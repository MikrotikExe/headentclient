package sk.tvhclient.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.graphics.drawable.toBitmap
import coil.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.api.ChannelRow
import sk.tvhclient.shared.model.EpgEvent
import sk.tvhclient.shared.model.TvhServer

/**
 * M573 (issue #7) — favourite channels as dynamic app shortcuts (ShortcutManager).
 *
 * Launchers that show app shortcuts (long-press on the icon on a phone,
 * on Google TV e.g. Projectivity) thus get tiles of favourite channels with
 * a picon; a click opens the player directly on the channel via the deep link
 * `headentclient://channel/<uuid>` ([DeepLink]).
 *
 * Published on every change of the favourites ([Favorites.save] -> [onFavoritesChanged])
 * and after every load of the channel list ([rowsLoaded], so that names and picons
 * are current). It keeps the channel list in [rows]; without it (e.g. a favourites change
 * before loading) it waits for the next load.
 *
 * The standard Google TV launcher does not show app shortcuts — nothing changes there.
 *
 * M809: favourite radio stations are published too (the favourites list is shared per server for
 * TV and radio) — after the TV favourites, in the user's order, within the same limit. Their
 * link carries `kind=radio`, so that they start as radio.
 */
object FavoriteShortcuts {

    private const val MAX = 8                 // launchers typically show 4–5, the system allows more
    private const val ICON_PX = 192

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var rows: Map<String, ChannelRow> = emptyMap()
    /** M809: the radio stations of the same load as [rows]. */
    @Volatile private var radioRows: Map<String, ChannelRow> = emptyMap()
    /** M580: now/next EPG for the row on the TV home screen. */
    @Volatile private var epg: Map<String, List<EpgEvent>> = emptyMap()
    @Volatile private var lastTvSignature: String? = null
    /** Signature of the most recently published content (server + uuid:name in order). */
    @Volatile private var lastSignature: String? = null
    /** Published with all picons? If not, it is retried on the next load. */
    @Volatile private var lastComplete = false

    /** The TV channel list has loaded — remember it and publish the shortcuts. */
    fun rowsLoaded(
        ctx: Context, serverId: String?, all: List<ChannelRow>, epgMap: Map<String, List<EpgEvent>> = emptyMap(),
        radio: List<ChannelRow> = emptyList()   // M809
    ) {
        rows = all.associateBy { it.channel.uuid }
        radioRows = radio.associateBy { it.channel.uuid }   // M809
        if (epgMap.isNotEmpty()) epg = epgMap
        schedule(ctx.applicationContext, serverId)
    }

    /**
     * M822: the background refresh ([TvHomeRefreshWorker]) loaded the channels and now/next of the
     * favourites while the app is closed — the same publishing as after [rowsLoaded], but awaited
     * (the worker must not finish before the row is written). It runs as [job], so a change coming
     * from the app itself replaces it exactly like any other pending publish. [epgMap] only holds
     * the favourites — all the row needs; the running app hands over its full map again with its
     * next [rowsLoaded].
     */
    suspend fun refreshFromBackground(
        ctx: Context, serverId: String, all: List<ChannelRow>, radio: List<ChannelRow>,
        epgMap: Map<String, List<EpgEvent>>
    ) {
        val app = ctx.applicationContext
        rows = all.associateBy { it.channel.uuid }
        radioRows = radio.associateBy { it.channel.uuid }
        if (epgMap.isNotEmpty()) epg = epgMap
        job?.cancel()
        val j = scope.launch {
            try { publish(app, serverId) }
            catch (e: CancellationException) { throw e }
            catch (e: Throwable) { CrashLogger.report(app, "FavoriteShortcuts", e) }
        }
        job = j
        try { j.join() }
        catch (e: CancellationException) { j.cancel(); throw e }   // the worker was stopped
    }

    /**
     * M738 (audit B21): the server the shortcuts and the TV home row were made for is gone — the
     * launcher shortcuts and the row are removed (publish() returned early without an active server,
     * so they stayed, pointing at channels that no longer exist). The next active server publishes
     * its own when its channel list loads.
     */
    fun clearAll(ctx: Context) {
        val app = ctx.applicationContext
        job?.cancel()
        rows = emptyMap(); epg = emptyMap()
        radioRows = emptyMap()   // M809
        lastSignature = null; lastTvSignature = null; lastComplete = false
        scope.launch {
            if (android.os.Build.VERSION.SDK_INT >= 25) runCatching { ShortcutManagerCompat.removeAllDynamicShortcuts(app) }
            runCatching { TvHomeChannel.remove(app) }
        }
    }

    /** The favourites have changed (add, remove, move). */
    fun onFavoritesChanged(ctx: Context, serverId: String) {
        schedule(ctx.applicationContext, serverId)
    }

    private fun schedule(app: Context, serverId: String?) {
        if (serverId == null) return
        if (android.os.Build.VERSION.SDK_INT < 25) return   // shortcuts are available from Android 7.1
        job?.cancel()
        job = scope.launch {
            delay(400)   // coalescing of rapid changes (dragging in Favourites)
            try { publish(app, serverId) }
            catch (e: CancellationException) { throw e }
            catch (e: Throwable) { CrashLogger.report(app, "FavoriteShortcuts", e) }
        }
    }

    private suspend fun publish(app: Context, serverId: String) {
        val server = Tvh.store.active()?.takeIf { it.id == serverId } ?: return
        val favs = Favorites.list(app, serverId)
        val snapshot = rows
        val favRows = favs.mapNotNull { snapshot[it] }
        TvInputProbe.rowsChanged(app, server, snapshot.values)   // M821: no-op unless the experimental TV input is on
        // M809: favourite radio stations follow the TV favourites (each part in the user's order)
        val radioSnapshot = radioRows
        val favRadio = favs.mapNotNull { u -> if (u in snapshot) null else radioSnapshot[u] }
        val radioIds = favRadio.mapTo(HashSet()) { it.channel.uuid }
        publishTvHome(app, (favRows + favRadio).take(MAX), radioIds)   // M580 (independent of the shortcut limit)
        val limit = minOf(MAX, ShortcutManagerCompat.getMaxShortcutCountPerActivity(app))
        // M809: TV channels first exactly as before, radio fills what is left of the limit
        val picked = (favRows.take(limit) + favRadio).take(limit)
        if (picked.isEmpty()) {
            if (lastSignature != "") { ShortcutManagerCompat.removeAllDynamicShortcuts(app); lastSignature = ""; lastComplete = true }
            return
        }
        // Cheap signature first — the channel list is refreshed on every EPG tick and
        // picons need not be loaded when nothing has changed (and last time they were all there)
        // M809: + the radio mark (a channel that turns out to be a radio gets a new link)
        val sig = picked.joinToString("|", prefix = serverId) {
            it.channel.uuid + ":" + it.channel.name + ":" + (it.piconUrl ?: "") + (if (it.channel.uuid in radioIds) ":r" else "")
        }
        if (sig == lastSignature && lastComplete) return
        val list = ArrayList<ShortcutInfoCompat>(picked.size)
        var complete = true
        picked.forEachIndexed { i, row ->
            val picon: Bitmap? = row.piconUrl?.let { loadPicon(app, server, it) }
            if (picon == null && row.piconUrl != null) complete = false
            val icon = when {
                picon == null -> IconCompat.createWithResource(app, R.mipmap.ic_launcher)
                android.os.Build.VERSION.SDK_INT >= 26 -> IconCompat.createWithAdaptiveBitmap(squareIcon(picon, adaptive = true))
                else -> IconCompat.createWithBitmap(squareIcon(picon, adaptive = false))
            }
            val isRadio = row.channel.uuid in radioIds   // M809
            val intent = Intent(Intent.ACTION_VIEW, DeepLink.channelUri(row.channel.uuid, serverId, radio = isRadio), app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            list += ShortcutInfoCompat.Builder(app, "ch:" + row.channel.uuid)
                .setShortLabel(row.channel.name.ifBlank { "#" + (row.channel.number ?: 0) })
                .setLongLabel(row.channel.name.ifBlank { "#" + (row.channel.number ?: 0) })
                .setIcon(icon)
                .setIntent(intent)
                .setRank(i)
                .build()
        }
        currentCoroutineContext().ensureActive()   // a cancelled job (a new change) publishes nothing
        ShortcutManagerCompat.setDynamicShortcuts(app, list)
        lastSignature = sig
        lastComplete = complete
    }

    /** Picon via Coil (cache + network); null when it fails to load. */
    suspend fun loadPicon(app: Context, server: TvhServer, url: String): Bitmap? {
        val loader = PiconImageLoader.get(app, server)
        return try {
            val res = loader.execute(
                ImageRequest.Builder(app).data(url).allowHardware(false).size(ICON_PX).build()
            )
            (res.drawable as? BitmapDrawable)?.bitmap ?: res.drawable?.toBitmap(ICON_PX, ICON_PX)
        } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
    }

    /**
     * M580: row on the Android TV home screen. The signature also includes the current
     * programmes so that the "Now / Next" text is rewritten on every new now/next.
     */
    private suspend fun publishTvHome(app: Context, picked: List<ChannelRow>, radio: Set<String> = emptySet()) {   // M809: radio
        if (!TvHomeChannel.supported(app)) return
        val e = epg
        val nowSec = System.currentTimeMillis() / 1000
        val sig = picked.joinToString("|") { r ->
            val ev = e[r.channel.uuid].orEmpty()
            val cur = ev.firstOrNull { it.isCurrentAt(nowSec) }
            val curStop = cur?.stop ?: r.nowStop
            val next = ev.firstOrNull { it.start >= (if (curStop > 0) curStop else nowSec) }
            r.channel.uuid + ":" + r.channel.name + ":" + (cur?.title ?: r.nowTitle.orEmpty()) + ":" + curStop + ":" + (next?.title ?: "") +
                (if (r.channel.uuid in radio) ":r" else "")   // M809
        }
        if (sig == lastTvSignature) return
        currentCoroutineContext().ensureActive()
        val ok = try { TvHomeChannel.publish(app, picked, e, radio); true }   // M809: radio
            catch (ce: CancellationException) { throw ce }
            catch (t: Throwable) { CrashLogger.report(app, "TvHomeChannel", t); false }
        if (ok) lastTvSignature = sig
    }

    /**
     * Picons are wide logos on a transparent background; a shortcut icon is a square. The logo is
     * placed into a square with a margin on a dark backing (white logos would otherwise blend into a light
     * launcher). The adaptive version (Android 8+) is "full bleed" — the launcher
     * crops it into its own shape itself, which is why the logo sits in the safe zone (the middle half)
     * and the backing has no rounding; the legacy version has rounded corners of its own.
     */
    private fun squareIcon(src: Bitmap, adaptive: Boolean): Bitmap {
        val out = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x1e, 0x2a, 0x3a) }
        val r = if (adaptive) 0f else ICON_PX * 0.18f
        c.drawRoundRect(RectF(0f, 0f, ICON_PX.toFloat(), ICON_PX.toFloat()), r, r, bg)
        val pad = ICON_PX * (if (adaptive) 0.25f else 0.14f)
        val avail = ICON_PX - 2 * pad
        val scale = minOf(avail / src.width, avail / src.height)
        val w = src.width * scale
        val h = src.height * scale
        val dst = RectF((ICON_PX - w) / 2f, (ICON_PX - h) / 2f, (ICON_PX + w) / 2f, (ICON_PX + h) / 2f)
        c.drawBitmap(src, null, dst, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }
}

/**
 * M573 — deep link to a channel: `headentclient://channel/<uuid>`.
 *
 * It is received by [MainActivity] (intent-filter in the manifest), which defers the request into
 * [pending]; it is carried out by the UI, which can wait for the channels to load and populate
 * LivePlaylist (the same reason as with restoring the last channel, M496) — opening the player
 * directly would play a single channel without CH+/-.
 *
 * It can also be used from other apps / launchers / adb:
 *   am start -a android.intent.action.VIEW -d "headentclient://channel/<uuid>"
 */
object DeepLink {
    const val SCHEME = "headentclient"
    const val HOST_CHANNEL = "channel"

    val pending = mutableStateOf<String?>(null)

    /** M809: the pending link is a radio station (`kind=radio`) — read by the TV home, which has to
     *  choose the list to wait for before the channels load; the phone finds the station by its list. */
    @Volatile var pendingRadio = false
    private const val PARAM_KIND = "kind"
    private const val KIND_RADIO = "radio"

    /** M743 (audit R3): the link carries the server it belongs to — a shortcut made on server A would
     *  otherwise start a different channel with the same id on server B. */
    private const val PARAM_SERVER = "srv"

    fun channelUri(uuid: String, serverId: String? = null, radio: Boolean = false): Uri {   // M809: radio
        val b = Uri.Builder().scheme(SCHEME).authority(HOST_CHANNEL).appendPath(uuid)
        if (!serverId.isNullOrBlank()) b.appendQueryParameter(PARAM_SERVER, serverId)
        if (radio) b.appendQueryParameter(PARAM_KIND, KIND_RADIO)   // M809
        return b.build()
    }

    /** Returns true if the intent was a deep link to a channel (and was taken over). */
    fun handle(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_VIEW) return false
        val d = intent.data ?: return false
        if (d.scheme != SCHEME || d.host != HOST_CHANNEL) return false
        val uuid = d.lastPathSegment?.trim().orEmpty()
        if (uuid.isEmpty()) return false
        // M743: a link made for another server is ignored (the app just opens); links without the
        // parameter (older shortcuts, adb, other apps) keep working on the active server as before
        val srv = runCatching { d.getQueryParameter(PARAM_SERVER) }.getOrNull()
        val radio = runCatching { d.getQueryParameter(PARAM_KIND) }.getOrNull() == KIND_RADIO   // M809
        // M917 (issue #98): the link names a server, and asking for the active one opens the
        // encrypted store - on a cold start that was a wait on the main thread (the ANR M688 took
        // out of the normal start). Until the store is open the link only waits here; it is kept in
        // the process, so a recreation of the activity in the meantime does not lose it.
        if (!sk.tvhclient.shared.Tvh.isStoreReady) { waiting = Waiting(uuid, srv, radio); return true }
        accept(uuid, srv, radio)
        return true
    }

    private class Waiting(val uuid: String, val srv: String?, val radio: Boolean)
    @Volatile private var waiting: Waiting? = null

    /** M917 (issue #98): the store is open - the link that waited for it is taken over now. */
    fun storeReady() {
        val w = waiting ?: return
        waiting = null
        accept(w.uuid, w.srv, w.radio)
    }

    private fun accept(uuid: String, srv: String?, radio: Boolean) {
        // a store that cannot be opened is left to the regular start (M512), the link is dropped
        if (!srv.isNullOrBlank() && srv != runCatching { sk.tvhclient.shared.Tvh.store.active()?.id }.getOrNull()) return
        pendingRadio = radio
        pending.value = uuid
    }
}
