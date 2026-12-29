package cc.fornow.music.play

import android.os.Handler
import android.os.Looper
import cc.fornow.music.App

/**
 * 交叉淡入淡出（软过渡）。
 *
 * ExoPlayer 本身不支持音频重叠式 crossfade，这里做的是"人工增益":
 * 一首歌最后 N 秒线性降到 0、下一首开头 N 秒线性升回 1。
 * N = 0 时什么都不做，并把音量复位成 1，避免关闭功能后残留半音量。
 * 无缝播放（gapless）由 ExoPlayer 自己保证，与本类无关。
 */
object Fade {

    private val handler = Handler(Looper.getMainLooper())
    private var running = false

    /**
     * 一拍的间隔。
     * 真正在淡入/淡出时才需要 120ms 的细腻度；歌中间那两三分钟增益恒为 1，
     * 以前照样每 120ms 醒一次去读 position/duration 再写一遍同样的音量——
     * 一首 4 分钟的歌有 3 分半都是这种空转。非淡变区放慢到 500ms，
     * 进入淡出窗口最多晚半拍，按 3 秒淡变算就是音量从 1.0 起跳差一档，听不出来。
     */
    private const val TICK_FAST = 120L
    private const val TICK_IDLE = 500L

    /** 表在不在跑：别的模块改完增益要判断"能不能立刻写音量"，别把淡变打断 */
    val isRunning: Boolean get() = running

    private val tick = object : Runnable {
        override fun run() {
            val p = PlayerHub.exoOrNull
            if (p == null) {
                // 播放器没了就别让 running 卡在 true，下次起表会以为还在跑
                running = false
                return
            }
            // 睡眠定时正在渐弱时让位：两个音量控制器抢同一个人会把音量弹回去
            if (SleepTimer.isFading) {
                // 让位期间暂停了就别再空转：恢复播放时 onIsPlayingChanged 会重新起表
                if (p.isPlaying) handler.postDelayed(this, 300) else running = false
                return
            }
            // 没在播放就不写音量：onMediaItemTransition 在暂停状态下也会 refresh，
            // 首帧算出来 pos≈0 的增益是 0.04，等于把用户暂停时的音量改成 4%。
            // 停在上一帧的增益即可，恢复播放时 onIsPlayingChanged 会重新起表
            if (!p.isPlaying) {
                running = false
                return
            }
            val fadeMs = App.settings.crossfadeSec * 1000L
            if (fadeMs <= 0L) {
                // 关闭淡入淡出时也要守住 ReplayGain 基准，不能直接写 1f
                PlayerHub.applyVolume(1f)
                running = false
                return
            }
            val dur = p.duration
            val pos = p.currentPosition
            var gain = 1f
            // 淡变时长不能超过歌长的 1/3：设了 5 秒淡变去放一段 3 秒的提示音时，
            // 原来整首都落在淡出/淡入区间里，音量最高只有 30%，听起来像"这歌声音特别小"。
            // 按歌长压缩之后，短歌中间至少有 1/3 是满音量
            val fade = if (dur > 0) minOf(fadeMs, dur / 3) else fadeMs
            var inFade = false
            if (fade > 0L) {
                if (dur > 0 && pos > dur - fade) {
                    gain = ((dur - pos).toFloat() / fade).coerceIn(0f, 1f)
                    inFade = true
                }
                if (pos >= 0 && pos < fade) {
                    // 起手不要从绝对 0 开始，否则会有一小段"没声音"的错觉
                    gain = minOf(gain, (pos.toFloat() / fade).coerceIn(0.04f, 1f))
                    inFade = true
                }
            }
            PlayerHub.applyVolume(gain)
            // 暂停/缓冲时不要继续空转；不在淡变区间时放慢到 500ms（见 TICK_IDLE）
            if (running && p.isPlaying) {
                handler.postDelayed(this, if (inFade) TICK_FAST else TICK_IDLE)
            } else {
                running = false
            }
        }
    }

    fun start() {
        if (App.settings.crossfadeSec <= 0) {
            stop()
            return
        }
        running = true
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(tick)
        // 收尾回到"纯 ReplayGain"基准，而不是绝对 1f
        PlayerHub.applyVolume(1f)
    }

    /** 播放/暂停/切歌后重新起表；暂停时停在当前增益，不硬拉回 1 */
    fun refresh() {
        if (App.settings.crossfadeSec <= 0) stop() else start()
    }
}
