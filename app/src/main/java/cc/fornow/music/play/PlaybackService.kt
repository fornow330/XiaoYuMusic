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

    override fun onCreate() {
        super.onCreate()
        val intent = Intent(this, PlayerActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val provider = DefaultMediaNotificationProvider.Builder(this)
            .setChannelId("xy_music_play")
            .setChannelName(R.string.notification_channel_name)
            .setNotificationId(1001)
            .build()
        provider.setSmallIcon(R.drawable.ic_music)
        setMediaNotificationProvider(provider)
        mediaSession = MediaSession.Builder(this, PlayerHub.player(this))
            .setSessionActivity(pending)
            .build()
        // 上次开着桌面歌词，服务起来就恢复（权限被收回时 show() 自己会放弃）
        if (App.settings.desktopLyrics) DesktopLyrics.show(this)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 正在播放就继续；已暂停还从最近任务划掉，就收掉通知和服务
        if (!PlayerHub.isPlayingNow()) stopSelf()
    }

    override fun onDestroy() {
        DesktopLyrics.hide()
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }
}
