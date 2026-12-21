package cc.fornow.music.play

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import cc.fornow.music.App
import cc.fornow.music.R
import cc.fornow.music.ui.PlayerActivity

class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private var defaultProvider: DefaultMediaNotificationProvider? = null
    private var lyricProvider: LyricNotificationProvider? = null

    override fun onCreate() {
        super.onCreate()
        INSTANCE = this
        val intent = Intent(this, PlayerActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val provider = DefaultMediaNotificationProvider.Builder(this)
            .setChannelId("xy_music_play")
            .setChannelName(R.string.notification_channel_name)
            .setNotificationId(LyricNotificationProvider.ID)
            .build()
        provider.setSmallIcon(R.drawable.ic_music)
        defaultProvider = provider
        lyricProvider = LyricNotificationProvider(this)
        // 开着通知栏歌词就用自定义通知，否则保持系统默认样式
        setMediaNotificationProvider(if (App.settings.notifyLyric) lyricProvider!! else provider)

        mediaSession = MediaSession.Builder(this, PlayerHub.player(this))
            .setSessionActivity(pending)
            .build()
        // 上次开着桌面歌词，服务起来就恢复（权限被收回时 show() 自己会放弃）
        if (App.settings.desktopLyrics) DesktopLyrics.show(this)
        if (App.settings.notifyLyric) LyricTicker.start(this)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    /** 歌词行变了：让系统重建前台通知（走公开的 onUpdateNotification，不自己 notify） */
    fun refreshNotification() {
        val s = mediaSession ?: return
        runCatching { onUpdateNotification(s) }
    }

    /** 设置里切换「通知栏歌词」后立刻生效，不用重启服务 */
    fun applyNotifMode() {
        val d = defaultProvider ?: return
        val l = lyricProvider ?: return
        runCatching {
            setMediaNotificationProvider(if (App.settings.notifyLyric) l else d)
        }
        if (App.settings.notifyLyric) LyricTicker.start(this) else LyricTicker.stop()
        refreshNotification()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 正在播放就继续；已暂停还从最近任务划掉，就收掉通知和服务
        if (!PlayerHub.isPlayingNow()) stopSelf()
    }

    override fun onDestroy() {
        DesktopLyrics.hide()
        LyricTicker.stop()
        LyricTicker.session = null
        LyricTicker.factory = null
        LyricTicker.host = null
        mediaSession?.release()
        mediaSession = null
        INSTANCE = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var INSTANCE: PlaybackService? = null
            private set
    }
}
