package cc.fornow.music.data

import android.content.Context
import android.util.Log
import cc.fornow.music.util.isUnknown
import cc.fornow.music.util.md5
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 把候选信息落到本地：下载封面到应用私有目录，歌词一并抓取。
 */
object Enricher {
    private const val TAG = "Enricher"

    /** 三处正则提到对象级：批量补全时每首歌都会走 cleanTitle，以前每次都重新编译三遍模式串 */
    private val BRACKET_RE = Regex("""[（(\[【][^）)\]】]*[）)\]】]""")
    private val NOISE_RE =
        Regex("""(?i)\b(feat\.?|ft\.|featuring|remix|live|cover|instrumental|remaster(ed)?)\b.*$""")
    private val SPACE_RE = Regex("""\s+""")

    /** 一组查询条件，penalty = 这条备选路线允许的分数折扣 */
    private data class Query(
        val title: String,
        val artist: String,
        val album: String,
        val penalty: Int
    )

    /**
     * 自动挑一个最像的。
     *
     * 以前是"原样查一轮，不够分再拿干净歌名查一轮，还不够再拆歌手查一轮"，
     * 每轮都要等满整个预算，几百首补全时就是成倍的时间。现在把最多两组查询同时发出去，
     * 谁先给出够分的结果就用谁。
     */
    suspend fun autoEnrich(ctx: Context, track: Track, minScore: Int = 45): Boolean {
        // 用户自己填过/选过的别被网络结果盖掉
        if (track.meta?.source == "手动") return false
        // 文件名本身就是线索：先把「歌手 - 歌名」「(2011)」这类解析出来落库，
        // 一来列表立刻有像样的歌名（不用等网络），二来下面的查询词比整串文件名干净得多
        withContext(Dispatchers.IO) { runCatching { Identifier.applyFileNameHint(track) } }
        val dur = track.duration / 1000
        val title = track.displayTitle
        val artist = track.displayArtist
        // 专辑只用真值：displayAlbum 在没有专辑时会兜底成「未知专辑」，
        // 传出去等于让音源按这个假专辑名过滤，lrclib 那边的命中率直接掉一半
        val album = track.meta?.album?.takeIf { it.isNotBlank() }
            ?: track.album.takeIf { !isUnknown(it) }
            ?: ""

        val queries = ArrayList<Query>(2)
        // 显式带上 album 名字：以前这里用 displayAlbum，把兜底值一起发了出去
        queries.add(Query(title, artist, album, 0))
        val clean = cleanTitle(title)
        if (clean.isNotBlank() && clean != title) {
            // 文件名里常带 [320k]、(Live)、feat.xxx 之类噪声，去掉更容易命中
            queries.add(Query(clean, artist, "", 10))
        } else {
            val parts = title.split(" - ", " – ", "—").map { it.trim() }.filter { it.isNotBlank() }
            if (parts.size >= 2 && parts.last() != title) {
                queries.add(Query(parts.last(), parts.first(), "", 10))
            }
        }

        val results = coroutineScope {
            queries.map { q ->
                async(Dispatchers.IO) { q to MetaFetcher.search(q.title, q.artist, q.album, dur) }
            }.map { it.await() }
        }
        var best: MetaFetcher.Candidate? = null
        var bestScore = Int.MIN_VALUE
        for ((q, list) in results) {
            val c = list.maxByOrNull { it.score } ?: continue
            if (c.score < minScore - q.penalty) continue
            if (c.score > bestScore) {
                bestScore = c.score
                best = c
            }
        }
        val b = best ?: return false
        return apply(ctx, track, b)
    }

    /** 去掉括号内的补充说明和后缀噪声，只留下最可能命中的歌名 */
    private fun cleanTitle(raw: String): String {
        var s = raw
        s = s.replace(BRACKET_RE, " ")
        s = s.replace(NOISE_RE, " ")
        return s.replace(SPACE_RE, " ").trim()
    }

    /** 每组关键词给多少毫秒：三个源并行，2.2 秒足够拿到快的那两个 */
    private const val LYRIC_BUDGET_MS = 2200L

    /**
     * 只补歌词，不动其它字段（播放页「联网获取歌词」用）。
     *
     * 「实在找不到歌词」多半不是音源没有，而是**搜索词本身就查不到**：
     * 标签里的歌名常带「(Live)」「(女声版)」「feat.xxx」，或者干脆整串文件名
     * 「01 - 半壶纱 - 刘珂矣」。以前只拿原样的歌名+歌手问一次，查不到就结束了。
     * 现在按「原样 → 去掉版本后缀 → 从文件名拆 → 只留歌名」四组依次试，
     * 拿到带时间轴的就停；全程只拿到纯文本的话，用第一份纯文本兜底。
     */
    suspend fun fetchLyrics(track: Track): Boolean = withContext(Dispatchers.IO) {
        // album 和 autoEnrich 一样只用真值：displayAlbum 在没有专辑时会兜底成「未知专辑」，
        // 拿它去过滤音源，lrclib 那边直接命中不了
        val album = track.meta?.album?.takeIf { it.isNotBlank() }
            ?: track.album.takeIf { !isUnknown(it) }
            ?: ""
        var plain: String? = null
        for (q in lyricQueries(track, album)) {
            val l = MetaFetcher.lyrics(q.first, q.second, q.third, track.duration / 1000, LYRIC_BUDGET_MS)
                ?: continue
            val synced = l.synced?.ifBlank { null }
            val any = synced ?: l.plain?.ifBlank { null } ?: continue
            if (synced == null) {
                if (plain == null) plain = any
                continue
            }
            return@withContext saveLyrics(track, any)
        }
        val text = plain ?: return@withContext false
        saveLyrics(track, text)
    }

    private fun saveLyrics(track: Track, text: String): Boolean {
        val old = track.meta?.copy() ?: MetaOverride()
        // 只有换到的是另一份歌词才清偏移（时间轴跟上一份不一样，旧校准会整首对不上）。
        // 抓回来的是同一份词时保留用户已经校准过的偏移，否则"重新获取"一次就白调了
        val o = if (text == old.lyrics) old.copy(lyrics = text)
        else old.copy(lyrics = text, lyrOffsetMs = 0)
        MetaStore.put(track.path, o)
        MetaStore.flush()
        track.meta = o
        return true
    }

    /** 依次尝试的查询组合：越靠前越精确，越靠后越宽容 */
    private fun lyricQueries(track: Track, album: String): List<Triple<String, String, String>> {
        val out = ArrayList<Triple<String, String, String>>(4)
        fun add(t: String, a: String, al: String) {
            val tt = t.trim()
            if (tt.isBlank()) return
            val aa = if (isUnknown(a)) "" else a.trim()
            if (out.any { it.first == tt && it.second == aa }) return
            out.add(Triple(tt, aa, al))
        }
        val title = track.displayTitle
        val artist = track.displayArtist
        add(title, artist, album)
        val clean = cleanTitle(title)
        add(clean, artist, "")
        // 文件名往往比标签干净：整串文件名的标签里，歌名是"01 - 半壶纱 - 刘珂矣"这种
        fileNameParts(track.path, artist)?.let { add(it.first, it.second, "") }
        // 歌手在源里写法不同（周杰伦 / Jay Chou），最后丢掉歌手只拿歌名试一次
        add(clean.ifBlank { title }, "", "")
        return out
    }

    /**
     * 从文件名里猜 (歌名, 歌手)。
     * 去掉扩展名、开头的音轨号、方括号里的噪声；「01 - 歌名 - 歌手」和「歌名 - 歌手」都认。
     */
    private fun fileNameParts(path: String, knownArtist: String): Pair<String, String>? {
        var name = path.substringAfterLast('/').substringBeforeLast('.')
        name = name.replace(BRACKET_RE, " ").replace(NOISE_RE, " ")
        name = name.replace(Regex("""^\s*\d{1,3}\s*[.\-_、]\s*"""), " ")
        name = name.replace(SPACE_RE, " ").trim()
        if (name.isBlank() || name.length < 2) return null
        val parts = name.split(" - ", " – ", "—", "_", "~")
            .map { it.trim() }
            .filter { it.isNotBlank() }
        return when {
            // 开头的音轨号已经在上面的正则里剥掉了，剩下的「A - B - C」多半是
            // 「歌名 - 歌手 - 专辑」。取中间那段当歌名会把歌手名当成歌名去搜，必然查不到
            parts.size >= 2 -> {
                val title0 = parts[0]
                val artist0 = parts[1]
                // 分隔符方向不可靠：解析出的第一段如果正好是已知歌手，说明是「歌手 - 歌名」
                val ka = if (isUnknown(knownArtist)) "" else knownArtist
                val swap = ka.isNotBlank() && norm0(title0) == norm0(ka)
                if (swap) artist0 to title0 else title0 to artist0
            }
            else -> name to ""
        }
    }

    private fun norm0(x: String): String =
        x.lowercase(java.util.Locale.ROOT).replace(Regex("""[\s\-_.,;:!?·'"~|/\\+&()（）\[\]【】]"""), "")

    /**
     * 把选定的候选落到本地。
     *
     * 封面下载和歌词抓取互不依赖，这里并行跑：以前是先下封面（1-3 秒）再抓歌词（1-3 秒）
     * 串成一条直线，用户点完要等五六秒；并行后取两者的最大值。
     */
    suspend fun apply(ctx: Context, track: Track, c: MetaFetcher.Candidate): Boolean = coroutineScope {
        withContext(Dispatchers.IO) {
            try {
                val old = track.meta?.copy() ?: MetaOverride()
                val o = old.copy(
                    title = c.title.ifBlank { old.title },
                    artist = c.artist.ifBlank { old.artist },
                    // 源里也有把专辑写成「未知专辑」「Unknown」的，这种别覆盖用户本地的真实值
                    album = c.album.takeIf { it.isNotBlank() && !isUnknown(it) } ?: old.album,
                    year = if (c.year > 0) c.year else old.year,
                    genre = c.genre.ifBlank { old.genre },
                    source = c.source
                )
                // 换成了另一个歌名/歌手的候选，旧歌词就是对不上的，清掉重抓
                val changedSong = (c.title.isNotBlank() && c.title != old.title) ||
                    (c.artist.isNotBlank() && c.artist != old.artist)
                val backupLyrics = old.lyrics
                val backupOffset = old.lyrOffsetMs
                if (changedSong) o.lyrics = null

                val coverJob = c.artworkUrl?.takeIf { it.isNotBlank() }?.let { url ->
                    async(Dispatchers.IO) { fetchCover(ctx, track, url) }
                }
                // 查询用落库后的值：有些源只回歌名不回歌手、或反过来，
                // 直接把 c.title/c.artist 丢给音源，空的那一项等于让搜索必然落空
                // MetaOverride 的三个字段都是可空的：空的那一项回落到本地解析出来的名字，
                // 否则 curl 出来的查询词会缺一半（title 为空时 MetaFetcher 直接不查）
                val qTitle = o.title?.takeIf { it.isNotBlank() } ?: track.displayTitle
                val qArtist = o.artist?.takeIf { it.isNotBlank() } ?: track.displayArtist
                val qAlbum = o.album.orEmpty().takeIf { !isUnknown(it) } ?: ""
                val lyricJob = if (o.lyrics.isNullOrBlank()) {
                    async(Dispatchers.IO) {
                        MetaFetcher.lyrics(qTitle, qArtist, qAlbum, track.duration / 1000)
                    }
                } else {
                    null
                }

                // 旧封面先记下来、等记录真的落盘再删：以前是下完新封面立刻删旧文件，
                // 要是后面抓歌词这一步被取消（退出播放页）或抛异常，这次 put 根本不会执行，
                // 记录里 coverPath 还指着那个已经被删掉的文件，封面就直接空了
                var staleCover: String? = null
                coverJob?.await()?.let { newCover ->
                    val oldPath = o.coverPath
                    o.coverPath = newCover
                    if (!oldPath.isNullOrBlank() && oldPath != newCover) staleCover = oldPath
                }

                if (lyricJob != null) {
                    val lyr = lyricJob.await()
                    val text = lyr?.synced?.ifBlank { null } ?: lyr?.plain
                    if (!text.isNullOrBlank()) {
                        o.lyrics = text
                        // 新歌词的时间轴和旧的不同，旧的校准偏移必须清掉，否则整首对不上
                        o.lyrOffsetMs = 0
                    } else if (!changedSong && !backupLyrics.isNullOrBlank()) {
                        // 歌没换（同一个歌名的候选）时，新候选没抓到歌词就留着旧的那份，
                        // 别补一次反而把能看的歌词补没。
                        // 换过歌名/歌手就不能这么干了：那份旧歌词是另一首的，留着就是"歌换了词没换"，
                        // 滚动到哪都对不上，比没有歌词更糟
                        o.lyrics = backupLyrics
                        o.lyrOffsetMs = backupOffset
                    }
                }
                MetaStore.put(track.path, o)
                track.meta = o
                // 新记录已经在内存里且标了脏，这时旧封面文件才真的没人引用了
                staleCover?.let { runCatching { File(it).delete() } }
                true
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 页面退出导致的取消必须原样抛出：被当成"保存失败"吞掉后，
                // 协程其实不会停，还会接着写记录、走回调
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "apply fail", e)
                false
            }
        }
    }

    /** 下封面到私有目录，成功返回路径 */
    private suspend fun fetchCover(ctx: Context, track: Track, url: String): String? {
        val dir = File(ctx.filesDir, "covers").apply { mkdirs() }
        // 文件名带时间戳：Coil 按路径做磁盘缓存，同名覆盖会一直显示旧封面
        val dest = File(dir, md5(track.path) + "_" + System.currentTimeMillis() + ".jpg")
        return if (MetaFetcher.download(url, dest)) {
            dest.absolutePath
        } else {
            runCatching { dest.delete() }
            null
        }
    }
}
