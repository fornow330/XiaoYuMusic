package cc.fornow.music.data

import android.util.Log
import cc.fornow.music.util.isUnknown
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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

    /** 读标签的总上限：moov/ID3 都按这个封顶，避免大文件整段吃进内存 */
    private const val MAX_TAG_BYTES = 8 * 1024 * 1024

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

    /**
     * 识别一首：本地线索 -> 联网核对 -> 分数够才算认出来。
     *
     * @param known 调用方已经读好的本地线索。播放页/对话框的「识别」流程会先读一遍拿给用户看
     *              （读懂一个 MP3 的 ID3 要打开文件、读到标签末尾，十兆的歌不是几次 read 的事），
     *              不传的话这里会再读一遍 —— 同一份标签读两次纯属白耗。
     */
    suspend fun identify(track: Track, known: List<Guess>? = null): Match? {
        val local = known ?: localGuess(track)
        if (local.isEmpty()) return null
        // 「歌手 - 歌名」和「歌名 - 歌手」两种命名都常见，两种都拿去核对，谁分高用谁
        val guesses = ArrayList<Guess>()
        local.forEach { g ->
            guesses.add(g)
            swapped(g)?.let { if (guesses.none { x -> x.title == it.title && x.artist == it.artist }) guesses.add(it) }
        }
        // 几种猜法一起核对：以前是一条一条查，四条猜法串起来就要四个网络往返
        val results = coroutineScope {
            guesses.take(4).map { g ->
                async(Dispatchers.IO) {
                    g to runCatching {
                        MetaFetcher.search(g.title, g.artist, "", track.duration / 1000)
                    }.getOrNull().orEmpty()
                }
            }.map { it.await() }
        }
        var best: MetaFetcher.Candidate? = null
        var bestGuess: Guess? = null
        for ((g, list) in results) {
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
            if (readFully(raf, head) < 10) return null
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
            val body = ByteArray(size.coerceAtMost(4_000_000))
            // RandomAccessFile.read 不保证一次读满：标签有几百 KB（内嵌封面）时，
            // 以前这里只读到前一段就当整个标签，后面的 TIT2/TPE1 在断点之后，
            // 于是一首"文件里明明有歌名"的歌识别不出来
            val read = readFully(raf, body)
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
            if (readFully(raf, magic) < 4) return null
            if (String(magic, Charsets.ISO_8859_1) != "fLaC") return null
            while (true) {
                val h = raf.read()
                if (h < 0) return null
                val last = (h and 0x80) != 0
                val type = h and 0x7f
                val lb = ByteArray(3)
                if (readFully(raf, lb) < 3) return null
                val len = ((lb[0].toInt() and 0xff) shl 16) or
                    ((lb[1].toInt() and 0xff) shl 8) or (lb[2].toInt() and 0xff)
                if (type == 4) {
                    val d = ByteArray(len)
                    if (readFully(raf, d) < len) return null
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
        val len = f.length()
        val bytes = RandomAccessFile(f, "r").use { raf ->
            // iTunes 起默认把 moov 放在文件末尾：无损 ALAC 动辄几十兆，
            // 只读文件前 8MB 时里面只有 ftyp + mdat 的开头，ilst 永远搜不到，
            // 这类文件的标签识别率是 0。先按顶层 box 走一遍定位 moov，
            // 找不到（moov 在前面或结构不认识）才退回读文件头
            val moov = findMoov(raf, len)
            val fromMoov = moov?.let { (off, size) -> readRange(raf, off, size) }
            fromMoov ?: readHead(raf, len)
        } ?: return null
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
        if (title.isNullOrBlank() && artist.isNullOrBlank()) return null
        return makeGuess(title, artist, "文件标签")
    }

    /** 顶层 box 里转一圈找 moov，返回 (内容偏移, 内容长度) */
    private fun findMoov(raf: RandomAccessFile, len: Long): Pair<Long, Int>? {
        var off = 0L
        val hdr = ByteArray(16)
        var guard = 0
        while (off + 8 <= len && guard++ < 64) {
            raf.seek(off)
            if (readFully(raf, hdr, 8) < 8) return null
            var size = beInt(hdr, 0).toLong() and 0xFFFFFFFFL
            val type = String(hdr, 4, 4, Charsets.ISO_8859_1)
            var head = 8L
            if (size == 1L) {
                // 64 位 largesize：原生 MP4/大文件常见
                if (readFully(raf, hdr, 16) < 16) return null
                size = ((hdr[8].toLong() and 0xff) shl 56) or ((hdr[9].toLong() and 0xff) shl 48) or
                    ((hdr[10].toLong() and 0xff) shl 40) or ((hdr[11].toLong() and 0xff) shl 32) or
                    ((hdr[12].toLong() and 0xff) shl 24) or ((hdr[13].toLong() and 0xff) shl 16) or
                    ((hdr[14].toLong() and 0xff) shl 8) or (hdr[15].toLong() and 0xff)
                head = 16L
            } else if (size == 0L) {
                size = len - off   // size 0 表示延伸到文件末尾
            }
            if (size < head) return null
            if (type == "moov") {
                if (size - head > MAX_TAG_BYTES.toLong()) return null
                return (off + head) to (size - head).toInt()
            }
            off += size
        }
        return null
    }

    /** 从指定偏移读最多 8MB，用于 moov 在文件末尾的情况 */
    private fun readRange(raf: RandomAccessFile, off: Long, size: Int): ByteArray? {
        val n = size.coerceAtMost(MAX_TAG_BYTES)
        if (n <= 0) return null
        val out = ByteArray(n)
        raf.seek(off)
        val got = readFully(raf, out)
        if (got <= 0) return null
        return if (got == n) out else out.copyOf(got)
    }

    /** 读文件头最多 8MB，moov 定位失败时的兜底 */
    private fun readHead(raf: RandomAccessFile, len: Long): ByteArray? {
        val limit = minOf(len, MAX_TAG_BYTES.toLong()).toInt()
        if (limit <= 0) return null
        val out = ByteArray(limit)
        raf.seek(0)
        val got = readFully(raf, out)
        if (got <= 0) return null
        return if (got == limit) out else out.copyOf(got)
    }

    /** ilst 子项里取 data atom 的 UTF-8 正文 */
    private fun mp4Text(b: ByteArray, atomStart: Int, atomSize: Int): String? {
        var p = atomStart + 8
        val end = atomStart + atomSize
        while (p + 8 <= end && p + 8 <= b.size) {
            val size = beInt(b, p)
            // 坏 atom 只跳过这一项继续找 data：以前直接 return null，
            // 排在前面的一个异常项就能让整首歌的标签全部读不到
            if (size < 8 || p + size > b.size) break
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

    // ---------------- 文件名当歌曲信息 ----------------

    /** 从文件名里解析出的可用信息（年份也认，专辑名不可靠就不猜） */
    data class FnInfo(val title: String, val artist: String, val year: Int)

    /**
     * 把文件名当"弱线索"解析成歌名/歌手/年份。
     * 认识这些常见形态：
     * - `01. 周杰伦 - 晴天.mp3` / `1-02 晴天 - 周杰伦.flac`
     * - `晴天[320k].mp3` / `晴天 (2011).mp3` / `【歌手】晴天.mp3`
     * - 下载站用下划线代替空格：`周杰伦_晴天.mp3`
     * 只做文本处理，不读文件，几乎零成本，可以在主线程之外随手调用。
     */
    fun fileNameInfo(track: Track): FnInfo? {
        val raw = track.fileName.substringBeforeLast('.').trim()
        if (raw.isBlank()) return null
        var s = raw
        // 年份：(2011) / [1999] / （2011）
        var year = 0
        Regex("""[（(\[]((?:19|20)\d{2})[）)\]]""").find(s)?.let {
            year = it.groupValues[1].toInt()
            s = s.removeRange(it.range)
        }
        // 音质/格式标记
        s = s.replace(
            Regex(
                """(?i)\s*[（(\[]\s*(?:320k|256k|192k|128k|flac|ape|wav|hires?|hi-res|lossless|dsd|mp3|aac|m4a|ogg)\s*[）)\]]"""
            ),
            ""
        )
        // 剩下的括号补充说明（Live/Remix/翻唱）用空格顶替
        s = s.replace(Regex("""[（(\[【][^）)\]】]*[）)\]】]"""), " ")
        s = s.replace(Regex("""\s+"""), " ").trim()
        if (s.isBlank() || isUnknown(s)) return null
        // 先把「02 - 」「01. 」这种编号前缀削掉，否则「02 - 五月天 - 温柔」会被拆成
        // 歌手="02"、歌名="五月天 - 温柔"
        s = trimNoise(s, false)
        // 「歌手 - 歌名」优先（下载站最常见的命名）
        for (sep in arrayOf(" - ", " – ", " — ")) {
            val i = s.indexOf(sep)
            if (i <= 0) continue
            val a = trimNoise(s.substring(0, i), true)
            // 歌名一侧不做"数字+空格"清理：`Jay-Z - 99 Problems` 的 99 是歌名的一部分
            val b = trimNoise(s.substring(i + sep.length), false)
            if (a.isNotBlank() && b.isNotBlank()) return FnInfo(title = b, artist = a, year = year)
        }
        // 下载站也常用下划线代替「 - 」：周杰伦_晴天
        val u = s.indexOf('_')
        if (u > 0 && u < s.length - 1) {
            val a = trimNoise(s.substring(0, u), true)
            val b = trimNoise(s.substring(u + 1), false)
            if (a.isNotBlank() && b.isNotBlank()) return FnInfo(title = b, artist = a, year = year)
        }
        s = s.replace('_', ' ')
        // 单破折号只拆一次，两侧都要有内容（"Hi-Five" 这种会被拆错，联网核对会兜住）
        val i = s.indexOf('-')
        if (i > 0 && i < s.length - 1) {
            val a = trimNoise(s.substring(0, i), true)
            val b = trimNoise(s.substring(i + 1), false)
            if (a.isNotBlank() && b.isNotBlank() && a.length > 1 && b.length > 1) {
                return FnInfo(title = b, artist = a, year = year)
            }
        }
        // 没有分隔符：整串就是歌名，只削掉明确的音轨号，不动"7 Years""500 Miles"
        return FnInfo(title = trimNoise(s, false), artist = "", year = year)
    }

    /**
     * 削掉文件名里的编号噪声。
     * aggressive = 已经确定这是「歌手 - 歌名」结构，才敢把"02 "这种纯数字前缀也当音轨号；
     * 否则 "7 Years"、"500 Miles" 会被削成半截歌名。
     */
    private fun trimNoise(x: String, aggressive: Boolean): String {
        var t = x
        t = t.replace(Regex("""^\s*[\[(（【]\s*\d{1,3}\s*[\])）】]\s*"""), "")
        t = t.replace(Regex("""^\s*\d{1,3}\s*[.、_\-]\s*"""), "")
        if (aggressive) t = t.replace(Regex("""^\s*\d{1,2}\s+"""), "")
        return t.trim()
    }

    /**
     * 把文件名线索落进补全记录（只填空缺，不覆盖已有值和用户手动填的）。
     * 联网全挂的时候，列表里也能看到像样的歌名歌手，而不是一串
     * `01. xx - xx (320k)`。
     */
    fun applyFileNameHint(track: Track) {
        var info = fileNameInfo(track) ?: return
        val old = track.meta?.copy() ?: MetaOverride()

        // 文件名写法的方向不可靠：「歌名 - 歌手」也很常见。
        // 用媒体库自带的字段交叉验证——解析出的"歌名"要是正好等于已知歌手，就说明拆反了
        val knownArtist = track.artist.takeIf { !isUnknown(it) && it.isNotBlank() }
        val knownTitle = track.title.takeIf { !isUnknown(it) && it.isNotBlank() }
        val baseName = track.fileName.substringBeforeLast('.')
        if (info.artist.isNotBlank()) {
            val titleLooksLikeArtist = sameText(info.title, knownArtist)
            val artistLooksLikeTitle = knownTitle != null && !sameText(knownTitle, baseName) &&
                sameText(info.artist, knownTitle)
            if (titleLooksLikeArtist || artistLooksLikeTitle) {
                info = FnInfo(title = info.artist, artist = info.title, year = info.year)
            }
        }
        if (old.source == "手动") return
        var changed = false
        // 只有"现在的歌名等于文件名/未知/空"时才用解析结果替换，
        // 文件标签里写好的真歌名不能被文件名盖掉。
        // 这里不能拿 track.title（MediaStore 的标题）当"弱"的依据：写完标签/补全之后
        // MediaStore 的标题会和真歌名一致，一旦把它算成弱，文件名里的噪声版本就会
        // 反过来覆盖掉刚补全好的名字
        val titleIsWeak = old.title.isNullOrBlank() || isUnknown(old.title) ||
            sameText(old.title, baseName)
        if (titleIsWeak && info.title.isNotBlank() && !sameText(info.title, old.title ?: "")) {
            old.title = info.title
            changed = true
        }
        if (info.artist.isNotBlank() && (old.artist.isNullOrBlank() || isUnknown(old.artist))) {
            old.artist = info.artist
            changed = true
        }
        if (old.year <= 0 && info.year > 0) {
            old.year = info.year
            changed = true
        }
        // 没改动就不要凭空塞一个空 meta：Track.enriched 是按 meta != null 判的，
        // 塞进去会让界面把"什么都没补到"的歌显示成已补全
        if (!changed) return
        if (old.source.isNullOrBlank()) old.source = "文件名"
        MetaStore.put(track.path, old)
        track.meta = old
    }

    private fun sameText(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        fun n(x: String) = x.lowercase(Locale.ROOT).replace(Regex("""[\s\-_.,;:!?·'"~|/\\+&]"""), "")
        return n(a) == n(b)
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

    /**
     * 读满 [len] 字节。RandomAccessFile.read(dst) 可能只读到一部分（大文件/大标签很常见），
     * 逐个读满才算真读完；返回实际读到的字节数。
     */
    private fun readFully(raf: RandomAccessFile, dst: ByteArray, len: Int = dst.size): Int {
        var got = 0
        while (got < len) {
            val n = raf.read(dst, got, len - got)
            if (n <= 0) break
            got += n
        }
        return got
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
