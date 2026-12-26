package cc.fornow.music.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs

/**
 * 拾音波形：把 Visualizer 给的 unsigned 8-bit 波形（128 是静音中心）降采样成
 * 一组幅度后，画成以中线对称的圆角竖条。
 *
 * 只用两条 Paint、一个 FloatArray，绘制里不分配对象——这个 View 在播放时会
 * 每秒收到 20 多次数据，onDraw 里 new 任何东西都会给 GC 添活。
 */
class WaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private var levels = FloatArray(0)

    /** 主色（跟播放页皮肤走） */
    private var color = 0xFFB6A2FF.toInt()

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setColor(c: Int) {
        if (c == color) return
        color = c
        invalidate()
    }

    /**
     * 由 Visualizer 回调线程调用：先把 128/1024 字节降到 96 个幅度，
     * 再切回主线程刷新。回调线程不能直接 invalidate。
     */
    fun submit(bytes: ByteArray) {
        val n = 96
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

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val n = levels.size
        if (n == 0) {
            // 没有数据时给一条淡淡的中线，页面不至于空得像坏了
            barPaint.color = Color.argb(30, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawRect(0f, h / 2f - dp(1f), w, h / 2f + dp(1f), barPaint)
            return
        }
        val cy = h / 2f
        val gap = dp(3f)
        val barW = ((w - gap * (n - 1)) / n).coerceAtLeast(dp(1f))
        val maxHalf = h / 2f - dp(8f)
        barPaint.color = Color.argb(150, Color.red(color), Color.green(color), Color.blue(color))
        capPaint.color = color
        val r = barW / 2f
        for (i in 0 until n) {
            val amp = levels[i].coerceIn(0.02f, 1f)
            val half = amp * maxHalf
            val left = i * (barW + gap)
            val right = left + barW
            canvas.drawRoundRect(left, cy - half, right, cy + half, r, r, barPaint)
            // 两端再点亮一小段，模拟"峰值"，比纯色条有层次
            val capH = (half * 0.22f).coerceAtMost(dp(6f))
            canvas.drawRoundRect(left, cy - half, right, cy - half + capH, r, r, capPaint)
            canvas.drawRoundRect(left, cy + half - capH, right, cy + half, r, r, capPaint)
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
