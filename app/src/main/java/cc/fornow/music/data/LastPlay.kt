package cc.fornow.music.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 上次播放位置：只记「最后一次在播的那首」和它的进度。
 *
 * 用途是冷启动后给一条「继续播放」——以前进程被系统回收再打开，队列和进度全丢，
 * 得回列表里重新找那首歌、再拖到刚才的位置。
 *
 * 写盘全部走 apply()（异步），不占主线程；同样的路径且位置差不到 1 秒的重复调用直接跳过，
 * 因为退到后台、暂停、切页这些动作都会顺手记一次。
 */
object LastPlay {
    private const val SP = "xy_music"
    private const val KEY_PATH = "last_path"
    private const val KEY_POS = "last_pos"

    private var sp: SharedPreferences? = null
    private var lastPath: String? = null
    private var lastPos = 0L

    fun init(ctx: Context) {
        if (sp != null) return
        sp = ctx.applicationContext.getSharedPreferences(SP, Context.MODE_PRIVATE)
        lastPath = sp?.getString(KEY_PATH, null)
        lastPos = sp?.getLong(KEY_POS, 0L) ?: 0L
    }

    /**
     * @param force 从头开始播同一首（或切歌）时置 true：这时位置必须归零，
     *              不能按「差异太小」跳过，否则下次续播会从上一遍的中间开始
     */
    fun save(path: String, posMs: Long, force: Boolean = false) {
        if (path.isBlank()) return
        val pos = posMs.coerceAtLeast(0L)
        if (!force && path == lastPath && kotlin.math.abs(pos - lastPos) < 1000L) return
        lastPath = path
        lastPos = pos
        sp?.edit()?.putString(KEY_PATH, path)?.putLong(KEY_POS, pos)?.apply()
    }

    fun path(): String? = lastPath?.takeIf { it.isNotBlank() }

    fun pos(): Long = lastPos.coerceAtLeast(0L)

    fun clear() {
        lastPath = null
        lastPos = 0L
        sp?.edit()?.remove(KEY_PATH)?.remove(KEY_POS)?.apply()
    }
}
