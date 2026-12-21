package cc.fornow.music.data

import android.util.Log
import cc.fornow.music.util.isUnknown
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

/**
 * 联网补全歌曲信息：
 * - iTunes Search API：歌名、艺术家、专辑、年份、曲风、600x600 封面（免费、无需 Key）
 * - MusicBrainz + Cover Art Archive：iTunes 没结果时兜底
 * - lrclib.net：歌词（含时间轴），免费、无需 Key
 */
object MetaFetcher {

    private const val TAG = "MetaFetcher"
    private const val UA = "XiaoYuMusic/0.0.5 (Android)"
    /** MusicBrainz 要求 UA 里带联系方式，否则容易被 403，兜底就形同虚设 */
    private const val MB_UA = "XiaoYuMusic/0.0.5 (contact: fornow330@users.noreply.github.com)"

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

    @Suppress("UNUSED_PARAMETER")
    suspend fun search(
        title: String,
        artist: String,
        album: String,
        durationSec: Long
    ): List<Candidate> = withContext(Dispatchers.IO) {
        // 歌名是空的就没法打分，任何结果都会因为"包含空串"拿到高分，宁可不查
        if (title.isBlank()) return@withContext emptyList()
        val out = ArrayList<Candidate>()
        try {
            out += fromItunes(title, artist, durationSec)
        } catch (e: Exception) {
            Log.w(TAG, "itunes fail", e)
        }
        // iTunes 只给了低分结果（常见于中文标题的英文歌）时，也别放弃 MusicBrainz 兜底
        if ((out.maxOfOrNull { it.score } ?: 0) < 45) {
            try {
                out += fromMusicBrainz(title, artist, durationSec)
            } catch (e: Exception) {
                Log.w(TAG, "musicbrainz fail", e)
            }
        }
        out.distinctBy { it.title + "|" + it.artist }
            .sortedByDescending { it.score }
            .take(10)
    }

    suspend fun lyrics(
        title: String,
        artist: String,
        album: String,
        durationSec: Long
    ): Lyrics? = withContext(Dispatchers.IO) {
        try {
            // 1) 歌名+歌手完全对上时用 /api/get，命中率与准确度都更高
            exactLyrics(title, artist, album, durationSec)?.let { o ->
                val p = o.optString("plainLyrics").ifBlank { null }
                val s = o.optString("syncedLyrics").ifBlank { null }
                if (p != null || s != null) return@withContext Lyrics(p, s)
            }
            // 2) 退回模糊搜索，但要求歌名相似、歌手对得上
            val kw = listOf(title, artist).filter { it.isNotBlank() && !isUnknown(it) }.joinToString(" ")
            if (kw.isBlank()) return@withContext null
            val q = URLEncoder.encode(kw, "UTF-8")
            val body = httpGet("https://lrclib.net/api/search?q=$q") ?: return@withContext null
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
                    else s -= 15
                }
                if (s > bestScore) {
                    bestScore = s
                    best = o
                }
            }
            val hit = best ?: return@withContext null
            if (bestScore < 20) return@withContext null
            val plain = hit.optString("plainLyrics").ifBlank { null }
            val synced = hit.optString("syncedLyrics").ifBlank { null }
            if (plain == null && synced == null) null else Lyrics(plain, synced)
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
            dest.parentFile?.mkdirs()
            FileOutputStream(dest).use { it.write(bytes) }
            true
        } catch (e: Exception) {
            Log.w(TAG, "download fail $url", e)
            false
        }
    }

    // ---------- iTunes ----------

    private fun fromItunes(title: String, artist: String, durationSec: Long): List<Candidate> {
        val q = buildString {
            append(title)
            if (artist.isNotBlank() && !isUnknown(artist)) append(' ').append(artist)
        }.trim()
        if (q.isBlank()) return emptyList()
        val term = URLEncoder.encode(q, "UTF-8")
        val result = ArrayList<Candidate>()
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
        query("CN")
        // 中文库没有高分命中（比如英文歌）时，再查一次美区，别因为 CN 有低分结果就错过正确条目
        if ((result.maxOfOrNull { it.score } ?: 0) < 60) query("US")
        return result.distinctBy { it.title + "|" + it.artist }
    }

    // ---------- MusicBrainz ----------

    private fun fromMusicBrainz(title: String, artist: String, durationSec: Long): List<Candidate> {
        var q = "recording:\"$title\""
        if (artist.isNotBlank() && !isUnknown(artist)) q += " AND artist:\"$artist\""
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
        if (nt == nq) s += 60
        else if (nt.contains(nq) || nq.contains(nt)) s += 36

        if (qArtist.isNotBlank() && !isUnknown(qArtist)) {
            val nqa = norm(qArtist)
            val na = norm(artist)
            if (na == nqa) s += 26
            else if (na.contains(nqa) || nqa.contains(na)) s += 14
        }

        if (qDuration > 0 && duration > 0) {
            val d = abs(duration - qDuration.toInt())
            s += when {
                d <= 2 -> 16
                d <= 6 -> 8
                d <= 15 -> 2
                else -> 0
            }
        }
        return s
    }

    private fun norm(s: String): String {
        return s.lowercase()
            .replace(Regex("[（(\\[【].*?[）)\\]】]"), "")
            .replace(Regex("[\\s\\-_.,;:!?·'\"~|/\\\\+&]"), "")
    }

    private fun httpGet(url: String, ua: String = UA): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 12000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", ua)
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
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
            if (conn.responseCode in 200..299) conn.inputStream.readBytes() else null
        } catch (e: Exception) {
            Log.w(TAG, "bytes fail $url", e)
            null
        } finally {
            conn?.disconnect()
        }
    }
}
