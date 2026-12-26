package cc.fornow.music.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 拾音可视化：数据来自播放器音频会话的 Visualizer，跟正在放的这首曲子同步。
 *
 * 两路数据各管一摊：
 *  - 波形幅值 → 先算 RMS 电平，起快落慢地放进一条 History 里滚动，画成"电平浪"
 *    （SILK 丝滑曲线 / DOTS 萤火点阵）。比直接画瞬时采样点稳得多，
 *    鼓点、人声进出、段落强弱都能看出来，不会每帧乱抖。
 *  - FFT 频段 → 32 段频谱（BARS 频谱柱），低频在左、高频在右。
 *
 * 绘制零分配：Path / Paint / LinearGradient / History 全是字段复用。
 */
class WaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    companion object {
        const val STYLE_SILK = 0
        const val STYLE_BARS = 1
        const val STYLE_DOTS = 2

        /** 电平历史长度：48 帧 ≈ 2.4 秒（20 帧/秒） */
        private const val POINTS = 48

        /** 频谱段数 */
        private const val BANDS = 32

        fun styleName(style: Int): String = when (style) {
            STYLE_BARS -> "频谱柱"
            STYLE_DOTS -> "萤火点阵"
            else -> "丝滑曲线"
        }

        fun nextStyle(style: Int): Int = when (style) {
            STYLE_SILK -> STYLE_BARS
            STYLE_BARS -> STYLE_DOTS
            else -> STYLE_SILK
        }
    }

    /** 电平历史，最右是最新一帧（画出来像一条往右流的浪） */
    private val history = FloatArray(POINTS)
    private var histFilled = false

    /** FFT 频谱，32 段，左低右高 */
    private val fftBars = FloatArray(BANDS)
    private var fftFilled = false

    /** 主色（跟播放页皮肤走） */
    private var color = 0xFFB6A2FF.toInt()

    var style: Int = STYLE_SILK
        private set

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    /** 缓存渐变：尺寸/颜色没变就复用，避免每帧 new LinearGradient */
    private var grad: LinearGradient? = null
    private var gradW = 0
    private var gradH = 0
    private var gradColor = 0

    /** 平滑后的电平，起快落慢，避免噪点一样的抖动 */
    private var env = 0f

    fun setColor(c: Int) {
        if (c == color) return
        color = c
        grad = null
        invalidate()
    }

    fun setStyle(s: Int) {
        if (s == style) return
        style = s
        grad = null
        invalidate()
    }

    /**
     * 波形回调（Visualizer 线程）：算这一帧的 RMS 电平，放大 + 平滑后推进历史。
     * 8-bit 波形以 128 为中心，音乐的能量主要落在 0.03~0.25 这一段，所以要放大几倍才看得见起伏。
     */
    fun submitWave(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        var sum = 0L
        for (b in bytes) {
            val v = (b.toInt() and 0xFF) - 128
            sum += v.toLong() * v
        }
        val rms = sqrt(sum.toDouble() / bytes.size) / 128.0
        val e = (rms * 3.2).coerceIn(0.0, 1.0).toFloat().let { it.pow(0.85f) }
        // 起快落慢：鼓点立刻冒头，收尾慢慢回落，像真的电平表
        env = if (e > env) e else env * 0.78f + e * 0.22f
        val v = env
        post {
            System.arraycopy(history, 1, history, 0, POINTS - 1)
            history[POINTS - 1] = v
            histFilled = true
            invalidate()
        }
    }

    /**
     * FFT 回调（Visualizer 线程）：1024 字节是 512 组 (实部, 虚部)，
     * 分成 32 段各取最大幅值，开方压一下动态范围，画出来低中高都看得见。
     */
    fun submitFft(bytes: ByteArray) {
        val bins = bytes.size / 2
        if (bins < BANDS) return
        val seg = bins / BANDS
        val out = FloatArray(BANDS)
        for (i in 0 until BANDS) {
            var m = 0f
            for (k in 0 until seg) {
                val idx = (i * seg + k) * 2
                val re = bytes[idx].toInt()
                val im = bytes[idx + 1].toInt()
                val mag = sqrt((re * re + im * im).toDouble()).toFloat()
                if (mag > m) m = mag
            }
            out[i] = (m / 96f).coerceIn(0f, 1f).pow(0.7f)
        }
        post {
            System.arraycopy(out, 0, fftBars, 0, BANDS)
            fftFilled = true
            invalidate()
        }
    }

    /** 播放器暂停/释放时把图形收回中线 */
    fun reset() {
        post {
            history.fill(0f)
            fftBars.fill(0f)
            histFilled = false
            fftFilled = false
            env = 0f
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        grad = null
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (!histFilled && !fftFilled) {
            drawIdle(canvas, w, h)
            return
        }
        when (style) {
            STYLE_BARS -> drawBars(canvas, w, h)
            STYLE_DOTS -> drawDots(canvas, w, h)
            else -> drawSilk(canvas, w, h)
        }
    }

    /** 没数据时给一条淡淡的中线，页面不至于空得像坏了 */
    private fun drawIdle(canvas: Canvas, w: Float, h: Float) {
        fillPaint.shader = null
        fillPaint.color = Color.argb(26, Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawRect(0f, h / 2f - dp(1f), w, h / 2f + dp(1f), fillPaint)
    }

    // ---------------- 丝滑曲线 / 点阵：用电平历史 ----------------

    private fun sampleAt(i: Int): Float = history[i].coerceIn(0f, 1f)

    private fun drawSilk(canvas: Canvas, w: Float, h: Float) {
        val cy = h / 2f
        val maxHalf = h / 2f - dp(10f)
        val stepX = w / (POINTS - 1)
        val sx = FloatArrayForSilk.x
        val sy = FloatArrayForSilk.y
        for (i in 0 until POINTS) {
            sx[i] = i * stepX
            val a = sampleAt(i)
            // 首尾收一点，最左最右不会突兀地站起来
            val edge = (minOf(i, POINTS - 1 - i) / 2.5f).coerceAtMost(1f)
            sy[i] = (dp(1.5f) + a * maxHalf) * (0.45f + 0.55f * edge)
        }

        path.reset()
        path.moveTo(0f, cy)
        smooth(sx, sy, 0, POINTS - 1, up = true, cy = cy, move = false)
        path.lineTo(w, cy)
        smooth(sx, sy, POINTS - 1, 0, up = false, cy = cy, move = false)
        path.close()
        fillPaint.shader = gradient(w, h)
        canvas.drawPath(path, fillPaint)
        fillPaint.shader = null

        linePaint.color = Color.argb(220, Color.red(color), Color.green(color), Color.blue(color))
        linePaint.strokeWidth = dp(1.6f)
        path.reset()
        smooth(sx, sy, 0, POINTS - 1, up = true, cy = cy, move = true)
        canvas.drawPath(path, linePaint)
    }

    /**
     * 从 from 画到 to（含两端），用相邻点中点做二次贝塞尔得到平滑线。
     * move=true 时先移到起点，否则接在当前 path 末端。
     */
    private fun smooth(
        sx: FloatArray,
        sy: FloatArray,
        from: Int,
        to: Int,
        up: Boolean,
        cy: Float,
        move: Boolean
    ) {
        val dir = if (to >= from) 1 else -1
        val sign = if (up) -1f else 1f
        var prevX = sx[from]
        var prevY = cy + sign * sy[from]
        if (move) path.moveTo(prevX, prevY) else path.lineTo(prevX, prevY)
        var i = from + dir
        while (true) {
            val cx = sx[i]
            val cyy = cy + sign * sy[i]
            path.quadTo(prevX, prevY, (prevX + cx) / 2f, (prevY + cyy) / 2f)
            prevX = cx
            prevY = cyy
            if (i == to) break
            i += dir
        }
        path.lineTo(prevX, prevY)
    }

    private fun gradient(w: Float, h: Float): LinearGradient {
        val cached = grad
        if (cached != null && gradW == w.toInt() && gradH == h.toInt() && gradColor == color) return cached
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        val fresh = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(
                Color.argb(240, r, g, b),
                Color.argb(120, r, g, b),
                Color.argb(40, r, g, b),
                Color.argb(120, r, g, b),
                Color.argb(240, r, g, b)
            ),
            floatArrayOf(0f, 0.32f, 0.5f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        grad = fresh
        gradW = w.toInt()
        gradH = h.toInt()
        gradColor = color
        return fresh
    }

    // ---------------- 频谱柱：用 FFT ----------------

    private fun drawBars(canvas: Canvas, w: Float, h: Float) {
        val n = BANDS
        val cy = h / 2f
        val gap = dp(2.6f)
        val barW = ((w - gap * (n - 1)) / n).coerceAtLeast(dp(1.5f))
        val maxHalf = h / 2f - dp(8f)
        val r = barW / 2f
        fillPaint.shader = gradient(w, h)
        for (i in 0 until n) {
            // FFT 还没来就先用电平历史顶上，不至于一根柱子都没有
            val amp = if (fftFilled) fftBars[i].coerceIn(0f, 1f)
            else sampleAt((i * POINTS / BANDS).coerceIn(0, POINTS - 1))
            val half = dp(1f) + amp * maxHalf
            val left = i * (barW + gap)
            canvas.drawRoundRect(left, cy - half, left + barW, cy + half, r, r, fillPaint)
        }
        fillPaint.shader = null
    }

    // ---------------- 萤火点阵 ----------------

    private fun drawDots(canvas: Canvas, w: Float, h: Float) {
        val cy = h / 2f
        val stepX = w / (POINTS - 1)
        val maxR = dp(6.5f)
        val r0 = Color.red(color)
        val g0 = Color.green(color)
        val b0 = Color.blue(color)
        fillPaint.shader = null
        for (i in 0 until POINTS) {
            val amp = sampleAt(i)
            val dy = (if (i % 2 == 0) 1 else -1) * amp * dp(7f)
            fillPaint.color = Color.argb((70 + 185 * amp).toInt(), r0, g0, b0)
            canvas.drawCircle(i * stepX, cy + dy, dp(1.1f) + maxR * amp, fillPaint)
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    /** 曲线绘制用的两个坐标缓冲，复用避免每帧分配 */
    private object FloatArrayForSilk {
        val x = FloatArray(POINTS)
        val y = FloatArray(POINTS)
    }
}
