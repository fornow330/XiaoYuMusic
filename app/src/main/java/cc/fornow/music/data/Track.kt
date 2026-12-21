package cc.fornow.music.data

import org.json.JSONObject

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

    val folder: String
        get() {
            val i = path.lastIndexOf('/')
            return if (i > 0) path.substring(0, i) else path
        }

    val fileName: String get() = path.substringAfterLast('/')

    val ext: String get() = fileName.substringAfterLast('.', "").lowercase()

    val displayTitle: String
        get() = meta?.title?.takeIf { it.isNotBlank() }
            ?: title.takeIf { it.isNotBlank() && !it.equals("<unknown>", true) }
            ?: fileName.substringBeforeLast('.')

    val displayArtist: String
        get() = meta?.artist?.takeIf { it.isNotBlank() }
            ?: artist.takeIf { it.isNotBlank() && !it.equals("<unknown>", true) }
            ?: "未知艺术家"

    val displayAlbum: String
        get() = meta?.album?.takeIf { it.isNotBlank() }
            ?: album.takeIf { it.isNotBlank() && !it.equals("<unknown>", true) }
            ?: "未知专辑"

    val displayYear: Int get() = meta?.year?.takeIf { it > 0 } ?: year
    val displayGenre: String get() = meta?.genre.orEmpty()

    val hasCover: Boolean
        get() = meta?.coverPath?.isNotBlank() == true || albumId > 0

    /** 已经联网补全过 */
    val enriched: Boolean get() = meta != null
}

data class FolderEntry(
    val path: String,
    val name: String,
    val total: Int,
    val included: Int,
    val selected: Boolean
)
