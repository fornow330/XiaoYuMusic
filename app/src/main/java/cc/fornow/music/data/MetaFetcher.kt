package cc.fornow.music.data

import android.util.Log
import cc.fornow.music.util.isUnknown
import cc.fornow.music.util.stripLrc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.abs

/**
 * 联网补全歌曲信息：
 * - iTunes Search API：歌名、艺术家、专辑、年份、曲风、600x600 封面（免费、无需 Key）
 * - MusicBrainz + Cover Art Archive：iTunes 没结果时兜底
 * - Deezer Search API：元数据 + 高清封面，中文/西文命中都不错，免费、无需 Key
 * - Cover Art Archive：Deezer 也没有封面时，按 MusicBrainz 结果再兜一层
 * - lrclib.net：歌词（含时间轴），免费、无需 Key
 * - 网易云音乐公开接口：中文歌歌词兜底（lrclib 对华语曲库覆盖很差）
 */
object MetaFetcher {

    private const val TAG = "MetaFetcher"
    private val UA = "XiaoYuMusic/${cc.fornow.music.BuildConfig.VERSION_NAME} (Android)"
    /** MusicBrainz 要求 UA 里带联系方式，否则容易被 403，兜底就形同虚设 */
    private val MB_UA = "XiaoYuMusic/${cc.fornow.music.BuildConfig.VERSION_NAME} " +
        "(contact: fornow330@users.noreply.github.com)"
    /** 网易云公开接口对 UA/Referer 挑剔，伪装成桌面网页更稳 */
    private const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0 Safari/537.36"

    private const val NET_EASE_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0 Safari/537.36"

    /** 并行竞速总预算：所有源一起跑，到这个时间还没"足够好"的结果就用手上最好的 */
    private const val TOTAL_BUDGET_MS = 4500L

    /** 早退阈值：歌名 + 歌手都完全对上（60 + 26）就认定命中，不等其它源 */
    private const val EARLY_OK = 86

    /** 搜索同时问几个源 / 歌词同时问几个源：全部回来就收工，不再干等满预算 */
    private const val SEARCH_SOURCES = 6
    private const val LYRIC_SOURCES = 3

    /**
     * 同一次补全里，搜索和抓歌词都会问酷狗/LRCLIB："补全"先搜元数据，紧接着又抓歌词，
     * 两边的第一步其实是同一个搜索请求。这里按「源|歌名|歌手」记 20 秒，
     * 省一半请求，也少一次被源站限流的机会。
     */
    private val memo = object : LinkedHashMap<String, Pair<Long, Any>>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Pair<Long, Any>>?): Boolean =
            size > 64
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> memoValue(key: String, ttlMs: Long = 20_000L, block: () -> T?): T? {
        val now = System.currentTimeMillis()
        synchronized(memo) {
            memo[key]?.let { (t, v) -> if (now - t < ttlMs) return v as T }
        }
        val v = block() ?: return null
        synchronized(memo) { memo[key] = now to v }
        return v
    }

    data class Candidate(
        val title: String,
        val artist: String,
        val album: String,
        val year: Int,
        val genre: String,
        val artworkUrl: String?,
        val source: String,
        val durationSec: Int,
        val score: Int
    )

    data class Lyrics(val plain: String?, val synced: String?)

    /**
     * 并行竞速搜索。
     *
     * 以前是"iTunes 跑完不够分再问 Deezer，再不够再问网易云…"，最坏串成四五次网络往返，
     * 单首就要十几秒。现在所有源同时发出去，谁先给出"歌名+歌手都对上"的高分结果就立刻用，
     * 4.5 秒还没等到更好的就用已收到里分最高的。慢源、挂掉的源都不再拖累整体。
     */
    suspend fun search(
        title: String,
        artist: String,
        album: String,
        durationSec: Long
    ): List<Candidate> {
        // 歌名是空的就没法打分，任何结果都会因为"包含空串"拿到高分，宁可不查
        if (title.isBlank()) return emptyList()
        // displayArtist 没有歌手时会兜底成「未知艺术家」，原样丢给音源等于让它们按这个假名字去搜，
        // 命中率直接归零。这里统一按"没有歌手"处理：既影响早退阈值，也影响真正发出去的查询词
        val ar = if (isUnknown(artist)) "" else artist.trim()
        // 同理：专辑名没信息时上游可能传「未知专辑」这种兜底值（displayAlbum 就会），
        // 原样丢给 lrclib 的 album_name 参数只会把结果过得更少，统一按"没有专辑"处理
        val al = if (isUnknown(album)) "" else album.trim()
        val ch = Channel<List<Candidate>>(Channel.UNLIMITED)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun fire(name: String, block: () -> List<Candidate>) {
            scope.launch {
                val r = try {
                    block()
                } catch (e: Exception) {
                    Log.w(TAG, "$name fail", e)
                    emptyList()
                }
                runCatching { ch.send(r) }
            }
        }

        fire("itunes") { fromItunes(title, ar, durationSec) }
        fire("deezer") { fromDeezer(title, ar, durationSec) }
        fire("netease") { fromNetEase(title, ar, durationSec) }
        fire("kugou") { fromKugou(title, ar, durationSec) }
        fire("musicbrainz") { fromMusicBrainz(title, ar, durationSec) }
        fire("lrclib") { fromLrcLib(title, ar, al, durationSec) }

        val acc = ArrayList<Candidate>()
        val deadline = System.currentTimeMillis() + TOTAL_BUDGET_MS
        // 歌手未知时最高只能拿「歌名全对 60 + 时长接近 16」= 76，用 86 的阈值就永远等不到早退，
        // 每首都白等满 4.5 秒——"补全慢"有一大半是这么来的
        val earlyOk = if (ar.isEmpty()) 76 else EARLY_OK
        var done = 0
        var bestScore = 0
        try {
            // 以前只按"分数够不够早退"和"总预算到没到"结束：一首根本没搜到的歌，
            // 六个源可能 0.4 秒就全回了空结果，剩下 4.1 秒就纯属干等——批量补全时
            // 几百首"搜不到"的歌每首白占 4.5 秒。现在数回收了几个源，全都回完就收工
            while (done < SEARCH_SOURCES) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                val got = withTimeoutOrNull(left) { ch.receiveCatching().getOrNull() } ?: break
                done++
                if (got.isEmpty()) continue
                acc += got
                val m = got.maxOfOrNull { it.score } ?: 0
                if (m > bestScore) bestScore = m
                if (bestScore >= earlyOk) break
            }
        } finally {
            // 独立作用域：这里 cancel 掉就不再等慢源，也不会拖住调用方
            scope.cancel()
            ch.close()
        }
        // 先按分排再去重：反过来时 distinctBy 保留的是"最先收到"的那条，
        // 同一首同名同歌手的现场版/原版并存时，先回的低分条目会把高分那条顶掉，
        // 于是时长、专辑、封面都被改成错版本
        return acc.sortedByDescending { it.score }
            .distinctBy { it.title + "|" + it.artist }
            .take(12)
    }

    /**
     * 并行竞速抓歌词。
     *
     * lrclib / 网易云 / 酷狗 三家同时问：谁先返回"带时间轴且不是占位文本"的就用谁；
     * 只拿到纯文本的先记着当兜底，继续等时间轴版本。总预算同样 4.5 秒。
     */
    suspend fun lyrics(
        title: String,
        artist: String,
        album: String,
        durationSec: Long,
        budgetMs: Long = TOTAL_BUDGET_MS
    ): Lyrics? {
        if (title.isBlank()) return null
        // 可空：抓不到也要回一个 null，好让下面知道"这个源已经答过了"
        val ch = Channel<Lyrics?>(Channel.UNLIMITED)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun fire(name: String, block: () -> Lyrics?) {
            scope.launch {
                val r = try {
                    block()
                } catch (e: Exception) {
                    Log.w(TAG, "$name lyrics fail", e)
                    null
                }
                runCatching { ch.send(r) }
            }
        }

        fire("lrclib") { lrcLib(title, artist, album, durationSec) }
        fire("netease") { lyricsNetEase(title, artist) }
        fire("kugou") { lyricsKugou(title, artist, durationSec) }

        var fallback: Lyrics? = null
        var done = 0
        val deadline = System.currentTimeMillis() + TOTAL_BUDGET_MS
        try {
            // 同 search：三家都回完了就结束。以前抓不到歌词时 null 根本不发进 channel，
            // 于是 receive 会一直等到 4.5 秒预算耗尽，纯文本兜底也要白等
            while (done < LYRIC_SOURCES) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                val res = withTimeoutOrNull(left) { ch.receiveCatching() } ?: break
                if (res.isClosed) break
                done++
                // 「纯音乐，请欣赏」这类占位文本带不带时间轴都不算歌词
                val c = res.getOrNull().dropPlaceholder() ?: continue
                if (!c.synced.isNullOrBlank()) return c
                if (fallback == null) fallback = c
            }
        } finally {
            scope.cancel()
            ch.close()
        }
        return fallback
    }

    private val PLACEHOLDER = listOf(
        "纯音乐，请欣赏", "纯音乐,请欣赏", "纯音乐", "请欣赏",
        "暂无歌词", "没有歌词", "无歌词", "instrumental", "lyrics not found"
    )

    private fun isPlaceholder(text: String): Boolean {
        val t = text.trim()
        // 正常歌词不会这么短；长文本里出现"纯音乐"四个字是歌名/内容，不能一刀切
        if (t.length > 60) return false
        return PLACEHOLDER.any { t.contains(it, ignoreCase = true) }
    }

    private fun Lyrics?.dropPlaceholder(): Lyrics? {
        val self = this ?: return null
        val plain = self.plain?.takeIf { !isPlaceholder(it) }
        var synced = self.synced
        if (!synced.isNullOrBlank()) {
            // 这里 Lyrics 指的是本类里的 Candidate/Lyrics 数据类，解析器要写全名
            val real = cc.fornow.music.data.Lyrics.parse(synced).map { it.text }.filter { !isPlaceholder(it) }
            if (real.isEmpty()) synced = null
        }
        if (plain == null && synced == null) return null
        return Lyrics(plain, synced)
    }

    /** 网易云：搜索歌曲 -> 取歌词。仅用于公开检索，不下载音频 */
    private fun lyricsNetEase(title: String, artist: String): Lyrics? {
        val kw = listOf(title, artist)
            .filter { it.isNotBlank() && !isUnknown(it) }
            .joinToString(" ")
        if (kw.isBlank()) return null
        val enc = URLEncoder.encode(kw, "UTF-8")
        val body = httpGet(
            "https://music.163.com/api/search/get?s=$enc&type=1&limit=8&offset=0",
            NET_EASE_UA, "https://music.163.com/"
        ) ?: return null
        val songs = JSONObject(body).optJSONObject("result")?.optJSONArray("songs") ?: return null
        val nt = norm(title)
        val na = if (artist.isNotBlank() && !isUnknown(artist)) norm(artist) else ""
        var bestId = ""
        var bestScore = -1
        for (i in 0 until songs.length()) {
            val o = songs.optJSONObject(i) ?: continue
            val name = norm(o.optString("name"))
            if (name.isEmpty()) continue
            var sc = when {
                name == nt -> 60
                name.contains(nt) || nt.contains(name) -> 32
                else -> 0
            }
            if (sc == 0) continue
            val art = o.optJSONArray("artists")
            var singer = ""
            if (art != null && art.length() > 0) {
                singer = art.optJSONObject(0)?.optString("name").orEmpty()
            }
            val ar = norm(singer)
            if (na.isNotEmpty() && ar.isNotEmpty()) {
                if (ar == na) sc += 40
                else if (ar.contains(na) || na.contains(ar)) sc += 22
                // 歌手完全不搭：只扣 20 分时，歌名满分 60 的「同名不同歌手」还剩 40，
                // 正好压在 40 分门槛上不落选，于是把别人的歌词写进这首（张冠李戴）。
                // 扣到连歌名满分都过不了门槛，宁可这首没词，也不给别人的词
                else sc -= 36
            }
            if (sc > bestScore) {
                bestScore = sc
                bestId = o.optString("id")
            }
        }
        if (bestId.isBlank() || bestScore < 40) return null
        val lrcBody = httpGet(
            "https://music.163.com/api/song/lyric?id=$bestId&lv=1&kv=1&tv=-1",
            NET_EASE_UA, "https://music.163.com/"
        ) ?: return null
        val lrc = JSONObject(lrcBody).optJSONObject("lrc")?.optString("lyric").orEmpty()
        if (lrc.isBlank()) return null
        // 版权/无歌词时接口会返回纯提示文本，直接丢掉，别当成歌词塞进库里
        if (!lrc.contains("[")) {
            val plain = lrc.trim()
            // 「纯音乐，请欣赏」「暂无歌词」这类占位提示存进去会变成一条假歌词
            val placeholder = plain.length < 40 && listOf("纯音乐", "暂无", "没有歌词", "无歌词", "instrumental")
                .any { plain.contains(it, ignoreCase = true) }
            return if (plain.isBlank() || placeholder) null else Lyrics(plain = plain, synced = null)
        }
        return Lyrics(plain = stripLrc(lrc), synced = lrc)
    }

    private fun lrcLib(
        title: String, artist: String, album: String, durationSec: Long
    ): Lyrics? {
        return try {
            // 1) 歌名+歌手完全对上时用 /api/get，命中率与准确度都更高
            exactLyrics(title, artist, album, durationSec)?.let { o ->
                val p = o.optString("plainLyrics").ifBlank { null }
                val s = o.optString("syncedLyrics").ifBlank { null }
                if (p != null || s != null) return Lyrics(p, s)
            }
            // 2) 退回模糊搜索，但要求歌名相似、歌手对得上
            val kw = listOf(title, artist).filter { it.isNotBlank() && !isUnknown(it) }.joinToString(" ")
            if (kw.isBlank()) return null
            val q = URLEncoder.encode(kw, "UTF-8")
            val body = httpGet("https://lrclib.net/api/search?q=$q") ?: return null
            val arr = JSONArray(body)
            val nt = norm(title)
            val na = if (artist.isNotBlank() && !isUnknown(artist)) norm(artist) else ""
            var best: JSONObject? = null
            var bestScore = -1
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = norm(o.optString("trackName"))
                if (name.isEmpty()) continue
                var s = when {
                    name == nt -> 60
                    name.contains(nt) || nt.contains(name) -> 30
                    else -> 0
                }
                if (s == 0) continue
                if (na.isNotEmpty()) {
                    val oa = norm(o.optString("artistName"))
                    if (oa == na) s += 40
                    else if (oa.contains(na) || na.contains(oa)) s += 20
                    // 同理：只扣 15 分时同名不同歌手仍有 45 分，轻松越过 20 分门槛
                    else s -= 45
                }
                // 同名同歌手的多个版本（同专辑的正版 vs 精选集里的现场版）只能靠专辑分：
                // 专辑对得上就加一档，同一张就不加不减，免得扣分把本来够格的词挤掉
                val bonus = albumBonus(album, o.optString("albumName"))
                if (bonus > 0) s += bonus
                if (s > bestScore) {
                    bestScore = s
                    best = o
                }
            }
            val hit = best ?: return null
            if (bestScore < 20) return null
            val plain = hit.optString("plainLyrics").ifBlank { null }
            val synced = hit.optString("syncedLyrics").ifBlank { null }
            return if (plain == null && synced == null) null else Lyrics(plain, synced)
        } catch (e: Exception) {
            Log.w(TAG, "lyrics fail", e)
            null
        }
    }

    /** lrclib 的精确接口：企划一致才返回，返回 null 就交给模糊搜索 */
    private fun exactLyrics(title: String, artist: String, album: String, durationSec: Long): JSONObject? {
        if (title.isBlank()) return null
        if (artist.isBlank() || isUnknown(artist)) return null
        val sb = StringBuilder("https://lrclib.net/api/get?")
        sb.append("track_name=").append(URLEncoder.encode(title, "UTF-8"))
        sb.append("&artist_name=").append(URLEncoder.encode(artist, "UTF-8"))
        if (album.isNotBlank() && !isUnknown(album)) {
            sb.append("&album_name=").append(URLEncoder.encode(album, "UTF-8"))
        }
        if (durationSec > 0) sb.append("&duration=").append(durationSec)
        val body = httpGet(sb.toString()) ?: return null
        return runCatching { JSONObject(body) }.getOrNull()
    }

    suspend fun download(url: String, dest: File): Boolean = withContext(Dispatchers.IO) {
        try {
            val bytes = httpGetBytes(url) ?: return@withContext false
            if (bytes.size < 512) return@withContext false
            // CDN 出错时会返回一段 HTML/JSON（200 也可能是错误页），
            // 以前直接存成 .jpg，Coil 解不开就永远显示默认封面，还把这条记录标成"已补全"
            if (!looksLikeImage(bytes)) {
                Log.w(TAG, "not an image: $url")
                return@withContext false
            }
            dest.parentFile?.mkdirs()
            FileOutputStream(dest).use { it.write(bytes) }
            true
        } catch (e: Exception) {
            Log.w(TAG, "download fail $url", e)
            false
        }
    }

    /** 按文件头认图：JPEG / PNG / WEBP / GIF / BMP */
    private fun looksLikeImage(b: ByteArray): Boolean {
        if (b.size < 12) return false
        val jpeg = b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
        val png = b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() &&
            b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()
        val riff = b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte()
        val gif = b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte()
        val bmp = b[0] == 'B'.code.toByte() && b[1] == 'M'.code.toByte()
        return jpeg || png || riff || gif || bmp
    }

    // ---------- iTunes ----------

    private fun fromItunes(title: String, artist: String, durationSec: Long): List<Candidate> {
        val q = buildString {
            append(title)
            if (artist.isNotBlank() && !isUnknown(artist)) append(' ').append(artist)
        }.trim()
        if (q.isBlank()) return emptyList()
        val term = URLEncoder.encode(q, "UTF-8")
        // 两个区同时问：以前是"CN 分数不够才再查 US"，串行两次往返。
        // 弱网下 CN 那次要拖到 connect+read 的超时才轮到 US，而外层 4.5 秒预算早结束了，
        // 于是英文歌常常表现为"iTunes 这条线路一点结果都没有"。现在 US 另开一条线程同时发，
        // CN 先回就先有结果，US 回得慢也不挡任何人；最多陪等 2 秒，不占满预算
        val result = java.util.concurrent.ConcurrentLinkedQueue<Candidate>()
        fun query(country: String) {
            val body = httpGet("https://itunes.apple.com/search?term=$term&entity=song&limit=15&country=$country")
                ?: return
            val arr = JSONObject(body).optJSONArray("results") ?: return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val t = o.optString("trackName")
                if (t.isBlank()) continue
                val a = o.optString("artistName")
                val al = o.optString("collectionName")
                val art = o.optString("artworkUrl100")
                    .replace("100x100bb", "600x600bb")
                    .ifBlank { null }
                val year = o.optString("releaseDate").take(4).toIntOrNull() ?: 0
                val genre = o.optString("primaryGenreName")
                val dur = (o.optLong("trackTimeMillis") / 1000).toInt()
                result.add(
                    Candidate(
                        title = t,
                        artist = a,
                        album = al,
                        year = year,
                        genre = genre,
                        artworkUrl = art,
                        source = "iTunes",
                        durationSec = dur,
                        score = score(title, artist, durationSec, t, a, dur)
                    )
                )
            }
        }
        val us = Thread { query("US") }.apply {
            isDaemon = true
            name = "itunes-us"
            start()
        }
        try {
            query("CN")
        } finally {
            // 不等满：拿不到就之后不用这块数据了，线程自己是 daemon，跑完即退
            runCatching { us.join(2_000L) }
        }
        return result.toList().distinctBy { it.title + "|" + it.artist }
    }

    // ---------- 网易云公开检索（华语曲库全，封面/专辑/时长都能带出来） ----------

    private fun fromNetEase(title: String, artist: String, durationSec: Long): List<Candidate> {
        val q = buildString {
            append(title)
            if (artist.isNotBlank() && !isUnknown(artist)) append(' ').append(artist)
        }.trim()
        if (q.isBlank()) return emptyList()
        val body = httpGet(
            "https://music.163.com/api/search/get?s=${urlEnc(q)}&type=1&limit=15&offset=0",
            NET_EASE_UA, "https://music.163.com/"
        ) ?: return emptyList()
        val songs = JSONObject(body).optJSONObject("result")?.optJSONArray("songs")
            ?: return emptyList()
        val result = ArrayList<Candidate>()
        for (i in 0 until songs.length()) {
            val o = songs.optJSONObject(i) ?: continue
            val t = o.optString("name")
            if (t.isBlank()) continue
            val artists = o.optJSONArray("artists")
            val a = if (artists != null && artists.length() > 0)
                artists.optJSONObject(0)?.optString("name").orEmpty() else ""
            val albumObj = o.optJSONObject("album")
            val al = albumObj?.optString("name").orEmpty()
            // picUrl 支持 ?param=宽y高 直接要高清图
            val art = albumObj?.optString("picUrl").orEmpty()
                .ifBlank { null }
                ?.let { if (it.contains('?')) it else "$it?param=600y600" }
            val dur = (o.optLong("duration") / 1000).toInt()
            result.add(
                Candidate(
                    title = t,
                    artist = a,
                    album = al,
                    year = 0,
                    genre = "",
                    artworkUrl = art,
                    source = "网易云",
                    durationSec = dur,
                    score = score(title, artist, durationSec, t, a, dur)
                )
            )
        }
        return result.distinctBy { it.title + "|" + it.artist }
    }

    // ---------- Deezer（免费、无需 Key，封面给到 1000x1000） ----------

    private fun fromDeezer(title: String, artist: String, durationSec: Long): List<Candidate> {
        val q = buildString {
            append(title)
            if (artist.isNotBlank() && !isUnknown(artist)) append(' ').append(artist)
        }.trim()
        if (q.isBlank()) return emptyList()
        val body = httpGet("https://api.deezer.com/search?q=${urlEnc(q)}&limit=15")
            ?: return emptyList()
        val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
        val result = ArrayList<Candidate>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.optString("title")
            if (t.isBlank()) continue
            val a = o.optJSONObject("artist")?.optString("name").orEmpty()
            val albumObj = o.optJSONObject("album")
            val al = albumObj?.optString("title").orEmpty()
            val art = albumObj?.optString("cover_xl")
                ?.ifBlank { albumObj.optString("cover_big") }
                ?.ifBlank { null }
            val dur = o.optInt("duration", 0)
            result.add(
                Candidate(
                    title = t,
                    artist = a,
                    album = al,
                    year = 0,
                    genre = "",
                    artworkUrl = art,
                    source = "Deezer",
                    durationSec = dur,
                    score = score(title, artist, durationSec, t, a, dur)
                )
            )
        }
        return result.distinctBy { it.title + "|" + it.artist }
    }

    // ---------- MusicBrainz ----------

    private fun fromMusicBrainz(title: String, artist: String, durationSec: Long): List<Candidate> {
        // 歌名里带引号/反斜杠会把 Lucene 查询语法搞崩，直接 400
        fun esc(raw: String): String = raw.replace("\\", "\\\\").replace("\"", "\\\"")
        var q = "recording:\"" + esc(title) + "\""
        if (artist.isNotBlank() && !isUnknown(artist)) q += " AND artist:\"" + esc(artist) + "\""
        val url = "https://musicbrainz.org/ws/2/recording?query=" +
            URLEncoder.encode(q, "UTF-8") + "&fmt=json&limit=8"
        val body = httpGet(url, MB_UA) ?: return emptyList()
        val root = JSONObject(body)
        val arr = root.optJSONArray("recordings") ?: return emptyList()
        val result = ArrayList<Candidate>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.optString("title")
            val credits = o.optJSONArray("artist-credit")
            val a = if (credits != null && credits.length() > 0)
                credits.optJSONObject(0)?.optString("name").orEmpty() else ""
            val releases = o.optJSONArray("releases")
            var album = ""
            var year = 0
            var art: String? = null
            if (releases != null && releases.length() > 0) {
                val rel = releases.optJSONObject(0)
                album = rel?.optString("title").orEmpty()
                year = rel?.optString("date").orEmpty().take(4).toIntOrNull() ?: 0
                val relId = rel?.optString("id").orEmpty()
                if (relId.isNotBlank()) {
                    art = "https://coverartarchive.org/release/$relId/front-500"
                }
            }
            val dur = ((o.optLong("length")) / 1000).toInt()
            result.add(
                Candidate(
                    title = t,
                    artist = a,
                    album = album,
                    year = year,
                    genre = "",
                    artworkUrl = art,
                    source = "MusicBrainz",
                    durationSec = dur,
                    score = score(title, artist, durationSec, t, a, dur)
                )
            )
        }
        return result
    }

    // ---------- 酷狗（华语覆盖最好，歌词直接给官方推荐 lrc） ----------

    private data class KgSong(
        val name: String,
        val singer: String,
        val album: String,
        val hash: String,
        val durSec: Int
    )

    private fun kugouSearch(title: String, artist: String): List<KgSong> =
        memoValue("kg|$title|$artist") { kugouSearch0(title, artist) } ?: emptyList()

    private fun kugouSearch0(title: String, artist: String): List<KgSong> {
        val q = listOf(title, artist)
            .filter { it.isNotBlank() && !isUnknown(it) }
            .joinToString(" ")
            .trim()
        if (q.isBlank()) return emptyList()
        val body = httpGet(
            "https://songsearch.kugou.com/song_search_v2?keyword=${urlEnc(q)}" +
                "&page=1&pagesize=8&platform=WebFilter&userid=-1&clientver=2000",
            WEB_UA, "https://www.kugou.com/"
        ) ?: return emptyList()
        val lists = runCatching { JSONObject(body).optJSONObject("data")?.optJSONArray("lists") }
            .getOrNull() ?: return emptyList()
        val out = ArrayList<KgSong>()
        for (i in 0 until lists.length()) {
            val o = lists.optJSONObject(i) ?: continue
            val name = o.optString("SongName")
            if (name.isBlank()) continue
            val hash = o.optString("FileHash").ifBlank { o.optString("HQFileHash") }
            if (hash.isBlank()) continue
            out.add(
                KgSong(
                    name = name,
                    singer = o.optString("SingerName"),
                    album = o.optString("AlbumName"),
                    hash = hash,
                    durSec = o.optInt("Duration", 0)
                )
            )
        }
        return out
    }

    private fun fromKugou(title: String, artist: String, durationSec: Long): List<Candidate> =
        kugouSearch(title, artist).map { k ->
            Candidate(
                title = k.name,
                artist = k.singer,
                album = k.album,
                year = 0,
                genre = "",
                // 搜索接口没有稳定的封面字段，封面交给其它源
                artworkUrl = null,
                source = "酷狗",
                durationSec = k.durSec,
                score = score(title, artist, durationSec, k.name, k.singer, k.durSec)
            )
        }.distinctBy { it.title + "|" + it.artist }

    private fun lyricsKugou(title: String, artist: String, durationSec: Long): Lyrics? {
        val songs = kugouSearch(title, artist)
        if (songs.isEmpty()) return null
        // 用同一套打分挑最像的那首，别把翻唱/live 版的词贴到原唱上。
        // 分数随手记在 Pair 里：以前 maxByOrNull 挑完又对 best 打一遍分，
        // 每个候选要被算两次（一次挑、一次复核）
        val scored = songs.map { k ->
            k to score(title, artist, durationSec, k.name, k.singer, k.durSec)
        }
        val (best, bestScore) = scored.maxByOrNull { it.second } ?: return null
        if (bestScore < 45) return null
        val kw = urlEnc(best.name + " - " + best.singer)
        val kbody = httpGet(
            "https://krcs.kugou.com/search?ver=1&man=yes&client=mobi&keyword=$kw" +
                "&duration=${best.durSec * 1000}&hash=${best.hash}",
            WEB_UA, "https://www.kugou.com/"
        ) ?: return null
        val cand = runCatching { JSONObject(kbody).optJSONArray("candidates")?.optJSONObject(0) }
            .getOrNull() ?: return null
        val id = cand.optString("id")
        val key = cand.optString("accesskey")
        if (id.isBlank() || key.isBlank()) return null
        val dl = httpGet(
            "https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=lrc&charset=utf8",
            WEB_UA
        ) ?: return null
        val b64 = runCatching { JSONObject(dl).optString("content") }.getOrNull()
        if (b64.isNullOrBlank()) return null
        val text = runCatching {
            String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull() ?: return null
        // 没有时间轴的不算 synced，宁可让别的源给
        if (!text.contains("[")) return null
        return Lyrics(plain = stripLrc(text), synced = text)
    }

    // ---------- LRCLIB 当元数据源（歌名/歌手/专辑/时长都有） ----------

    private fun fromLrcLib(
        title: String,
        artist: String,
        album: String,
        durationSec: Long
    ): List<Candidate> {
        val q = listOf(title, artist)
            .filter { it.isNotBlank() && !isUnknown(it) }
            .joinToString(" ")
        if (q.isBlank()) return emptyList()
        // 专辑以前是收着没用（只是签名里挂着），同名同歌手的多个版本只能靠时长区分。
        // 库里已经有专辑名时就把它当决胜项：同分条目优先选专辑对得上的那条
        val memoKey = "lrs|$q|" + (if (isUnknown(album)) "" else album.trim())
        return memoValue(memoKey) {
            lrcLibSearch(q, title, artist, album, durationSec)
        } ?: emptyList()
    }

    /** 目标专辑与源专辑的吻合度：对得上加分，明显不是同一张才扣分 */
    private fun albumBonus(album: String, candidateAlbum: String): Int {
        if (album.isBlank() || isUnknown(album)) return 0
        val na = norm(candidateAlbum)
        if (na.isEmpty()) return 0
        val qa = norm(album)
        if (qa.isEmpty()) return 0
        return when {
            na == qa -> 8
            na.contains(qa) || qa.contains(na) -> 4
            else -> -6
        }
    }

    private fun lrcLibSearch(
        q: String,
        title: String,
        artist: String,
        album: String,
        durationSec: Long
    ): List<Candidate> {
        val body = httpGet("https://lrclib.net/api/search?q=${urlEnc(q)}") ?: return emptyList()
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Candidate>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.optString("trackName")
            if (t.isBlank()) continue
            val a = o.optString("artistName")
            val al = o.optString("albumName")
            // 这个接口的 duration 是秒，可能带小数
            val dur = o.optDouble("duration", 0.0).toInt()
            out.add(
                Candidate(
                    title = t,
                    artist = a,
                    album = al,
                    year = 0,
                    genre = "",
                    artworkUrl = null,
                    source = "LRCLIB",
                    durationSec = dur,
                    score = score(title, artist, durationSec, t, a, dur) + albumBonus(album, al)
                )
            )
        }
        return out.distinctBy { it.title + "|" + it.artist }
    }

    // ---------- helpers ----------

    private fun score(
        qTitle: String,
        qArtist: String,
        qDuration: Long,
        title: String,
        artist: String,
        duration: Int
    ): Int {
        var s = 0
        val nq = norm(qTitle)
        val nt = norm(title)
        // 源没给歌名（或剥完括号变成空串）时，下面的 contains 会变成 "xx".contains("") == true，
        // 白送 36 分，加上歌手 26 + 时长 16 就过了 45 分线——错的信息就是这么补进来的
        if (nt.isEmpty()) return 0
        if (nt == nq) s += 60
        else if (nt.contains(nq) || nq.contains(nt)) s += 36

        if (qArtist.isNotBlank() && !isUnknown(qArtist)) {
            val nqa = norm(qArtist)
            val na = norm(artist)
            when {
                na.isEmpty() -> {}          // 源没给歌手：只靠歌名+时长判断，不奖不罚
                na == nqa -> s += 26
                na.contains(nqa) || nqa.contains(na) -> s += 14
                // 歌手完全不搭：以前这里不扣分，同名不同歌手的条目能拿 60+时长分
                // 直接越过 45 分线，于是把别人的专辑/封面/年份补到这首上，
                // 「信息补错了」多半就是这么来的。这里扣到连歌名满分都过不了线
                else -> s -= 38
            }
        }

        if (qDuration > 0 && duration > 0) {
            val d = abs(duration - qDuration.toInt())
            // 时长差以前只是"不加分"，差 3 分钟也只给 0 分：同名不同版本（现场版/加长版）
            // 或干脆是另一首同名歌，靠歌名+歌手就能拿 86 分压过一切，把别人的专辑、
            // 年份、封面补到这首歌上。差到一分钟以上已经基本不是同一版，必须扣分
            s += when {
                d <= 2 -> 16
                d <= 6 -> 8
                d <= 15 -> 2
                d <= 40 -> 0
                d <= 90 -> -12
                else -> -30
            }
        }
        return s
    }

    private fun norm(s: String): String {
        // 必须显式 Locale.ROOT：默认 Locale 下（例如土耳其语）"I".lowercase() 会变成 "ı"，
        // 同一首歌的歌名在两边算出不同的规范形，匹配直接失效
        return s.lowercase(Locale.ROOT)
            .replace(Regex("[（(\\[【].*?[）)\\]】]"), "")
            .replace(Regex("[\\s\\-_.,;:!?·'\"~|/\\\\+&]"), "")
    }

    private fun urlEnc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun httpGet(url: String, ua: String = UA, referer: String? = null): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 9000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", ua)
                setRequestProperty("Accept", "application/json")
                if (referer != null) setRequestProperty("Referer", referer)
            }
            if (conn.responseCode in 200..299) {
                // 和 httpGetBytes 一样带上限：查询接口正常只回几十 KB，
                // 撞上站点改版/风控页会吐几百 KB HTML，readText() 会整段吃进内存
                val max = 4L * 1024 * 1024
                val declared = conn.contentLengthLong
                if (declared > max) {
                    Log.w(TAG, "too large $declared $url")
                    null
                } else {
                    conn.inputStream.bufferedReader().use { r ->
                        val sb = StringBuilder(8 * 1024)
                        val buf = CharArray(8 * 1024)
                        var total = 0L
                        while (true) {
                            val n = r.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > max) {
                                Log.w(TAG, "too large while reading $url")
                                return null
                            }
                            sb.append(buf, 0, n)
                        }
                        sb.toString()
                    }
                }
            } else {
                Log.w(TAG, "http ${conn.responseCode} $url")
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "http fail $url", e)
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun httpGetBytes(url: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 20000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
            }
            if (conn.responseCode !in 200..299) return null
            // 读多少写多少，超过上限立刻放弃：CDN 出错时可能返回超大对象，
            // readBytes() 无上限直接吃内存，弱机型上就是一次 OOM 闪退
            val max = 16L * 1024 * 1024
            val declared = conn.contentLengthLong
            if (declared > max) {
                Log.w(TAG, "too large $declared $url")
                return null
            }
            val out = ByteArrayOutputStream()
            conn.inputStream.use { ins ->
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > max) {
                        Log.w(TAG, "too large while reading $url")
                        return null
                    }
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } catch (e: Exception) {
            Log.w(TAG, "bytes fail $url", e)
            null
        } finally {
            conn?.disconnect()
        }
    }
}
