package sk.tvhclient.android

import android.content.Context
import android.util.Base64
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import sk.tvhclient.shared.model.TvhServer
import sk.tvhclient.shared.net.DigestAuthenticator

/**
 * Coil ImageLoader for picons. Auth: Basic pre-emptively (the fast path for
 * basic/auto servers) + DigestAuthenticator on a 401 challenge, so picons
 * come through from a digest-only server as well in the default mode. 50 MB disk cache + memory
 * cache — picons are fetched lazily as you scroll, no upfront burst.
 */
object PiconImageLoader {

    @Volatile private var loader: ImageLoader? = null
    @Volatile private var forKey: String? = null
    /** M738: one disk cache for every loader built (two DiskCache instances must not share a directory). */
    @Volatile private var disk: DiskCache? = null

    /**
     * M738 (audit B22): the loader is keyed by what its auth depends on, not by the server id alone —
     * after editing a server's password or host (same id) the old loader kept sending the old
     * credentials / limiting them to the old host, and picons failed with 401 until a restart.
     */
    private fun keyOf(server: TvhServer?): String? = server?.let {
        it.id + "|" + it.baseUrl + "|" + it.username + "|" + it.password.hashCode() + "|" + it.authMode
    }

    fun get(context: Context, server: TvhServer?): ImageLoader {
        val key = keyOf(server)
        val existing = loader
        if (existing != null && forKey == key) return existing
        synchronized(this) {
            val again = loader
            if (again != null && forKey == key) return again
            val built = build(context.applicationContext, server)
            loader = built
            forKey = key
            // MXM7: the loader of the previous server / login is replaced — its decoded picons (up
            // to 32 MB) were held until the last screen let go of it and the collector got to it.
            // The loader itself stays usable for a screen that still shows it (it only decodes again).
            runCatching { again?.memoryCache?.clear() }
            return built
        }
    }

    /** M738: forget the loader (a server deleted / a backup restored); the next get() builds a new one. */
    fun invalidate() {
        synchronized(this) {
            runCatching { loader?.memoryCache?.clear() }   // MXM7
            loader = null; forKey = null
        }
    }

    /** M761 (audit S6): the system is short of memory — let the decoded picons go (the disk cache stays). */
    fun trimMemory() { runCatching { loader?.memoryCache?.clear() } }

    /** M272: manual clearing of the picon cache (memory + disk) — for "Refresh list" in settings. */
    fun clearCache(context: Context, server: TvhServer?) {
        val il = get(context, server)
        runCatching { il.memoryCache?.clear() }
        runCatching { il.diskCache?.clear() }
    }

    private fun build(context: Context, server: TvhServer?): ImageLoader {
        val hasCreds = server != null && server.username.isNotEmpty()
        // We send Basic pre-emptively only when digest is not forced (saves a roundtrip
        // on basic/auto servers); for digest-only the Authenticator below sorts it out.
        val preemptiveBasic: String? = if (hasCreds && server!!.authMode != "digest" && server.authMode != "none") {   // M903 (issue #74)
            val raw = sk.tvhclient.shared.net.TvhCredEscape.basicPair(server.username, server.password)   /* M712 */
            "Basic " + Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        } else null

        // M712: the server's own host/port as OkHttp sees it (null = cannot tell -> no restriction)
        val ownUrl = server?.baseUrl?.let { runCatching { it.toHttpUrlOrNull() }.getOrNull() }
        val builder = OkHttpClient.Builder()
            .connectionPool(sk.tvhclient.shared.net.TvhHttpPool.pool)   // MXC1: emptied when the app goes to the background
            .addInterceptor(Interceptor { chain ->
                // M712: credentials only to the Tvheadend server itself — a picon may be an
                // external logo URL (icon_public_url when the server's image cache is off)
                val u = chain.request().url
                val own = sk.tvhclient.shared.net.isOwnServer(ownUrl, u)   // M903 (issue #71)
                val req = chain.request().newBuilder().apply {
                    if (preemptiveBasic != null && own && sk.tvhclient.shared.net.AuthSchemeMemo.basicAllowed(server!!.authMode, u))   // M715
                        header("Authorization", preemptiveBasic)
                }.build()
                chain.proceed(req)
            })

        // Digest (and the Basic fallback) via the 401 challenge — so picons come through from
        // a digest-only server too, not only when Basic is forced.
        if (hasCreds && server!!.authMode != "none") {
            builder.authenticator(DigestAuthenticator(server.username, server.password, onlyHost = ownUrl?.host, onlyPort = ownUrl?.port ?: -1, httpsUpgradeOk = ownUrl?.isHttps == false))   // M712, M903
        }

        val ok = builder.build()

        return ImageLoader.Builder(context)
            .okHttpClient(ok)
            .memoryCache {
                // M761: a smaller share on devices with little memory (largeHeap makes 15 % tens of MB)
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                val small = am != null && (am.isLowRamDevice || am.memoryClass <= 128)
                val byShare = MemoryCache.Builder(context).maxSizePercent(if (small) 0.08 else 0.15).build()
                // M834: and never more than 32 MB — with largeHeap the share alone came to 40–75 MB
                val cap = 32 * 1024 * 1024
                if (byShare.maxSize <= cap) byShare else MemoryCache.Builder(context).maxSizeBytes(cap).build()
            }
            .diskCache {
                disk ?: DiskCache.Builder()
                    .directory(context.cacheDir.resolve("picons"))
                    .maxSizeBytes(50L * 1024 * 1024)
                    .build()
                    .also { disk = it }
            }
            .build()
    }

}
