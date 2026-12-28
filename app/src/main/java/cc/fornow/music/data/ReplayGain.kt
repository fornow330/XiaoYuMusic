package cc.fornow.music.data

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.pow

/**
 * ReplayGain 回放增益。
 *
 * 不同专辑、不同来源抓下来的歌响度差得离谱，随机播放时"这首很轻、下一首炸耳"。
 * 这里读文件里已经写好的增益值（ID3v2 的 TXXX:REPLAYGAIN_TRACK_GAIN，
 * 形如 `-7.32 dB`），换算成线性系数乘到音量上。
 * 读不到就算 1.0（不调整），设置里可以整个关掉。
 */
object ReplayGain {

    private val cache = object : LinkedHashMap<String, Float>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Float>?): Boolean =
            size > 200
    }

    /** 当前文件应乘的音量系数（1.0 = 原样） */
    fun factorOf(path: String): Float {
        synchronized(cache) { cache[path] }?.let { return it }
        val db = runCatching { readGainDb(path) }.getOrNull()
        val factor = when {
            db == null -> 1f
            // +12dB 以上基本是写错了/整轨增益，硬压一下免得真炸喇叭
            abs(db) < 0.5f -> 1f
            else -> 10.0.pow(db.coerceIn(-24f, 12f) / 20.0).toFloat().coerceIn(0.1f, 3f)
        }
        synchronized(cache) { cache[path] = factor }
        return factor
    }

    /** 只查缓存，绝不读文件：主线程（切歌、改设置）用它判断要不要去后台算 */
    fun peek(path: String): Float? = synchronized(cache) { cache[path] }

    fun clear() {
        synchronized(cache) { cache.clear() }
    }

    /** 只认 ID3v2.3/2.4 的 TXXX 帧；其它格式（FLAC/M4A）暂时当作没有增益 */
    private fun readGainDb(path: String): Float? {
        val f = File(path)
        if (!f.isFile || f.length() < 128) return null
        RandomAccessFile(f, "r").use { raf ->
            val head = ByteArray(10)
            if (raf.read(head) != 10) return null
            if (head[0] != 'I'.code.toByte() || head[1] != 'D'.code.toByte() ||
                head[2] != '3'.code.toByte()
            ) return null
            val major = head[3].toInt() and 0xff
            if (major != 3 && major != 4) return null
            // 标签长度编码按版本分：v2.4 是 syncsafe（每字节只用低 7 位），
            // v2.3 是普通 32 位大端。以前一律按 syncsafe 解，v2.3 标签（本 App 写回
            // 标签用的就是 v2.3）的长度会被算小一半以上，后面的 TXXX 帧根本读不到，
            // 结果就是"手动写回标签后回放增益反而全部失效"
            val size = if (major >= 4) {
                ((head[6].toInt() and 0x7f) shl 21) or
                    ((head[7].toInt() and 0x7f) shl 14) or
                    ((head[8].toInt() and 0x7f) shl 7) or
                    (head[9].toInt() and 0x7f)
            } else {
                ((head[6].toInt() and 0xff) shl 24) or
                    ((head[7].toInt() and 0xff) shl 16) or
                    ((head[8].toInt() and 0xff) shl 8) or
                    (head[9].toInt() and 0xff)
            }
            if (size <= 0) return null
            // 一个 ID3 标签不会超过 1MB，异常值直接放弃
            val body = ByteArray(minOf(size, 1 shl 20))
            // 一次 read 不保证读满（大标签、某些 ROM 上读 1MB 会提前返回）：
            // 读不满的话后面的 TXXX 帧落在断点之后，增益直接被当成"没有"，整首歌不校正响度
            var off = 0
            while (off < body.size) {
                val r = raf.read(body, off, body.size - off)
                if (r <= 0) break
                off += r
            }
            if (off <= 0) return null
            val data = if (off == body.size) body else body.copyOf(off)

            var i = 0
            while (i + 10 <= data.size) {
                val id = String(data, i, 4, Charsets.ISO_8859_1)
                if (id[0] == '\u0000') break
                val fsz = if (major == 4) {
                    ((data[i + 4].toInt() and 0x7f) shl 21) or
                        ((data[i + 5].toInt() and 0x7f) shl 14) or
                        ((data[i + 6].toInt() and 0x7f) shl 7) or
                        (data[i + 7].toInt() and 0x7f)
                } else {
                    ((data[i + 4].toInt() and 0xff) shl 24) or
                        ((data[i + 5].toInt() and 0xff) shl 16) or
                        ((data[i + 6].toInt() and 0xff) shl 8) or
                        (data[i + 7].toInt() and 0xff)
                }
                if (fsz < 0) return null
                val start = i + 10
                // fsz 为 0 或大到让 end 越过数据尾时，i = start + fsz 可能溢出成负数，
                // 下一轮 String(data, i, 4) 直接抛异常，整首歌的增益被静默当成"没有"
                if (fsz == 0 || start + fsz < 0 || start + fsz > data.size) break
                val end = minOf(start + fsz, data.size)
                if (id == "TXXX" && end > start) {
                    parseUserText(data, start, end)?.let { (desc, value) ->
                        if (desc.trim().equals("replaygain_track_gain", ignoreCase = true)) {
                            val n = GAIN_RE.find(value)?.groupValues?.get(1)?.toFloatOrNull()
                            if (n != null) return n
                        }
                    }
                }
                i = start + fsz
            }
        }
        return null
    }

    private val GAIN_RE = Regex("""([+-]?\d+(?:\.\d+)?)""")

    /** TXXX 帧体：编码 1 字节 + 描述 + 0 + 值 */
    private fun parseUserText(b: ByteArray, start: Int, end: Int): Pair<String, String>? {
        val enc = b[start].toInt() and 0xff
        val wide = enc == 1 || enc == 2
        val from = start + 1
        var i = from
        var term = -1
        while (i < end - 1) {
            if (wide) {
                if (b[i].toInt() == 0 && b[i + 1].toInt() == 0) {
                    term = i
                    break
                }
                i += 2
            } else {
                if (b[i].toInt() == 0) {
                    term = i
                    break
                }
                i++
            }
        }
        if (term < 0) return null
        val cs = when (enc) {
            0 -> Charsets.ISO_8859_1
            3 -> Charsets.UTF_8
            1, 2 -> Charsets.UTF_16
            else -> return null
        }
        val desc = runCatching { String(b, from, term - from, cs) }.getOrNull() ?: return null
        val vStart = term + if (wide) 2 else 1
        if (vStart >= end) return null
        val value = runCatching { String(b, vStart, end - vStart, cs) }.getOrNull() ?: return null
        return desc to value
    }
}
