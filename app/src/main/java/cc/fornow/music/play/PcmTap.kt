package cc.fornow.music.play

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import android.os.SystemClock
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 直接从播放链路里取 PCM。
 *
 * 为什么不用系统的 Visualizer：从 Android 12 起它对普通应用越收越紧，
 * 很多机型照样回调、但每一帧都是静音，画出来就是一条没有起伏的线（用户会以为波形是假的）。
 * 而这个播放器的音频本来就要经过 ExoPlayer 的音频处理链，在链上挂一个
 * AudioProcessor 就能拿到解码后的原始 PCM——不需要麦克风权限、不受 ROM 限制、
 * 而且天然和当前这首同步（这正是 MinePlayer、Dawn 的 FFT visualizer、
 * ExoPlayer-With_CustomVisualizer 等项目采用的做法）。
 *
 * 采样在音频线程上做，只算 RMS 与 32 段 FFT，开销几万次浮点运算，
 * 相对于每秒几十次的回调可以忽略；结果通过 [sink] 交给波形视图，视图自己再切主线程。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object PcmTap {

    /** 最近一次真正拿到 PCM 的时刻；0 表示还没播过 */
    @Volatile
    var lastFrameAt = 0L
        private set

    /** 波形/频谱数据的接收方：参数是 8-bit 波形（128 为中心，无符号 0..255）与 32 段×2 字节的频谱 */
    @Volatile
    var sink: ((ByteArray, ByteArray?) -> Unit)? = null

    /** 最近 1.5 秒内收到过 PCM：说明这条链路是通的，不必再去挂系统 Visualizer */
    fun hasData(): Boolean =
        lastFrameAt > 0L && SystemClock.uptimeMillis() - lastFrameAt < 1500L

    /**
     * 延迟对齐：AudioProcessor 拿到的 PCM 早于真正从扬声器出来的声音。
     * 解码后的数据进 AudioTrack 还有一段要缓冲播放，缓冲长度通常在 100~250ms，
     * 所以直连的波形会比听到的声音"抢"一百多毫秒，快歌鼓点上很明显。
     * 这里把每一帧连同"该显示的时长"入队，等到期了才交给视图，视觉就和声音对上了。
     */
    @Volatile
    var delayMs: Long = 150L

    /**
     * 画出来的电平放大倍数（1 = 原始）。
     * 安静的歌原始电平只有 0.1 左右，波形贴着中线几乎看不出起伏；
     * 这里只放大"画法"，音频本身一个采样都不改。
     */
    @Volatile
    var gain: Float = 1f

    /**
     * 每次建 AudioSink 都新建一个实例。
     * BaseAudioProcessor 有"是否已挂上"的状态，一个实例被两个 sink 共用时，
     * 重建播放器（错误恢复、睡眠定时释放）后新的 sink 会configure 失败、直接没声音。
     */
    fun newProcessor(): AudioProcessor = TapProcessor()

    // ---------------- 实现 ----------------

    /**
     * 1024 点：44.1kHz 下分辨率 43Hz。512 点时只有 86Hz，
     * 低频整块（贝斯、底鼓）全挤在一两个 bin 里，频谱柱左边一大片永远同一个高度、看着不动。
     */
    private const val FFT_SIZE = 1024
    private const val BANDS = 32

    /** 一批 PCM 最多取这么多帧（约 46ms@44.1k），够算 RMS 又不会拖住音频线程 */
    private const val MAX_FRAMES = 2048

    /** 对齐队列最多攒这么多帧，超过就丢最旧的（设备异常时防止无限堆积） */
    private const val MAX_PENDING = 16

    /**
     * 出帧间隔。
     * 音频线程每十几毫秒就会进来一次，若每批都推给视图，72 点的历史窗口一秒要滚三四遍，
     * 看起来只剩抖动、没有"声音从左飘到右"的走向。按 55ms 出一帧，
     * 窗口就是约 1 秒的视觉历史，和原来挂 Visualizer 时的观感一致。
     */
    private const val PUSH_INTERVAL_MS = 55L

    @Volatile
    private var lastPushAt = 0L

    /** queueInput 里读样本用的复用缓冲：每秒几十批，别每次都 new 一个几 KB 的数组 */
    private var copyBuf = ByteArray(0)

    private class Frame(val wave: ByteArray, val fft: ByteArray?, val dueAt: Long)

    private val queueLock = Any()
    private val pending = ArrayDeque<Frame>()

    /** 解析后的一批单声道样本 */
    private val chunk = FloatArray(MAX_FRAMES)

    /**
     * 最近 FFT_SIZE 个单声道样本。
     * ExoPlayer 每次给的数据量不固定（有时只有一两百帧），直接拿单次数据做 FFT 会样本不足、
     * 低频分辨率虚高；滚一段固定长度的窗口，不管这批多少帧都基于"最新 1024 个样本"。
     */
    private val recent = FloatArray(FFT_SIZE)
    private val re = FloatArray(FFT_SIZE)
    private val im = FloatArray(FFT_SIZE)
    private val window = FloatArray(FFT_SIZE) { i ->
        // Hann 窗：不加窗时边界突变会把能量糊到整条频谱上（频谱泄漏）
        (0.5 - 0.5 * cos(2.0 * PI * i / (FFT_SIZE - 1))).toFloat()
    }

    /** 32 段的对数频率边界（bin 下标），由 buildEdges 按真实采样率算出来 */
    private val bandEdge = IntArray(BANDS + 1)
    private var edgesFor = 0

    private class TapProcessor : BaseAudioProcessor() {

        override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            // 只认 16bit 与 float PCM；旁路（直通解码器输出）时会被绕过，不会出假数据
            val enc = inputAudioFormat.encoding
            if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) {
                return AudioProcessor.AudioFormat.NOT_SET
            }
            noteFormat(inputAudioFormat.channelCount, enc == C.ENCODING_PCM_FLOAT, inputAudioFormat.sampleRate)
            return inputAudioFormat
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val n = inputBuffer.remaining()
            if (n <= 0) return
            // 先把这一批样本整份读出来（原 buffer 的 position 会被 get 走，正好当"已消费"）
            if (copyBuf.size < n) copyBuf = ByteArray(n)
            inputBuffer.get(copyBuf, 0, n)
            val out = replaceOutputBuffer(n)
            out.put(copyBuf, 0, n)
            out.flip()
            // 缓冲是复用的（可能比这一批更长），长度必须显式传进去
            analyze(copyBuf, n)
        }

        override fun onReset() {
            // 换歌/停止时清空分析状态，别让上一首的尾巴留在新歌开头
            recent.fill(0f)
            lastPushAt = 0L
            synchronized(queueLock) { pending.clear() }
        }
    }

    /** 音频线程：把一批 PCM 变成一帧 8-bit 波形 + 32 段频谱 */
    private fun analyze(buf: ByteArray, size: Int) {
        val ch = if (lastChannels > 0) lastChannels else 2
        val isFloat = lastWasFloat
        val bytesPerSample = if (isFloat) 4 else 2
        val frameBytes = bytesPerSample * ch
        val frames = size / frameBytes
        if (frames <= 0) return
        if (edgesFor != lastSampleRate) buildEdges(lastSampleRate)

        val want = if (frames > MAX_FRAMES) MAX_FRAMES else frames
        val startFrame = frames - want
        for (f in 0 until want) {
            var acc = 0f
            val base = (startFrame + f) * frameBytes
            for (c in 0 until ch) {
                val idx = base + c * bytesPerSample
                if (isFloat) {
                    val bits = (buf[idx].toInt() and 0xFF) or
                        ((buf[idx + 1].toInt() and 0xFF) shl 8) or
                        ((buf[idx + 2].toInt() and 0xFF) shl 16) or
                        ((buf[idx + 3].toInt() and 0xFF) shl 24)
                    acc += Float.fromBits(bits)
                } else {
                    val lo = buf[idx].toInt() and 0xFF
                    val hi = buf[idx + 1].toInt()
                    acc += (((hi shl 8) or lo).toShort().toInt()) / 32768f
                }
            }
            chunk[f] = (acc / ch).coerceIn(-1f, 1f)
        }

        pushRecent(want)

        val now = SystemClock.uptimeMillis()
        lastFrameAt = now
        // 到期帧每一批都排：只在出帧那一次排，实际延迟会被出帧间隔再放大 55ms
        pumpDue()
        // 按固定间隔出帧，剩下的批次只更新窗口
        if (now - lastPushAt < PUSH_INTERVAL_MS) return
        lastPushAt = now

        // 8-bit 波形，128 为中心：与 Visualizer 的 waveform 同格式（无符号字节，读的时候再 &0xFF），
        // 波形视图那边直接复用。注意别再减 128——那样静音会被读成满幅。
        // 波形直接取"最近 1024 个样本"这一整窗，而不是这一批的尾巴：
        // 一批可能只有一两百帧，出帧间隔却有 55ms，用单批会只画出零头、剩下的时间空着
        val g = gain.coerceIn(0.5f, 2f)
        val wave = ByteArray(FFT_SIZE)
        for (i in 0 until FFT_SIZE) {
            val v = (recent[i] * g).coerceIn(-1f, 1f)
            wave[i] = ((v * 120f + 128f).toInt().coerceIn(0, 255)).toByte()
        }

        enqueue(Frame(wave, fftBands(), now + delayMs))
        pumpDue()
    }

    /** 入队并按上限裁剪最旧的帧 */
    private fun enqueue(f: Frame) {
        synchronized(queueLock) {
            pending.addLast(f)
            while (pending.size > MAX_PENDING) pending.removeFirst()
        }
    }

    /**
     * 把已经到期的帧交给视图，只交最后一帧（中间那些过期帧画出来只会是抖动）。
     * 不另开线程：音频线程本来每十几毫秒就会进来一次，顺手排出即可；
     * 暂停时队列里剩的帧会在恢复播放的第一次调用里一次排空。
     */
    private fun pumpDue() {
        var latest: Frame? = null
        val now = SystemClock.uptimeMillis()
        synchronized(queueLock) {
            while (true) {
                val head = pending.firstOrNull() ?: break
                if (head.dueAt > now) break
                pending.removeFirst()
                latest = head
            }
        }
        latest?.let { f -> sink?.invoke(f.wave, f.fft) }
    }

    /** 把这一批样本推进"最近 1024 个样本"的窗口 */
    private fun pushRecent(n: Int) {
        if (n >= FFT_SIZE) {
            System.arraycopy(chunk, n - FFT_SIZE, recent, 0, FFT_SIZE)
            return
        }
        System.arraycopy(recent, n, recent, 0, FFT_SIZE - n)
        System.arraycopy(chunk, 0, recent, FFT_SIZE - n, n)
    }

    /**
     * 32 段频谱：取最新 1024 个样本做 FFT，每段取最大幅值，压到 0..127。
     * 频段按对数切分（音乐能量集中在低频，线性切分会让左边几根柱狂跳、右边一动不动），
     * 并且强制每段边界严格递增——以前直接把 2^(i/4) 取整再 clamp 到 1，
     * 结果前九段全都是 bin 1，等于九根柱子读同一个频点，画出来就是一片不动的柱墙。
     */
    private fun fftBands(): ByteArray? {
        for (i in 0 until FFT_SIZE) {
            re[i] = recent[i] * window[i]
            im[i] = 0f
        }
        fft(re, im)

        val out = ByteArray(BANDS * 2)
        val half = FFT_SIZE / 2
        for (b in 0 until BANDS) {
            val lo = bandEdge[b].coerceIn(1, half - 1)
            val hi = bandEdge[b + 1].coerceIn(lo + 1, half)
            var m = 0f
            for (k in lo until hi) {
                val mag = sqrt(re[k] * re[k] + im[k] * im[k])
                if (mag > m) m = mag
            }
            // 满幅单频的正弦在对应 bin 上约等于 窗长/4：按它归一，再放大到 0..127
            val v = ((m / (FFT_SIZE / 4f)) * 200f).coerceIn(0f, 127f).toInt()
            out[b * 2] = v.toByte()
            out[b * 2 + 1] = 0
        }
        return out
    }

    /** 按真实采样率把 45Hz~16kHz 对数切成 32 段，映射成 bin 下标 */
    private fun buildEdges(sampleRate: Int) {
        val sr = if (sampleRate > 0) sampleRate else 44100
        val bins = FFT_SIZE / 2
        val perBin = sr.toDouble() / FFT_SIZE
        val loHz = max(perBin, 45.0)
        val hiHz = minOf(16000.0, perBin * (bins - 1))
        for (i in 0..BANDS) {
            val hz = if (hiHz <= loHz) loHz else loHz * Math.pow(hiHz / loHz, i.toDouble() / BANDS)
            var b = Math.round(hz / perBin).toInt().coerceIn(1, bins - 1)
            // 严格递增：低端分辨率不够时就往后挪一个 bin，绝不让两段读同一个频点
            val prev = if (i == 0) 0 else bandEdge[i - 1]
            b = max(prev + 1, b).coerceAtMost(bins)
            bandEdge[i] = b
        }
        edgesFor = sr
    }

    /** 原地 radix-2 FFT（1024 点，足够画 32 段频谱） */
    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wr = cos(ang).toFloat()
            val wi = sin(ang).toFloat()
            var i = 0
            val half = len / 2
            while (i < n) {
                var curR = 1f
                var curI = 0f
                for (k in 0 until half) {
                    val ur = re[i + k]
                    val ui = im[i + k]
                    val vr = re[i + k + half] * curR - im[i + k + half] * curI
                    val vi = re[i + k + half] * curI + im[i + k + half] * curR
                    re[i + k] = ur + vr
                    im[i + k] = ui + vi
                    re[i + k + half] = ur - vr
                    im[i + k + half] = ui - vi
                    val nr = curR * wr - curI * wi
                    curI = curR * wi + curI * wr
                    curR = nr
                }
                i += len
            }
            len = len shl 1
        }
    }

    // TapProcessor.onConfigure 里记下来的格式，供分析时按声道数/采样宽度解析
    @Volatile
    private var lastChannels = 2

    @Volatile
    private var lastWasFloat = false

    @Volatile
    private var lastSampleRate = 44100

    /** 由 TapProcessor 在 configure 时调用（同文件内，保持状态简单） */
    private fun noteFormat(channels: Int, isFloat: Boolean, sampleRate: Int) {
        lastChannels = channels
        lastWasFloat = isFloat
        lastSampleRate = if (sampleRate > 0) sampleRate else 44100
    }
}
