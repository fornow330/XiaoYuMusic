package cc.fornow.music.data

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import davaguine.jmac.decoder.APEDecompress
import davaguine.jmac.info.APEInfo
import java.io.File

/**
 * 把 Monkey's Audio（.ape）转成 m4a（AAC）。
 *
 * 为什么需要它：Android 系统和 ExoPlayer 都没有 ape 解码器，这类文件点开只会
 * 报「格式不受支持」，顺序播放时还会把整条队列卡住。
 *
 * 做法：用纯 Java 的 jmac（约 190KB，无 native 库）解出 PCM，再交给系统自带的
 * AAC 编码器和 MediaMuxer 封成 m4a。全程只用标准 API，不引入几十 MB 的 ffmpeg。
 */
object ApeCodec {
    private const val TAG = "ApeCodec"
    private const val AAC_MIME = "audio/mp4a-latm"

    /** 按扩展名判断。ape 在媒体库里通常入不了库，能走到这里的基本都是目录里直接点开的 */
    fun isApe(path: String): Boolean =
        path.substringAfterLast('.', "").equals("ape", ignoreCase = true)

    /**
     * 同步转码。[onProgress] 收到 0~100。
     * 返回 null 表示成功，否则是给用户看的原因（不吞异常，调用方决定怎么提示）。
     */
    fun transcode(src: File, dst: File, bitrate: Int = 192_000, onProgress: ((Int) -> Unit)?): String? {
        var info: APEInfo? = null
        var dec: APEDecompress? = null
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var ok = false
        try {
            info = APEInfo(src)
            val sampleRate = info.apeInfoSampleRate
            val channels = info.apeInfoChannels
            val bits = info.apeInfoBitsPerSample
            val blockAlign = info.apeInfoBlockAlign
            val blocksPerFrame = info.apeInfoBlocksPerFrame.takeIf { it > 0 } ?: 73_728
            val totalBlocks = info.apeInfoTotalBlocks
            if (bits != 16) {
                // AAC 输入只吃 16bit PCM；24bit 源降位会损失精度，不如如实说
                return "这首是 ${bits}bit 的 ape，暂只支持 16bit（可用电脑上的 foobar2000 转一次）"
            }
            if (sampleRate <= 0 || channels <= 0 || blockAlign <= 0) {
                return "文件头读不出来，可能已经损坏"
            }
            dec = APEDecompress(info)

            val format = MediaFormat.createAudioFormat(AAC_MIME, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                // 一帧 PCM 最大就是 blocksPerFrame * blockAlign，留一倍余量
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, blocksPerFrame * blockAlign)
            }
            codec = MediaCodec.createEncoderByType(AAC_MIME)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val pcm = ByteArray(blocksPerFrame * blockAlign)
            val bufInfo = MediaCodec.BufferInfo()
            var ptsUs = 0L
            var track = -1
            var muxStarted = false
            var inputDone = false
            var outputDone = false
            var blocksDone = 0L
            var progressAt = 0

            while (!outputDone) {
                // ---- 喂 PCM ----
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val ib = codec.getInputBuffer(inIdx)
                        if (ib == null) {
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                        } else {
                            ib.clear()
                            val got = dec.getData(pcm, blocksPerFrame)
                            if (got <= 0) {
                                inputDone = true
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                            } else {
                                val bytes = got * blockAlign
                                ib.put(pcm, 0, bytes)
                                codec.queueInputBuffer(inIdx, 0, bytes, ptsUs, 0)
                                // 每块 blockAlign 字节 = 每个声道的两个字节 × 通道数
                                ptsUs += bytes.toLong() * 1_000_000L / (sampleRate * blockAlign).toLong()
                                blocksDone += got
                                if (totalBlocks > 0 && onProgress != null) {
                                    val p = (blocksDone * 100 / totalBlocks).toInt().coerceIn(0, 100)
                                    if (p != progressAt) {
                                        progressAt = p
                                        onProgress(p)
                                    }
                                }
                            }
                        }
                    }
                }
                // ---- 取 AAC ----
                val outIdx = codec.dequeueOutputBuffer(bufInfo, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxStarted = true
                    }
                    outIdx >= 0 -> {
                        val ob = codec.getOutputBuffer(outIdx)
                        val isConfig = bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (ob != null && bufInfo.size > 0 && !isConfig && muxStarted) {
                            ob.position(bufInfo.offset)
                            ob.limit(bufInfo.offset + bufInfo.size)
                            muxer.writeSampleData(track, ob, bufInfo)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            ok = dst.length() > 4096
            if (!ok) return "编码出来的文件是空的，可能这首 ape 的帧数据有问题"
            return null
        } catch (e: Throwable) {
            // jmac 解不了某些版本的 ape 时抛的是运行期异常，这里一律转成可读的原因
            Log.w(TAG, "transcode fail", e)
            return "转码失败：${e.message ?: e.javaClass.simpleName}"
        } finally {
            // 任何一步提前返回都要把编解码器和封装器还回去，否则下一次转码会抢不到编码器
            runCatching { if (muxer != null) { if (ok) muxer.stop(); } }
            runCatching { muxer?.release() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { info?.close() }
            if (!ok) runCatching { dst.delete() }
        }
    }
}
