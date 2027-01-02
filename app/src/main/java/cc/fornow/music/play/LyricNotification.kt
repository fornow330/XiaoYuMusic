package cc.fornow.music.play

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import kotlinx.coroutines.launch

/**
 * 通知栏歌词：自己实现 Media3 的 MediaNotification.Provider，把「正在唱的那一句」放到通知正文。
 *
 * 只用官方 ActionFactory 造上一首/播放暂停/下一首三个动作，不走自绘按钮，
 * 避免自己拼 PendingIntent 把媒体按钮弄坏。
 * 通知 ID 与默认通知一致（1001），否则会同时出现两条媒体通知。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class LyricNotificationProvider(private val host: PlaybackService) : MediaNotification.Provider {

    override fun createNotification(
        session: MediaSession,
        customLayout: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        callback: MediaNotification.Provider.Callback,
    ): MediaNotification {
        // 只留 host：歌词变化时 LyricTicker 通过它重建通知。
        // session / factory 记了但从没被读过，重建走 onUpdateNotification 就够了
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
        val liked = track?.let { cc.fornow.music.data.Collect.isFavorite(it.path) } == true
        val b = NotificationCompat.Builder(ctx, CHANNEL)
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
            .addAction(
                factory.createCustomAction(
                    session,
                    icon(if (liked) R.drawable.ic_heart else R.drawable.ic_heart_outline),
                    if (liked) "取消喜欢" else "喜欢",
                    PlaybackService.ACTION_LIKE,
                    Bundle.EMPTY
                )
            )
        // 通知栏/锁屏上的封面（QQ 音乐、网易云都是这张大图）：以前只有文字，
        // 系统通知里光秃秃的，锁屏也不显示专辑图
        if (track != null) {
            // 主线程绝不在这里读文件/解码封面：歌词每换一行都会重建通知。
            // 命中缓存就直接贴大图，没命中先不贴，后台解完再刷新一次通知补上
            coverBitmap(ctx, track)?.let { b.setLargeIcon(it) }
            val accent = cc.fornow.music.util.Skin.peek(track)
            if (accent != null) {
                // 只设 accent 色，不要 setColorized(true)：那是给纯自定义 RemoteViews 用的，
                // 挂在 MediaStyle 上时 MIUI/EMUI 会把整条通知刷成一块纯色，
                // 标题和歌词行跟着变成同色系，正文直接看不清
                b.setColor(accent)
            } else {
                cc.fornow.music.util.Skin.prefetch(ctx, track)
            }
        }
        return b.build()
    }

    /**
     * 封面大图：主线程只查内存缓存，绝不在这里读文件/解码。
     * 以前是"缓存没命中就当场 decodeFile"，而通知每 800ms 就重建一次，
     * 换歌第一行歌词时会在主线程解一张 512px 图（读盘 + 解码），能明显顿一下。
     * 现在未命中就丢给后台解一次，解完刷新通知，下一次重建自然贴上。
     */
    private fun coverBitmap(ctx: Context, track: cc.fornow.music.data.Track): Bitmap? {
        val src = cc.fornow.music.util.Covers.source(track) ?: return null
        val key = src.toString()
        synchronized(coverLock) {
            if (key == coverKey) return coverCache
        }
        if (!coverPending.add(key)) return null
        val app = ctx.applicationContext
        cc.fornow.music.App.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val bmp = decodeCover(app, src)
                synchronized(coverLock) {
                    coverKey = key
                    coverCache = bmp
                }
                // 解完立刻让通知重建一次，封面不用等下一行歌词才出现
                host.refreshNotification()
            } finally {
                coverPending.remove(key)
            }
        }
        return null
    }

    /** 按 512px 上限采样解码；只在后台线程调用 */
    private fun decodeCover(ctx: Context, src: Any): Bitmap? = runCatching {
        when (src) {
            is java.io.File -> {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(src.absolutePath, opts)
                if (opts.outWidth <= 0) return@runCatching null
                var scale = 1
                while (opts.outWidth / scale > 512) scale *= 2
                BitmapFactory.decodeFile(
                    src.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = scale }
                )
            }
            // 同 Skin：content:// 的封面可能几千像素，固定 2 倍降采样后仍是一张上千万像素的位图，
            // 塞进通知大图纯属浪费内存（还可能 OOM）。先读图头，再按 512px 目标选采样倍数
            is android.net.Uri -> {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                ctx.contentResolver.openInputStream(src)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
                if (bounds.outWidth <= 0) return@runCatching null
                var uriScale = 1
                while (bounds.outWidth / uriScale > 512) uriScale *= 2
                ctx.contentResolver.openInputStream(src)?.use { input ->
                    BitmapFactory.decodeStream(
                        input, null,
                        BitmapFactory.Options().apply { inSampleSize = uriScale }
                    )
                }
            }
            else -> null
        }
    }.getOrNull()

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        // 通知每 800ms 就会重建一次，getNotificationChannel 是跨进程调用：
        // 建过一次就记下来，别每轮都去问一遍系统
        if (channelReady) return
        val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(CHANNEL) != null) {
            channelReady = true
            return
        }
        val ch = NotificationChannel(CHANNEL, "歌词通知", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
            description = "在通知栏显示当前播放的歌词行"
        }
        mgr.createNotificationChannel(ch)
        channelReady = true
    }

    companion object {
        const val ID = 1001
        // 历史渠道（xy_music_play / xy_music_lyric）一旦被用户在系统里单独关过，
        // 渠道重要性就再也提不回来，媒体卡会一直静默。换一个干净的渠道名，
        // 老渠道残留不影响新渠道重新按 LOW 建
        const val CHANNEL = "xy_music_media_v1"

        /** 通知大图缓存：同一首歌只解一次，歌词换行重建通知时直接复用 */
        private val coverLock = Any()
        private var coverKey: String? = null
        private var coverCache: Bitmap? = null
        /** 已经排队在后台解的封面键，避免每 800ms 重复排队 */
        private val coverPending = java.util.Collections.synchronizedSet(HashSet<String>())
        /** 通知渠道已确认存在，避免每条通知重建都做一次跨进程查询 */
        @Volatile
        private var channelReady = false
    }
}

/**
 * 歌词刷新：每 800ms 比对一次当前句，变了才让服务重建通知。
 * 重建走 MediaSessionService.onUpdateNotification（公开方法），不自己 notify，
 * 免得跟前台通知抢同一个 ID。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object LyricTicker {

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
        // 同桌面歌词：键用歌词原文，别用 hashCode——撞哈希时通知栏会一直滚上一首的词
        val raw = track.lyricsRaw
        if (raw != linesKey) {
            linesKey = raw
            lines = Lyrics.parseCached(raw)
        }
        if (lines.isEmpty()) {
            // 有纯文本歌词只是没有时间轴，说"暂无歌词"会让人以为补全没生效
            return if (track.lyricsRaw.isNullOrBlank()) "♪ 暂无歌词"
            else "♪ ${track.displayTitle}"
        }
        val pos = (PlayerHub.exoOrNull?.currentPosition ?: 0L) - cc.fornow.music.util.lyricOffsetOf(track)
        val idx = Lyrics.indexAt(lines, pos)
        return when {
            idx < 0 -> "♪ 前奏"
            else -> lines[idx].text.ifBlank { "♪ 间奏" }
        }
    }
}
