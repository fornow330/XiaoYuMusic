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
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 波形可视化：数据来自播放链路里的 PCM（见 PcmTap），与扬声器出来的是同一段声音，
 * 并按 AudioTrack 缓冲做了延迟对齐；系统 Visualizer 那条老路已经不用了。
 *
 * 两路数据各管一摊：
 *  - 波形幅值 → 每帧拆成 4 段各算 RMS 电平，起快落慢平滑后推进 96 格历史，
 *    画成往右流的"电平浪"（SILK 丝滑曲线 / DOTS 萤火点阵）。
 *  - FFT 频段 → 32 段频谱（BARS 频谱柱），低频在左、高频在右，柱顶留一颗峰值点。
 *
 * 绘制零分配：Path / Paint / LinearGradient / 各缓冲全是字段复用。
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

        /**
         * 电平历史格数。原来是 96 格（每帧推进 4 格，约 1.2 秒历史）——
         * 96 格铺满屏幕，视觉上像一条缓慢流动的带子，鼓点被抹平，看着跟歌没关系。
         * 收到 72 格后每格占的横向像素更宽、同样 18 帧历史更短，
         * 起伏更密、能跟着拍子跳
         */
        private const val POINTS = 72

        /** 每帧拆几段算电平：段多了纹理会抖，4 段比较像"声纹" */
        private const val CHUNK = 4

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

    /** 电平历史，最右是最新（画出来像一条往右流的浪） */
    private val history = FloatArray(POINTS)
    private var histFilled = false

    /**
     * 上一次收到"有声音"的帧的时间（uptimeMillis）。
     * Visualizer 在很多 ROM 上会正常 enabled、也照样按帧回调，但每一帧都是静音（全 128），
     * 用户看到的就是一条毫无起伏的线，自然会问"这是不是假的"。
     * 有帧 ≠ 有数据，得靠这个时间戳区分
     */
    @Volatile
    private var lastSignalAt = 0L

    /** 主线程回调：true = 最近 2.5 秒一直没读到任何声音 */
    var onSignalState: ((Boolean) -> Unit)? = null
    private var noSignal: Boolean? = null



    /** FFT 频谱与它的峰值保持 */
    private val fftBars = FloatArray(BANDS)
    private val fftPeak = FloatArray(BANDS)
    private var fftFilled = false

    /** 主色（跟播放页皮肤走） */
    private var color = 0xFFB6A2FF.toInt()

    var style: Int = STYLE_SILK
        private set

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    /** 曲线绘制用的坐标缓冲（实例字段，别用共享对象） */
    private val sx = FloatArray(POINTS)
    private val sy = FloatArray(POINTS)

    /** 缓存渐变：尺寸/颜色没变就复用，避免每帧 new LinearGradient */
    private var grad: LinearGradient? = null
    private var gradW = 0
    private var gradH = 0
    private var gradColor = 0

    /**
     * 平滑后的电平，起快落慢，避免噪点一样的抖动。
     * 每一段各一份：以前整帧共用一个 env，4 段是"接力"平滑的——后一段从上一次的
     * 电平接着走，低段的高电平会被高段继承、高段的低电平又被拖回去，画出来四段的
     * 起伏互相粘连，看着像一条从左往右渐变糊掉的带子，而不是同一瞬间的声纹。
     */
    private val envs = FloatArray(CHUNK)

    /**
     * 回调线程算好、等主线程取走的"最新一帧"。
     * Visualizer 的回调在它自己的线程上，每秒几十次；以前每帧都 post 一个 Runnable，
     * 波形与 FFT 两路各一个，主线程稍微忙一点就排队几十个任务等着跑，而真正有用的
     * 只有最后一帧。现在回调线程只把结果写进这两块缓冲，再用 framePosted 合并成一次 post。
     * 顺带把每帧 new 的两个小数组也省掉了（缓冲原样复用）。
     */
    private val waveLock = Any()
    private val waveBuf = FloatArray(CHUNK)
    private var waveReady = false
    private val fftLock = Any()
    private val fftBuf = FloatArray(BANDS)
    private var fftReady = false
    private val framePosted = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 暂停后让波形自行落回中线，而不是冻在最后一帧 */
    @Volatile
    private var decaying = false
    private val decayTick = object : Runnable {
        override fun run() {
            if (!decaying) return
            var alive = false
            for (i in history.indices) {
                val v = history[i] * 0.88f
                history[i] = if (v < 0.01f) 0f else v
                if (history[i] > 0f) alive = true
            }
            for (i in 0 until BANDS) {
                val v = fftBars[i] * 0.86f
                fftBars[i] = if (v < 0.01f) 0f else v
                if (fftBars[i] > 0f) alive = true
                fftPeak[i] *= 0.9f
            }
            postInvalidateOnAnimation()
            if (alive) {
                postDelayed(this, 70)
            } else {
                // 全落下来了就回到"没数据"的状态，画一条淡淡的中线
                decaying = false
                histFilled = false
                fftFilled = false
                postInvalidateOnAnimation()
            }
        }
    }

    fun startDecay() {
        if (decaying || (!histFilled && !fftFilled)) return
        decaying = true
        removeCallbacks(decayTick)
        postDelayed(decayTick, 70)
    }

    fun stopDecay() {
        decaying = false
        removeCallbacks(decayTick)
    }

    override fun onDetachedFromWindow() {
        stopDecay()
        super.onDetachedFromWindow()
    }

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
     * 波形回调（Visualizer 线程）：把这一帧的采样拆成 CHUNK 段各算 RMS，
     * 8-bit 波形以 128 为中心，音乐能量多在 0.03~0.25，放大 3.2 倍才看得出起伏。
     */
    fun submitWave(bytes: ByteArray) {
        if (bytes.size < CHUNK) return
        val per = bytes.size / CHUNK
        val vals = FloatArray(CHUNK)
        for (c in 0 until CHUNK) {
            val from = c * per
            val to = if (c == CHUNK - 1) bytes.size else from + per
            var sum = 0L
            for (i in from until to) {
                val v = (bytes[i].toInt() and 0xFF) - 128
                sum += v.toLong() * v
            }
            val n = (to - from).coerceAtLeast(1)
            val rms = sqrt(sum.toDouble() / n) / 128.0
            val e = (rms * 3.6).coerceIn(0.0, 1.0).toFloat().pow(0.85f)
            // 起快落稍快：下落系数原来是 0.72，拖得太长（一次鼓点要七八帧才落回去），
            // 相邻几拍叠在一起就成了一条平滑的带子；0.55 更像电平表那种"跟着拍子跳"
            val prev = envs[c]
            val sm = if (e > prev) e else prev * 0.55f + e * 0.45f
            if (sm > 0.004f) lastSignalAt = android.os.SystemClock.uptimeMillis()
            envs[c] = sm
            vals[c] = sm
        }
        synchronized(waveLock) {
            System.arraycopy(vals, 0, waveBuf, 0, CHUNK)
            waveReady = true
        }
        postFrame()
    }

    /** 两路回调共用一个"这一帧还没处理"的标记，主线程一帧只跑一次 */
    private fun postFrame() {
        if (!framePosted.compareAndSet(false, true)) return
        post {
            framePosted.set(false)
            applyFrame()
            postInvalidateOnAnimation()
        }
    }

    /** 主线程：把回调线程攒下的最新一帧搬进绘制用的 history/fftBars */
    private fun applyFrame() {
        decaying = false
        removeCallbacks(decayTick)
        synchronized(waveLock) {
            if (waveReady) {
                waveReady = false
                System.arraycopy(history, CHUNK, history, 0, POINTS - CHUNK)
                System.arraycopy(waveBuf, 0, history, POINTS - CHUNK, CHUNK)
                histFilled = true
            }
        }
        // 有帧在来、但一直没读到声音：说明这台设备根本没把音频输出给到 Visualizer
        val silent = histFilled &&
            android.os.SystemClock.uptimeMillis() - lastSignalAt > 2500L
        if (noSignal != silent) {
            noSignal = silent
            onSignalState?.invoke(silent)
        }
        synchronized(fftLock) {
            if (fftReady) {
                fftReady = false
                for (i in 0 until BANDS) {
                    fftBars[i] = fftBuf[i]
                    fftPeak[i] = max(fftBuf[i], fftPeak[i] * 0.90f)
                }
                fftFilled = true
            }
        }
    }

    /**
     * FFT 回调（Visualizer 线程）：1024 字节是 512 组 (实部, 虚部)，
     * 分 32 段各取最大幅值，开方压动态范围；峰值点按 0.90 衰减，柱塌了亮点还在。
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
                // PcmTap 交上来的是无符号幅度字节（0..127），别当有符号读，否则 128 以上会翻成负数
                val re = bytes[idx].toInt() and 0xFF
                val im = bytes[idx + 1].toInt() and 0xFF
                val mag = sqrt((re * re + im * im).toDouble()).toFloat()
                if (mag > m) m = mag
            }
            out[i] = (m / 96f).coerceIn(0f, 1f).pow(0.7f)
        }
        synchronized(fftLock) {
            System.arraycopy(out, 0, fftBuf, 0, BANDS)
            fftReady = true
        }
        postFrame()
    }

    /** 播放器暂停/释放时把图形收回中线 */
    fun reset() {
        stopDecay()
        post {
            synchronized(waveLock) {
                history.fill(0f)
                // envs 是 Visualizer 回调线程在读写的平滑值，清它得在同一把锁里，
                // 否则回调插在中间会把刚清零的段又按旧值抬回去
                envs.fill(0f)
                waveReady = false
            }
            synchronized(fftLock) {
                fftBars.fill(0f)
                fftPeak.fill(0f)
                fftReady = false
            }
            histFilled = false
            fftFilled = false
            postInvalidateOnAnimation()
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

    // ---------------- 丝滑曲线 ----------------

    private fun sampleAt(i: Int): Float = history[i].coerceIn(0f, 1f)

    private fun drawSilk(canvas: Canvas, w: Float, h: Float) {
        val cy = h / 2f
        val maxHalf = h / 2f - dp(10f)
        val stepX = w / (POINTS - 1)
        for (i in 0 until POINTS) {
            sx[i] = i * stepX
            val a = sampleAt(i)
            // 首尾收一点，最左最右不会突兀地站起来
            val edge = (minOf(i, POINTS - 1 - i) / 3f).coerceAtMost(1f)
            sy[i] = (dp(1.5f) + a * maxHalf) * (0.55f + 0.45f * edge)
        }

        path.reset()
        path.moveTo(0f, cy)
        smooth(0, POINTS - 1, up = true, cy = cy, move = false)
        path.lineTo(w, cy)
        smooth(POINTS - 1, 0, up = false, cy = cy, move = false)
        path.close()
        fillPaint.shader = gradient(w, h)
        canvas.drawPath(path, fillPaint)
        fillPaint.shader = null

        linePaint.color = Color.argb(225, Color.red(color), Color.green(color), Color.blue(color))
        linePaint.strokeWidth = dp(1.6f)
        path.reset()
        smooth(0, POINTS - 1, up = true, cy = cy, move = true)
        canvas.drawPath(path, linePaint)
    }

    /**
     * 从 from 画到 to（含两端），用相邻点中点做二次贝塞尔得到平滑线。
     * move=true 时先移到起点，否则接在当前 path 末端。
     */
    private fun smooth(from: Int, to: Int, up: Boolean, cy: Float, move: Boolean) {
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

    // ---------------- 频谱柱：FFT + 峰值保持 ----------------

    private fun drawBars(canvas: Canvas, w: Float, h: Float) {
        val cy = h / 2f
        val gap = dp(2.6f)
        val barW = ((w - gap * (BANDS - 1)) / BANDS).coerceAtLeast(dp(1.5f))
        val maxHalf = h / 2f - dp(9f)
        val r = barW / 2f
        fillPaint.shader = gradient(w, h)
        capPaint.shader = null
        capPaint.color = Color.argb(235, Color.red(color), Color.green(color), Color.blue(color))
        for (i in 0 until BANDS) {
            val amp = if (fftFilled) fftBars[i].coerceIn(0f, 1f)
            else sampleAt((i * POINTS / BANDS).coerceIn(0, POINTS - 1))
            val half = dp(1f) + amp * maxHalf
            val left = i * (barW + gap)
            canvas.drawRoundRect(left, cy - half, left + barW, cy + half, r, r, fillPaint)
            // 柱顶那颗峰值点：柱塌下去了它慢慢落，看着有"惯性"
            if (fftFilled) {
                val peakHalf = dp(1f) + fftPeak[i].coerceIn(0f, 1f) * maxHalf
                canvas.drawCircle(left + r, cy - peakHalf, r, capPaint)
                canvas.drawCircle(left + r, cy + peakHalf, r, capPaint)
            }
        }
        fillPaint.shader = null
    }

    // ---------------- 萤火点阵 ----------------

    private fun drawDots(canvas: Canvas, w: Float, h: Float) {
        val cy = h / 2f
        val stepX = w / (POINTS - 1)
        // 原来位移只有 ±7dp、半径最大 5.4dp，放在几十上百 dp 高的视图里几乎看不出在动，
        // 看着就像一排固定不动的点；按视图高度取振幅，点也跟着放大，动静才对得上声音
        val swing = ((h / 2f - dp(8f)) * 0.55f).coerceIn(dp(6f), dp(26f))
        val maxR = (h * 0.06f).coerceIn(dp(2.2f), dp(7f))
        val r0 = Color.red(color)
        val g0 = Color.green(color)
        val b0 = Color.blue(color)
        fillPaint.shader = null
        for (i in 0 until POINTS) {
            val amp = sampleAt(i)
            val dy = (if (i % 2 == 0) 1 else -1) * amp * swing
            // 静音时几乎透明（原来固定 60 的底透明度，看着就是一排常亮的点）
            fillPaint.color = Color.argb((18 + 237 * amp).toInt().coerceIn(0, 255), r0, g0, b0)
            canvas.drawCircle(i * stepX, cy + dy, dp(0.6f) + maxR * amp, fillPaint)
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
