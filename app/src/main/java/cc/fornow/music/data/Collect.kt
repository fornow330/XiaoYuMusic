package cc.fornow.music.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 收藏与播放列表。
 *
 * 只按文件路径记，不复制、不移动任何文件；库重扫后路径还在就仍然有效。
 * 存 filesDir/collect.json，写入前整体序列化，量级很小（几千个路径 ~100KB）不成问题。
 */
object Collect {

    private const val FILE = "collect.json"

    private val favorites = LinkedHashSet<String>()
    private val playlists = LinkedHashMap<String, MutableList<String>>()

    private var file: File? = null
    private var loaded = false

    @Synchronized
    fun init(ctx: Context) {
        if (loaded) return
        val f = File(ctx.applicationContext.filesDir, FILE)
        file = f
        loaded = true
        if (!f.isFile) return
        runCatching {
            val root = JSONObject(f.readText())
            root.optJSONArray("favorites")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { favorites.add(it) }
                }
            }
            root.optJSONObject("playlists")?.let { obj ->
                obj.keys().forEach { name ->
                    val list = ArrayList<String>()
                    val arr = obj.optJSONArray(name)
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            arr.optString(i).takeIf { it.isNotBlank() }?.let { list.add(it) }
                        }
                    }
                    playlists[name] = list
                }
            }
        }
    }

    @Synchronized
    private fun save() {
        val f = file ?: return
        runCatching {
            val root = JSONObject()
            root.put("favorites", JSONArray(favorites.toList()))
            val obj = JSONObject()
            playlists.forEach { (name, list) -> obj.put(name, JSONArray(list)) }
            root.put("playlists", obj)
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(root.toString())
            // 先写临时文件再改名：写到一半被杀不会把原文件写坏
            if (!tmp.renameTo(f)) {
                f.writeText(root.toString())
                tmp.delete()
            }
        }
    }

    // ---------------- 收藏 ----------------

    @Synchronized
    fun isFavorite(path: String): Boolean = favorites.contains(path)

    @Synchronized
    fun favoritesCount(): Int = favorites.size

    /** @return 收藏后是 true，取消收藏是 false */
    @Synchronized
    fun toggleFavorite(path: String): Boolean {
        val added = if (favorites.contains(path)) {
            favorites.remove(path)
            false
        } else {
            favorites.add(path)
            true
        }
        save()
        return added
    }

    @Synchronized
    fun favoritePaths(): List<String> = favorites.toList()

    // ---------------- 播放列表 ----------------

    @Synchronized
    fun playlistNames(): List<String> = playlists.keys.toList()

    @Synchronized
    fun createPlaylist(name: String): Boolean {
        val n = name.trim()
        if (n.isBlank()) return false
        if (playlists.containsKey(n)) return false
        playlists[n] = ArrayList()
        save()
        return true
    }

    @Synchronized
    fun deletePlaylist(name: String) {
        playlists.remove(name)
        save()
    }

    /** @return false = 已经在这个歌单里 */
    @Synchronized
    fun addTo(name: String, path: String): Boolean {
        val n = name.trim()
        if (n.isBlank()) return false
        val list = playlists.getOrPut(n) { ArrayList() }
        if (list.contains(path)) return false
        list.add(path)
        save()
        return true
    }

    @Synchronized
    fun removeFrom(name: String, path: String): Boolean {
        val list = playlists[name] ?: return false
        val removed = list.remove(path)
        if (removed) save()
        return removed
    }

    @Synchronized
    fun contains(name: String, path: String): Boolean = playlists[name]?.contains(path) == true

    @Synchronized
    fun playlistSize(name: String): Int = playlists[name]?.size ?: 0

    /** 曲库索引：只有曲库对象换了才重建，避免搜索每敲一个字都整表 associateBy 一遍 */
    private var indexSource: List<Track>? = null
    private var index: Map<String, Track> = emptyMap()

    private fun trackIndex(): Map<String, Track> {
        val src = Library.allTracks
        if (src !== indexSource) {
            indexSource = src
            index = src.associateBy { it.path }
        }
        return index
    }

    /** 把路径还原成曲库里的 Track，顺序按记录顺序；找不到的（文件已删）自动跳过 */
    @Synchronized
    fun tracksOf(name: String): List<Track> {
        val paths = playlists[name]?.toList() ?: return emptyList()
        if (paths.isEmpty()) return emptyList()
        val byPath = trackIndex()
        return paths.mapNotNull { byPath[it] }
    }

    @Synchronized
    fun favoriteTracks(): List<Track> {
        if (favorites.isEmpty()) return emptyList()
        val byPath = trackIndex()
        return favorites.toList().mapNotNull { byPath[it] }
    }

    /** 文件被删/移动后清掉悬空记录，设置页可以手动点一次 */
    @Synchronized
    fun prune(): Int {
        val alive = Library.allTracks.map { it.path }.toSet()
        // 还没扫描到任何音频（没权限/第一次进来）时，"活着"的集合是空的，
        // 这时候清理等于把用户所有收藏和歌单全部抹掉，绝不能做
        if (alive.isEmpty()) return 0
        var removed = favorites.count { !alive.contains(it) }
        favorites.retainAll(alive)
        playlists.forEach { (_, list) ->
            val before = list.size
            list.retainAll(alive)
            removed += before - list.size
        }
        if (removed > 0) save()
        return removed
    }
}
