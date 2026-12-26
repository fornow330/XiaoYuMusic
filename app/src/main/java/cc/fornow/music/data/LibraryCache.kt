package cc.fornow.music.data

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 扫描结果的本地快照。
 *
 * 原来每次冷启动都是一片空白等 MediaStore 扫完（几千首时要几秒），
 * 现在扫描完成后落盘一份，下次打开先把上次的列表直接摆出来，再在后台重扫覆盖。
 * 只存扫描得到的原始字段（补全信息另有 MetaStore），所以过滤规则、排序改了以后
 * 重放这份快照依然按当前设置算，不会把旧规则的过滤结果固化下来。
 */
object LibraryCache {
    private const val TAG = "LibraryCache"
    private const val FILE = "library_cache.json"
    private const val VERSION = 1

    fun save(ctx: Context, tracks: List<Track>) {
        runCatching {
            val arr = JSONArray()
            tracks.forEach { t ->
                val o = JSONObject()
                o.put("id", t.id)
                o.put("uri", t.uri)
                o.put("path", t.path)
                o.put("title", t.title)
                o.put("artist", t.artist)
                o.put("album", t.album)
                o.put("albumId", t.albumId)
                o.put("year", t.year)
                o.put("trackNo", t.trackNo)
                o.put("duration", t.duration)
                o.put("size", t.size)
                o.put("dateAdded", t.dateAdded)
                o.put("mime", t.mime)
                t.lrcPath?.let { o.put("lrc", it) }
                arr.put(o)
            }
            val root = JSONObject()
            root.put("v", VERSION)
            root.put("at", System.currentTimeMillis())
            root.put("t", arr)
            val f = File(ctx.applicationContext.filesDir, FILE)
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(root.toString())
            // 先写临时文件再改名：写一半被系统杀掉不会留下一份坏快照
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        }.onFailure { Log.w(TAG, "save failed: ${it.message}") }
    }

    fun load(ctx: Context): List<Track>? = runCatching {
        val f = File(ctx.applicationContext.filesDir, FILE)
        if (!f.isFile || f.length() < 3L) return null
        val root = JSONObject(f.readText())
        if (root.optInt("v", 0) != VERSION) return null
        val arr = root.optJSONArray("t") ?: return null
        val out = ArrayList<Track>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val path = o.optString("path")
            // 路径是唯一标识，空路径的行直接丢，宁可少一首也不要构造出坏 Track
            if (path.isBlank()) continue
            val t = Track(
                id = o.optLong("id"),
                uri = o.optString("uri"),
                path = path,
                title = o.optString("title"),
                artist = o.optString("artist"),
                album = o.optString("album"),
                albumId = o.optLong("albumId"),
                year = o.optInt("year"),
                trackNo = o.optInt("trackNo"),
                duration = o.optLong("duration"),
                size = o.optLong("size"),
                dateAdded = o.optLong("dateAdded"),
                mime = o.optString("mime")
            )
            o.optString("lrc").takeIf { it.isNotBlank() }?.let { t.lrcPath = it }
            out.add(t)
        }
        out
    }.getOrNull()
}
