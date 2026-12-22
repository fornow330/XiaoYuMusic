package cc.fornow.music.play

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import cc.fornow.music.R
import cc.fornow.music.data.Lyrics

/**
 * 通知栏歌词：自己实现 Media3 的 MediaNotification.Provider，把「正在唱的那一句」放到通知正文。
 *
 * 只用官方 ActionFactory 造上一首/播放暂停/下一首三个动作，不走自绘按钮，
 * 避免自己拼 PendingIntent 把媒体按钮弄坏。
 * 通知 ID 与默认通知一致（1001），否则会同时出现两条媒体通知。
 */
class LyricNotificationProvider(private val host: PlaybackService) : MediaNotification.Provider {

    override fun createNotification(
        session: MediaSession,
        customLayout: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        callback: MediaNotification.Provider.Callback,
    ): MediaNotification {
        // 记下来：歌词变化时 LyricTicker 要用它们重建通知
        LyricTicker.session = session
        LyricTicker.factory = actionFactory
        LyricTicker.host = host
        ensureChannel(host)
        return MediaNotification(ID, build(host, session, actionFactory))
    }

    override fun handleCustomCommand(session: MediaSession, customAction: String, extras: Bundle): Boolean =
        false

    private fun build(
        ctx: Context,
        session: MediaSession,
        factory: MediaNotification.ActionFactory,
    ): Notification {
        val p = session.player
        val track = PlayerHub.current(ctx)
        val playing = p.playWhenReady && p.playbackState != Player.STATE_ENDED
        val line = LyricTicker.lineOf(ctx)
        val icon = { res: Int -> IconCompat.createWithResource(ctx, res) }
        return NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_music)
            .setContentTitle(track?.displayTitle ?: ctx.getString(R.string.app_name))
            .setContentText(line)
            .setSubText(track?.displayArtist)
            .setContentIntent(session.sessionActivity)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            // 播放中锁住通知，暂停后允许滑掉
            .setOngoing(playing)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            // 用 media3 自带的 MediaStyle：它会把这个通知正确关联到会话，系统才能认成媒体通知
            .setStyle(
                androidx.media3.session.MediaStyleNotificationHelper.MediaStyle(session)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .addAction(
                factory.createMediaAction(
                    session, icon(R.drawable.ic_prev), "上一首",
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
                )
            )
            .addAction(
                factory.createMediaAction(
                    session,
                    icon(if (playing) R.drawable.ic_pause else R.drawable.ic_play),
                    if (playing) "暂停" else "播放",
                    Player.COMMAND_PLAY_PAUSE
                )
            )
            .addAction(
                factory.createMediaAction(
                    session, icon(R.drawable.ic_next), "下一首",
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
                )
            )
            .build()
    }

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(CHANNEL) != null) return
        val ch = NotificationChannel(CHANNEL, "歌词通知", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
            description = "在通知栏显示当前播放的歌词行"
        }
        mgr.createNotificationChannel(ch)
    }

    companion object {
        const val ID = 1001
        const val CHANNEL = "xy_music_lyric"
    }
}

/**
 * 歌词刷新：每 800ms 比对一次当前句，变了才让服务重建通知。
 * 重建走 MediaSessionService.onUpdateNotification（公开方法），不自己 notify，
 * 免得跟前台通知抢同一个 ID。
 */
object LyricTicker {

    @Volatile
    var session: MediaSession? = null

    @Volatile
    var factory: MediaNotification.ActionFactory? = null

    @Volatile
    var host: PlaybackService? = null

    private val handler = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private var lastLine: String? = null

    private var linesKey: String? = null
    private var lines: List<Lyrics.Line> = emptyList()

    val running: Boolean get() = appCtx != null

    fun start(ctx: Context) {
        appCtx = ctx.applicationContext
        handler.removeCallbacks(tick)
        lastLine = null
        handler.post(tick)
    }

    fun stop() {
        appCtx = null
        lastLine = null
        handler.removeCallbacks(tick)
    }

    private val tick = object : Runnable {
        override fun run() {
            val c = appCtx ?: return
            runCatching {
                val line = lineOf(c)
                if (line != lastLine) {
                    lastLine = line
                    host?.refreshNotification()
                }
            }
            // 暂停时歌词不会变，没必要每 800ms 醒一次；放到 3 秒一次，恢复播放立刻回到 800ms
            handler.postDelayed(this, if (PlayerHub.isPlayingNow()) 800 else 3000)
        }
    }

    /** 当前应显示的歌词行：无时间轴歌词时给提示，不留空白正文 */
    fun lineOf(ctx: Context): String {
        val track = PlayerHub.current(ctx) ?: return "小羽音乐"
        val key = track.path + "|" + (track.meta?.lyrics?.hashCode() ?: 0) + "|" + (track.meta?.lyrOffsetMs ?: 0)
        if (key != linesKey) {
            linesKey = key
            lines = Lyrics.parseCached(track.meta?.lyrics)
        }
        if (lines.isEmpty()) {
            // 有纯文本歌词只是没有时间轴，说"暂无歌词"会让人以为补全没生效
            return if (track.meta?.lyrics.isNullOrBlank()) "♪ 暂无歌词"
            else "♪ ${track.displayTitle}"
        }
        val pos = PlayerHub.player(ctx).currentPosition - (track.meta?.lyrOffsetMs ?: 0)
        val idx = Lyrics.indexAt(lines, pos)
        return when {
            idx < 0 -> "♪ 前奏"
            else -> lines[idx].text.ifBlank { "♪ 间奏" }
        }
    }
}
