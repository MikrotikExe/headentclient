package sk.tvhclient.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.View
import sk.tvhclient.shared.htsp.DvbSubtitleDecoder
import sk.tvhclient.shared.teletext.TeletextSubtitles

/**
 * An overlay above the video that renders DVB subtitles decoded by us (DvbSubtitleDecoder).
 * libVLC does not touch the subtitles at all — we alone decide about display, so nothing gets dropped.
 *
 * Every page arrives with a target time (ms on the player axis). A ticker reads the player's current
 * time and shows the newest page with targetMs <= now; an empty page = hide.
 *
 * M808: teletext subtitles (page 888…) go through the same queue as text cues ([onCue]) and are
 * drawn here as ordinary subtitle lines on a dark box — only one of the two sources is on at a time.
 */
class SubtitleOverlayView(context: Context) : View(context) {

    private class Timed(
        val targetMs: Long, val timeoutMs: Int,
        val w: Int, val h: Int, val pixels: IntArray?, val empty: Boolean,
        val cue: TeletextSubtitles.Cue? = null,   // M808: a teletext subtitle (text) instead of a bitmap
        // M833: [pixels] is the rectangle pw × ph at (px, py) of the w × h subtitle display
        val px: Int = 0, val py: Int = 0, val pw: Int = w, val ph: Int = h
    )

    private val queue = ArrayList<Timed>()   // sorted by targetMs
    private val lock = Any()
    private var clock: (() -> Long)? = null
    private var aspect: (() -> Float)? = null
    private var current: Timed? = null
    private var bitmap: Bitmap? = null
    /** M808: the teletext subtitle on the screen (null = none). */
    private var textCue: TeletextSubtitles.Cue? = null
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val boxPaint = Paint().apply { color = 0xC0000000.toInt() }
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val src = Rect()
    private val dst = Rect()
    /** M833: where the bitmap sits in the subtitle display (px, py) and the display's size — set with [bitmap]. */
    private val dstF = android.graphics.RectF()
    private var bmpX = 0
    private var bmpY = 0
    private var pageW = 0
    private var pageH = 0
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    /** M761: [start] was called and [stopTicker] not yet — the ticker may run when there is work. */
    @Volatile private var started = false

    /**
     * M761 (audit V1): the ticker runs only while there is something to time — a page waiting in
     * the queue or a page on the screen (its timeout). Until now it ran 25 times a second on the
     * main thread for the whole playback, each time asking libVLC for the clock, even with no
     * subtitles selected at all.
     */
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            update()
            val idle = bitmap == null && textCue == null && synchronized(lock) { queue.isEmpty() }   // M808: + text
            if (idle) { running = false; return }
            handler.postDelayed(this, 40)
        }
    }

    /** Starts the ticker if it is allowed and not running (safe from any thread). */
    private fun kick() {
        handler.post {
            if (started && !running) { running = true; tick.run() }
        }
    }

    fun start(clockSource: () -> Long, aspectSource: () -> Float) {
        clock = clockSource
        aspect = aspectSource
        started = true
        kick()
    }

    fun stopTicker() { started = false; running = false; handler.removeCallbacks(tick) }

    /** A newly decoded page with a target time (ms on the player axis). */
    fun onPage(page: DvbSubtitleDecoder.DecodedPage, targetMs: Long) {
        val t = Timed(
            targetMs,
            if (page.timeoutMs in 1..30000) page.timeoutMs else 12000,
            page.width, page.height, page.pixels, page.isEmpty,
            px = page.pixX, py = page.pixY, pw = page.pixW, ph = page.pixH   // M833
        )
        synchronized(lock) {
            queue.add(t)
            queue.sortBy { it.targetMs }
            while (queue.size > 256) queue.removeAt(0)
        }
        kick()   // M761
    }

    /**
     * M808: a teletext subtitle cue with a target time (ms on the player's axis); an empty cue hides
     * the previous one. Teletext has no display time of its own — a cue stays until the next one,
     * [TTX_TIMEOUT_MS] is only a guard against a lost "erase".
     */
    fun onCue(cue: TeletextSubtitles.Cue, targetMs: Long) {
        val t = Timed(targetMs, TTX_TIMEOUT_MS, 0, 0, null, cue.isEmpty, cue)
        synchronized(lock) {
            queue.add(t)
            queue.sortBy { it.targetMs }
            while (queue.size > 256) queue.removeAt(0)
        }
        kick()
    }

    /** Clears the state (channel/language switch, subtitles turned off). */
    fun reset() {
        synchronized(lock) { queue.clear() }
        current = null
        bitmap = null
        textCue = null   // M808
        postInvalidate()
    }

    private fun update() {
        // clock touches mediaPlayer.time; after the player is released getTime() throws
        // IllegalStateException ("can't get VLCObject instance") — it must not bring the app down.
        val now = runCatching { clock?.invoke() }.getOrNull() ?: return
        var chosen: Timed? = null
        synchronized(lock) {
            var idx = -1
            for (k in queue.indices) { if (queue[k].targetMs <= now) idx = k else break }
            if (idx >= 0) {
                chosen = queue[idx]
                repeat(idx) { queue.removeAt(0) }   // discard already past pages (chosen stays at the beginning)
            }
        }
        val c = chosen ?: return
        val expired = now > c.targetMs + c.timeoutMs
        if (c === current) {
            if (expired && (bitmap != null || textCue != null)) { bitmap = null; textCue = null; invalidate() }   // M808: + text
            return
        }
        current = c
        textCue = if (c.empty || expired) null else c.cue   // M808
        bitmap = if (c.empty || c.pixels == null || expired) {
            null
        } else {
            // M833: the bitmap is only the regions' bounding box, not the whole display
            src.set(0, 0, c.pw, c.ph)
            bmpX = c.px; bmpY = c.py; pageW = c.w; pageH = c.h
            runCatching { Bitmap.createBitmap(c.pixels, c.pw, c.ph, Bitmap.Config.ARGB_8888) }.getOrNull()
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val bmp = bitmap
        val cue = textCue   // M808
        if (bmp == null && cue == null) return
        // The subtitle area corresponds to the whole video picture. The video is inserted into the view
        // preserving the aspect ratio (letterbox/pillarbox), so we map the subtitles onto
        // the same rectangle — otherwise vertically they would fall into the black bar.
        val va = (aspect?.invoke() ?: (16f / 9f)).let { if (it > 0f) it else 16f / 9f }
        val vw = width.toFloat()
        val vh = height.toFloat()
        var rw = vw
        var rh = vw / va
        if (rh > vh) { rh = vh; rw = vh * va }
        val ox = ((vw - rw) / 2f).toInt()
        val oy = ((vh - rh) / 2f).toInt()
        if (bmp != null && pageW > 0 && pageH > 0) {
            // M833: the whole display maps onto this rectangle (as before); the bitmap covers only
            // its part (bmpX, bmpY, src.width × src.height) and is drawn at the same mapping
            dst.set(ox, oy, ox + rw.toInt(), oy + rh.toInt())
            val sx = dst.width().toFloat() / pageW
            val sy = dst.height().toFloat() / pageH
            dstF.set(
                dst.left + bmpX * sx, dst.top + bmpY * sy,
                dst.left + (bmpX + src.width()) * sx, dst.top + (bmpY + src.height()) * sy
            )
            canvas.drawBitmap(bmp, src, dstF, paint)
        }
        if (cue != null) drawCue(canvas, cue, ox.toFloat(), oy.toFloat(), rw, rh)   // M808
    }

    /**
     * M808: teletext subtitle lines inside the video rectangle — centred, stacked at the bottom (at
     * the top when the page places them in the upper half), each on its own dark box, in the
     * colours of the page. The 40×25 teletext grid itself is not reproduced.
     */
    private fun drawCue(canvas: Canvas, cue: TeletextSubtitles.Cue, ox: Float, oy: Float, rw: Float, rh: Float) {
        val lines = cue.lines
        if (lines.isEmpty() || rw <= 0f || rh <= 0f) return
        val size = rh / 19f
        val lineH = size * 1.32f
        val pad = size * 0.35f
        val maxW = rw * 0.94f - 2f * pad
        val top = lines.sumOf { it.row } / lines.size <= 11
        var y = if (top) oy + rh * 0.06f else oy + rh * 0.94f - lineH * lines.size
        for (line in lines) {
            textPaint.textSize = size
            var w = 0f
            for (s in line.segments) w += textPaint.measureText(s.text)
            if (w > maxW && w > 0f) {
                // a line too long for the picture (narrow video): shrink it to fit
                textPaint.textSize = size * maxW / w
                w = 0f
                for (s in line.segments) w += textPaint.measureText(s.text)
            }
            val left = ox + (rw - w) / 2f
            canvas.drawRect(left - pad, y, left + w + pad, y + lineH, boxPaint)
            val fm = textPaint.fontMetrics
            val base = y + (lineH - (fm.descent - fm.ascent)) / 2f - fm.ascent
            var x = left
            for (s in line.segments) {
                textPaint.color = TTX_COLORS[s.fg and 7]
                canvas.drawText(s.text, x, base, textPaint)
                x += textPaint.measureText(s.text)
            }
            y += lineH
        }
    }

    private companion object {
        /** M808: a teletext cue is dropped after this long without an update (ms). */
        const val TTX_TIMEOUT_MS = 20_000
        /** M808: teletext colours 0..7 — black, red, green, yellow, blue, magenta, cyan, white. */
        val TTX_COLORS = intArrayOf(
            0xFF000000.toInt(), 0xFFFF4040.toInt(), 0xFF40FF40.toInt(), 0xFFFFFF40.toInt(),
            0xFF6080FF.toInt(), 0xFFFF60FF.toInt(), 0xFF40FFFF.toInt(), 0xFFFFFFFF.toInt()
        )
    }
}
