package br.arthur.tvhome

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/** The Sky screensaver: hills under a sky that follows the time of day, with the clock above. */
class SkyDream : SaverDream() {
    override fun create(): Saver = SkySaver(this)
}

class SkySaver(context: Context) : Saver {
    val sky = SkyView(context)
    private val clock = DriftingClock(context, restAlpha = 0.92f, shadow = true)
    override val view = FrameLayout(context).apply {
        clipChildren = false
        addView(sky, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(clock.view, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    // The clock keeps to the sky, clear of the sun and moon, and moves every few minutes.
    private var minute = 0
    private val minutes = MinuteTicker(view) {
        if (minute++ % 3 == 0) clock.showNext(::place) else clock.refresh()
    }

    private fun place(w: Int, h: Int): Pair<Float, Float> {
        val margin = clock.dp(56).toFloat()
        return clearSpot(
            w.toFloat(), h.toFloat(),
            left = margin, top = margin,
            right = view.width - margin, bottom = view.height * 0.52f,
            avoid = sky.bodies(),
        )
    }

    override fun start() {
        sky.running = true
        minutes.start()
    }

    override fun stop() {
        sky.running = false
        minutes.stop()
    }
}

/** A rectangle to keep clear of. Plain numbers, so [clearSpot] can be tested off the device. */
class Zone(val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * A random spot for a [w] x [h] block inside the given bounds, clear of everything in [avoid].
 * With the sun and moon both up there may be no such spot: then it's the one covering them least.
 */
fun clearSpot(
    w: Float, h: Float, left: Float, top: Float, right: Float, bottom: Float,
    avoid: List<Zone>, random: Random = Random,
): Pair<Float, Float> {
    val roomX = (right - left - w).coerceAtLeast(0f)
    val roomY = (bottom - top - h).coerceAtLeast(0f)
    // Every spot on a fine grid, nudged at random so it doesn't always land on the same lines.
    val columns = 40
    val rows = 8
    val nudgeX = random.nextFloat()
    val nudgeY = random.nextFloat()
    var best = left to top
    var least = Float.MAX_VALUE
    var ties = 0
    for (i in 0 until columns) for (j in 0 until rows) {
        val x = left + roomX * (i + nudgeX) / columns
        val y = top + roomY * (j + nudgeY) / rows
        var covered = 0f
        for (z in avoid) {
            covered += (min(x + w, z.right) - max(x, z.left)).coerceAtLeast(0f) *
                (min(y + h, z.bottom) - max(y, z.top)).coerceAtLeast(0f)
        }
        if (covered < least) {
            least = covered
            ties = 0
        }
        // Each of the equally good spots is as likely as the others.
        if (covered == least && random.nextInt(++ties) == 0) best = x to y
    }
    return best
}

/**
 * A window onto hills under the real sky. The sun crosses from 6:30 to 18:30, dawn and dusk warm
 * the horizon, and at night the stars come out and wheel slowly round the pole, the moon shows
 * tonight's phase, a shooting star crosses now and then, and lamps come on in the valley (most go
 * out late at night, and come back on before dawn). From 23:00 to midnight there's a meteor
 * shower. Clouds drift across all day.
 *
 * Kept cheap for the TV. [SkyScene] paints the sky and the hills into bitmaps on its own thread,
 * and only when they would come out different, so a frame here is two bitmaps, the clouds and all
 * the stars in a single draw. Frames come at a steady 15 fps (30 while a shooting star crosses
 * and through the meteor shower).
 */
class SkyView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    /** The real clock, unless a preview asks for another time of day or a time-lapse. */
    private class SceneClock(val real: Long, val scene: Long, val speed: Float) {
        fun now() = scene + ((System.currentTimeMillis() - real) * speed.toDouble()).toLong()
    }

    @Volatile private var clock = System.currentTimeMillis().let { SceneClock(it, it, 1f) }

    /** Shows the sky at [minuteOfDay] (0–1439) today, running [speed] times faster than real time. */
    fun setTime(minuteOfDay: Int?, speed: Float) {
        val real = System.currentTimeMillis()
        val scene = if (minuteOfDay == null) real else Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis + minuteOfDay.coerceIn(0, 1439) * 60_000L
        clock = SceneClock(real, scene, speed.coerceAtLeast(0.1f))
        painter?.repaint()
    }

    var running = false
        set(value) {
            if (field == value) return
            field = value
            if (value) startPainter() else {
                removeCallbacks(frame)
                painter?.quit()
                painter = null
            }
        }

    /** Where the sun and moon are, so the clock can stay out of their way. */
    fun bodies(): List<Zone> = SkyMoment(clock.now(), width, height, density).bodies(pad = dp(70f))

    // ---------------------------------------------------------------- the painter's thread

    private var painter: Painter? = null
    private var scene: SkyScene? = null
    private var look: SkyLook? = null
    private var stars: StarField? = null
    private var firstLookAt = 0L

    /** Builds the scene, then keeps the look and the stars up to date, away from the view's thread. */
    private inner class Painter(private val w: Int, private val h: Int, ready: SkyScene?) {
        private val thread = HandlerThread("sky").apply { start() }
        private val handler = Handler(thread.looper)
        private val main = Handler(Looper.getMainLooper())
        private var scene = ready
        private var last: SkyLook? = null
        private var lastAt = 0L

        private val tick = object : Runnable {
            override fun run() {
                val clock = clock
                val now = clock.now()
                val scene = scene ?: SkyScene(w, h, density, dayOf(now)).also { scene = it }
                val at = SystemClock.uptimeMillis()
                // Colours take many seconds to change by a single step, so that's often enough to look.
                var look = last
                if (look == null || clock.speed > 1f || at - lastAt >= 10_000) {
                    look = scene.look(SkyMoment(now, w, h, density), last)
                    lastAt = at
                    // From here on it's upkeep: leave the fast cores to whoever needs them.
                    if (last == null) Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                    last = look
                }
                val stars = scene.stars(now, look.moment)
                main.post { if (painter === this@Painter) show(scene, look, stars) }
                handler.postDelayed(this, if (clock.speed > 1f) 250 else 2_000)
            }
        }

        init {
            handler.post(tick)
        }

        fun repaint() {
            handler.removeCallbacks(tick)
            handler.post {
                lastAt = 0L
                tick.run()
            }
        }

        fun quit() {
            thread.quit()
        }
    }

    private fun startPainter() {
        if (!running || width == 0 || height == 0) return
        painter?.quit()
        painter = Painter(width, height, scene?.takeIf { it.w == width && it.h == height })
    }

    private fun show(scene: SkyScene, look: SkyLook, stars: StarField?) {
        if (this.scene !== scene) {
            this.scene = scene
            starPaint.shader = BitmapShader(scene.starDots, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        if (stars !== this.stars) scene.spareStars = this.stars
        this.stars = stars
        val old = this.look
        this.look = look
        if (old == null) invalidate() else old.recycle(except = look)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = startPainter()

    override fun onDetachedFromWindow() {
        running = false
        super.onDetachedFromWindow()
        // TV Home stays in memory after the screensaver; its pictures needn't.
        look?.recycle(except = null)
        look = null
        stars = null
        scene?.recycle()
        scene = null
    }

    private fun dayOf(millis: Long): Long {
        val c = Calendar.getInstance().apply { timeInMillis = millis }
        return c.get(Calendar.YEAR) * 1000L + c.get(Calendar.DAY_OF_YEAR)
    }

    // ---------------------------------------------------------------- drawing

    private val copy = Paint(Paint.FILTER_BITMAP_FLAG)
    private val cloudPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val sunPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val starPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val rect = RectF()

    private var lastFrame = 0L
    private var shootStart = 0L
    private var shootNext = 0L
    private val shoot = FloatArray(5) // x, y, dx, dy, length
    private val frame = Runnable { invalidate() }
    private var starVis = 0f

    override fun onDraw(canvas: Canvas) {
        val look = look
        val scene = scene
        if (look == null || scene == null) {
            // The painter is still on its first look; it asks for a frame when it's done.
            canvas.drawColor(Color.BLACK)
            return
        }
        val w = width
        val h = height
        val m = look.moment
        starVis = m.starVis
        // The time of the frame itself, not of this call: steps come out even.
        val real = drawingTime
        if (firstLookAt == 0L) firstLookAt = real
        val dt = if (lastFrame == 0L) 0f else ((real - lastFrame).coerceIn(0, 200)) / 1000f
        lastFrame = real

        rect.set(0f, 0f, w.toFloat(), look.back.height * 2f)
        canvas.drawBitmap(look.back, null, rect, copy)

        stars?.let { drawStars(canvas, it, real) }
        drawShootingStar(canvas, w, h, real)
        drawShower(canvas, w, h, m, real, dt)

        look.moon?.let { canvas.drawBitmap(it, m.moonX - it.width / 2, m.moonY - it.height / 2, null) }
        if (m.sunUp) {
            sunPaint.color = m.sunColor
            canvas.drawCircle(m.sunX, m.sunY, dp(30f), sunPaint)
        }

        // Clouds are alpha masks: the paint's colour fills them.
        cloudPaint.color = m.cloudColor
        for (cloud in scene.clouds) {
            cloud.x += cloud.speed * dt
            if (cloud.x > w) cloud.x = -cloud.width
            rect.set(cloud.x, cloud.y, cloud.x + cloud.width, cloud.y + cloud.height)
            canvas.drawBitmap(cloud.bitmap, null, rect, cloudPaint)
        }

        canvas.drawBitmap(look.front, 0f, scene.frontTop.toFloat(), null)

        // The first look comes up out of the dark.
        val dark = 1f - (real - firstLookAt) / FADE_IN_MS
        if (dark > 0f) canvas.drawColor(SkyMoment.withAlpha(Color.BLACK, dark))

        // 15 fps is plenty for drifting clouds and twinkling; shooting stars get 30.
        val fast = dark > 0f || shootStart != 0L || showerLevel > 0f || meteors.any { it.active }
        if (running) nextFrame(real, if (fast) 33 else 66)
    }

    /**
     * Asks for the frame [gap] ms after the one at [last]. The screen refreshes every 16.7 ms and
     * a frame lands on the refresh after it's asked for, so ask half a refresh early: asking on
     * the dot would miss by a hair as often as not, and the motion would stutter.
     */
    private fun nextFrame(last: Long, gap: Int) {
        removeCallbacks(frame)
        postDelayed(frame, (last + gap - 9 - SystemClock.uptimeMillis()).coerceAtLeast(0))
    }

    // ---------------------------------------------------------------- stars

    private val starColors = IntArray(SkyScene.MAX_STARS * 4)

    private fun drawStars(canvas: Canvas, field: StarField, real: Long) {
        // Doubles, counted from the first frame: a TV stays up for months, and by then the time
        // since boot no longer fits a float finely enough for a smooth twinkle.
        val t = (real - firstLookAt) / 1000.0
        for (i in 0 until field.count) {
            val turn = ((t * field.rate[i] + field.phase[i]) * SINE_STEPS_PER_RADIAN).toLong().toInt() and (SINE.size - 1)
            val color = field.rgb[i] or ((field.alpha[i] * (0.78f + 0.22f * SINE[turn])).toInt() shl 24)
            val at = i * 4
            starColors[at] = color
            starColors[at + 1] = color
            starColors[at + 2] = color
            starColors[at + 3] = color
        }
        if (Build.VERSION.SDK_INT >= 29) {
            canvas.drawVertices(
                Canvas.VertexMode.TRIANGLES, field.count * 8, field.corners, 0, field.dots, 0,
                starColors, 0, STAR_CORNERS, 0, field.count * 6, starPaint,
            )
        } else {
            // Hardware canvases couldn't draw vertices before Android 10.
            for (i in 0 until field.count) {
                sunPaint.color = starColors[i * 4]
                val x = (field.corners[i * 8] + field.corners[i * 8 + 2]) / 2
                val y = (field.corners[i * 8 + 1] + field.corners[i * 8 + 5]) / 2
                canvas.drawCircle(x, y, dp(0.6f), sunPaint)
            }
        }
    }

    // ---------------------------------------------------------------- the 11 pm meteor shower

    /**
     * From 23:00 to midnight the sky puts on a meteor shower: meteors streak out from one point
     * high in the sky (the radiant), a few at a time, now and then in a burst, with the odd
     * fireball that leaves a glowing trail behind it. It builds up over the first few minutes
     * and tails off before midnight.
     */
    private class Meteor {
        var active = false
        var start = 0L
        var duration = 0f
        var x = 0f
        var y = 0f
        var dx = 0f
        var dy = 0f
        var length = 0f
        var width = 0f
        var color = Color.WHITE
        var fireball = false
    }

    private val meteors = Array(14) { Meteor() }
    private var showerLevel = 0f
    private val streakPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val streakArea = RectF()

    /** Brightness across a streak: one plain, one a bright core in a glow three and a half times as wide. */
    private val plainStreak = streak { 1f }
    private val glowStreak = streak { across -> if (across < 1 / 3.5f) 1f else 95 / 255f }

    /**
     * A streak of light, brightening from its tail to its head, drawn once. Each meteor stretches
     * and tints it, where a gradient would have to be built anew for each one on every frame.
     */
    private fun streak(brightness: (Float) -> Float): Bitmap {
        val picture = Bitmap.createBitmap(64, 32, Bitmap.Config.ALPHA_8)
        val canvas = Canvas(picture)
        val along = intArrayOf(Color.TRANSPARENT, Color.WHITE, Color.TRANSPARENT)
        val paint = Paint().apply { shader = LinearGradient(1f, 0f, 63f, 0f, along, floatArrayOf(0f, 0.95f, 1f), Shader.TileMode.CLAMP) }
        // A clear edge all round, so it stays smooth when it's turned.
        for (y in 2 until 30) {
            paint.alpha = (brightness(abs(y + 0.5f - 16) / 14) * 255).toInt()
            canvas.drawRect(1f, y.toFloat(), 63f, y + 1f, paint)
        }
        return picture
    }

    private fun drawStreak(canvas: Canvas, picture: Bitmap, x0: Float, y0: Float, x1: Float, y1: Float, width: Float, color: Int) {
        val half = width / 2 * 16 / 14
        streakPaint.color = color
        streakArea.set(0f, -half, hypot(x1 - x0, y1 - y0), half)
        canvas.save()
        canvas.translate(x0, y0)
        canvas.rotate(Math.toDegrees(atan2(y1 - y0, x1 - x0).toDouble()).toFloat())
        canvas.drawBitmap(picture, null, streakArea, streakPaint)
        canvas.restore()
    }

    private val meteorHead = Paint(Paint.ANTI_ALIAS_FLAG)

    /** How busy the shower is at this minute of the day: 0 outside 23:00–00:00, 1 at its height. */
    private fun shower(m: Float): Float {
        if (m < SHOWER_START || m >= 1440f) return 0f
        val rise = ((m - SHOWER_START) / 4f).coerceIn(0f, 1f)
        val fall = ((1440f - m) / 10f).coerceIn(0f, 1f)
        fun smooth(x: Float) = x * x * (3 - 2 * x)
        return smooth(rise) * smooth(fall)
    }

    private fun drawShower(canvas: Canvas, w: Int, h: Int, moment: SkyMoment, real: Long, dt: Float) {
        showerLevel = shower(moment.minuteOfDay) * starVis
        if (showerLevel > 0f) {
            // About two and a half a second at the height of it, and a burst now and then.
            if (Random.nextFloat() < 2.5f * showerLevel * dt) {
                launchMeteor(w, h, real)
                if (Random.nextFloat() < 0.15f) repeat(2 + Random.nextInt(3)) {
                    launchMeteor(w, h, real + 90 + Random.nextLong(320))
                }
            }
        }
        for (m in meteors) if (m.active) drawMeteor(canvas, m, real)
    }

    private fun launchMeteor(w: Int, h: Int, at: Long) {
        val m = meteors.firstOrNull { !it.active } ?: return
        val horizon = h * 0.74f
        // The radiant sits high up, left of centre; meteors fan out from it, mostly downward.
        val rx = w * 0.36f
        val ry = horizon * 0.1f
        for (attempt in 0 until 6) {
            val a = (-0.15f + Random.nextFloat() * 1.3f) * PI.toFloat()
            val d = dp(60f) + Random.nextFloat().pow(0.8f) * w * 0.55f
            val x = rx + cos(a) * d
            val y = ry + sin(a) * d
            // Skip ones that would leave through the top before they show.
            if (x < 0 || x > w || y < 0 || y > horizon * 0.82f || (sin(a) < 0 && y < dp(80f))) continue
            m.active = true
            m.start = at
            m.fireball = Random.nextFloat() < 0.08f
            m.x = x
            m.y = y
            m.dx = cos(a)
            m.dy = sin(a)
            // Meteors far from the radiant come in at a shallower angle, so their streaks are longer.
            m.length = (dp(70f) + d * 0.55f) * (0.7f + Random.nextFloat() * 0.6f) * (if (m.fireball) 1.6f else 1f)
            m.duration = if (m.fireball) 1_500f else 450f + Random.nextFloat() * 650f
            m.width = if (m.fireball) dp(3.2f) else dp(1.5f + Random.nextFloat() * 1.1f)
            val tint = Random.nextFloat()
            m.color = when {
                m.fireball -> 0xFFD8FFE6.toInt()
                tint < 0.55f -> 0xFFF4F7FF.toInt()
                tint < 0.72f -> 0xFFC8FFDC.toInt()
                tint < 0.88f -> 0xFFFFE6B0.toInt()
                else -> 0xFFCDDDFF.toInt()
            }
            return
        }
    }

    private fun drawMeteor(canvas: Canvas, m: Meteor, real: Long) {
        if (real < m.start) return
        val p = (real - m.start) / m.duration
        // A fireball's trail lingers, fading, for a little over a second after it burns out.
        val linger = if (m.fireball) 0.8f else 0f
        if (p >= 1f + linger) {
            m.active = false
            return
        }
        val reach = m.length * 1.5f
        val head = reach * (1 - (1 - min(p, 1f)).pow(2))
        val hx = m.x + m.dx * head
        val hy = m.y + m.dy * head
        val vis = starVis
        if (p < 1f) {
            // The streak grows behind the head, then the tail catches up as it burns out.
            val tail = m.length * min(1f, p * 3f) * (1f - 0.5f * ((p - 0.7f) / 0.3f).coerceIn(0f, 1f))
            val tx = hx - m.dx * tail
            val ty = hy - m.dy * tail
            val bright = (min(1f, p * 6f) * min(1f, (1f - p) * 3f) * vis).coerceIn(0f, 1f)
            drawStreak(canvas, glowStreak, tx, ty, hx, hy, m.width * 3.5f, SkyMoment.withAlpha(m.color, bright))
            meteorHead.color = SkyMoment.withAlpha(Color.WHITE, bright)
            canvas.drawCircle(hx, hy, m.width * (if (m.fireball) 1.4f else 0.9f), meteorHead)
        } else {
            // What's left of a fireball: a faint green train along its path.
            val f = 1f - (p - 1f) / linger
            val sx = m.x + m.dx * m.length * 0.2f
            val sy = m.y + m.dy * m.length * 0.2f
            drawStreak(canvas, plainStreak, sx, sy, hx, hy, m.width * 2.5f, SkyMoment.withAlpha(0xFF9CF0C0.toInt(), 0.35f * f * vis))
        }
    }

    private fun drawShootingStar(canvas: Canvas, w: Int, h: Int, real: Long) {
        if (shootNext == 0L) shootNext = real + 8_000
        if (shootStart == 0L && real > shootNext && starVis >= 0.7f) {
            shootStart = real
            val left = Random.nextBoolean()
            val angle = (0.3f + Random.nextFloat() * 0.35f)
            shoot[0] = w * (0.15f + Random.nextFloat() * 0.7f)
            shoot[1] = h * (0.05f + Random.nextFloat() * 0.25f)
            shoot[2] = cos(angle) * (if (left) -1 else 1)
            shoot[3] = sin(angle)
            shoot[4] = dp(130f + Random.nextFloat() * 90f)
        }
        if (shootStart == 0L) return
        val p = (real - shootStart) / 900f
        if (p >= 1f) {
            shootStart = 0L
            shootNext = real + 20_000 + Random.nextLong(50_000)
            return
        }
        val travel = shoot[4] * 2.2f * (1 - (1 - p) * (1 - p))
        val hx = shoot[0] + shoot[2] * travel
        val hy = shoot[1] + shoot[3] * travel
        val len = shoot[4] * min(1f, p * 2.5f)
        val tx = hx - shoot[2] * len
        val ty = hy - shoot[3] * len
        val fade = sin(PI.toFloat() * p) * starVis
        drawStreak(canvas, plainStreak, tx, ty, hx, hy, dp(1.6f), SkyMoment.withAlpha(Color.WHITE, fade))
    }

    private companion object {
        const val SHOWER_START = 23 * 60f
        const val FADE_IN_MS = 600f

        /** One turn of a sine wave, for twinkling a thousand stars a frame. */
        val SINE = FloatArray(1024) { sin(2 * PI * it / 1024).toFloat() }
        const val SINE_STEPS_PER_RADIAN = 1024 / (2 * PI)

        /** Each star's square as two triangles. */
        val STAR_CORNERS = ShortArray(SkyScene.MAX_STARS * 6) { i ->
            (i / 6 * 4 + intArrayOf(0, 1, 2, 0, 2, 3)[i % 6]).toShort()
        }
    }
}
