package cc.fornow.music.data

import cc.fornow.music.util.isUnknown
import org.json.JSONObject
import java.util.Locale

/**
 * 联网补全或手动编辑得到的信息。不修改原文件，只保存在应用内。
 */
data class MetaOverride(
    var title: String? = null,
    var artist: String? = null,
    var album: String? = null,
    var year: Int = 0,
    var genre: String? = null,
    var coverPath: String? = null,
    var lyrics: String? = null,
    var source: String? = null,
    /** 歌词时间轴校准：正数 = 歌词提前（显示得更早），单位毫秒 */
    var lyrOffsetMs: Int = 0
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        title?.let { o.put("title", it) }
        artist?.let { o.put("artist", it) }
        album?.let { o.put("album", it) }
        genre?.let { o.put("genre", it) }
        coverPath?.let { o.put("cover", it) }
        lyrics?.let { o.put("lyrics", it) }
        source?.let { o.put("source", it) }
        if (year > 0) o.put("year", year)
        if (lyrOffsetMs != 0) o.put("lyrOffset", lyrOffsetMs)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): MetaOverride = MetaOverride(
            title = if (o.has("title")) o.optString("title").ifBlank { null } else null,
            artist = if (o.has("artist")) o.optString("artist").ifBlank { null } else null,
            album = if (o.has("album")) o.optString("album").ifBlank { null } else null,
            genre = if (o.has("genre")) o.optString("genre").ifBlank { null } else null,
            coverPath = if (o.has("cover")) o.optString("cover").ifBlank { null } else null,
            lyrics = if (o.has("lyrics")) o.optString("lyrics").ifBlank { null } else null,
            source = if (o.has("source")) o.optString("source").ifBlank { null } else null,
            year = o.optInt("year", 0),
            lyrOffsetMs = o.optInt("lyrOffset", 0)
        )
    }
}

data class Track(
    val id: Long,
    val uri: String,
    val path: String,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val year: Int,
    val trackNo: Int,
    val duration: Long,
    val size: Long,
    val dateAdded: Long,
    val mime: String
) {
    @Volatile
    var meta: MetaOverride? = null

    /** 扫描时探到的同名 .lrc 路径（同目录或 lyrics/ 子目录），没有就是 null */
    @Volatile
    var lrcPath: String? = null

    /**
     * 真正拿来显示/解析的歌词原文：联网抓到的优先，其次本地 .lrc。
     * 以前只有 meta.lyrics 一个来源，本地带歌词文件的歌也显示"暂无歌词"。
     */
    val lyricsRaw: String?
        get() = meta?.lyrics?.takeIf { it.isNotBlank() } ?: LocalLrc.rawFor(lrcPath)

    val folder: String
        get() {
            val i = path.lastIndexOf('/')
            return if (i > 0) path.substring(0, i) else path
        }

    val fileName: String get() = path.substringAfterLast('/')

    // 必须带 Locale.ROOT：无参 lowercase() 跟系统 Locale 走，土耳其语环境里 "I" 会变成 "ı"，
    // 带大写 I 的扩展名（如 .MIDI）就判断不出来
    val ext: String get() = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)

    val displayTitle: String
        get() = meta?.title?.takeIf { it.isNotBlank() }
            ?: title.takeIf { !isUnknown(it) }
            ?: fileName.substringBeforeLast('.')

    val displayArtist: String
        get() = meta?.artist?.takeIf { it.isNotBlank() }
            ?: artist.takeIf { !isUnknown(it) }
            ?: "未知艺术家"

    val displayAlbum: String
        get() = meta?.album?.takeIf { it.isNotBlank() }
            ?: album.takeIf { !isUnknown(it) }
            ?: "未知专辑"

    val displayYear: Int get() = meta?.year?.takeIf { it > 0 } ?: year
    val displayGenre: String get() = meta?.genre.orEmpty()

    val hasCover: Boolean
        get() = meta?.coverPath?.isNotBlank() == true || albumId > 0

    /** 已经联网补全过 */
    val enriched: Boolean get() = meta != null

    /**
     * 搜索用的全小写搜索串（歌名 + 歌手 + 专辑 + 文件名）。
     *
     * 以前每敲一个字都对几千首各做 4 次 ignoreCase regionMatches，逐字符 toLowerCase，
     * 一次搜索几十毫秒全压在主线程。这里按 meta 快照算一次小写串，之后 contains 直接比。
     * 补全/手改会把 meta 换成新对象，用引用比较就能自动失效。
     */
    private var searchKeyCache: String? = null
    private var searchKeyStamp: MetaOverride? = null

    val searchKey: String
        get() {
            val m = meta
            val hit = searchKeyCache
            if (hit != null && searchKeyStamp === m) return hit
            // 歌手/专辑要比"原始值"：displayArtist/displayAlbum 没信息时会兜底成
            // 「未知艺术家」「未知专辑」，拿它们比的话搜"未知"会把大半个库都命中
            val k = (displayTitle + '\u0000' + (m?.artist?.takeIf { it.isNotBlank() } ?: artist) +
                '\u0000' + (m?.album?.takeIf { it.isNotBlank() } ?: album) +
                '\u0000' + fileName).lowercase(Locale.ROOT)
            searchKeyCache = k
            searchKeyStamp = m
            return k
        }
}

data class FolderEntry(
    val path: String,
    val name: String,
    val total: Int,
    val included: Int,
    val selected: Boolean
)
