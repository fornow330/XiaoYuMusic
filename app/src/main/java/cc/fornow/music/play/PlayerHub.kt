package cc.fornow.music.play

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import cc.fornow.music.App
import cc.fornow.music.data.ApeCache
import cc.fornow.music.data.ApeCodec
import cc.fornow.music.data.Track
import cc.fornow.music.ui.Dialogs
import cc.fornow.music.util.Covers
import cc.fornow.music.util.isUnknown
import java.io.File
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * 全局唯一的播放器实例：UI 直接操作它，PlaybackService 用 MediaSession 包住它出通知/锁屏控制。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object PlayerHub {

    private var exo: ExoPlayer? = null

    /** 只读句柄：淡入淡出/音量这类每 100ms 都要碰的调用，不要为它把播放器创建出来 */
    val exoOrNull: ExoPlayer? get() = exo

    /**
     * 当前曲目的回放增益系数（1.0 = 不调整）。
     * 交叉淡入淡出和睡眠定时都在改音量，它们必须以这里为基准去乘，
     * 否则淡入淡出收尾把音量写回 1f，会把 ReplayGain 一秒钟内抹掉。
     */
    @Volatile
    var rgGain: Float = 1f
        private set

    /** 上次真正写进播放器的音量与对应的播放器实例（见 applyVolume） */
    private var volApplied = -1f
    private var volOwner: ExoPlayer? = null

    /** 统一音量入口：factor 是"淡入淡出/渐弱"的相对量，rgGain 是曲子固有增益 */
    fun applyVolume(factor: Float) {
        val want = (factor * rgGain).coerceAtLeast(0f)
        // volume 只能表达 0~1，正增益（factor>1，比如 ReplayGain 的 +6dB）以前被这里
        // 的 coerceIn 静默吃掉，"回放增益"实际只降不升。超出的部分交给会话级增益
        val v = want.coerceIn(0f, 1f)
        val p = exo
        // 淡入淡出每 120ms 调一次，而歌中间那段增益恒为 1：以前每拍都往 ExoPlayer 写一次
        // 一模一样的 volume（内部会走一遍音量变更并通知事件）。数值没变、播放器也没换就不写。
        // 播放器被重建时 volume 会回到 1，所以还要比实例，不能只看数值
        if (p !== volOwner || v != volApplied) {
            volOwner = p
            volApplied = v
            p?.volume = v
        }
        RgBoost.setGain(want)
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * 每次 play() 自增。ape 转码要十几秒，回调回来时用户很可能已经点了别的歌，
     * 拿旧 token 的回调必须放弃，否则会把队列抢回之前那一份
     */
    @Volatile private var playToken = 0

    /** 连着头几首都解不了（整批格式都不支持）时，自动跳歌只会一首首空转，到上限就停下 */
    private var failStreak = 0
    private val MAX_FAIL_STREAK = 3
    /** 上一条错误提示的曲目与时刻：主界面和播放页都挂着监听，别让它弹两遍 */
    @Volatile private var lastErrPath: String? = null
    @Volatile private var lastErrAt = 0L

    /**
     * 一首歌解不了时：说清楚是哪首、什么格式，然后自动跳到下一首。
     * 以前只在界面上弹一条 toast 就停在这一首，顺序播放也跟着一起卡住，
     * 用户只能自己一首首手动跳过；遇到曲库里成批的 ape/wma/midi 就完全没法听。
     */
    private fun onTrackError(ctx: Context, error: PlaybackException) {
        val cur = runCatching { current(ctx) }.getOrNull()
        val path = cur?.path.orEmpty()
        // .ape：报错是正常的（播放器没有 ape 解码器）。转码后按原队列位置重播，
        // 而不是像其它格式那样跳到下一首——用户点的是这首，就该听到这首
        if (cur != null && ApeCodec.isApe(path) && !ApeCache.has(ctx, path)) {
            lastErrPath = path
            lastErrAt = android.os.SystemClock.elapsedRealtime()
            failStreak = 0
            mainHandler.post { Dialogs.toast(ctx, "这首是 .ape，正在转成可播放的 m4a…") }
            ApeCache.ensure(ctx, cur) { ok, msg ->
                if (!ok) {
                    mainHandler.post { Dialogs.toast(ctx, msg ?: "这首 .ape 转码失败") }
                    return@ensure
                }
                // 换了 uri 必须重建时间线才会用上缓存文件，原地 seek 还是原来那条。
                // 但转码这十几秒里用户可能已经切到别的歌了，只在这一首仍是当前曲时才重播
                val q = queue
                val i = currentIndex(ctx).takeIf { it in q.indices }
                    ?: q.indexOfFirst { it.path == path }
                if (q.isNotEmpty() && i in q.indices && q[i].path == path) {
                    mainHandler.post { play(ctx, q, i) }
                }
            }
            return
        }
        val file = path.substringAfterLast('/')
        val name = file.substringBeforeLast('.').ifBlank { "这首歌" }
        val ext = file.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val why = if (ext.isNotEmpty()) ".$ext ${error.errorCodeName}" else error.errorCodeName
        val now = android.os.SystemClock.elapsedRealtime()
        // 同一首在 1.5 秒内重试出来的错误只提示一次（错误回调可能连着来好几次）
        val show = path != lastErrPath || now - lastErrAt > 1500
        if (show) {
            lastErrPath = path
            lastErrAt = now
        }
        failStreak++
        if (failStreak >= MAX_FAIL_STREAK) {
            failStreak = 0
            mainHandler.post {
                runCatching { pause() }
                if (show) Dialogs.toast(ctx, "连续 $MAX_FAIL_STREAK 首都无法播放，已暂停（$why）——这些格式可能不被支持")
            }
            return
        }
        mainHandler.post {
            val jumped = runCatching { next(ctx) }.getOrDefault(false)
            if (show) {
                Dialogs.toast(
                    ctx,
                    "「$name」无法播放（$why）" + if (jumped) "，已自动跳到下一首" else "；队列里没有下一首"
                )
            }
        }
    }

    /**
     * @param applyNow 改完立刻把音量按新基准重设一次。
     *                 切歌那条路不用（紧随其后的 Fade.refresh 会写音量），
     *                 但「开关回放增益」「恢复备份」这类用户动作必须马上听到变化：
     *                 以前只改 rgGain 不重设 volume，关掉开关后耳机里还是那把压低的声音，
     *                 要等到下次切歌/淡入淡出 tick 才恢复，看着像开关没生效。
     */
    fun refreshGain(applyNow: Boolean = false) {
        val c = appCtx
        val t = if (c != null) runCatching { current(c) }.getOrNull() else null
        if (t == null || !App.settings.replayGain) {
            rgGain = 1f
            // 淡变/渐弱还在跑就别抢音量，它们每一拍都会按新基准重算
            if (applyNow && !Fade.isRunning && !SleepTimer.isFading) applyVolume(1f)
            return
        }
        // 缓存命中直接设（常见情况，零 IO）
        cc.fornow.music.data.ReplayGain.peek(t.path)?.let {
            rgGain = it
            if (applyNow && !Fade.isRunning && !SleepTimer.isFading) applyVolume(1f)
            return
        }
        // 缓存没命中：这里在主线程（切歌的 onMediaItemTransition），绝不能当场读
        // 最多 1MB 的 ID3 标签——那一下就是换歌时的卡顿。先按原始音量起播，后台算完再补
        rgGain = 1f
        val path = t.path
        App.scope.launch {
            val f = runCatching { cc.fornow.music.data.ReplayGain.factorOf(path) }.getOrDefault(1f)
            mainHandler.post {
                val ctx = appCtx ?: return@post
                // 算完可能已经切到别的歌了，只对还是这首的时候生效
                if (runCatching { current(ctx)?.path }.getOrNull() == path) {
                    rgGain = f
                    Fade.refresh()
                }
            }
        }
    }

    /** 界面监听的登记表：播放器晚于 Activity 创建，建好后再统一挂上去 */
    private val uiListeners = java.util.concurrent.CopyOnWriteArrayList<Player.Listener>()
    private val attached = java.util.Collections.synchronizedSet(HashSet<Player.Listener>())

    fun addUiListener(l: Player.Listener) {
        if (!uiListeners.contains(l)) uiListeners.add(l)
        val p = exo ?: return
        if (attached.add(l)) p.addListener(l)
    }

    fun removeUiListener(l: Player.Listener) {
        uiListeners.remove(l)
        if (attached.remove(l)) exo?.removeListener(l)
    }

    /** 封面 content:// 的缓存：列表几千首时不要每首都走一遍 FileProvider + 文件 stat */
    private val artCache = HashMap<String, Uri?>()
    /** 上一次计进播放次数的条目与时刻：用来认出"原地刷新元数据"带来的假 transition */
    private var lastCountedPath: String? = null
    private var lastCountedAt = 0L

    /** 建时间线要用 Context（随机播放下拖动排序要重建），play() 时记一份 */
    private var appCtx: Context? = null

    @Volatile
    var queue: List<Track> = emptyList()
        private set

    fun player(context: Context): ExoPlayer {
        var p = exo
        if (p == null) {
            // 增益/切歌回调里要按 context 反查当前曲目，这里先把 ctx 记下来
            appCtx = context.applicationContext
            // 在音频链路里挂一个 PCM 采集器（PcmTap）：波形/频谱直接用解码后的原始 PCM，
            // 不依赖系统的 Visualizer，也就不需要麦克风权限、不受 ROM 限制。
            // 播放速度（SonicAudioProcessor）与去静音必须原样保留，否则变速会失效
            val renderers = object : androidx.media3.exoplayer.DefaultRenderersFactory(
                context.applicationContext
            ) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean
                ): androidx.media3.exoplayer.audio.AudioSink {
                    val chain = androidx.media3.exoplayer.audio.DefaultAudioSink.DefaultAudioProcessorChain(
                        arrayOf<androidx.media3.common.audio.AudioProcessor>(PcmTap.newProcessor()),
                        androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor(),
                        androidx.media3.common.audio.SonicAudioProcessor()
                    )
                    return androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                        .setAudioProcessorChain(chain)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .build()
                }
            }
            p = ExoPlayer.Builder(context.applicationContext, renderers)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    true
                )
                .setHandleAudioBecomingNoisy(true)
                .build()
            p.setWakeMode(C.WAKE_MODE_LOCAL)
            // 播放速度是实例状态，重建播放器后要重新设
            runCatching { p.setPlaybackSpeed(App.settings.playbackSpeed) }
            p.addListener(object : Player.Listener {
                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    // 均衡器/低音增强挂在音频会话上，会话变了必须重挂
                    if (App.settings.eqEnabled || App.settings.bassBoost > 0) {
                        Eq.attach(audioSessionId)
                    }
                    // 回放增益的正增益补偿也挂在会话上；和均衡器是两种效果，互不影响
                    RgBoost.attach(audioSessionId)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) {
                        // 真的出声了才算这一批歌里有能播的，失败计数归零
                        failStreak = 0
                        Fade.refresh()
                    } else {
                        Fade.stop()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    val ctx = appCtx ?: return
                    onTrackError(ctx, error)
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    // 增益是逐曲的，切歌必须先算好再让淡入淡出按新基准走
                    refreshGain()
                    Fade.refresh()
                    // 最近播放：mediaId 就是文件路径，只记真的切过去的那一首。
                    // 翻列表、开菜单都不走这里，不会污染记录
                    mediaItem?.mediaId?.let {
                        cc.fornow.music.data.Recent.mark(it)
                        // 这里以前写着"reason == SEEK 就跳过，那是拖动进度条找位置，不算又听一遍"。
                        // 但同一首里拖进度条根本不会触发 onMediaItemTransition（item 没变），
                        // 能走到这个回调说明 item 真的换了：从播放队列点某首、单曲循环下点
                        // 「下一首」、插播后跳过去，用的都是 seekTo(索引)，reason 正好是 SEEK。
                        // 于是这些歌一直不进「最近播放」，也永远排不进「最常播放」。
                        // 给队列里某首换标题/封面时（refreshQueueMeta）会 replaceMediaItem，
                        // 播放器会补发一次 reason=PLAYLIST_CHANGED 的 transition。照单全收的话，
                        // 改个歌名就平白多一次播放次数。同一条目 1.5 秒内的"列表变了"算原地刷新；
                        // 真的重复点同一首，两次点击之间的间隔远不止这么短
                        val now = android.os.SystemClock.elapsedRealtime()
                        val refreshing = reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED &&
                            it == lastCountedPath && now - lastCountedAt < 1500
                        if (!refreshing) {
                            cc.fornow.music.data.PlayCount.mark(it)
                            lastCountedPath = it
                            lastCountedAt = now
                        }
                        // 冷启动"继续播放"靠这条路径；换歌时位置必须归零，所以 force
                        cc.fornow.music.data.LastPlay.save(it, 0L, force = true)
                    }
                }
            })
            // 播放器建出来之后，把界面那边早就注册的监听一次挂上
            attached.clear()
            uiListeners.forEach { l ->
                p.addListener(l)
                attached.add(l)
            }
            exo = p
        }
        return p
    }

    /** 睡眠定时到点用：只暂停，不切歌不改队列 */
    fun pause() {
        val p = exo ?: return
        if (p.isPlaying) p.pause()
        Fade.stop()
    }

    fun currentIndex(@Suppress("UNUSED_PARAMETER") context: Context): Int {
        // 只用已存在的播放器：读一下"现在第几首"不该把播放器创建出来，
        // 否则每次刷新迷你播放条、每 500ms 刷歌词都会顺手 new 一条解码链
        val p = exo ?: return -1
        val i = p.currentMediaItemIndex
        val id = p.currentMediaItem?.mediaId
        // 正常情况下下标和队列对得上；对不上（随机播放/时间线异常）时按 mediaId 兜底找
        if (i in queue.indices && (id == null || queue[i].path == id)) return i
        if (id == null) return -1
        return queue.indexOfFirst { it.path == id }
    }

    fun current(context: Context): Track? {
        val i = currentIndex(context)
        return queue.getOrNull(i)
    }

    fun trackAt(index: Int): Track? = queue.getOrNull(index)

    /**
     * 重扫媒体库会生成一批全新的 Track 实例，队列里留着的还是旧的。
     * 不换掉的话，补全信息 / 写回标签之后，迷你播放条和播放页仍在显示旧标题封面，
     * 要等切歌才更新。
     */
    fun refreshQueueMeta() {
        if (queue.isEmpty()) return
        val byPath = cc.fornow.music.data.Library.allTracks.associateBy { it.path }
        if (byPath.isEmpty()) return
        val old = queue
        val rebuilt = old.map { byPath[it.path] ?: it }
        // Track 是 data class：equals 只比构造参数，不含 meta。
        // 用 rebuilt != queue 判断会认为"字段全一样=没变化"，于是永远不换实例，
        // 补全后的新标题/新封面到了队列里就等于没到。这里比引用。
        if (rebuilt.indices.none { rebuilt[it] !== old[it] }) return
        queue = rebuilt
        // 光换内存队列不够：通知栏、锁屏、车机、耳机读的都是播放器 timeline 里的 mediaItem。
        // 以前补全/手动改名之后这些地方要等到下一次切歌才更新，看着像没生效。
        // replaceMediaItem 在 uri 和 mediaId 都没变时只换 metadata，不会重载当前曲。
        val ctx = appCtx ?: return
        val p = exo ?: return
        // 只换"没在播"的那些条目。替换正在播的这一条会让播放器重建 MediaSource，
        // 实测会出现播放位置被拉回、按钮点了没反应；当前这条的标题封面等切歌时自然会更新
        val playing = runCatching { p.currentMediaItemIndex }.getOrDefault(-1)
        for (i in rebuilt.indices) {
            if (rebuilt[i] === old[i] || i == playing) continue
            runCatching { p.replaceMediaItem(i, toMediaItem(ctx, rebuilt[i])) }
        }
    }

    /**
     * 把内存队列重新塞回播放器。
     *
     * 正常流程里 play() 会先 setMediaItems，两者不会脱节；但播放器被别的路径重新创建、
     * 或者队列从缓存恢复之后，mediaItemCount 会是 0——此时界面照样显示着歌名，
     * 点上一首/下一首却完全没反应，看着像按钮坏了。这里补一条对齐路径。
     */
    private fun reseedPlayer(context: Context) {
        val q = queue
        if (q.isEmpty()) return
        val p = player(context)
        runCatching {
            p.setMediaItems(q.map { toMediaItem(context, it) }, 0, 0L)
        }
    }

    /** 只读状态：调用方只想知道"在放吗"时，不要顺手把播放器创建出来 */
    fun isPlayingNow(): Boolean = exo?.isPlaying == true

    fun play(context: Context, tracks: List<Track>, startIndex: Int, shuffle: Boolean = false) {
        if (tracks.isEmpty()) return
        appCtx = context.applicationContext
        val token = ++playToken
        val start = tracks.getOrNull(startIndex.coerceIn(0, tracks.size - 1))
        // .ape 播放器自己解不了：先把这首转成 m4a（应用私有目录，只转一次），转完再真正开播。
        // 不这么做的话点开就是一句"格式不受支持"，得用户自己去电脑上想办法
        if (start != null && ApeCache.needs(context, start)) {
            Dialogs.toast(context, "这首是 .ape，正在转成可播放的 m4a…")
            ApeCache.ensure(context, start) { ok, msg ->
                if (token != playToken) return@ensure
                if (ok) play(context, tracks, startIndex, shuffle)
                else Dialogs.toast(context, msg ?: "这首 .ape 转码失败")
            }
            return
        }
        queue = tracks
        val p = player(context)
        val items = tracks.map { toMediaItem(context, it) }
        val idx = startIndex.coerceIn(0, items.size - 1)
        // 随机是播放器级状态，而且播放页/迷你条上的随机按钮本来就是读它的，
        // 开没开一眼就能看见。以前点一首歌会把它静默复位成顺序播放——用户刚在播放页
        // 点亮的随机，回列表点首歌就没了；只有明确要求随机（文件夹页）时才强制打开
        if (shuffle && !p.shuffleModeEnabled) p.shuffleModeEnabled = true
        p.setMediaItems(items, idx, 0L)
        p.prepare()
        p.playWhenReady = true
        // 同一个 mediaId 重新 set 不一定触发 transition，这里补一次，保证一开播音量就对
        refreshGain()
        Fade.refresh()
        startService(context)
    }

    fun toggle(context: Context) {
        // 播放器还没建 = 一次都没播过，队列必然为空，没什么可"切"的。
        // 这里以前是 player(context) 无条件建一个，界面误点一下就会白占一个 ExoPlayer
        val p = exoOrNull ?: return
        if (p.mediaItemCount == 0) return
        // 缓冲中 isPlaying 还是 false，用 isPlaying 判断会导致"点了暂停没反应"
        when {
            p.playbackState == Player.STATE_ENDED -> {
                // 播到末尾后 play() 是空操作，必须先把位置挪回当前曲目开头
                p.seekTo(p.currentMediaItemIndex.coerceAtLeast(0), 0L)
                p.play()
                startService(context)
            }
            p.playbackState == Player.STATE_IDLE -> {
                p.prepare()
                p.play()
                startService(context)
            }
            p.playWhenReady -> p.pause()
            else -> {
                p.play()
                startService(context)
            }
        }
    }

    /** 界面上的"暂停键/播放键"该显示哪个：缓冲中也要算在播 */
    fun isActiveNow(): Boolean =
        exo?.let { it.playWhenReady && it.playbackState != Player.STATE_ENDED } == true

    fun next(context: Context): Boolean {
        val p = player(context)
        // 队列和播放器脱节时（极少见，但一旦发生就是"点了完全没反应"）先把它对齐
        if (p.mediaItemCount == 0) {
            reseedPlayer(context)
            if (p.mediaItemCount == 0) return false
        }
        // 单曲循环时系统的 seekToNextMediaItem() 算出来还是同一首，按下"下一首"看着像没反应
        // （原地重播）。这里按列表顺序自己走到下一首，循环模式只影响"自动播完"的行为。
        if (p.repeatMode == Player.REPEAT_MODE_ONE) {
            val n = p.mediaItemCount
            if (n <= 1) {
                p.seekTo(0L)
            } else {
                val cur = p.currentMediaItemIndex
                val target = if (p.shuffleModeEnabled) {
                    // 随机模式下按列表 +1 就不是随机了：随便挑一首别的
                    var r = (0 until n).random()
                    if (r == cur) r = (cur + 1) % n
                    r
                } else if (cur + 1 < n) cur + 1 else 0
                p.seekTo(target, 0L)
            }
            return true
        }
        if (p.hasNextMediaItem()) {
            p.seekToNextMediaItem()
            // 顺序播放到末尾就停住，不硬跳回第一首；列表循环时 hasNextMediaItem() 已经是 true
            return true
        }
        // 播放器里的时间线可能比内存队列短：从"最近播放""搜索过滤""某个歌单"里点歌时，
        // 队列只是当时那份子集；也有队列与播放器脱节的情况。这时 hasNextMediaItem() 为 false，
        // 但内存队列后面明明还有歌——按内存队列往后走，别让用户以为已经是最后一首
        val cur = p.currentMediaItemIndex
        val q = queue
        if (cur >= 0 && cur + 1 < q.size) {
            // 时间线里本来就有这一首就直接挪过去。只有时间线真的比队列短一大截
            // （队列被换过、或播放器只塞了子集）才重建整个列表——
            // 重建要重新构造几十个 MediaItem，主线程会卡住几百毫秒，声音也跟着断
            if (cur + 1 < p.mediaItemCount) {
                p.seekTo(cur + 1, 0L)
                p.play()
            } else {
                play(context, q, cur + 1)
            }
            return true
        }
        return false
    }

    fun prev(context: Context): Boolean {
        val p = player(context)
        if (p.mediaItemCount == 0) {
            reseedPlayer(context)
            if (p.mediaItemCount == 0) return false
        }
        // 播了一会儿先回本曲开头，再按才切上一首，和常见播放器一致
        if (p.currentPosition > 3000L) {
            p.seekTo(0L)
            return true
        }
        // 和 next() 同理：单曲循环下系统的上一首也指回自己，这里按列表顺序退一首
        if (p.repeatMode == Player.REPEAT_MODE_ONE) {
            val n = p.mediaItemCount
            if (n <= 1) {
                p.seekTo(0L)
            } else {
                val cur = p.currentMediaItemIndex
                val target = if (p.shuffleModeEnabled) {
                    var r = (0 until n).random()
                    if (r == cur) r = (cur - 1 + n) % n
                    r
                } else if (cur - 1 >= 0) cur - 1 else n - 1
                p.seekTo(target, 0L)
            }
            return true
        }
        if (p.hasPreviousMediaItem()) {
            p.seekToPreviousMediaItem()
            return true
        }
        // 同 next()：播放器时间线比内存队列短时，按内存队列往前走
        val cur = p.currentMediaItemIndex
        val q = queue
        if (cur - 1 >= 0 && cur - 1 < q.size) {
            if (cur - 1 < p.mediaItemCount) {
                p.seekTo(cur - 1, 0L)
                p.play()
            } else {
                play(context, q, cur - 1)
            }
            return true
        }
        p.seekTo(0L)
        return true
    }

    /** 队列里换位置（拖动排序用）：播放器和内存里的队列要一起改 */
    fun moveInQueue(from: Int, to: Int): Boolean {
        val p = exo ?: return false
        if (from !in queue.indices || to !in queue.indices || from == to) return false
        val m = queue.toMutableList()
        m.add(to, m.removeAt(from))
        val wasShuffle = p.shuffleModeEnabled
        if (wasShuffle) {
            // 随机播放时时间线顺序是打乱的，moveMediaItem 的下标指的是"打乱后的第几个"，
            // 直接搬会搬错歌。以前这里是重建整条时间线（setMediaItems + prepare），
            // 结果一拖动当前曲就重新缓冲、播放被打断。改成先关掉随机：关闭后时间线
            // 立刻恢复成队列顺序，再按同一下标移动就对得上，播放也不会中断
            p.shuffleModeEnabled = false
        }
        val ok = runCatching { p.moveMediaItem(from, to) }.isSuccess
        // 移完要把随机模式恢复回去：以前这里一关了之，用户只是在队列里拖一下位置，
        // 随机播放就被静默关掉了，播放页和迷你条的随机按钮状态也跟着变，看着像被自己动过
        if (wasShuffle && !p.shuffleModeEnabled) {
            runCatching { p.shuffleModeEnabled = true }
        }
        if (!ok) return false
        queue = m
        return true
    }

    /** 从队列里去掉一首；只剩一首时不允许（会把播放器清空） */
    fun removeFromQueue(index: Int): Boolean {
        val p = exo ?: return false
        if (index !in queue.indices) return false
        if (queue.size <= 1) return false
        // 随机播放时时间线顺序和队列顺序不是一回事：按队列下标直接删会删掉另一首
        // （和 moveInQueue 是同一类问题，之前只修了拖动排序）
        val target = if (p.shuffleModeEnabled) {
            timelineIndexOf(p, queue[index].path).takeIf { it >= 0 } ?: return false
        } else index
        if (runCatching { p.removeMediaItem(target) }.isFailure) return false
        val m = queue.toMutableList()
        m.removeAt(index)
        queue = m
        return true
    }

    /**
     * 插播：把这歌放到"下一首"位置，不清空也不打断当前这首。
     * 只用时间线下标 +1（随机播放时 queue 顺序和时间线顺序不是一回事，
     * 拿队列下标去 add 会插到别处）；队列数组这边按当前曲在 queue 里的位置 +1 同步。
     * 没有播放器/队列为空时退回成"直接放这一首"。
     */
    fun insertNext(context: Context, track: Track): Boolean {
        appCtx = context.applicationContext
        val p = exo
        if (p == null || p.mediaItemCount == 0 || queue.isEmpty()) {
            play(context, listOf(track), 0)
            return true
        }
        val cur = currentIndex(context)
        val at = if (cur in queue.indices) cur + 1 else queue.size
        val tlAt = (p.currentMediaItemIndex + 1).coerceIn(0, p.mediaItemCount)
        if (runCatching { p.addMediaItem(tlAt, toMediaItem(context, track)) }.isFailure) return false
        val m = queue.toMutableList()
        m.add(at.coerceIn(0, m.size), track)
        queue = m
        startService(context)
        return true
    }

    /**
     * 插播之后为什么可能听不到它：单曲循环只重复当前这一首，随机播放则会去挑别的，
     * 两者都不会走到"下一首"那个位置。不提示的话，用户点了插播却始终播不到，
     * 只会以为功能坏了。返回 null 表示当前模式会正常播到。
     */
    fun insertHint(): String? {
        val p = exo ?: return null
        if (p.repeatMode == Player.REPEAT_MODE_ONE) {
            return "当前是单曲循环，切到列表循环或顺序播放才会播到它"
        }
        if (p.shuffleModeEnabled) return "当前开着随机播放，关掉随机才会按这个位置播"
        return null
    }

    /**
     * 把当前曲目与进度记下来（退到后台/关界面时调）。
     * 只读播放器内存值，不碰磁盘；写盘在 LastPlay 里异步做。
     */
    fun capturePos() {
        val p = exo ?: return
        val id = p.currentMediaItem?.mediaId ?: return
        runCatching { cc.fornow.music.data.LastPlay.save(id, p.currentPosition) }
    }

    /** 冷启动续播：放这一首并从上次的位置开始，不重建整个曲库队列 */
    fun resume(context: Context, track: Track, posMs: Long) {
        appCtx = context.applicationContext
        // 续播不能把队列压成"只有这一首"：那样迷你条、播放页的上一首/下一首、
        // 列表左右滑动全都没得切，用户会以为按钮坏了。
        // 曲库里找得到就带上整个（当前过滤后的）曲库，并停在那一首上
        val list = cc.fornow.music.data.Library.tracks
        val idx = list.indexOfFirst { it.path == track.path }
        val p = player(context)
        if (idx >= 0 && list.size > 1) {
            queue = list
            val pos = posMs.coerceIn(0L, (track.duration - 1000L).coerceAtLeast(0L))
            p.setMediaItems(list.map { toMediaItem(context, it) }, idx, pos)
            p.prepare()
            p.playWhenReady = true
            refreshGain()
            Fade.refresh()
            startService(context)
            return
        }
        // 曲库还没扫完 / 这首被过滤掉了：退回单曲续播
        queue = listOf(track)
        p.setMediaItem(toMediaItem(context, track))
        p.prepare()
        // 先 prepare 再 seek：一开始就 seek 会多一次取样，起播会晚一拍
        runCatching { p.seekTo(posMs.coerceIn(0L, (track.duration - 1000L).coerceAtLeast(0L))) }
        p.playWhenReady = true
        refreshGain()
        Fade.refresh()
        startService(context)
    }

    /** 队列里点一首直接跳过去播 */
    fun jumpToQueue(context: Context, index: Int) {
        if (index !in queue.indices) return
        val p = player(context)
        if (index >= p.mediaItemCount) return
        // 随机播放时时间线顺序和队列顺序不是一回事：queue 下标是"歌曲列表里的位置"，
        // seekTo 要的是时间线下标。直接拿队列下标去 seek 会跳到另一首（点 A 放 B）。
        val target = if (p.shuffleModeEnabled) {
            timelineIndexOf(p, queue[index].path).takeIf { it >= 0 } ?: index
        } else index
        p.seekTo(target, 0L)
        p.play()
        startService(context)
    }

    /** 按 mediaId 在当前时间线里找下标（随机播放时用）；找不到返回 -1 */
    private fun timelineIndexOf(p: Player, path: String): Int {
        val tl = runCatching { p.currentTimeline }.getOrNull() ?: return -1
        if (tl.isEmpty) return -1
        val w = androidx.media3.common.Timeline.Window()
        for (i in 0 until tl.windowCount) {
            tl.getWindow(i, w)
            if (w.mediaItem.mediaId == path) return i
        }
        return -1
    }

    /** 只读当前曲目 id：列表刷新时调用，没播过就别为了它 new 一个播放器出来 */
    fun mediaIdOf(): String? = exo?.currentMediaItem?.mediaId

    private fun startService(context: Context) {
        // 必须走 startForegroundService：媒体通知是前台服务通知，Android 12 起用普通
        // startService 起的服务再调 startForeground 会被系统直接拒绝
        // （ForegroundServiceStartNotAllowedException），结果是服务在跑、通知一条都没有，
        // 通知栏和锁屏就都空着。旧系统没有这个入口，退回普通 startService
        val it = Intent(context, PlaybackService::class.java)
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(it)
            } else {
                context.startService(it)
            }
        } catch (_: Exception) {
            runCatching { context.startService(it) }
        }
    }

    /** 封面 content://：同一张封面只解析一次，列表几千首时也不要每次都走 FileProvider */
    private fun artworkUri(ctx: Context, track: Track): Uri? {
        val src = Covers.source(track) ?: return null
        return when (src) {
            is Uri -> src
            is File -> {
                val key = src.absolutePath
                // 不能用 getOrPut：它是按 get(key) == null 判断"有没有"的，
                // 而这里解析失败存的正是 null，于是每一首取不到 content:// 的歌
                // 每绑一次行都要再走一遍 FileProvider、再抛一次异常。按 containsKey 判"问过没有"
                if (artCache.containsKey(key)) {
                    artCache[key]
                } else {
                    // 每次补全都会生成新路径的封面文件，旧键永不命中；不设上限这表只增不减
                    if (artCache.size > 3000) artCache.clear()
                    val uri = try {
                        FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", src)
                    } catch (e: Exception) {
                        null
                    }
                    artCache[key] = uri
                    uri
                }
            }
            else -> null
        }
    }

    fun toMediaItem(ctx: Context, track: Track): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(track.displayTitle)
            .setArtist(track.displayArtist)
        // 没专辑就别把兜底的"未知专辑"塞进通知和锁屏
        if (!isUnknown(track.meta?.album ?: track.album)) meta.setAlbumTitle(track.displayAlbum)
        artworkUri(ctx, track)?.let { meta.setArtworkUri(it) }
        return MediaItem.Builder()
            // ape 换成转码后的 m4a 缓存；mediaId 仍然用原路径，收藏/次数/歌词都还对着原曲
            .setUri(ApeCache.uriFor(ctx, track) ?: track.uri)
            .setMediaId(track.path)
            .setMediaMetadata(meta.build())
            .build()
    }
}
