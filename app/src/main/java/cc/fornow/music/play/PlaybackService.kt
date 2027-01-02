package cc.fornow.music.play

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import cc.fornow.music.App
import cc.fornow.music.R
import cc.fornow.music.ui.PlayerActivity
import kotlinx.coroutines.launch

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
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
            .setChannelId(LyricNotificationProvider.CHANNEL)
            .setChannelName(R.string.notification_channel_name)
            .setNotificationId(LyricNotificationProvider.ID)
            .build()
        provider.setSmallIcon(R.drawable.ic_music)
        defaultProvider = provider
        val lyric = LyricNotificationProvider(this)
        lyricProvider = lyric
        // Android 13 起通知栏媒体卡和锁屏都由系统按会话自己画，我们塞进去的正文它不看，
        // 自定义通知在这类系统上反而可能因为样式差异整条不显示。13 及以上统一交给系统默认，
        // 歌词在 12L 及以下才走自定义通知的正文
        setMediaNotificationProvider(if (useLyricNotif()) lyric else provider)

        // 系统媒体卡（Android 13 的通知卡、锁屏、车机、耳机按键）只认这里的 CommandButton，
        // 我们自己通知里 addAction 的按钮它一概不看。不声明的话，那里就只剩一个播放/暂停
        val layout = listOf(
            CommandButton.Builder(CommandButton.ICON_PREVIOUS)
                .setPlayerCommand(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .setDisplayName("上一首")
                .build(),
            CommandButton.Builder(CommandButton.ICON_NEXT)
                .setPlayerCommand(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .setDisplayName("下一首")
                .build()
        )
        val session = MediaSession.Builder(this, PlayerHub.player(this))
            .setSessionActivity(pending)
            .setCustomLayout(layout)
            .setCallback(object : MediaSession.Callback {
                // 自定义命令默认不在允许列表里，不放开的话通知上的「喜欢」按了没反应
                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo
                ): MediaSession.ConnectionResult {
                    val base = super.onConnect(session, controller)
                    // 服务现在对系统开放了，系统 UI 是可信的；第三方应用只给播放控制，
                    // 「喜欢」这种会改写用户数据的自定义命令不开放
                    if (!controller.isTrusted) return base
                    val cmds = base.availableSessionCommands.buildUpon()
                        .add(SessionCommand(ACTION_LIKE, Bundle.EMPTY))
                        .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(cmds)
                        .setAvailablePlayerCommands(base.availablePlayerCommands)
                        .build()
                }

                // 通知栏/锁屏上的「喜欢」按钮走自定义命令回服务里改收藏
                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: Bundle
                ): ListenableFuture<SessionResult> {
                    if (customCommand.customAction == ACTION_LIKE) {
                        PlayerHub.current(this@PlaybackService)?.let { t ->
                            cc.fornow.music.data.Collect.toggleFavorite(t.path)
                            // 通知按钮上的喜欢状态要立刻落盘，进程被回收也不丢。
                            // 写盘放后台：这里是主线程的通知回调，别让它卡一下
                            App.scope.launch { runCatching { cc.fornow.music.data.Collect.flushNow() } }
                        }
                        // 按钮图标和文案跟着变
                        refreshNotification()
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    // 要用 SessionError 里的错误码：SessionResult 上那个同名常量不是合法值，
                    // 控制器那边会把它当成"未知结果"，以后 media3 收紧校验还会直接抛异常
                    return Futures.immediateFuture(
                        SessionResult(SessionError.ERROR_NOT_SUPPORTED)
                    )
                }
            })
            .build()
        mediaSession = session
        // 关键：不调 addSession() 的话 MediaSessionService 内部根本没有这个会话的引用，
        // 它也就不会去监听播放器、不会 post 媒体通知、更不会 startForeground。
        // 表现就是——会话是好的（耳机/蓝牙能控），播放正常，但通知栏和锁屏一条通知都没有，
        // 通知渠道甚至一直没被创建。v0.5.145 之前正是漏了这一句
        addSession(session)
        // 上次开着桌面歌词，服务起来就恢复（权限被收回时 show() 自己会放弃）
        if (App.settings.desktopLyrics) DesktopLyrics.show(this)
        if (useLyricNotif()) LyricTicker.start(this)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    /**
     * 歌词行变了：让系统重建前台通知（走公开的 onUpdateNotification，不自己 notify）。
     *
     * Media3 的 onUpdateNotification 必须主线程调用。调用方不止 LyricTicker（主线程 Handler），
     * 还有通知大图的后台解码回调；在 IO 线程直接调会被 runCatching 静默吞掉，
     * 表现为「只有第一首有封面，之后换的歌大图一直不出现」。这里统一派发到主线程。
     */
    fun refreshNotification() {
        val s = mediaSession ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { onUpdateNotification(s) }
        } else {
            mainHandler.post {
                // 期间服务可能已销毁，重新取一次
                mediaSession?.let { runCatching { onUpdateNotification(it) } }
            }
        }
    }

    /** 设置里切换「通知栏歌词」后立刻生效，不用重启服务 */
    fun applyNotifMode() {
        val d = defaultProvider ?: return
        val l = lyricProvider ?: return
        runCatching {
            setMediaNotificationProvider(if (useLyricNotif()) l else d)
        }
        if (useLyricNotif()) LyricTicker.start(this) else LyricTicker.stop()
        refreshNotification()
    }

    /**
     * 自检用：把"服务/会话/通知"这一层的关键状态压成一行。
     * 用户报"通知栏和锁屏都没有媒体卡"时，光看权限看不出来，得知道会话到底建没建、
     * 通知走的是系统媒体卡还是我们自己那条歌词通知
     */
    fun debugInfo(): String {
        val s = mediaSession
        if (s == null) return "服务在、会话没建（onCreate 里 session 为 null）"
        val p = PlayerHub.exoOrNull
        val playing = p?.isPlaying == true || p?.playWhenReady == true
        return "会话已建（sessionId=" + s.id + "）；" +
            (if (useLyricNotif()) "通知走自定义歌词通知" else "通知走系统媒体卡") +
            "；播放器 " + (p?.mediaItemCount ?: 0) + " 首；" +
            (if (playing) "在播/待播" else "暂停")
    }

    /** 是否用自定义歌词通知：Android 13 及以上一律交给系统媒体卡 */
    private fun useLyricNotif(): Boolean =
        App.settings.notifyLyric && android.os.Build.VERSION.SDK_INT < 33

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 正在播放就继续；已暂停还从最近任务划掉，就收掉通知和服务。
        // 用 isActiveNow 而不是 isPlayingNow：缓冲中 isPlaying 还是 false，
        // 划掉任务的瞬间正在缓冲，服务会被收掉、音乐直接断
        if (!PlayerHub.isActiveNow()) stopSelf()
    }

    override fun onDestroy() {
        // 只在用户已经把「桌面歌词」关掉时才收浮窗。
        // 以前无条件 hide：暂停后从最近任务划掉，浮窗没了，设置里却还显示开着，
        // 用户只能先关再开一次才恢复
        if (!App.settings.desktopLyrics) DesktopLyrics.hide()
        LyricTicker.stop()
        LyricTicker.host = null
        mediaSession?.let {
            runCatching { removeSession(it) }
            it.release()
        }
        mediaSession = null
        INSTANCE = null
        super.onDestroy()
    }

    companion object {
        private val mainHandler = Handler(Looper.getMainLooper())

        const val ACTION_LIKE = "cc.fornow.music.LIKE"

        @Volatile
        var INSTANCE: PlaybackService? = null
            private set
    }
}
