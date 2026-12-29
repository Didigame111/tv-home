package br.arthur.tvhome

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** Where the ground meets the sky, as a share of the screen's height. */
private const val HORIZON = 0.74f

/**
 * The sky at one moment: where the sun and moon are and what colour everything is. Only numbers,
 * worked out from the time and the screen's size, so it's cheap to ask for and can be tested.
 */
class SkyMoment(millis: Long, w: Int, h: Int, density: Float) {
    val minuteOfDay: Float
    val sunElev: Float
    val sunX: Float
    val sunY: Float
    val moonPhase = moonPhase(millis)
    val moonX: Float
    val moonY: Float
    /** How much of the moon is lit, 0 (new) to 1 (full). */
    val moonLit = (1 - cos(2 * PI * moonPhase).toFloat()) / 2
    val moonUp: Boolean
    val starVis: Float
    val lampVis: Float

    /** Sky from top to horizon, then the glow round the sun (its middle and its shoulder). */
    val skyColors: IntArray
    val glowColors: IntArray
    val glowX: Float
    val hillColors: IntArray
    val cloudColor: Int
    val sunColor: Int
    val moonHalo: Int

    val sunUp get() = sunElev > -0.1f

    /** Everything the painted sky shows. While this stays the same there's nothing to repaint. */
    val backKey: List<Int>

    init {
        val c = Calendar.getInstance().apply { timeInMillis = millis }
        val m = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE) + c.get(Calendar.SECOND) / 60f
        minuteOfDay = m
        val horizon = h * HORIZON
        val top = horizon * 0.12f
        val (e, across) = elevation(m)
        sunElev = e
        // Whole pixels: the halos are painted ahead of time, and must sit right behind their discs.
        sunX = (w * (0.08f + 0.84f * across)).roundToInt().toFloat()
        sunY = (horizon - e * (horizon - top)).roundToInt().toFloat()

        // The moon is on the sun's path, late by its phase: a full moon is high at midnight.
        val (me, moonAcross) = elevation((m - moonPhase * 1440 + 1440) % 1440)
        moonX = (w * (0.08f + 0.84f * moonAcross)).roundToInt().toFloat()
        moonY = (horizon - me * (horizon - top) * 0.9f).roundToInt().toFloat()
        moonUp = me > -0.08f && moonLit > 0.03f

        starVis = ((-e - 0.03f) / 0.22f).coerceIn(0f, 1f)
        lampVis = ((0.12f - e) / 0.16f).coerceIn(0f, 1f)

        val ramp = if (m < 12.5f * 60) DAWN else DUSK
        val low = ramp.horizon.at(e)
        skyColors = intArrayOf(ramp.zenith.at(e), ramp.middle.at(e), low)
        // The horizon glows where the sun is, around sunrise and sunset.
        val glow = (1f - abs(e) / 0.32f).coerceIn(0f, 1f)
        val glowColor = ramp.glow.at(e)
        glowColors = intArrayOf(withAlpha(glowColor, 0.62f * glow), withAlpha(glowColor, 0.22f * glow), 0)
        glowX = sunX.coerceIn(w * 0.04f, w * 0.96f)

        val near = NEAR.at(e)
        hillColors = IntArray(HILL_MIX.size) { mix(low, near, HILL_MIX[it]) }
        cloudColor = withAlpha(CLOUD.at(e), 0.36f + 0.14f * glow)
        sunColor = SUN.at(e)
        moonHalo = if (moonUp) withAlpha(0xFFDDE4FF.toInt(), 0.18f * max(starVis, 0.35f) * moonLit) else 0

        backKey = buildList {
            skyColors.forEach(::add)
            if (glow > 0f) { glowColors.forEach(::add); add(glowX.toInt()) }
            if (sunUp) { add(sunX.toInt()); add(sunY.toInt()); add(sunColor) }
            if (moonUp) { add(moonX.toInt()); add(moonY.toInt()); add(moonHalo) }
        }
    }

    /** Where the sun and moon can be seen, so the clock can stay out of their way. */
    fun bodies(pad: Float): List<Zone> = buildList {
        if (sunUp) add(Zone(sunX - pad, sunY - pad, sunX + pad, sunY + pad))
        if (moonUp) add(Zone(moonX - pad, moonY - pad, moonX + pad, moonY + pad))
    }

    /** Colours keyed by the sun's height, blended between the keys. */
    private class Ramp(private val keys: FloatArray, private val colors: IntArray) {
        fun at(e: Float): Int {
            if (e <= keys.first()) return colors.first()
            for (i in 1 until keys.size) {
                if (e <= keys[i]) return mix(colors[i - 1], colors[i], (e - keys[i - 1]) / (keys[i] - keys[i - 1]))
            }
            return colors.last()
        }
    }

    private class Palette(val zenith: Ramp, val middle: Ramp, val horizon: Ramp, val glow: Ramp)

    companion object {
        /** From the far range to the nearest hills: how much of the near colour each takes. */
        private val HILL_MIX = floatArrayOf(0.28f, 0.52f, 0.76f, 1f)
        private val E = floatArrayOf(-1f, -0.35f, -0.15f, -0.04f, 0.04f, 0.15f, 0.35f, 1f)

        private fun ramp(vararg c: Long) = Ramp(E, IntArray(c.size) { c[it].toInt() })

        // Evening: violet, then coral and amber low down.
        private val DUSK = Palette(
            zenith = ramp(0xFF04060F, 0xFF080C1E, 0xFF121838, 0xFF1D2350, 0xFF2D3A6E, 0xFF3A5A96, 0xFF3C6FAD, 0xFF3A6EB2),
            middle = ramp(0xFF070B19, 0xFF0D1431, 0xFF26295A, 0xFF4B3B72, 0xFF8A5A80, 0xFFC08A86, 0xFF86AED6, 0xFF7FB0DE),
            horizon = ramp(0xFF0C1328, 0xFF1A2146, 0xFF4A3566, 0xFFB5596A, 0xFFEE8A5C, 0xFFF3BC80, 0xFFC9DEEC, 0xFFBAD8EE),
            glow = ramp(0xFF1A2146, 0xFF2A2350, 0xFF7A3A6A, 0xFFE0645A, 0xFFFF9A5A, 0xFFFFC27A, 0xFFFFE6B8, 0xFFFFF0D0),
        )

        // Morning: the same night, waking to rose and peach.
        private val DAWN = Palette(
            zenith = ramp(0xFF04060F, 0xFF080C1E, 0xFF141A3E, 0xFF22295A, 0xFF34437A, 0xFF4064A0, 0xFF3C70AE, 0xFF3A6EB2),
            middle = ramp(0xFF070B19, 0xFF0D1431, 0xFF2E3266, 0xFF5A4A80, 0xFFA07094, 0xFFD2A0A0, 0xFF8DB4DA, 0xFF7FB0DE),
            horizon = ramp(0xFF0C1328, 0xFF1A2146, 0xFF54406E, 0xFFC76F8A, 0xFFF4A483, 0xFFF7CB9A, 0xFFCDE0EC, 0xFFBAD8EE),
            glow = ramp(0xFF1A2146, 0xFF2C2655, 0xFF8A4A7A, 0xFFF0807E, 0xFFFFB08A, 0xFFFFD2A0, 0xFFFFEAC4, 0xFFFFF0D0),
        )

        // The nearest hills, darker than the sky; farther ranges blend toward the horizon.
        private val NEAR = ramp(0xFF020309, 0xFF04060F, 0xFF0A0B1C, 0xFF14122A, 0xFF1C1C34, 0xFF22283E, 0xFF253848, 0xFF243D4C)
        private val CLOUD = ramp(0xFF222A4C, 0xFF262E52, 0xFF4A3E6E, 0xFFC0727E, 0xFFF1A48C, 0xFFF8D2B8, 0xFFF7F8FB, 0xFFFFFFFF)
        private val SUN = ramp(0xFFFF7A40, 0xFFFF7A40, 0xFFFF7A40, 0xFFFF8248, 0xFFFF9C58, 0xFFFFC27A, 0xFFFFEDC2, 0xFFFFF8E4)

        /**
         * How high the sun is for a minute of the day, -1 (midnight) to 1 (noon), and how far
         * across the sky it is (0 at sunrise, 1 at sunset; beyond that at night).
         */
        fun elevation(m: Float): Pair<Float, Float> {
            val rise = 390f
            val set = 1110f
            return if (m in rise..set) {
                val f = (m - rise) / (set - rise)
                sin(PI.toFloat() * f) to f
            } else {
                val n = ((m - set + 1440) % 1440) / (1440 - (set - rise))
                // Past sunset it carries on off the right; before sunrise it comes in from the left.
                -sin(PI.toFloat() * n) to (if (n < 0.5f) 1f + n else n - 1f)
            }
        }

        /** Moon phase 0–1: 0 new, 0.5 full. From the new moon of 6 Jan 2000, 18:14 UTC. */
        fun moonPhase(millis: Long): Float {
            val days = (millis - 947_182_440_000L) / 86_400_000.0
            val p = (days / 29.530588853) % 1.0
            return (if (p < 0) p + 1 else p).toFloat()
        }

        private fun mix(a: Int, b: Int, t: Float): Int {
            val u = t.coerceIn(0f, 1f)
            fun ch(shift: Int) = ((a shr shift and 0xFF) * (1 - u) + (b shr shift and 0xFF) * u).toInt() shl shift
            return ch(24) or ch(16) or ch(8) or ch(0)
        }

        fun withAlpha(color: Int, alpha: Float) = (color and 0x00FFFFFF) or ((alpha.coerceIn(0f, 1f) * 255).toInt() shl 24)
    }
}

/** A pre-blurred puff of cloud; the view tints it and drifts [x] along. */
class Cloud(val bitmap: Bitmap, val width: Float, val height: Float, val y: Float, var x: Float, val speed: Float)

/**
 * The stars in view, laid out as squares to be drawn in one go: where each goes, which dot on the
 * [SkyScene.starDots] sheet it uses, and its colour before it twinkles.
 */
class StarField(max: Int) {
    var count = 0
    val corners = FloatArray(max * 8)
    val dots = FloatArray(max * 8)
    val rgb = IntArray(max)
    val alpha = FloatArray(max)
    val phase = FloatArray(max)
    val rate = FloatArray(max)
}

/** The painted parts of the sky, and the numbers for the rest. */
class SkyLook(
    val moment: SkyMoment,
    val back: Bitmap,
    val front: Bitmap,
    val moon: Bitmap?,
    /** Which lamps are lit and how brightly, as painted into [front]. */
    val lamps: Int,
) {
    /** Frees the painted parts at once, but not those [except] still uses. */
    fun recycle(except: SkyLook?) {
        if (back !== except?.back) back.recycle()
        if (front !== except?.front) front.recycle()
        if (moon !== except?.moon) moon?.recycle()
    }
}

/**
 * The landscape and sky for one screen size, and the painter of its slow parts. All of it is slow
 * by the standards of a frame, so it's built and used on a thread of its own, never the view's.
 */
class SkyScene(val w: Int, val h: Int, private val density: Float, day: Long) {
    private fun dp(v: Float) = v * density

    private val horizon = h * HORIZON
    val frontTop = (h * 0.52f).toInt()
    private val backHeight = (horizon + dp(12f)).toInt()

    // ---------------------------------------------------------------- hills and lamps

    private class Lamp(val x: Float, val y: Float, val onBelow: Float, val offAt: Int, val bright: Float)

    /** Ridge heights every 4 px, far to near. */
    private val ridges: Array<FloatArray>
    private val hills: List<Path>
    private val lamps: List<Lamp>

    init {
        // A new landscape each day, chosen when the screensaver starts.
        val rnd = Random(day)
        val bases = floatArrayOf(0.66f, 0.745f, 0.83f, 0.915f)
        val amps = floatArrayOf(0.10f, 0.065f, 0.05f, 0.035f)
        ridges = Array(4) { layer ->
            val k1 = 2 * PI.toFloat() / (w * (0.55f + rnd.nextFloat() * 0.6f))
            val k2 = 2 * PI.toFloat() / (w * (0.2f + rnd.nextFloat() * 0.18f))
            val k3 = 2 * PI.toFloat() / (w * (0.06f + rnd.nextFloat() * 0.05f))
            val p1 = rnd.nextFloat() * 6.28f
            val p2 = rnd.nextFloat() * 6.28f
            val p3 = rnd.nextFloat() * 6.28f
            FloatArray(w / 4 + 2) { i ->
                val x = i * 4f
                // The far range is peaked (folded sines); the nearer hills roll.
                val f = if (layer == 0) {
                    0.6f * (1 - abs(sin(x * k1 + p1))).pow(1.4f) + 0.3f * (1 - abs(sin(x * k2 + p2))) + 0.1f * sin(x * k3 + p3)
                } else {
                    0.5f + 0.32f * sin(x * k1 + p1) + 0.13f * sin(x * k2 + p2) + 0.05f * sin(x * k3 + p3)
                }
                h * bases[layer] - h * amps[layer] * (f * 2 - 0.6f)
            }
        }
        hills = ridges.map { ridge ->
            Path().apply {
                moveTo(0f, (h - frontTop).toFloat())
                ridge.forEachIndexed { i, y -> lineTo(i * 4f, y - frontTop) }
                lineTo((ridge.size - 1) * 4f, (h - frontTop).toFloat())
                close()
            }
        }

        // Lamps live on the third range, where the nearest hills don't hide them.
        val found = ArrayList<Lamp>()
        var tries = 0
        while (found.size < 22 && tries++ < 800) {
            val x = dp(20f) + rnd.nextFloat() * (w - dp(40f))
            val y = ridge(2, x) + dp(5f) + rnd.nextFloat() * dp(26f)
            if (y > ridge(3, x) - dp(4f)) continue
            if (found.any { abs(it.x - x) < dp(14f) && abs(it.y - y) < dp(10f) }) continue
            found += Lamp(
                x, y,
                onBelow = -0.02f + rnd.nextFloat() * 0.1f,
                // Most homes turn in between 21:30 and 01:30; a few stay lit all night.
                offAt = if (rnd.nextFloat() < 0.8f) 1290 + rnd.nextInt(240) else -1,
                // Lamps differ a little in brightness.
                bright = 0.75f + 0.25f * sin(rnd.nextFloat() * 6.28f),
            )
        }
        lamps = found
    }

    private fun ridge(layer: Int, x: Float): Float {
        val i = (x / 4f).toInt().coerceIn(0, ridges[layer].size - 2)
        val t = (x / 4f - i).coerceIn(0f, 1f)
        return ridges[layer][i] * (1 - t) + ridges[layer][i + 1] * t
    }

    // ---------------------------------------------------------------- stars and clouds, the same every day

    private class Star(val r: Float, val angle: Float, val size: Float, val bright: Float, val color: Int, val phase: Float, val rate: Float)

    // Stars sit on circles round a pole above the top right, so turning them is one angle.
    private val poleX = w * 0.82f
    private val poleY = -h * 0.28f
    private val stars: List<Star>
    val clouds: List<Cloud>

    init {
        val rnd = Random(7)
        val inner = -poleY
        val outer = hypot(poleX, horizon - poleY)
        stars = List(MAX_STARS) {
            val u = rnd.nextFloat()
            val b = rnd.nextFloat()
            val tint = rnd.nextFloat()
            Star(
                r = sqrt(inner * inner + rnd.nextFloat() * (outer * outer - inner * inner)),
                angle = rnd.nextFloat() * 2 * PI.toFloat(),
                size = dp(0.45f + 1.25f * u.pow(5)),
                bright = 0.3f + 0.7f * max(b * b, u.pow(5)),
                color = when {
                    tint < 0.1f -> 0xCFDBFF
                    tint < 0.15f -> 0xFFE2B8
                    else -> 0xF6F3EA
                },
                phase = rnd.nextFloat() * 6.28f,
                rate = 0.6f + rnd.nextFloat() * 2.2f,
            )
        }

        clouds = List(6) { i ->
            val width = dp(240f + rnd.nextFloat() * 260f)
            val height = width * 0.34f
            val blur = dp(14f) * CLOUD_SCALE
            val bw = (width * CLOUD_SCALE + 4 * blur).toInt()
            val bh = (height * CLOUD_SCALE + 4 * blur).toInt()
            val bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ALPHA_8)
            val canvas = Canvas(bitmap)
            val puff = Paint(Paint.ANTI_ALIAS_FLAG).apply { maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL) }
            val base = 2 * blur + height * CLOUD_SCALE * 0.78f
            val n = 7 + rnd.nextInt(5)
            for (p in 0 until n) {
                val cx = 2 * blur + width * CLOUD_SCALE * (0.12f + 0.76f * p / (n - 1)) + rnd.nextFloat() * dp(10f)
                // Taller puffs in the middle, so each cloud has a crown.
                val middle = 1f - abs(p / (n - 1f) - 0.5f) * 2f
                val rx = width * CLOUD_SCALE * (0.09f + 0.07f * middle + rnd.nextFloat() * 0.05f)
                val ry = rx * (0.62f + rnd.nextFloat() * 0.3f)
                puff.alpha = 150 + rnd.nextInt(100)
                canvas.drawOval(cx - rx, base - ry * (1.2f + middle * 0.6f), cx + rx, base + ry * 0.35f, puff)
            }
            bitmap.prepareToDraw()
            Cloud(
                bitmap,
                width = bw / CLOUD_SCALE,
                height = bh / CLOUD_SCALE,
                y = h * (0.05f + 0.07f * i + rnd.nextFloat() * 0.05f),
                x = rnd.nextFloat() * (w + width) - width,
                speed = dp(1.6f + rnd.nextFloat() * 3.2f) * (0.7f + 0.3f * (i / 5f)),
            )
        }
    }

    /** One round dot per size, small to large, for the stars to be stamped from. */
    val starDots: Bitmap = Bitmap.createBitmap(DOT_CELL * DOT_SIZES, DOT_CELL, Bitmap.Config.ARGB_8888).also {
        val canvas = Canvas(it)
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        for (i in 0 until DOT_SIZES) canvas.drawCircle(DOT_CELL * (i + 0.5f), DOT_CELL / 2f, dotRadius(i), white)
    }

    private fun dotRadius(i: Int) = dp(0.45f + 1.25f * i / (DOT_SIZES - 1))

    // ---------------------------------------------------------------- painting

    /** The look for [moment], keeping whatever in [last] would come out the same. */
    fun look(moment: SkyMoment, last: SkyLook?): SkyLook {
        val was = last?.moment
        val lampsNow = lampsLit(moment)
        val sameMoon = was != null && moment.moonUp == was.moonUp && moment.starVis == was.starVis &&
            (moment.moonPhase * 2000).toInt() == (was.moonPhase * 2000).toInt()
        return SkyLook(
            moment,
            back = if (was != null && moment.backKey == was.backKey) last.back else paintBack(moment),
            front = if (was != null && lampsNow == last.lamps && moment.hillColors.contentEquals(was.hillColors)) last.front else paintFront(moment),
            moon = if (sameMoon) last.moon else if (moment.moonUp) paintMoon(moment) else null,
            lamps = lampsNow,
        )
    }

    /**
     * The sky, with the glow and the sun's and moon's halos, at half size: it's all soft, so it
     * scales up without a seam.
     */
    private fun paintBack(m: SkyMoment): Bitmap {
        val bitmap = Bitmap.createBitmap(w / 2, backHeight / 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(0.5f, 0.5f)
        val paint = Paint().apply { isDither = true }
        fun fill(shader: Shader) {
            paint.shader = shader
            canvas.drawRect(0f, 0f, w.toFloat(), backHeight.toFloat(), paint)
        }
        fill(LinearGradient(0f, 0f, 0f, horizon, m.skyColors, floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP))
        if (Color.alpha(m.glowColors[0]) > 0) {
            fill(RadialGradient(m.glowX, horizon, w * 0.62f, m.glowColors, floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP))
        }
        if (m.moonUp) {
            paint.shader = RadialGradient(m.moonX, m.moonY, dp(120f), m.moonHalo, Color.TRANSPARENT, Shader.TileMode.CLAMP)
            canvas.drawCircle(m.moonX, m.moonY, dp(120f), paint)
        }
        if (m.sunUp) {
            paint.shader = RadialGradient(
                m.sunX, m.sunY, dp(150f),
                intArrayOf(SkyMoment.withAlpha(m.sunColor, 0.45f), SkyMoment.withAlpha(m.sunColor, 0.12f), Color.TRANSPARENT),
                floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(m.sunX, m.sunY, dp(150f), paint)
        }
        bitmap.prepareToDraw()
        return bitmap
    }

    /** The hills and lamps, at full size for crisp ridges. */
    private fun paintFront(m: SkyMoment): Bitmap {
        val bitmap = Bitmap.createBitmap(w, h - frontTop, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        hills.forEachIndexed { layer, path ->
            if (layer == hills.lastIndex) paintLamps(canvas, m)
            paint.color = m.hillColors[layer]
            canvas.drawPath(path, paint)
        }
        bitmap.prepareToDraw()
        return bitmap
    }

    private fun Lamp.isOn(m: SkyMoment): Boolean {
        if (m.lampVis <= 0.01f || m.sunElev > onBelow) return false
        if (offAt < 0) return true
        // Off from bedtime until 5:30.
        val minute = m.minuteOfDay.toInt()
        return if (offAt < 1440) minute in 330 until offAt else minute < offAt - 1440 || minute >= 330
    }

    /** Which lamps are on, a bit each, and above those how bright they are in 64 steps. */
    private fun lampsLit(m: SkyMoment): Int {
        var lit = 0
        lamps.forEachIndexed { i, lamp -> if (lamp.isOn(m)) lit = lit or (1 shl i) }
        return if (lit == 0) 0 else lit or ((m.lampVis * 63).toInt() shl 22)
    }

    private fun paintLamps(canvas: Canvas, m: SkyMoment) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        for (lamp in lamps) {
            if (!lamp.isOn(m)) continue
            val a = m.lampVis * lamp.bright
            val y = lamp.y - frontTop
            paint.shader = RadialGradient(lamp.x, y, dp(6f), SkyMoment.withAlpha(LAMP, 0.22f * a), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            paint.color = Color.BLACK
            canvas.drawCircle(lamp.x, y, dp(6f), paint)
            paint.shader = null
            paint.color = SkyMoment.withAlpha(LAMP, a)
            canvas.drawCircle(lamp.x, y, dp(1.1f), paint)
        }
    }

    /** The moon in tonight's phase, in a square just big enough for it. */
    private fun paintMoon(m: SkyMoment): Bitmap {
        val r = moonRadius
        val c = r + 2
        val bitmap = Bitmap.createBitmap((c * 2).toInt(), (c * 2).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        // The dark disc faintly (earthshine), then the lit part.
        paint.color = SkyMoment.withAlpha(0xFF2A3154.toInt(), 0.55f * m.starVis)
        canvas.drawCircle(c, c, r, paint)

        val waxing = m.moonPhase < 0.5f
        val crescent = m.moonLit < 0.5f
        val rx = r * abs(cos(2 * PI * m.moonPhase)).toFloat()
        val lit = Path().apply {
            arcTo(RectF(c - r, c - r, c + r, c + r), -90f, if (waxing) 180f else -180f)
            // Back up the terminator: a crescent's bows toward the lit side, a gibbous moon's away.
            arcTo(RectF(c - rx, c - r, c + rx, c + r), 90f, if (waxing == crescent) -180f else 180f)
            close()
        }
        paint.color = SkyMoment.withAlpha(0xFFF2ECDC.toInt(), 0.4f + 0.6f * max(m.starVis, 0.35f))
        canvas.drawPath(lit, paint)

        // A few grey seas, on the lit part only.
        canvas.clipPath(lit)
        paint.color = SkyMoment.withAlpha(0xFF8C8FA0.toInt(), 0.22f)
        canvas.drawCircle(c - r * 0.3f, c - r * 0.25f, r * 0.32f, paint)
        canvas.drawCircle(c + r * 0.25f, c + r * 0.05f, r * 0.24f, paint)
        canvas.drawCircle(c - r * 0.05f, c + r * 0.45f, r * 0.18f, paint)
        bitmap.prepareToDraw()
        return bitmap
    }

    private val moonRadius = dp(24f)

    /** A star field the view has finished with, to be filled again. */
    @Volatile var spareStars: StarField? = null

    /**
     * The stars in view at [millis]. They turn by a seventh of a pixel a second at most, so
     * they're placed every couple of seconds; only their twinkling is drawn afresh each frame.
     */
    fun stars(millis: Long, m: SkyMoment): StarField? {
        if (m.starVis <= 0.01f) return null
        val field = spareStars ?: StarField(stars.size)
        spareStars = null
        // One turn a sidereal day, against the clock as you face the pole.
        val turn = -((millis % 86_164_091L) / 86_164_091.0 * 2 * PI).toFloat()
        val bottom = horizon + dp(20f)
        var n = 0
        for (s in stars) {
            val a = s.angle + turn
            val x = poleX + s.r * cos(a)
            if (x < -4 || x > w + 4) continue
            val y = poleY + s.r * sin(a)
            if (y < -4 || y > ridge(0, x) + s.size) continue
            // The moon's dark side hides the stars behind it.
            if (m.moonUp && hypot(x - m.moonX, y - m.moonY) < moonRadius) continue
            // Stars low in the sky are dimmer, as they are through more air.
            val air = ((bottom - y) / (horizon * 0.35f)).coerceIn(0.2f, 1f)
            field.rgb[n] = s.color
            field.phase[n] = s.phase
            field.rate[n] = s.rate

            // The dot nearest in size, stretched the last little bit to match.
            val dot = ((s.size / density - 0.45f) / 1.25f * (DOT_SIZES - 1)).roundToInt()
            val reach = dotRadius(dot) + 1.5f
            // Stamped between pixels, the smallest dots spread out and lose their sparkle: make up for it.
            val sparkle = 1.3f - 0.3f * dot / (DOT_SIZES - 1)
            field.alpha[n] = (255 * m.starVis * s.bright * air * sparkle).coerceAtMost(255f)
            val half = reach * s.size / dotRadius(dot)
            val at = n * 8
            square(field.corners, at, x, y, half)
            square(field.dots, at, DOT_CELL * (dot + 0.5f), DOT_CELL / 2f, reach)
            n++
        }
        field.count = n
        return field
    }

    fun recycle() {
        clouds.forEach { it.bitmap.recycle() }
        starDots.recycle()
    }

    private fun square(out: FloatArray, at: Int, x: Float, y: Float, half: Float) {
        out[at] = x - half; out[at + 1] = y - half
        out[at + 2] = x + half; out[at + 3] = y - half
        out[at + 4] = x + half; out[at + 5] = y + half
        out[at + 6] = x - half; out[at + 7] = y + half
    }

    companion object {
        const val MAX_STARS = 1500
        private const val LAMP = 0xFFFFC870.toInt()
        private const val CLOUD_SCALE = 0.5f
        private const val DOT_SIZES = 8
        private const val DOT_CELL = 16
    }
}
