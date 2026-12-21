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
 */
object MetaStore {
    private const val TAG = "MetaStore"
    private lateinit var file: File
    private val map = LinkedHashMap<String, MetaOverride>()
    private val lock = Any()

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "meta_overrides.json")
        synchronized(lock) { load() }
    }

    private fun load() {
        map.clear()
        try {
            if (file.exists() && file.length() > 2) {
                val root = JSONObject(file.readText())
                val it = root.keys()
                while (it.hasNext()) {
                    val key = it.next()
                    // 单条坏掉只丢这一条，不能让整份补全记录一起报废
                    try {
                        map[key] = MetaOverride.fromJson(root.getJSONObject(key))
                    } catch (e: Exception) {
                        Log.w(TAG, "skip bad entry $key", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "load fail", e)
            // 文件坏了先留一份，别让后续保存直接覆盖掉还能人工抢救的内容
            runCatching {
                file.copyTo(File(file.parentFile, file.name + ".broken"), overwrite = true)
            }
        }
    }

    fun get(path: String): MetaOverride? = synchronized(lock) { map[path] }

    fun all(): Map<String, MetaOverride> = synchronized(lock) { LinkedHashMap(map) }

    fun size(): Int = synchronized(lock) { map.size }

    private var saveScheduled = false

    /**
     * 批量补全时每首都会写一次，整份 JSON 重写会很伤闪存，
     * 所以这里合并成 400ms 写一次；真正要落盘时也可以直接调 flush()。
     */
    fun put(path: String, value: MetaOverride) {
        synchronized(lock) { map[path] = value }
        scheduleSave()
    }

    private fun scheduleSave() {
        synchronized(lock) {
            if (saveScheduled) return
            saveScheduled = true
        }
        App.scope.launch {
            delay(400)
            synchronized(lock) {
                saveScheduled = false
                save()
            }
        }
    }

    fun flush() {
        synchronized(lock) { save() }
    }

    fun remove(path: String) {
        synchronized(lock) {
            if (map.remove(path) != null) save()
        }
    }

    fun clear() {
        synchronized(lock) {
            map.clear()
            save()
        }
    }

    private fun save() {
        try {
            val root = JSONObject()
            map.forEach { (k, v) -> root.put(k, v.toJson()) }
            // 先写临时文件再改名：直接覆盖写如果正好被系统杀进程，JSON 会被截断，
            // 下次启动 load() 解析失败，所有补全记录就白丢了。
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(root.toString())
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) {
                    file.writeText(root.toString())
                    tmp.delete()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "save fail", e)
        }
    }
}
