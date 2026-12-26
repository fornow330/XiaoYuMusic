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
import kotlin.math.abs

/**
 * 拾音波形：Visualizer 给的 unsigned 8-bit 波形（128 = 静音中心）降采样后画出来。
 *
 * 三种画法，点一下切换、记在 SharedPreferences 里：
 *  - SILK 丝滑曲线：上下对称的平滑波浪，中间渐隐、描边发光，像"正在唱歌"的那种
 *  - BARS 频谱柱：圆角竖条，中间渐隐
 *  - DOTS 萤火点阵：一排随音量呼吸的圆点
 *
 * 播放时每秒会被喂 20 多次数据，onDraw 里除了复用对象什么都不分配：
 * Path / Paint / LinearGradient 全是字段，渐变只在尺寸或颜色变化时重建。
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

        /** 采样点数：96 段对曲线来说太密，48 个点画出来更顺 */
        private const val POINTS = 48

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

    private var levels = FloatArray(0)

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

    /** 每个采样点的 x 与"半高"，复用数组，避免每帧分配 */
    private val px = FloatArray(POINTS)
    private val py = FloatArray(POINTS)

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
     * 由 Visualizer 回调线程调用：先把 128/1024 字节降到 POINTS 个幅度，
     * 再切回主线程刷新。回调线程不能直接 invalidate。
     */
    fun submit(bytes: ByteArray) {
        val n = POINTS
        val step = (bytes.size / n).coerceAtLeast(1)
        val out = FloatArray(n)
        for (i in 0 until n) {
            var acc = 0
            var cnt = 0
            var k = i * step
            val end = (k + step).coerceAtMost(bytes.size)
            while (k < end) {
                acc += abs((bytes[k].toInt() and 0xFF) - 128)
                cnt++
                k++
            }
            out[i] = if (cnt == 0) 0f else (acc.toFloat() / cnt) / 128f
        }
        post {
            levels = out
            invalidate()
        }
    }

    /** 播放器暂停/释放时把波形收回中线 */
    fun reset() {
        post {
            levels = FloatArray(0)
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
        if (levels.isEmpty()) {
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

    // ---------------- 丝滑曲线 ----------------

    private fun drawSilk(canvas: Canvas, w: Float, h: Float) {
        val n = levels.size
        val cy = h / 2f
        val maxHalf = h / 2f - dp(10f)
        val stepX = w / (n - 1).coerceAtLeast(1)
        for (i in 0 until n) {
            px[i] = i * stepX
            // 幅度做一次软压缩：小音量保留细节，大音量不顶到边
            val a = levels[i].coerceIn(0f, 1f)
            val shaped = a * a * 0.3f + a * 0.7f
            // 首尾收一点，避免最左最右两列突兀地站起来
            val edge = (minOf(i, n - 1 - i) / 3f).coerceAtMost(1f)
            py[i] = (dp(1.5f) + shaped * maxHalf) * (0.35f + 0.65f * edge)
        }

        // 一个闭合形状：上边界走到右、镜像走回左，整块填渐变
        path.reset()
        path.moveTo(0f, cy)
        smooth(0, n - 1, up = true, cy = cy, move = false)
        path.lineTo(w, cy)
        smooth(n - 1, 0, up = false, cy = cy, move = false)
        path.close()
        fillPaint.shader = gradient(w, h)
        canvas.drawPath(path, fillPaint)
        fillPaint.shader = null

        // 上下两条描边，比填充亮一点，边缘有"发声"的感觉
        linePaint.color = Color.argb(215, Color.red(color), Color.green(color), Color.blue(color))
        linePaint.strokeWidth = dp(1.5f)
        path.reset()
        smooth(0, n - 1, up = true, cy = cy, move = true)
        canvas.drawPath(path, linePaint)
        path.reset()
        smooth(n - 1, 0, up = false, cy = cy, move = true)
        canvas.drawPath(path, linePaint)
    }

    /**
     * 从 from 画到 to（含两端），用相邻点中点做二次贝塞尔，得到 C1 连续的平滑线。
     * move=true 时先把画笔移到起点，否则接在当前 path 末端。
     */
    private fun smooth(from: Int, to: Int, up: Boolean, cy: Float, move: Boolean) {
        val dir = if (to >= from) 1 else -1
        val sign = if (up) -1f else 1f
        var prevX = px[from]
        var prevY = cy + sign * py[from]
        if (move) path.moveTo(prevX, prevY) else path.lineTo(prevX, prevY)
        var i = from + dir
        while (true) {
            val cx = px[i]
            val cyy = cy + sign * py[i]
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
                Color.argb(235, r, g, b),
                Color.argb(80, r, g, b),
                Color.argb(26, r, g, b),
                Color.argb(80, r, g, b),
                Color.argb(235, r, g, b)
            ),
            floatArrayOf(0f, 0.34f, 0.5f, 0.66f, 1f),
            Shader.TileMode.CLAMP
        )
        grad = fresh
        gradW = w.toInt()
        gradH = h.toInt()
        gradColor = color
        return fresh
    }

    // ---------------- 频谱柱 ----------------

    private fun drawBars(canvas: Canvas, w: Float, h: Float) {
        val n = levels.size
        val cy = h / 2f
        val gap = dp(3.2f)
        val barW = ((w - gap * (n - 1)) / n).coerceAtLeast(dp(1f))
        val maxHalf = h / 2f - dp(8f)
        val r = barW / 2f
        fillPaint.shader = gradient(w, h)
        for (i in 0 until n) {
            val amp = levels[i].coerceIn(0.02f, 1f)
            val half = dp(1f) + amp * maxHalf
            val left = i * (barW + gap)
            canvas.drawRoundRect(left, cy - half, left + barW, cy + half, r, r, fillPaint)
        }
        fillPaint.shader = null
    }

    // ---------------- 萤火点阵 ----------------

    private fun drawDots(canvas: Canvas, w: Float, h: Float) {
        val n = levels.size
        val cy = h / 2f
        val stepX = w / (n - 1).coerceAtLeast(1)
        val maxR = dp(6.5f)
        val r0 = Color.red(color)
        val g0 = Color.green(color)
        val b0 = Color.blue(color)
        fillPaint.shader = null
        for (i in 0 until n) {
            val amp = levels[i].coerceIn(0f, 1f)
            // 隔一列上下错开一点，像有呼吸的生命感
            val dy = (if (i % 2 == 0) 1 else -1) * amp * dp(7f)
            fillPaint.color = Color.argb((70 + 185 * amp).toInt(), r0, g0, b0)
            canvas.drawCircle(i * stepX, cy + dy, dp(1.1f) + maxR * amp, fillPaint)
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
