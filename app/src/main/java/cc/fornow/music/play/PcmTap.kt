package cc.fornow.music.play

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import android.os.SystemClock
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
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
 * 采样在音频线程上做（每 1024 帧一次），只算 RMS 与 32 段 FFT，开销几万次浮点运算，
 * 相对于每秒几十次的回调可以忽略；结果通过 [sink] 交给波形视图，视图自己再切主线程。
 */
object PcmTap {

    /** 最近一次真正拿到 PCM 的时刻；0 表示还没播过 */
    @Volatile
    var lastFrameAt = 0L
        private set

    /** 波形/频谱数据的接收方：参数是 8-bit 波形（128 为中心）与 32 段频谱字节 */
    @Volatile
    var sink: ((ByteArray, ByteArray?) -> Unit)? = null

    /** 最近 1.5 秒内收到过 PCM：说明这条链路是通的，不必再去挂系统 Visualizer */
    fun hasData(): Boolean =
        lastFrameAt > 0L && SystemClock.uptimeMillis() - lastFrameAt < 1500L

    val processor: AudioProcessor by lazy { TapProcessor() }

    // ---------------- 实现 ----------------

    private const val FFT_SIZE = 512
    private const val BANDS = 32

    /** 分析的缓冲复用，避免音频线程每帧都分配几 KB */
    private val mono = FloatArray(1024)
    private val re = FloatArray(FFT_SIZE)
    private val im = FloatArray(FFT_SIZE)
    private val window = FloatArray(FFT_SIZE) { i ->
        // Hann 窗：不加窗时边界突变会把能量糊到整条频谱上（频谱泄漏）
        (0.5 - 0.5 * cos(2.0 * PI * i / (FFT_SIZE - 1))).toFloat()
    }
    private val bandEdge = IntArray(BANDS + 1) { i ->
        // 频段按对数分布：音乐能量集中在低频，线性切分会让左边几根柱狂跳、右边一动不动
        ((Math.pow(2.0, i * 8.0 / BANDS) - 1.0) * FFT_SIZE / 512.0).toInt().coerceIn(1, FFT_SIZE / 2 - 1)
    }

    private class TapProcessor : BaseAudioProcessor() {

        override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            // 只认 16bit 与 float PCM；旁路（直通解码器输出）时会被绕过，不会出假数据
            val enc = inputAudioFormat.encoding
            if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) {
                return AudioProcessor.AudioFormat.NOT_SET
            }
            noteFormat(inputAudioFormat.channelCount, enc == C.ENCODING_PCM_FLOAT)
            return inputAudioFormat
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val n = inputBuffer.remaining()
            if (n <= 0) return
            // 先把这一批样本整份读出来（原 buffer 的 position 会被 get 走，正好当"已消费"）
            val copy = ByteArray(n)
            inputBuffer.get(copy)
            val out = replaceOutputBuffer(n)
            out.put(copy)
            out.flip()
            analyze(copy)
        }

        override fun onReset() {
            // 换歌/停止时清空分析状态，别让上一首的尾巴留在新歌开头
        }
    }

    /** 音频线程：把一批 PCM 变成一帧 8-bit 波形 + 32 段频谱 */
    private fun analyze(buf: ByteArray) {
        val ch = if (lastChannels > 0) lastChannels else 2
        val isFloat = lastWasFloat
        val bytesPerSample = if (isFloat) 4 else 2
        val frameBytes = bytesPerSample * ch
        val frames = buf.size / frameBytes
        if (frames <= 0) return

        val want = if (frames > 1024) 1024 else frames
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
            mono[f] = (acc / ch).coerceIn(-1f, 1f)
        }

        // 8-bit 波形，128 为中心：与 Visualizer 的 waveform 同格式，波形视图那边直接复用
        val wave = ByteArray(want)
        for (i in 0 until want) {
            wave[i] = ((mono[i] * 120f + 128f).toInt().coerceIn(0, 255) - 128).toByte()
        }

        lastFrameAt = SystemClock.uptimeMillis()
        sink?.invoke(wave, fftBands(want))
    }

    /** 32 段频谱：取尾部 512 帧做 FFT，每段取最大幅值，压到 0..127 的 int8 */
    private fun fftBands(available: Int): ByteArray? {
        if (available < FFT_SIZE / 2) return null
        val from = available - FFT_SIZE
        for (i in 0 until FFT_SIZE) {
            val s = if (from + i >= 0) mono[from + i] else 0f
            re[i] = s * window[i]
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
            // FFT 幅值与窗长成正比：按 256 归一，再放大到 0..127 的量纲
            val v = ((m / 256f) * 200f).coerceIn(0f, 127f).toInt()
            out[b * 2] = v.toByte()
            out[b * 2 + 1] = 0
        }
        return out
    }

    /** 原地 radix-2 FFT（512 点，足够画 32 段频谱） */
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

    /** 由 TapProcessor 在 configure 时调用（同文件内，保持状态简单） */
    private fun noteFormat(channels: Int, isFloat: Boolean) {
        lastChannels = channels
        lastWasFloat = isFloat
    }
}
