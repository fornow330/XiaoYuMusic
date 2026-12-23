package cc.fornow.music.data

import android.util.Log
import cc.fornow.music.util.isUnknown
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/**
 * 歌曲识别：给"歌名歌手都是空的"文件找回名字。
 *
 * 两条路，都不用联网猜：
 * 1. 读文件自己的标签（MP3 ID3v2 / FLAC Vorbis / M4A ilst）——媒体库没索引到，
 *    不代表文件里没写；
 * 2. 从文件名、上级文件夹名里拆「歌手 - 歌名」（下载站的命名习惯），
 *    拆出来的结果再交给现有联网补全去核对，分数不够就当没认出来。
 *
 * 没做音频指纹（AcoustID/Chromaprint 那种）：那要打包 native 库并上传音频片段，
 * 与本应用"极简、不传文件"的定位冲突。
 */
object Identifier {

    private const val TAG = "Identifier"

    data class Guess(val title: String, val artist: String, val from: String)

    /** 识别结果：候选信息 + 是从哪认出来的 */
    data class Match(val candidate: MetaFetcher.Candidate, val guess: Guess)

    /** 本地能读到的线索（不联网） */
    fun localGuess(track: Track): List<Guess> {
        val out = ArrayList<Guess>()
        tags(track)?.let { out.add(it) }
        fromName(track)?.let { g ->
            if (out.none { it.title == g.title && it.artist == g.artist }) out.add(g)
        }
        return out
    }

    /**
     * 判断这首歌是不是"连名字都没有"。
     * 只看歌名：以前写成 标题未知 || 歌手未知，歌名好好的、只是歌手缺失的歌也算进来，
     * 批量补全时那 80 首识别配额会被这批歌全吃掉，真正没名字的一首也轮不到。
     */
    fun nameless(track: Track): Boolean =
        track.meta?.title.isNullOrBlank() && isUnknown(track.title)

    /** 识别一首：本地线索 -> 联网核对 -> 分数够才算认出来 */
    suspend fun identify(track: Track): Match? {
        val local = localGuess(track)
        if (local.isEmpty()) return null
        // 「歌手 - 歌名」和「歌名 - 歌手」两种命名都常见，两种都拿去核对，谁分高用谁
        val guesses = ArrayList<Guess>()
        local.forEach { g ->
            guesses.add(g)
            swapped(g)?.let { if (guesses.none { x -> x.title == it.title && x.artist == it.artist }) guesses.add(it) }
        }
        var best: MetaFetcher.Candidate? = null
        var bestGuess: Guess? = null
        for (g in guesses.take(4)) {
            val list = runCatching {
                MetaFetcher.search(g.title, g.artist, "", track.duration / 1000)
            }.getOrNull() ?: continue
            val c = list.maxByOrNull { it.score } ?: continue
            if (c.score < 45) continue
            if (best == null || c.score > best.score) {
                best = c
                bestGuess = g
            }
        }
        val b = best ?: return null
        return Match(b, bestGuess ?: guesses.first())
    }

    // ---------------- 文件标签 ----------------

    private fun tags(track: Track): Guess? = try {
        when (track.ext) {
            "mp3" -> id3(track)
            "flac", "oga", "ogg" -> vorbis(track)
            "m4a", "m4b", "mp4", "alac", "aac" -> mp4(track)
            else -> null
        }
    } catch (e: Exception) {
        Log.w(TAG, "tags fail ${track.path}", e)
        null
    }

    private fun id3(track: Track): Guess? {
        RandomAccessFile(track.path, "r").use { raf ->
            val head = ByteArray(10)
            if (raf.read(head) < 10) return null
            if (head[0] != 'I'.code.toByte() || head[1] != 'D'.code.toByte() ||
                head[2] != '3'.code.toByte()
            ) return null
            val major = head[3].toInt() and 0xff
            if (major !in 2..4) return null
            // 只有 v2.4 的标签长度是 syncsafe；v2.2/v2.3 是普通 32 位大端。
            // 一律按 syncsafe 解会把 v2.3 的长度算得小很多，读到一半就 break，
            // 于是「文件里明明写了歌名却识别不出来」——本应用自己写回用的正是 v2.3。
            val size = if (major == 4) syncsafe(head, 6) else beInt(head, 6)
            if (size <= 0) return null
            val body = ByteArray(size.coerceAtMost(2_000_000))
            val read = raf.read(body)
            if (read <= 0) return null
            var p = 0
            var title: String? = null
            var artist: String? = null
            while (p < read) {
                if (body[p].toInt() == 0) break // padding
                val hsize: Int
                val frameSize: Int
                val id: String
                when (major) {
                    4 -> {
                        if (p + 10 > read) break
                        id = String(body, p, 4, Charsets.ISO_8859_1)
                        frameSize = syncsafe(body, p + 4)
                        hsize = 10
                    }
                    3 -> {
                        if (p + 10 > read) break
                        id = String(body, p, 4, Charsets.ISO_8859_1)
                        frameSize = beInt(body, p + 4)
                        hsize = 10
                    }
                    else -> {
                        if (p + 6 > read) break
                        id = String(body, p, 3, Charsets.ISO_8859_1)
                        frameSize = ((body[p + 3].toInt() and 0xff) shl 16) or
                            ((body[p + 4].toInt() and 0xff) shl 8) or
                            (body[p + 5].toInt() and 0xff)
                        hsize = 6
                    }
                }
                if (frameSize <= 0 || p + hsize + frameSize > read) break
                val data = body.copyOfRange(p + hsize, p + hsize + frameSize)
                when (id) {
                    "TIT2", "TT2" -> if (title.isNullOrBlank()) title = textFrame(data)
                    "TPE1", "TP1" -> if (artist.isNullOrBlank()) artist = textFrame(data)
                }
                p += hsize + frameSize
                if (!title.isNullOrBlank() && !artist.isNullOrBlank()) break
            }
            return makeGuess(title, artist, "文件标签")
        }
    }

    private fun textFrame(d: ByteArray): String? {
        if (d.isEmpty()) return null
        val enc = d[0].toInt() and 0xff
        val bytes = d.copyOfRange(1, d.size)
        val s = when (enc) {
            0 -> String(bytes, Charsets.ISO_8859_1)
            1 -> String(bytes, Charsets.UTF_16)
            2 -> String(bytes, Charsets.UTF_16BE)
            3 -> String(bytes, Charsets.UTF_8)
            else -> String(bytes, Charsets.ISO_8859_1)
        }
        return s.trim('\u0000', ' ', '\uFEFF', '\n', '\r').takeIf { it.isNotBlank() }
    }

    private fun vorbis(track: Track): Guess? {
        RandomAccessFile(track.path, "r").use { raf ->
            val magic = ByteArray(4)
            if (raf.read(magic) < 4) return null
            if (String(magic, Charsets.ISO_8859_1) != "fLaC") return null
            while (true) {
                val h = raf.read()
                if (h < 0) return null
                val last = (h and 0x80) != 0
                val type = h and 0x7f
                val lb = ByteArray(3)
                if (raf.read(lb) < 3) return null
                val len = ((lb[0].toInt() and 0xff) shl 16) or
                    ((lb[1].toInt() and 0xff) shl 8) or (lb[2].toInt() and 0xff)
                if (type == 4) {
                    val d = ByteArray(len)
                    if (raf.read(d) < len) return null
                    return parseVorbis(d)
                }
                raf.seek(raf.filePointer + len)
                if (last) return null
            }
        }
    }

    private fun parseVorbis(d: ByteArray): Guess? {
        if (d.size < 8) return null
        var p = 0
        fun leU32(): Int {
            val v = (d[p].toInt() and 0xff) or ((d[p + 1].toInt() and 0xff) shl 8) or
                ((d[p + 2].toInt() and 0xff) shl 16) or ((d[p + 3].toInt() and 0xff) shl 24)
            p += 4
            return v
        }
        val vendorLen = leU32()
        p += vendorLen
        if (p + 4 > d.size) return null
        val count = leU32()
        var title: String? = null
        var artist: String? = null
        for (i in 0 until count) {
            if (p + 4 > d.size) break
            val len = leU32()
            if (len < 0 || p + len > d.size) break
            val line = String(d, p, len, Charsets.UTF_8)
            p += len
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).uppercase(Locale.ROOT)
            val value = line.substring(eq + 1).trim()
            if (value.isEmpty()) continue
            when (key) {
                "TITLE" -> if (title.isNullOrBlank()) title = value
                "ARTIST" -> if (artist.isNullOrBlank()) artist = value
            }
        }
        return makeGuess(title, artist, "文件标签")
    }

    private fun mp4(track: Track): Guess? {
        val f = File(track.path)
        if (!f.isFile || f.length() <= 0) return null
        val limit = minOf(f.length(), 8L * 1024 * 1024).toInt()
        val bytes = ByteArray(limit)
        RandomAccessFile(f, "r").use { raf ->
            var off = 0
            while (off < limit) {
                val n = raf.read(bytes, off, limit - off)
                if (n <= 0) break
                off += n
            }
        }
        val key = "ilst".toByteArray(Charsets.ISO_8859_1)
        val idx = indexOf(bytes, key)
        if (idx < 0) return null
        var p = idx + 4
        var title: String? = null
        var artist: String? = null
        while (p + 8 <= bytes.size) {
            val size = beInt(bytes, p)
            if (size < 8 || p + size > bytes.size) break
            val name = String(bytes, p + 4, 4, Charsets.ISO_8859_1)
            if (name == "\u00a9nam" || name == "\u00a9ART") {
                val v = mp4Text(bytes, p, size)
                if (!v.isNullOrBlank()) {
                    if (name == "\u00a9nam") title = v else artist = v
                }
            }
            p += size
        }
        return makeGuess(title, artist, "文件标签")
    }

    /** ilst 子项里取 data atom 的 UTF-8 正文 */
    private fun mp4Text(b: ByteArray, atomStart: Int, atomSize: Int): String? {
        var p = atomStart + 8
        val end = atomStart + atomSize
        while (p + 8 <= end && p + 8 <= b.size) {
            val size = beInt(b, p)
            if (size < 8 || p + size > b.size) return null
            val type = String(b, p + 4, 4, Charsets.ISO_8859_1)
            if (type == "data") {
                // data: size(4) "data"(4) 类型(4) 语言(4) 正文
                val s = p + 16
                val e = (p + size).coerceAtMost(b.size)
                if (e <= s) return null
                return String(b, s, e - s, Charsets.UTF_8).trim('\u0000', ' ').takeIf { it.isNotBlank() }
            }
            p += size
        }
        return null
    }

    // ---------------- 文件名 ----------------

    /** "01. 周杰伦 - 晴天.mp3"、"晴天 - 周杰伦"、"01 晴天" 都能拆 */
    fun fromName(track: Track): Guess? {
        val base = track.fileName.substringBeforeLast('.').trim()
        if (base.isBlank()) return null
        val cleaned = base
            // 开头的音轨号：01 / 01. / 1-02 / [03]
            // 必须"方括号包着的号"或"号+分隔符"才算音轨号：
            // 以前 [\d{1,3}] 后面全是可选的，"500 Miles" 会被削成 "Miles"
            .replace(Regex("^\\s*(?:[\\[(]\\d{1,3}[\\])]|\\d{1,3}\\s*[.、_\\-])\\s*"), "")
            .replace(Regex("(?i)\\s*\\[(?:320k|128k|flac|ape|wav|hires|hi-res|lossless)]"), "")
            .trim()
        if (cleaned.isBlank()) return null
        // 先按比较"确定"的分隔符拆，单破折号容易误伤连字符歌名，放最后并只拆一次
        val seps = listOf(" - ", " – ", " — ", "-")
        for (sep in seps) {
            val i = cleaned.indexOf(sep)
            if (i <= 0) continue
            val a = cleaned.substring(0, i).trim().removeSurrounding("\"").trim()
            val b = cleaned.substring(i + sep.length).trim().removeSurrounding("\"").trim()
            if (a.isBlank() || b.isBlank()) continue
            // 下载站习惯是「歌手 - 歌名」；真实情况两种都有，
            // 这里先按"歌手 - 歌名"给出，联网核对分数不够再反过来试一次
            return Guess(title = b, artist = a, from = "文件名")
        }
        return Guess(title = cleaned, artist = "", from = "文件名")
    }

    /** 分隔符拆反了的情况：把结果对调再查一次 */
    fun swapped(g: Guess): Guess? {
        if (g.artist.isBlank()) return null
        return Guess(title = g.artist, artist = g.title, from = g.from)
    }

    private fun makeGuess(title: String?, artist: String?, from: String): Guess? {
        val t = title?.trim().orEmpty()
        val a = artist?.trim().orEmpty()
        if (t.isBlank() || isUnknown(t)) return null
        return Guess(t, if (isUnknown(a)) "" else a, from)
    }

    private fun syncsafe(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7f) shl 21) or ((b[off + 1].toInt() and 0x7f) shl 14) or
            ((b[off + 2].toInt() and 0x7f) shl 7) or (b[off + 3].toInt() and 0x7f)

    private fun beInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xff) shl 24) or ((b[off + 1].toInt() and 0xff) shl 16) or
            ((b[off + 2].toInt() and 0xff) shl 8) or (b[off + 3].toInt() and 0xff)

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || hay.size < needle.size) return -1
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
