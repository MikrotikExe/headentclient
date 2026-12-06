package sk.tvhclient.android

import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.tv.TvContract
import androidx.tvprovider.media.tv.ChannelLogoUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.api.ChannelRow
import sk.tvhclient.shared.model.TvhServer

/**
 * M821: "System TV input (experimental)" — off by default, TV devices only.
 */
object TvInputPref {
    private const val PREFS = "app_prefs"
    private const val KEY = "tv_input_probe"

    fun get(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun set(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, enabled).apply()
    }
}

/**
 * M821: a minimal Android TV Input Framework (TIF) probe.
 *
 * The purpose is to find out whether a device's own TV app (which may show only the built-in DVB
 * input) lists third-party TV inputs at all. With the setting on, [TvInputProbeService] is enabled
 * (it is declared disabled in the manifest) and the favourite TV channels of the active server are
 * written to the system TV provider under our input id; playback is a plain HTTP live stream in
 * the service's session. No EPG programmes.
 *
 * With the setting off (the default) nothing here runs: the service and its setup activity stay
 * disabled components, so the system does not know the app as a TV input, and the channels written
 * earlier are deleted.
 *
 * A channel row carries "<server id>\n<channel uuid>" in COLUMN_INTERNAL_PROVIDER_DATA — that is
 * the key for updating in place and what the session resolves on a tune.
 */
internal object TvInputProbe {

    /** Without favourites the first channels of the list are published, so the probe shows something. */
    private const val FALLBACK_COUNT = 20

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    /** Signature of the rows written last (server + uuid:number:name), to skip identical rewrites. */
    @Volatile private var lastSignature: String? = null

    fun supported(ctx: Context): Boolean = isTvUiMode(ctx)

    fun inputId(ctx: Context): String =
        TvContract.buildInputId(ComponentName(ctx.applicationContext, TvInputProbeService::class.java))

    fun providerData(serverId: String, uuid: String): String = serverId + "\n" + uuid

    /** (server id, channel uuid) from a row's provider data, null when it is not ours. */
    fun parseProviderData(blob: ByteArray?): Pair<String, String>? {
        val s = blob?.let { runCatching { String(it, Charsets.UTF_8) }.getOrNull() } ?: return null
        val i = s.indexOf('\n')
        if (i <= 0 || i >= s.length - 1) return null
        return s.substring(0, i) to s.substring(i + 1)
    }

    /** The setting was switched in the Settings: enable + sync, or disable + delete. Returns at once. */
    fun onSettingChanged(ctx: Context, enabled: Boolean) {
        val app = ctx.applicationContext
        scope.launch {
            runCatching {
                setComponentsEnabled(app, enabled && supported(app))
                if (enabled && supported(app)) syncBlocking(app) else removeChannels(app)
            }.onFailure { CrashLogger.report(app, "TvInputProbe", it) }
        }
    }

    /**
     * The channel list has loaded or the favourites have changed (called from [FavoriteShortcuts],
     * IO thread). Does nothing unless the setting is on.
     */
    fun rowsChanged(app: Context, server: TvhServer, tvRows: Collection<ChannelRow>) {
        if (!TvInputPref.get(app) || !supported(app)) return
        runCatching {
            // a setting restored from a backup: the component state is not part of the backup
            setComponentsEnabled(app, true)
            writeChannels(app, server, pick(app, server, tvRows.toList()), force = false)
        }.onFailure { CrashLogger.report(app, "TvInputProbe", it) }
    }

    /**
     * Loads the channels of the active server and writes them. Blocking (network) — call off the
     * main thread. Returns the number of channels published, null when it could not be done.
     */
    fun syncBlocking(app: Context): Int? {
        if (!TvInputPref.get(app) || !supported(app)) return null
        val server = runCatching { Tvh.store.active() }.getOrNull() ?: return null
        val rows = runCatching {
            runBlocking {
                withTimeoutOrNull(20_000L) {
                    val api = Tvh.apiFor(server)
                    try { Tvh.channelRepository(server, api).allRows(false) } finally { api.close() }
                }
            }
        }.onFailure { CrashLogger.report(app, "TvInputProbe", it) }.getOrNull() ?: return null
        return runCatching { writeChannels(app, server, pick(app, server, rows), force = true) }
            .onFailure { CrashLogger.report(app, "TvInputProbe", it) }.getOrNull()
    }

    /** Favourite TV channels in the user's order; none -> the first [FALLBACK_COUNT] of the list.
     *  Hidden channels and channels behind the parental PIN are never published. */
    private fun pick(app: Context, server: TvhServer, tvRows: List<ChannelRow>): List<ChannelRow> {
        val hidden = HiddenChannels.all(app, server.id)
        val usable = tvRows.filter {
            it.channel.uuid !in hidden && !ParentalLock.channelLockedProtected(app, server.id, it.channel.uuid)
        }
        val byUuid = usable.associateBy { it.channel.uuid }
        val favs = Favorites.list(app, server.id).mapNotNull { byUuid[it] }
        return favs.ifEmpty { usable.take(FALLBACK_COUNT) }
    }

    private fun setComponentsEnabled(app: Context, enabled: Boolean) {
        val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        for (cls in listOf(TvInputProbeService::class.java, TvInputSetupActivity::class.java)) {
            runCatching {
                val cn = ComponentName(app, cls)
                val pm = app.packageManager
                if (pm.getComponentEnabledSetting(cn) != state) {
                    pm.setComponentEnabledSetting(cn, state, PackageManager.DONT_KILL_APP)
                    CrashLogger.report(app, "TvInputProbe", cls.simpleName + (if (enabled) " enabled" else " disabled"))
                }
            }.onFailure { CrashLogger.report(app, "TvInputProbe", it) }
        }
    }

    /** Deletes every channel of our input (the home-screen preview channel has no input id and stays). */
    private fun removeChannels(app: Context) {
        synchronized(lock) {
            lastSignature = null
            val n = runCatching {
                app.contentResolver.delete(TvContract.buildChannelsUriForInput(inputId(app)), null, null)
            }.onFailure { CrashLogger.report(app, "TvInputProbe", it) }.getOrDefault(0)
            if (n > 0) CrashLogger.report(app, "TvInputProbe", "removed $n channels")
        }
    }

    /** Idempotent: existing rows are updated in place, new ones inserted, stale ones deleted. */
    private fun writeChannels(app: Context, server: TvhServer, rows: List<ChannelRow>, force: Boolean): Int {
        val sig = rows.joinToString("|", prefix = server.id + "|") {
            it.channel.uuid + ":" + it.channel.numberText + ":" + it.channel.name
        }
        val newLogos = ArrayList<Pair<Long, String>>()
        synchronized(lock) {
            if (!force && sig == lastSignature) return rows.size
            val resolver = app.contentResolver
            val input = inputId(app)
            val channelsUri = TvContract.buildChannelsUriForInput(input)
            val existing = HashMap<String, Long>()
            val stale = ArrayList<Long>()
            resolver.query(
                channelsUri,
                arrayOf(TvContract.Channels._ID, TvContract.Channels.COLUMN_INTERNAL_PROVIDER_DATA),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val key = runCatching { c.getBlob(1) }.getOrNull()?.let { String(it, Charsets.UTF_8) }
                    // a row without a key, or a second row with the same key, is removed below
                    if (key == null || existing.containsKey(key)) stale += id else existing[key] = id
                }
            }
            var inserted = 0
            var updated = 0
            var browsableWritable = true
            rows.forEachIndexed { i, row ->
                val key = providerData(server.id, row.channel.uuid)
                val values = ContentValues().apply {
                    put(TvContract.Channels.COLUMN_INPUT_ID, input)
                    put(TvContract.Channels.COLUMN_TYPE, TvContract.Channels.TYPE_OTHER)
                    put(TvContract.Channels.COLUMN_SERVICE_TYPE, TvContract.Channels.SERVICE_TYPE_AUDIO_VIDEO)
                    put(TvContract.Channels.COLUMN_DISPLAY_NAME, row.channel.name.ifBlank { "#" + (row.channel.number ?: 0) })
                    put(TvContract.Channels.COLUMN_DISPLAY_NUMBER, row.channel.numberText.ifEmpty { (i + 1).toString() })
                    put(TvContract.Channels.COLUMN_INTERNAL_PROVIDER_DATA, key.toByteArray(Charsets.UTF_8))
                    put(TvContract.Channels.COLUMN_SEARCHABLE, 1)
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        put(TvContract.Channels.COLUMN_INTERNAL_PROVIDER_ID, row.channel.uuid)
                    }
                }
                val id = existing.remove(key)
                if (id != null) {
                    if (runCatching { resolver.update(TvContract.buildChannelUri(id), values, null, null) }
                            .onFailure { CrashLogger.report(app, "TvInputProbe", it) }.isSuccess) updated++
                } else {
                    // COLUMN_BROWSABLE is a system column: a TV provider that reserves it for system apps
                    // rejects the whole insert with a SecurityException — then the row goes in without it
                    // and the device's TV app decides about showing the channel.
                    var uri: android.net.Uri? = null
                    if (browsableWritable) {
                        uri = runCatching {
                            resolver.insert(TvContract.Channels.CONTENT_URI, ContentValues(values).apply {
                                put(TvContract.Channels.COLUMN_BROWSABLE, 1)
                            })
                        }.onFailure {
                            if (it is SecurityException) {
                                browsableWritable = false
                                CrashLogger.report(app, "TvInputProbe", "COLUMN_BROWSABLE is not writable here: " + it.message)
                            }
                        }.getOrNull()
                    }
                    if (uri == null) {
                        uri = runCatching { resolver.insert(TvContract.Channels.CONTENT_URI, values) }
                            .onFailure { CrashLogger.report(app, "TvInputProbe", it) }.getOrNull()
                    }
                    val newId = uri?.let { runCatching { ContentUris.parseId(it) }.getOrNull() }
                    if (newId != null) {
                        inserted++
                        row.piconUrl?.let { newLogos += newId to it }
                    }
                }
            }
            stale += existing.values
            for (id in stale) runCatching { resolver.delete(TvContract.buildChannelUri(id), null, null) }
            lastSignature = sig
            if (inserted > 0 || stale.isNotEmpty() || force) {
                CrashLogger.report(app, "TvInputProbe",
                    "channels: ${rows.size} published ($inserted new, $updated updated, ${stale.size} removed), input $input")
            }
        }
        // channel logos for the new rows, best effort and outside the lock (picons come over the network)
        if (newLogos.isNotEmpty()) scope.launch {
            for ((id, url) in newLogos) runCatching {
                val bmp = FavoriteShortcuts.loadPicon(app, server, url) ?: return@runCatching
                ChannelLogoUtils.storeChannelLogo(app, id, bmp)
            }
        }
        return rows.size
    }
}
