package cc.fornow.music.data

import android.content.Context
import android.util.Log
import cc.fornow.music.App
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/**
 * 补全信息的持久化（JSON 文件，按文件绝对路径索引）。
 *
 * 分片存放：以前是单个 meta_overrides.json，几千首补全下来这份 JSON 有 1~2MB，
 * 每补一首都要把全量重序列化 + 全量写盘，批量补全时 IO 直接占满后台线程。
 * 现在按路径 hash 分成 8 片，只重写"变化过的那一片"，单次写盘量降到 1/8 左右。
 * 老的整份文件会在首次启动时自动迁移成新格式。
 */
object MetaStore {
    private const val TAG = "MetaStore"
    private const val SHARDS = 8

    private lateinit var dir: File
    private lateinit var legacy: File
    private lateinit var shards: Array<File>
    private val map = LinkedHashMap<String, MetaOverride>()
    private val dirty = HashSet<Int>()
    private val lock = Any()

    fun init(ctx: Context) {
        dir = ctx.filesDir
        legacy = File(dir, "meta_overrides.json")
        shards = Array(SHARDS) { File(dir, "meta_overrides_$it.json") }
        // 迁移用的落盘必须放到锁外：save() 先拿 saveLock 再拿 lock，
        // 持着 lock 去调 save() 会在两个线程之间形成相反的加锁顺序
        val needMigrate = synchronized(lock) { load() }
        if (needMigrate) {
            save()
            runCatching { legacy.renameTo(File(dir, legacy.name + ".migrated")) }
        }
    }

    private fun shardOf(path: String): Int = (path.hashCode() and 0x7fffffff) % SHARDS

    /** @return 是否把老的单文件并了进来（需要外面补一次落盘） */
    private fun load(): Boolean {
        version++
        map.clear()
        shards.forEachIndexed { i, f ->
            if (!f.exists() || f.length() <= 2) return@forEachIndexed
            try {
                val root = JSONObject(f.readText())
                val it = root.keys()
                while (it.hasNext()) {
                    val key = it.next()
                    // 单条坏掉只丢这一条，不能让整片补全记录一起报废
                    try {
                        map[key] = MetaOverride.fromJson(root.getJSONObject(key))
                    } catch (e: Exception) {
                        Log.w(TAG, "skip bad entry $key", e)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "load shard $i fail", e)
                runCatching {
                    f.copyTo(File(dir, f.name + ".broken"), overwrite = true)
                }
            }
        }
        // 老版本的单文件：并进来后由 init 按新格式落盘，成功再把原文件改名收起来
        if (legacy.exists() && legacy.length() > 2) {
            try {
                val root = JSONObject(legacy.readText())
                val it = root.keys()
                while (it.hasNext()) {
                    val key = it.next()
                    if (map.containsKey(key)) continue
                    try {
                        map[key] = MetaOverride.fromJson(root.getJSONObject(key))
                    } catch (e: Exception) {
                        Log.w(TAG, "skip bad legacy entry $key", e)
                    }
                }
                dirty.clear()
                for (i in 0 until SHARDS) dirty.add(i)
                return true
            } catch (e: Exception) {
                Log.w(TAG, "migrate legacy fail", e)
            }
        }
        return false
    }

    fun get(path: String): MetaOverride? = synchronized(lock) { map[path] }

    /**
     * 内容版本号：map 有任何改动就 +1。all() 以前每次都整表复制一遍，几千条的情况
     * 下「点个收藏 → refreshMeta → all()」就是一次无谓的全量拷贝；内容没变直接复用上一份
     * 快照（返回的 Map 一直只读，值对象也从不原地改）。
     */
    private var version = 0L
    private var snapVersion = -1L
    private var snap: Map<String, MetaOverride> = emptyMap()

    fun all(): Map<String, MetaOverride> = synchronized(lock) {
        if (snapVersion == version) return snap
        snap = LinkedHashMap(map)
        snapVersion = version
        snap
    }

    fun size(): Int = synchronized(lock) { map.size }

    /** 备份恢复：整表替换，8 片全部标脏后一次性重写 */
    fun replaceAll(items: Map<String, MetaOverride>) {
        synchronized(lock) {
            map.clear()
            map.putAll(items)
            version++
            dirty.clear()
            for (i in 0 until SHARDS) dirty.add(i)
        }
        scheduleSave()
    }


    private var saveScheduled = false

    /**
     * 批量补全时每首都会写一次，整份重写太伤闪存，
     * 所以这里合并成 400ms 写一次；真正要落盘时也可以直接调 flush()。
     */
    fun put(path: String, value: MetaOverride) {
        synchronized(lock) {
            map[path] = value
            dirty.add(shardOf(path))
            version++
        }
        scheduleSave()
    }

    private fun scheduleSave() {
        synchronized(lock) {
            if (saveScheduled) return
            saveScheduled = true
        }
        App.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            delay(400)
            synchronized(lock) { saveScheduled = false }
            save()
        }
    }

    fun flush() {
        // save() 自己只把取快照放在锁里，这里不要再套一层锁去写盘
        save()
    }

    fun remove(path: String) {
        synchronized(lock) {
            version++
            if (map.remove(path) != null) {
                dirty.add(shardOf(path))
                // 和 put 一致走合并写：这个方法会被主线程（手动编辑清空）调到，
                // 几千条时同步重写整片会让界面卡一下
                scheduleSave()
            }
        }
    }

    /**
     * 清掉文件已经不存在的补全记录（文件被删/改名/换手机后）。
     * alive 为空说明这一轮根本没扫到任何音频（没权限或第一次进来），
     * 这时候清理等于把用户的补全记录全抹掉，必须直接返回。
     * @return 清掉的条数
     */
    fun prune(alive: Set<String>): Int {
        if (alive.isEmpty()) return 0
        var n = 0
        val covers = ArrayList<String>()
        synchronized(lock) {
            // 只在"当前能看到的那几块存储"上判失效：
            // 外置 SD 卡没挂载时，卡上的歌不会出现在 alive 里，但它们的补全记录、
            // 收藏、歌单都还在——一律按"文件没了"删掉就是真实的数据丢失
            val aliveVolumes = alive.mapTo(HashSet()) { volumeOf(it) }
            val dead = map.keys.filter { p ->
                !alive.contains(p) && aliveVolumes.contains(volumeOf(p))
            }
            if (dead.isEmpty()) return 0
            version++
            dead.forEach {
                // 记录删了，它下载的封面也别留在私有目录里，不然越清越大
                // 但删除本身是磁盘 IO，先只把路径收起来，出锁再删
                map.remove(it)?.coverPath?.let { cp -> covers.add(cp) }
                dirty.add(shardOf(it))
            }
            n = dead.size
        }
        // save() 必须放在锁外：它在锁内拿到重入锁后照样"持锁"做序列化与写盘，
        // 几千条时主线程列表每行 onBind 的 get() 全得排队等磁盘写完
        save()
        // 删封面同样是系统调用：几百上千个文件在锁内删，照样会顶着补全表把主线程卡住
        covers.forEach { cp -> runCatching { File(cp).delete() } }
        return n
    }

    /**
     * /storage/emulated/0/Music/a.mp3 -> /storage/emulated/0；用来区分不同的存储卷。
     * 以前"截到第二个斜杠"就收手，/storage/emulated/0 会被算成 /storage/emulated，
     * 于是同一台设备上的多用户 / 工作资料（/storage/emulated/10）被当成同一卷，
     * prune 会把另一个用户目录下的补全记录、收藏当成"文件已删"清掉。
     */
    private fun volumeOf(path: String): String {
        val parts = path.split('/')
        return when {
            parts.size > 3 && parts.getOrNull(1) == "storage" && parts.getOrNull(2) == "emulated" ->
                "/" + parts.subList(1, 4).joinToString("/")
            parts.size > 2 && parts.getOrNull(1) == "storage" ->
                "/" + parts.subList(1, 3).joinToString("/")
            parts.size > 1 && parts[1].isNotEmpty() -> "/" + parts[1]
            else -> path
        }
    }

    fun clear() {
        synchronized(lock) {
            version++
            map.clear()
            dirty.clear()
            for (i in 0 until SHARDS) dirty.add(i)
        }
        // 同上：写盘放锁外。清除补全是几千条一起重写 8 个分片，
        // 持锁做这件事会把主线程所有 get() 卡住好几秒
        save()
    }

    /**
     * 只重写 dirty 的分片；某片被清空时直接把文件删掉，下次 load 当空处理。
     *
     * 关键点：取快照在锁里（微秒级），序列化和写盘在锁外。
     * 以前整个函数都在 synchronized 里跑：批量补全三千首时，"序列化 + 落盘"整段
     * 都压着 map 的锁，主线程任何 get()/put()（列表每行 onBind 都会 get 一次）
     * 都得等磁盘写完，表现就是补全时列表卡得动不了。
     */
    /** save 串行闸：flush()（主线程 onStop）和后台合并写协程可能同时进来 */
    private val saveLock = Any()

    private fun save() {
        synchronized(saveLock) {
            val todo: List<Int>
            val entries: List<Map.Entry<String, MetaOverride>>
            synchronized(lock) {
                if (dirty.isEmpty()) return
                todo = dirty.toList()
                dirty.clear()
                // 浅拷贝一次引用，锁外再按分片遍历，避免持锁遍历几千条 +
                // 每条 toJson() 拼字符串
                entries = ArrayList(map.entries)
            }
            // 一次遍历把条目分到各自的分片桶里：以前是"每个脏分片都从头过滤一遍"，
            // 8 片全脏时几千条要被扫 8 遍、每条算一次 hashCode，纯白烧
            val buckets = arrayOfNulls<JSONObject>(SHARDS)
            for ((k, v) in entries) {
                val i = shardOf(k)
                val b = buckets[i] ?: JSONObject().also { buckets[i] = it }
                b.put(k, v.toJson())
            }
            val stamp = System.nanoTime()
            for (i in todo) {
                val f = shards.getOrNull(i) ?: continue
                val root = buckets[i]
                try {
                    if (root == null || root.length() == 0) {
                        f.delete()
                        continue
                    }
                    // 先写临时文件再改名：写到一半被杀不会把原文件写坏。
                    // tmp 名带上本次时间戳：万一还是有两路写同一片，各自写各自的文件，
                    // 共用一个固定 .tmp 会互相截断，最后落盘的是半截 JSON
                    val tmp = File(dir, f.name + ".$stamp.tmp")
                    tmp.writeText(root.toString())
                    if (!tmp.renameTo(f)) {
                        f.delete()
                        if (!tmp.renameTo(f)) {
                            f.writeText(root.toString())
                            tmp.delete()
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "save shard $i fail", e)
                    // 这片重新标脏，下次 put/flush 再试，别把记录丢在内存里
                    synchronized(lock) { dirty.add(i) }
                }
            }
        }
    }
}
