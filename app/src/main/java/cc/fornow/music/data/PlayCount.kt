package cc.fornow.music.data

import android.content.Context
import cc.fornow.music.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/**
 * 播放次数。
 *
 * 只记"这首歌开始播了几次"，存 `filesDir/playcount.json`（路径 -> 次数）。
 * 歌曲页的「最常播放」档就是按它排的——收藏是"我觉得好听"，次数是"我实际反复听"，
 * 两者经常不是同一批歌。
 *
 * 记录点同样是 [cc.fornow.music.play.PlayerHub] 的 `onMediaItemTransition`，
 * 但会跳过"拖动进度条跳过来的"那一种（reason = SEEK）：那是用户找位置，不是真的又听了一遍。
 */
object PlayCount {

    /** 表的上限：超了按次数留下最多的那些，避免几年后这份文件无限长大 */
    private const val MAX = 2000
    private const val SAVE_DELAY = 800L
    private const val SAVE_GAP = 600L

    private val lock = Any()
    private var file: File? = null
    private val counts = HashMap<String, Int>(256)
    private var loaded = false
    private var dirty = false
    private var lastSchedule = 0L

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "playcount.json")
        load()
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = file ?: return
        val raw = runCatching { f.readText() }.getOrNull() ?: return
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = o.optInt(k, 0)
            if (k.isNotBlank() && v > 0) counts[k] = v
        }
    }

    /** 计一次：切到这首歌开始播时调用 */
    fun mark(path: String) {
        if (path.isBlank()) return
        synchronized(lock) {
            load()
            val n = (counts[path] ?: 0) + 1
            counts[path] = if (n > 9999) 9999 else n
            dirty = true
            if (counts.size > MAX) {
                val keep = counts.entries.sortedByDescending { it.value }.take(MAX)
                counts.clear()
                for (e in keep) counts[e.key] = e.value
            }
        }
        scheduleSave()
    }

    /** 单首次数：列表行 onBind 会问，所以走内存查（loaded 之后就一次 HashMap 命中） */
    fun of(path: String): Int = synchronized(lock) {
        load()
        counts[path] ?: 0
    }

    /** 一次性快照：排序时用，别在排序比较器里逐首加锁 */
    fun snapshot(): Map<String, Int> = synchronized(lock) {
        load()
        HashMap(counts)
    }

    /** 有播放记录的歌曲数 */
    fun count(): Int = synchronized(lock) {
        load()
        counts.size
    }

    /**
     * 清掉一首歌的播放次数。
     * 以前只能整体清空：统计里混进一首"其实只点开过一次"的歌，
     * 想把它从「最常播放」里拿掉就得把全部记录一起删了。
     * @return 这首歌原来记的次数（0 表示本来就没记录）
     */
    fun remove(path: String): Int {
        if (path.isBlank()) return 0
        val old = synchronized(lock) {
            load()
            val v = counts.remove(path) ?: 0
            if (v > 0) dirty = true
            v
        }
        if (old > 0) saveNow()
        return old
    }

    fun clear() {
        synchronized(lock) {
            counts.clear()
            dirty = false
        }
        runCatching { file?.delete() }
    }

    /**
     * 备份恢复：整表替换。
     * @return 恢复进来的条数
     */
    fun restoreFrom(items: Map<String, Int>): Int {
        var n = 0
        synchronized(lock) {
            load()
            counts.clear()
            items.forEach { (k, v) ->
                if (k.isNotBlank() && v > 0) {
                    counts[k] = if (v > 9999) 9999 else v
                    n++
                }
            }
            dirty = n > 0
            if (n == 0) runCatching { file?.delete() }
        }
        saveNow()
        return n
    }

    /** 同步落盘一次：恢复/清空这种一次性动作不必等 800ms 的合并窗口 */
    private fun saveNow() {
        val o = JSONObject()
        synchronized(lock) {
            if (!dirty) return
            dirty = false
            for ((k, v) in counts) runCatching { o.put(k, v) }
        }
        runCatching { file?.writeText(o.toString()) }
    }

    private fun scheduleSave() {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (!dirty) return
            // 连点切歌时别一首写一次盘：这段窗口里记的次数都会被下一次写盘一起带上
            if (now - lastSchedule < SAVE_GAP) return
            lastSchedule = now
        }
        App.scope.launch(Dispatchers.IO) {
            delay(SAVE_DELAY)
            var body: String? = null
            synchronized(lock) {
                if (!dirty) return@launch
                dirty = false
                val o = JSONObject()
                for ((k, v) in counts) runCatching { o.put(k, v) }
                body = o.toString()
            }
            val text = body ?: return@launch
            val f = file ?: return@launch
            runCatching { f.writeText(text) }
        }
    }
}
