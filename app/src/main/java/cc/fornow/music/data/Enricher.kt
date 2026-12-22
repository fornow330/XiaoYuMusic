package cc.fornow.music.data

import android.content.Context
import android.util.Log
import cc.fornow.music.util.md5
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 把候选信息落到本地：下载封面到应用私有目录，歌词一并抓取。
 */
object Enricher {
    private const val TAG = "Enricher"

    /** 自动挑一个最像的，分数不够就换更干净的歌名再试一轮 */
    suspend fun autoEnrich(ctx: Context, track: Track, minScore: Int = 45): Boolean {
        // 用户自己填过/选过的别被网络结果盖掉
        if (track.meta?.source == "手动") return false
        val dur = track.duration / 1000
        val title = track.displayTitle
        val artist = track.displayArtist

        fun pick(list: List<MetaFetcher.Candidate>, need: Int): MetaFetcher.Candidate? =
            list.maxByOrNull { it.score }?.takeIf { it.score >= need }

        var best = pick(MetaFetcher.search(title, artist, track.displayAlbum, dur), minScore)

        // 文件名里常带 [320k]、(Live)、feat.xxx 之类噪声，去掉再查一次
        if (best == null) {
            val clean = cleanTitle(title)
            if (clean.isNotBlank() && clean != title) {
                best = pick(MetaFetcher.search(clean, artist, "", dur), minScore - 10)
            }
        }
        // 标题本身就是「歌手 - 歌名」，或者歌手字段是未知，拆开再查一次
        if (best == null) {
            val parts = title.split(" - ", " – ", "-").map { it.trim() }.filter { it.isNotBlank() }
            if (parts.size >= 2) {
                best = pick(
                    MetaFetcher.search(parts.last(), parts.first(), "", dur),
                    minScore - 10
                )
            }
        }
        val b = best ?: return false
        return apply(ctx, track, b)
    }

    /** 去掉括号内的补充说明和后缀噪声，只留下最可能命中的歌名 */
    private fun cleanTitle(raw: String): String {
        var s = raw
        s = s.replace(Regex("""[（(\[【][^）)\]】]*[）)\]】]"""), " ")
        s = s.replace(Regex("""(?i)\b(feat\.?|ft\.|featuring|remix|live|cover|instrumental|remaster(ed)?)\b.*$"""), " ")
        return s.replace(Regex("""\s+"""), " ").trim()
    }

    /** 只补歌词，不动其它字段（播放页「联网获取歌词」用） */
    suspend fun fetchLyrics(track: Track): Boolean = withContext(Dispatchers.IO) {
        val l = MetaFetcher.lyrics(
            track.displayTitle, track.displayArtist, track.displayAlbum, track.duration / 1000
        ) ?: return@withContext false
        val text = l.synced?.ifBlank { null } ?: l.plain?.ifBlank { null } ?: return@withContext false
        val old = track.meta?.copy() ?: MetaOverride()
        // 换的是另一份歌词，时间轴跟上一份不一样，旧的校准偏移必须清零
        val o = old.copy(lyrics = text, lyrOffsetMs = 0)
        MetaStore.put(track.path, o)
        MetaStore.flush()
        track.meta = o
        true
    }

    suspend fun apply(ctx: Context, track: Track, c: MetaFetcher.Candidate): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val old = track.meta?.copy() ?: MetaOverride()
                val o = old.copy(
                    title = c.title.ifBlank { old.title },
                    artist = c.artist.ifBlank { old.artist },
                    album = c.album.ifBlank { old.album },
                    year = if (c.year > 0) c.year else old.year,
                    genre = c.genre.ifBlank { old.genre },
                    source = c.source
                )
                if (!c.artworkUrl.isNullOrBlank()) {
                    val dir = File(ctx.filesDir, "covers").apply { mkdirs() }
                    // 文件名带时间戳：Coil 按路径做磁盘缓存，同名覆盖会一直显示旧封面
                    val dest = File(dir, md5(track.path) + "_" + System.currentTimeMillis() + ".jpg")
                    if (MetaFetcher.download(c.artworkUrl, dest)) {
                        val oldPath = o.coverPath
                        o.coverPath = dest.absolutePath
                        if (!oldPath.isNullOrBlank() && oldPath != dest.absolutePath) {
                            runCatching { File(oldPath).delete() }
                        }
                    } else {
                        runCatching { dest.delete() }
                    }
                }
                // 换成了另一个歌名/歌手的候选，旧歌词就是对不上的，清掉重抓
                val changedSong = (c.title.isNotBlank() && c.title != old.title) ||
                    (c.artist.isNotBlank() && c.artist != old.artist)
                val backupLyrics = old.lyrics
                val backupOffset = old.lyrOffsetMs
                if (changedSong) o.lyrics = null
                if (o.lyrics.isNullOrBlank()) {
                    val lyr = MetaFetcher.lyrics(c.title, c.artist, c.album, track.duration / 1000)
                    val text = lyr?.synced?.ifBlank { null } ?: lyr?.plain
                    if (!text.isNullOrBlank()) {
                        o.lyrics = text
                        // 新歌词的时间轴和旧的不同，旧的校准偏移必须清掉，否则整首对不上
                        o.lyrOffsetMs = 0
                    } else if (!backupLyrics.isNullOrBlank()) {
                        // 新候选没抓到歌词：宁可留着旧的那份能看的，也别补一次把歌词补没
                        o.lyrics = backupLyrics
                        o.lyrOffsetMs = backupOffset
                    }
                }
                MetaStore.put(track.path, o)
                track.meta = o
                true
            } catch (e: Exception) {
                Log.w(TAG, "apply fail", e)
                false
            }
        }
}
