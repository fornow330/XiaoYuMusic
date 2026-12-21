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

    /** 自动挑一个最像的，分数不够就放弃 */
    suspend fun autoEnrich(ctx: Context, track: Track, minScore: Int = 45): Boolean {
        // 用户自己填过/选过的别被网络结果盖掉
        if (track.meta?.source == "手动") return false
        val list = MetaFetcher.search(
            track.displayTitle, track.displayArtist, track.displayAlbum, track.duration / 1000
        )
        val best = list.firstOrNull { it.score >= minScore } ?: return false
        return apply(ctx, track, best)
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
                if (changedSong) o.lyrics = null
                if (o.lyrics.isNullOrBlank()) {
                    val lyr = MetaFetcher.lyrics(c.title, c.artist, c.album, track.duration / 1000)
                    val text = lyr?.synced?.ifBlank { null } ?: lyr?.plain
                    if (!text.isNullOrBlank()) o.lyrics = text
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
