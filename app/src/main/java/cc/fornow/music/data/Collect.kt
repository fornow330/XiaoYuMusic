package cc.fornow.music.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.launch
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

    /**
     * 收藏集合的只读快照。
     * isFavorite 是列表每绑一行都要调一次的高频读（几千首滚动时每秒上百次），
     * 以前每次都要抢 Collect 的对象锁——写盘线程拿着锁的时候，滚动就会卡在读锁上。
     * 现在读走这个 volatile 快照（无锁），只在收藏真正变化时整体换一份（几十~几百条，成本可忽略）。
     */
    @Volatile
    private var favSnap: Set<String> = emptySet()

    @Synchronized
    fun init(ctx: Context) {
        if (loaded) return
        val f = File(ctx.applicationContext.filesDir, FILE)
        file = f
        loaded = true
        if (!f.isFile) {
            favSnap = emptySet()
            return
        }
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
        favSnap = HashSet(favorites)
    }

    private var saveScheduled = false

    /**
     * 合并写：以前 addTo / toggleFavorite 每次都整份重写一遍 JSON。
     * 从文件夹「整个加入播放列表」时是几百上千次「全量序列化 + 写盘」，而且全在主线程，
     * 界面会直接卡住（数据量大时就是 ANR）。现在 400ms 合并一次，写到 IO 线程。
     */
    private fun scheduleSave() {
        if (saveScheduled) return
        saveScheduled = true
        cc.fornow.music.App.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.delay(400)
            synchronized(this@Collect) {
                saveScheduled = false
                save()
            }
        }
    }

    /** 立刻落盘（导出/需要同步结果时用） */
    fun flush() {
        synchronized(this) {
            saveScheduled = false
            save()
        }
    }

    /**
     * 立刻在 IO 线程落盘：合并写有 400ms 窗口，这期间进程被杀（划掉最近任务/系统回收）
     * 最后一次收藏或歌单改动就丢了。界面退到后台时调它一次，窗口就基本不存在了。
     */
    fun flushNow() {
        val pending = synchronized(this) {
            val p = saveScheduled
            saveScheduled = false
            p
        }
        if (!pending) return
        cc.fornow.music.App.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            synchronized(this@Collect) { save() }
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

    /** 无锁读：走 favSnap 快照，见字段注释 */
    fun isFavorite(path: String): Boolean = favSnap.contains(path)

    @Synchronized
    fun favoritesCount(): Int = favorites.size

    /** 收藏状态变了（含通知栏/锁屏点「喜欢」）：界面靠它同步星标 */
    @Volatile
    var onFavoriteChanged: ((String) -> Unit)? = null

    /** @return 收藏后是 true，取消收藏是 false */
    fun toggleFavorite(path: String): Boolean {
        val added = synchronized(this) {
            val a = if (favorites.contains(path)) {
                favorites.remove(path)
                false
            } else {
                favorites.add(path)
                true
            }
            favSnap = HashSet(favorites)
            scheduleSave()
            a
        }
        // 回调放在锁外面：界面收到后可能回头读 Collect 的其它接口
        onFavoriteChanged?.invoke(path)
        return added
    }

    /**
     * 批量设收藏（多选后一次收藏/取消几百首）。
     *
     * 以前界面里是逐首 toggleFavorite：锁内每首都要新建一份 HashSet 快照、还各排一次
     * 合并写，几百首就是几百次整表复制，而且中间每一首都会让"已收藏 N 首"变一次。
     * 这里一次改完、重建一次快照、只调一次 scheduleSave。
     * @return 真正变了的条数
     */
    @Synchronized
    fun setFavorite(paths: Collection<String>, fav: Boolean): Int {
        var changed = 0
        paths.forEach { p ->
            if (p.isBlank()) return@forEach
            val had = favorites.contains(p)
            if (fav && !had) {
                favorites.add(p)
                changed++
            } else if (!fav && had) {
                favorites.remove(p)
                changed++
            }
        }
        if (changed > 0) {
            favSnap = HashSet(favorites)
            scheduleSave()
        }
        return changed
    }

    @Synchronized
    fun favoritePaths(): List<String> = favorites.toList()

    /** 备份恢复：整体替换收藏与歌单（保持备份文件里的顺序） */
    @Synchronized
    fun restoreFrom(favs: List<String>, pl: Map<String, List<String>>) {
        favorites.clear()
        favs.filter { it.isNotBlank() }.forEach { favorites.add(it) }
        favSnap = HashSet(favorites)
        playlists.clear()
        pl.forEach { (name, list) ->
            val n = name.trim()
            if (n.isBlank()) return@forEach
            playlists[n] = list.filter { it.isNotBlank() }.toMutableList()
        }
        scheduleSave()
        flush()
    }

    // ---------------- 播放列表 ----------------

    @Synchronized
    fun playlistNames(): List<String> = playlists.keys.toList()

    /** 歌单里的原始路径（不经曲库过滤：文件暂时不在也照样备份下来） */
    @Synchronized
    fun playlistPaths(name: String): List<String> = playlists[name]?.toList() ?: emptyList()

    @Synchronized
    fun createPlaylist(name: String): Boolean {
        val n = name.trim()
        if (n.isBlank()) return false
        if (playlists.containsKey(n)) return false
        playlists[n] = ArrayList()
        scheduleSave()
        return true
    }

    @Synchronized
    fun deletePlaylist(name: String) {
        playlists.remove(name)
        scheduleSave()
    }

    /**
     * 重命名歌单：只改名字，里面的歌原样保留。
     * 直接 remove + put 会把歌单挪到列表末尾（顺序是用户看得见的），所以整体重建一遍保持原位。
     * @return false = 原名不存在，或新名为空/已重名
     */
    @Synchronized
    fun renamePlaylist(old: String, new: String): Boolean {
        val from = old.trim()
        val to = new.trim()
        if (from == to) return true
        val list = playlists[from] ?: return false
        if (to.isBlank() || playlists.containsKey(to)) return false
        val rebuilt = LinkedHashMap<String, MutableList<String>>(playlists.size * 2)
        for ((k, v) in playlists) {
            if (k == from) rebuilt[to] = v else rebuilt[k] = v
        }
        playlists.clear()
        playlists.putAll(rebuilt)
        scheduleSave()
        return true
    }

    /** @return false = 已经在这个歌单里 */
    @Synchronized
    fun addTo(name: String, path: String): Boolean {
        val n = name.trim()
        if (n.isBlank()) return false
        val list = playlists.getOrPut(n) { ArrayList() }
        if (list.contains(path)) return false
        list.add(path)
        scheduleSave()
        return true
    }

    @Synchronized
    fun removeFrom(name: String, path: String): Boolean {
        val list = playlists[name] ?: return false
        val removed = list.remove(path)
        if (removed) scheduleSave()
        return removed
    }

    @Synchronized
    fun contains(name: String, path: String): Boolean = playlists[name]?.contains(path) == true

    @Synchronized
    fun playlistSize(name: String): Int = playlists[name]?.size ?: 0

    /** 曲库索引：只有曲库对象换了才重建，避免搜索每敲一个字都整表 associateBy 一遍 */
    private var indexSource: List<Track>? = null
    private var index: Map<String, Track> = emptyMap()

    @Synchronized
    private fun trackIndex(): Map<String, Track> {
        val src = Library.allTracks
        if (src !== indexSource) {
            indexSource = src
            index = src.associateBy { it.path }
        }
        return index
    }

    /** 把路径还原成曲库里的 Track，顺序按记录顺序；找不到的（文件已删）自动跳过 */
    fun tracksOf(name: String): List<Track> {
        // 只把「取快照」放在锁里：trackIndex() 要按 path 整库 associateBy，
        // 挂着 @Synchronized 时这个开销会把 isFavorite（每行 onBind 都调）一起堵住，
        // 切库那一瞬整个列表都卡着不动
        val paths = synchronized(this) { playlists[name]?.toList() } ?: return emptyList()
        if (paths.isEmpty()) return emptyList()
        val byPath = trackIndex()
        return paths.mapNotNull { byPath[it] }
    }

    fun favoriteTracks(): List<Track> {
        val paths = synchronized(this) {
            if (favorites.isEmpty()) return emptyList()
            favorites.toList()
        }
        val byPath = trackIndex()
        return paths.mapNotNull { byPath[it] }
    }

    /** 文件被删/移动后清掉悬空记录，设置页可以手动点一次 */
    @Synchronized
    fun prune(): Int {
        val alive = Library.allTracks.map { it.path }.toSet()
        // 还没扫描到任何音频（没权限/第一次进来）时，"活着"的集合是空的，
        // 这时候清理等于把用户所有收藏和歌单全部抹掉，绝不能做
        if (alive.isEmpty()) return 0
        // 只在"这次真能看到"的存储卷上判失效：外置卡没插/没权限时，卡上的歌不在 alive 里，
        // 但它们并没有被删——以前一律清理会把整个歌单和收藏清空，取消隐藏也救不回来
        val aliveVolumes = alive.mapTo(HashSet()) { volumeOf(it) }
        fun dead(path: String): Boolean = !alive.contains(path) && aliveVolumes.contains(volumeOf(path))
        // 一遍扫完就地removed 计数：以前 count{dead} + removeAll{dead} 把同一个路径
        // 问了两遍，每遍都要 split 一次卷路径
        var removed = 0
        val fit = favorites.iterator()
        while (fit.hasNext()) {
            if (dead(fit.next())) {
                fit.remove()
                removed++
            }
        }
        playlists.forEach { (_, list) ->
            val it2 = list.iterator()
            while (it2.hasNext()) {
                if (dead(it2.next())) {
                    it2.remove()
                    removed++
                }
            }
        }
        // 收藏变了就必须换一份无锁快照：favSnap 是列表每绑一行读的那个，
        // 不同步的话已经清掉的路径在界面上还显示成"已收藏"，点一下星标反而
        // 又把它写回 favorites，清理等于白做
        if (removed > 0) {
            favSnap = HashSet(favorites)
            scheduleSave()
        }
        return removed
    }

    /**
     * /storage/emulated/0/Music/a.mp3 -> /storage/emulated/0。
     * 以前"截到第二个斜杠"就收手，/storage/emulated/0 会被算成 /storage/emulated，
     * 多用户 / 工作资料（/storage/emulated/10）就被当成同一卷，prune 会把另一个
     * 用户目录下的收藏和歌单当成"文件已删"清掉。
     */
    private fun volumeOf(path: String): String {
        // 纯下标扫描，不 split/subList/join：prune 一晚上要对几千条路径各算一遍，
        // 每次 split 都是一串临时字符串和 ArrayList
        if (path.length < 2 || path[0] != '/') return path
        val i1 = path.indexOf('/', 1)
        if (i1 < 0) return path
        val seg1 = path.substring(1, i1)
        if (seg1 != "storage") return "/$seg1"
        val i2 = path.indexOf('/', i1 + 1)
        if (i2 < 0) return path
        val seg2 = path.substring(i1 + 1, i2)
        if (seg2 != "emulated") return "/storage/$seg2"
        val i3 = path.indexOf('/', i2 + 1)
        if (i3 < 0) return path
        return path.substring(0, i3)
    }
}
