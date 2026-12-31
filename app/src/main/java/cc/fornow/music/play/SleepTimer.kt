package cc.fornow.music.play

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import cc.fornow.music.ui.Dialogs

/**
 * 睡眠定时：到点暂停播放。
 *
 * 最后 [FADE_MS] 毫秒做线性渐弱（Poweramp / Musicolet 都是这个手感）：
 * 直接"啪"一下静音会把人从半睡里惊醒，渐弱下去就自然得多。
 * 用主线程 Handler 计时，进程被杀就不再生效（本地播放器可以接受，不需要闹钟级精确）。
 */
object SleepTimer {

    private const val FADE_MS = 20_000L
    private const val TICK_MS = 300L

    private val handler = Handler(Looper.getMainLooper())
    private var deadline = 0L
    /** 本次实际使用的渐弱时长（短定时会缩短，保证不会一开就渐弱） */
    private var fadeMs = FADE_MS
    private var appCtx: Context? = null

    /** 正在渐弱：此时音量由本类接管，交叉淡入淡出不要再来抢 */
    @Volatile
    var isFading = false
        private set

    val isActive: Boolean get() = deadline > System.currentTimeMillis()

    /** 剩余分钟（向上取整），未开启返回 0 */
    val remainingMinutes: Int
        get() {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return 0
            return ((left + 59_999L) / 60_000L).toInt()
        }

    private val fadeTick: Runnable = object : Runnable {
        override fun run() {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) {
                fireNow()
                return
            }
            isFading = true
            PlayerHub.applyVolume((left.toFloat() / fadeMs).coerceIn(0f, 1f))
            handler.postDelayed(this, TICK_MS)
        }
    }

    private val fire: Runnable = Runnable { fireNow() }

    /** 两个 Runnable 互相引用会触发 Kotlin 递归类型推导，落点收成一个函数 */
    private fun fireNow() {
        // 渐弱 tick 和到点 fire 都排到了收尾时刻，谁先到谁收尾，另一个直接空跑，
        // 否则会连弹两次"睡眠定时结束"、连暂停两次
        if (deadline == 0L) return
        deadline = 0L
        isFading = false
        handler.removeCallbacks(fadeTick)
        handler.removeCallbacks(fire)
        val c = appCtx ?: return
        PlayerHub.pause()
        // 必须真正停掉交叉淡入淡出：只把音量设回 1，Fade 的 120ms ticker 下一轮
        // 又会在"曲尾淡出"区间把音量摁回 0，用户第二天点播放是没声音的
        Fade.stop()
        PlayerHub.applyVolume(1f)
        Dialogs.toast(c, "睡眠定时结束，已暂停播放")
    }

    fun start(ctx: Context, minutes: Int) {
        if (minutes <= 0) {
            cancel()
            return
        }
        appCtx = ctx.applicationContext
        // 上一轮可能正处在渐弱中：这时候直接改定时，音量会停在渐弱的那一刻
        // （比如 0.4），之后整段时间都是小声，而且没有任何入口能把它拉回来——
        // 先把音量还给「纯 ReplayGain」基准，再按新时长重新起表
        val wasFading = isFading
        handler.removeCallbacks(fire)
        handler.removeCallbacks(fadeTick)
        isFading = false
        if (wasFading) {
            PlayerHub.applyVolume(1f)
            Fade.refresh()
        }
        val total = minutes * 60_000L
        deadline = System.currentTimeMillis() + total
        // 短定时（比如 1 分钟）也要留一点渐弱时间，但不能一开就渐弱
        fadeMs = minOf(FADE_MS, total / 4).coerceAtLeast(1L)
        handler.postDelayed(fadeTick, total - fadeMs)
        handler.postDelayed(fire, total)
    }

    fun cancel() {
        val wasFading = isFading
        val hadTimer = deadline != 0L
        deadline = 0L
        isFading = false
        handler.removeCallbacks(fadeTick)
        handler.removeCallbacks(fire)
        // 这条以前无条件把音量写回 1f：定时根本没过、或者压根没开定时的时候点一下
        // 「关闭定时」（菜单里这一项永远都在），正在曲尾淡出的那一秒就被顶回满音量，
        // 听得出来"啪"一下。音量平时归交叉淡入淡出/回放增益管，这里只在真的接管过
        // （渐弱中）时才还回去，并且顺序必须是先复位再让 Fade 按当前位置重算
        if (!wasFading) {
            if (hadTimer) Log.d("SleepTimer", "cancel: 未在渐弱，音量交给 Fade")
            return
        }
        PlayerHub.applyVolume(1f)
        Fade.refresh()
    }
}
