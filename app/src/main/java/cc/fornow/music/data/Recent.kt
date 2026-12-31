package cc.fornow.music.data

import android.content.Context
import cc.fornow.music.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File

/**
 * 最近播放。
 *
 * 只记文件路径，最多 [MAX] 条，存 `filesDir/recent.json`，最近听的在最前面。
 * 歌曲页多了一个「最近播放」档，就是按这个顺序排的——顶部排序按钮在这一档不生效，
 * 因为它本身的意义就是时间序。
 *
 * 记录点是 [cc.fornow.music.play.PlayerHub] 的 `onMediaItemTransition`，
 * mediaId 就是文件路径：只有真的切过去开始加载的那一首才会进表，
 * 翻列表、打开菜单、拖动进度条都不会污染这份记录。
 */
object Recent {

    private const val MAX = 200
    /** 连点切歌时别每首都写一次盘，合并到这个窗口之后写一次就好 */
    private const val SAVE_DELAY = 500L
    private const val SAVE_GAP = 400L

    private val lock = Any()
    private var file: File? = null
    /** 最近在前 */
    private val order = ArrayList<String>(MAX)
    private var loaded = false
    private var dirty = false
    private var lastSchedule = 0L

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "recent.json")
        load()
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = file ?: return
        val raw = runCatching { f.readText() }.getOrNull() ?: return
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val p = arr.optString(i)
            if (p.isNotBlank() && !order.contains(p)) order.add(p)
        }
        while (order.size > MAX) order.removeAt(order.size - 1)
    }

    /** 记一次播放：已经在表里的提到最前，不在的插到最前 */
    fun mark(path: String) {
        if (path.isBlank()) return
        synchronized(lock) {
            load()
            val i = order.indexOf(path)
            if (i == 0) return          // 已经在最前，什么都不用做（反复点同一首不重复写盘）
            if (i > 0) order.removeAt(i)
            order.add(0, path)
            while (order.size > MAX) order.removeAt(order.size - 1)
            dirty = true
        }
        scheduleSave()
    }

    /** 路径快照，最近的在前。调用方自己按曲库过滤掉已经不在的歌 */
    fun list(): List<String> = synchronized(lock) {
        load()
        ArrayList(order)
    }

    fun count(): Int = synchronized(lock) {
        load()
        order.size
    }

    fun clear() {
        synchronized(lock) {
            order.clear()
            dirty = false
        }
        runCatching { file?.delete() }
    }

    /**
     * 备份恢复：整表替换（最近的在前，超过上限的截掉）。
     * @return 恢复进来的条数
     */
    fun restoreFrom(items: List<String>): Int {
        var n = 0
        synchronized(lock) {
            load()
            order.clear()
            items.forEach { p ->
                if (p.isNotBlank() && !order.contains(p) && order.size < MAX) {
                    order.add(p)
                    n++
                }
            }
            dirty = n > 0
            if (n == 0) runCatching { file?.delete() }
        }
        saveNow()
        return n
    }

    /** 同步落盘一次：恢复这种一次性动作不必等合并窗口 */
    private fun saveNow() {
        var body: String? = null
        synchronized(lock) {
            if (!dirty) return
            dirty = false
            body = JSONArray(order).toString()
        }
        val b = body ?: return
        runCatching { file?.writeText(b) }
    }

    private fun scheduleSave() {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (!dirty) return
            // 刚排过一次就别再排：那次写盘取的是"写那一刻"的快照，
            // 这期间新记的歌都会被带上，不必为每一首各排一个协程
            if (now - lastSchedule < SAVE_GAP) return
            lastSchedule = now
        }
        App.scope.launch(Dispatchers.IO) {
            delay(SAVE_DELAY)
            var snapshot: String? = null
            synchronized(lock) {
                if (!dirty) return@launch
                dirty = false
                snapshot = JSONArray(order).toString()
            }
            val body = snapshot ?: return@launch
            val f = file ?: return@launch
            runCatching { f.writeText(body) }
        }
    }
}
