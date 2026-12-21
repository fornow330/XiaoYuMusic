package cc.fornow.music.play

import android.content.Context
import android.os.Handler
import android.os.Looper
import cc.fornow.music.ui.Dialogs

/**
 * 睡眠定时：到点暂停播放。
 * 用主线程 Handler 计时，进程被杀就不再生效（本地播放器可以接受，不需要闹钟级精确）。
 */
object SleepTimer {

    private val handler = Handler(Looper.getMainLooper())
    private var deadline = 0L
    private var appCtx: Context? = null

    val isActive: Boolean get() = deadline > System.currentTimeMillis()

    /** 剩余分钟（向上取整），未开启返回 0 */
    val remainingMinutes: Int
        get() {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return 0
            return ((left + 59_999L) / 60_000L).toInt()
        }

    private val fire = object : Runnable {
        override fun run() {
            deadline = 0L
            val c = appCtx ?: return
            PlayerHub.pause()
            Dialogs.toast(c, "睡眠定时结束，已暂停播放")
        }
    }

    fun start(ctx: Context, minutes: Int) {
        if (minutes <= 0) {
            cancel()
            return
        }
        appCtx = ctx.applicationContext
        handler.removeCallbacks(fire)
        deadline = System.currentTimeMillis() + minutes * 60_000L
        handler.postDelayed(fire, minutes * 60_000L)
    }

    fun cancel() {
        deadline = 0L
        handler.removeCallbacks(fire)
    }
}
