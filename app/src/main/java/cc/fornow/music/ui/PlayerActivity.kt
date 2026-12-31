package cc.fornow.music.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.addCallback
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import coil.load
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import cc.fornow.music.App
import cc.fornow.music.R
import cc.fornow.music.data.Enricher
import cc.fornow.music.data.Library
import cc.fornow.music.data.Lyrics
import cc.fornow.music.data.Track
import cc.fornow.music.play.DesktopLyrics
import cc.fornow.music.play.PlayerHub
import cc.fornow.music.play.SleepTimer
import cc.fornow.music.util.fmtTime
import cc.fornow.music.util.Skin
import cc.fornow.music.util.isUnknown
import cc.fornow.music.util.loadCover
import cc.fornow.music.util.stripLrc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.lifecycleScope

class PlayerActivity : AppCompatActivity() {

    private lateinit var cover: ImageView
    private lateinit var title: TextView
    private lateinit var artist: TextView
    private lateinit var seek: SeekBar
    private lateinit var curTime: TextView
    private lateinit var totalTime: TextView
    private lateinit var btnPlay: ImageButton
    private lateinit var btnPrev: ImageButton
    private lateinit var btnNext: ImageButton
    private lateinit var btnShuffle: ImageButton
    private lateinit var btnRepeat: ImageButton
    private lateinit var btnMore: ImageButton
    private lateinit var btnLyrics: TextView
    private lateinit var btnInfo: TextView
    private lateinit var btnEnrich: TextView
    private lateinit var lyricsPage: View
    private lateinit var lyricsScroll: ScrollView
    private lateinit var lyricsBox: LinearLayout
    private lateinit var lyricsTitle: TextView

    /** 当前曲目的时间轴歌词与对应视图，空 = 没有可用时间轴 */
    private var lyricLines: List<Lyrics.Line> = emptyList()
    private val lyricViews = ArrayList<TextView>()
    private var lyricIndex = -1
    private var skinKey: String? = null

    /**
     * 这首歌的主色还没算出来（Android 10+ 的本地歌封面是异步从文件里抽的）。
     * skinKey 只看 path|coverPath|albumId，封面抽出后这三项都不变，
     * 不单独记一笔的话播放页会一直停在默认紫，直到下次切歌。
     */
    private var skinPending = false
    private var skinRetryTicks = 0
    private var accent: Int = Skin.DEFAULT
    private lateinit var skinGlow: View
    private lateinit var coverBlur: ImageView
    private lateinit var wave: cc.fornow.music.ui.WaveView
    private lateinit var coverLayer: View
    private lateinit var waveHint: TextView

    /** 拾音波形的数据源：只在波形页可见且拿到麦克风权限时才建立 */
    private var visualizer: android.media.audiofx.Visualizer? = null
    private var visualizerSession = -1
    /**
     * 上次挂 Visualizer 失败的时刻（0 = 没失败过）。
     * 有的 ROM 直接禁用 AudioEffect：以前失败后 visualizer 还是 null、session 还是旧值，
     * ticker 每 500ms 就重新 new 一个 Visualizer 再抛一次异常 —— 波形页挂着不动也在
     * 一直建对象 + 刷日志。失败后退避一段时间再来。
     */
    private var visualizerFailAt = 0L
    private val VISUALIZER_RETRY_MS = 15_000L
    /** 合并页标题上次的文本，避免每次进度刷新都 setText */
    private var mixTitleText: String? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val handler = Handler(Looper.getMainLooper())
    private var dragging = false
    /** 用户刚手动滚动过歌词，这段时间内不要再自动跳行，否则手指一动就被拽回去 */
    private var userScrollUntil = 0L
    private var coverKey: String? = null
    /** 下面几个都是 syncUi 的"上次写进控件的值"，用来跳过无变化的刷新 */
    private var titleText: String? = null
    private var subTextKey: String? = null
    private var playIconActive: Boolean? = null
    private var shuffleOn: Boolean? = null
    private var repeatModeShown = -1
    private var totalText: String? = null
    private var seekMax = -1
    /** 队列为空会直接 finish()，此时视图还没建，onStart 里不能再碰控件 */
    private var inited = false

    /** 等系统写入授权回来的那一首 */
    private var pendingTagTrack: Track? = null

    /** 去系统设置开悬浮窗权限了：回来要自动把桌面歌词接上，而不是让用户再点一遍 */
    private var awaitingOverlay = false

    /** Android 10 以下写回标签要先拿到存储写权限 */
    private val writePermLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        val t = pendingTagTrack
        pendingTagTrack = null
        if (granted && t != null) {
            Dialogs.runWrite(this, t) { afterMetaChanged() }
        } else {
            Dialogs.toast(this, "没有存储写权限，文件未改动")
        }
    }

    private val tagWriteLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val t = pendingTagTrack
        pendingTagTrack = null
        if (t == null) return@registerForActivityResult
        if (result.resultCode == RESULT_OK) {
            Dialogs.runWrite(this, t) { afterMetaChanged() }
        } else {
            Dialogs.toast(this, "没有授权写入，文件未改动")
        }
    }

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            syncUi()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            restartTicker()
            // 暂停时波形不该冻在最后一帧：让它缓缓落回中线，回来播放时新数据会立刻接管
            if (inited && ::wave.isInitialized) {
                if (isPlaying) wave.stopDecay() else wave.startDecay()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Dialogs.toast(this@PlayerActivity, "这首歌无法播放（${error.errorCodeName}），可能格式不受支持")
            syncUi()
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            syncProgress()
            maybeRebindVisualizer()
            // 封面异步抽出来的那次：skinKey 没变也要重算一次皮肤。
            // 每 6 个 tick（约 3 秒）试一次就够，别让解不出来的歌每 500ms 空转
            if (inited && skinPending && ++skinRetryTicks % 6 == 0) {
                PlayerHub.current(this@PlayerActivity).let { t ->
                    if (t != null) applySkinIfNeeded(t)
                }
            }
            // 暂停时不必每 500ms 空转一次；恢复播放会重新起表。
            // 这里读状态用 isPlayingNow()：player() 在播放器还没建时会顺手 new 一条解码链
            if (inited && PlayerHub.isPlayingNow()) handler.postDelayed(this, 500)
        }
    }

    /**
     * 波形的会话补偿：刚进波形页时播放器常常还没拿到自己的 audioSessionId，
     * 只能先挂在全局输出混音上，抓到的是整机混音（跟这首歌关系不大）。
     * 以前只在 400ms 后重挂一次，那一次要是还没好就永远停在混音上了——
     * 现在每个 tick 顺手看一次，拿到真实会话就切过去。
     */
    private fun maybeRebindVisualizer() {
        if (!inited || currentPage() != Page.MIX) return
        if (visualizer == null || visualizerSession > 0) return
        // 刚失败过就别每 tick 重建：不支持 AudioEffect 的机器上这一步只会一路抛异常
        if (visualizerFailAt > 0 &&
            android.os.SystemClock.uptimeMillis() - visualizerFailAt < VISUALIZER_RETRY_MS
        ) return
        val now = runCatching { PlayerHub.exoOrNull?.audioSessionId ?: 0 }.getOrDefault(0)
        if (now > 0) {
            releaseVisualizer()
            attachVisualizer(now)
        }
    }

    private fun restartTicker() {
        handler.removeCallbacks(ticker)
        if (inited) handler.post(ticker)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC

        // 进程被杀后从通知点进来，队列是空的，直接退回去，不留一个空壳页面
        if (PlayerHub.current(this) == null) {
            finish()
            return
        }

        setContentView(R.layout.activity_player)

        // 歌词页盖在播放页上面时，返回键应该先收起歌词页，而不是直接退出播放页。
        // 物理/手势返回以前会直接 finish()
        onBackPressedDispatcher.addCallback(this) {
            if (inited && currentPage() != Page.COVER) {
                showPage(Page.COVER)
            } else {
                finish()
            }
        }

        cover = findViewById(R.id.cover)
        title = findViewById(R.id.title)
        artist = findViewById(R.id.artist)
        seek = findViewById(R.id.seek)
        curTime = findViewById(R.id.curTime)
        totalTime = findViewById(R.id.totalTime)
        btnPlay = findViewById(R.id.btnPlay)
        btnPrev = findViewById(R.id.btnPrev)
        btnNext = findViewById(R.id.btnNext)
        btnShuffle = findViewById(R.id.btnShuffle)
        btnRepeat = findViewById(R.id.btnRepeat)
        btnMore = findViewById(R.id.btnMore)
        btnLyrics = findViewById(R.id.btnLyrics)
        btnInfo = findViewById(R.id.btnInfo)
        btnEnrich = findViewById(R.id.btnEnrich)
        lyricsPage = findViewById(R.id.lyricsPage)
        lyricsScroll = findViewById(R.id.lyricsScroll)
        lyricsBox = findViewById(R.id.lyricsBox)
        lyricsTitle = findViewById(R.id.lyricsTitle)
        skinGlow = findViewById(R.id.skinGlow)
        coverBlur = findViewById(R.id.coverBlur)
        wave = findViewById(R.id.wave)
        waveHint = findViewById(R.id.waveHint)
        coverLayer = findViewById(R.id.coverLayer)
        // 没权限时点提示文字可以再要一次（弹窗被误点"拒绝"后不至于只能重进）
        waveHint.setOnClickListener {
            // 已经"不再询问"的权限再 requestPermissions 只会静默失败，
            // 这种情况直接把用户送到系统设置，别让点一下什么也不发生
            val asked = getSharedPreferences("xy_music", MODE_PRIVATE)
                .getBoolean(KEY_RECORD_ASKED, false)
            val canAsk = !asked || runCatching {
                shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            }.getOrDefault(false)
            if (!hasRecordPermission() && !canAsk) openRecordSettings()
            else ensureWavePermissionThenStart(byUser = true)
        }
        // 设备把音频输出给不给 Visualizer：有帧回调但一直静音就是"读不到"。
        // 这种时候波形只是一条没起伏的线，容易被当成"假波形"，
        // 与其让用户猜，不如直说清楚（系统从 Android 12 起对普通应用收紧了音频输出读取）
        wave.onSignalState = { silent ->
            if (silent) {
                if (waveHint.visibility != View.VISIBLE) {
                    waveHint.text =
                        "这台设备没把音频输出给普通应用（系统限制），波形读不到真实数据；播放不受影响"
                    waveHint.visibility = View.VISIBLE
                }
            } else if (waveHint.text != null &&
                waveHint.text.startsWith("这台设备没把音频输出")
            ) {
                waveHint.visibility = View.GONE
            }
        }
        // 波形样式：点一下换一种，记在本地，下次打开还是上次那种
        val sp = getSharedPreferences("xy_music", MODE_PRIVATE)
        wave.setStyle(sp.getInt("wave_style", cc.fornow.music.ui.WaveView.STYLE_SILK))
        wave.setOnClickListener {
            val next = cc.fornow.music.ui.WaveView.nextStyle(wave.style)
            wave.setStyle(next)
            getSharedPreferences("xy_music", MODE_PRIVATE).edit().putInt("wave_style", next).apply()
            refreshMixTitle()
        }
        inited = true
        // 封面改成正方形容器后，它的 parent 不再是最外层内容布局，padding 得直接落在 playerContent 上
        val playerRoot = findViewById<View>(R.id.playerContent)
        val baseTop = playerRoot.paddingTop
        val baseBottom = playerRoot.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(playerRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, baseTop + bars.top, v.paddingRight, baseBottom + bars.bottom)
            insets
        }


        // 手滑把歌词滚到别处之后，想回到正在唱的那一行：双击即可。
        // 不返回 true，让 ScrollView 自己继续处理滚动
        val lyricsDoubleTap = android.view.GestureDetector(
            this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (!inited || currentPage() != Page.MIX) return false
                    // 清掉"用户刚滚过"的窗口，否则 scrollToLine 会被它挡掉
                    userScrollUntil = 0L
                    updateLyricHighlight(
                        PlayerHub.player(this@PlayerActivity).currentPosition, force = true
                    )
                    return true
                }
            }
        )
        lyricsScroll.setOnTouchListener { _, ev ->
            lyricsDoubleTap.onTouchEvent(ev)
            false
        }

        lyricsScroll.setOnScrollChangeListener { _, _, _, _, _ ->
            // 程序自己滚的也会回调，用 "最近一次是自动滚动" 的标记区分
            if (System.currentTimeMillis() > autoScrollUntil) {
                userScrollUntil = System.currentTimeMillis() + 3000
            }
        }


        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        btnPlay.setOnClickListener { PlayerHub.toggle(this); syncUi() }
        btnPrev.setOnClickListener {
            if (!PlayerHub.prev(this)) {
                Dialogs.toast(this, "队列里只有这一首（或在开头），先放个歌单再切")
            }
        }
        btnNext.setOnClickListener {
            // 顺序播放到最后一首时原来什么都不做，按钮看着像坏了；这里说清楚
            if (!PlayerHub.next(this)) {
                Dialogs.toast(this, "已经是最后一首了（顺序播放不会自动回到第一首）")
            }
        }

        btnShuffle.setOnClickListener {
            val p = PlayerHub.player(this)
            p.shuffleModeEnabled = !p.shuffleModeEnabled
            syncUi()
        }
        btnRepeat.setOnClickListener {
            val p = PlayerHub.player(this)
            p.repeatMode = when (p.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            when (p.repeatMode) {
                Player.REPEAT_MODE_ALL -> Dialogs.toast(this, "列表循环：播完继续从第一首开始")
                Player.REPEAT_MODE_ONE -> Dialogs.toast(this, "单曲循环：只重复当前这一首")
                else -> Dialogs.toast(this, "顺序播放：播完最后一首就停")
            }
            syncUi()
        }

        // 歌词按钮直接翻到滚动歌词页（纯文本歌词仍可在「更多 → 查看歌词」里看）
        btnLyrics.setOnClickListener { openLyricsPage() }
        btnInfo.setOnClickListener {
            currentTrack()?.let { Dialogs.showInfo(this, it) { afterMetaChanged() } }
        }
        btnEnrich.setOnClickListener {
            currentTrack()?.let { Dialogs.enrich(this, it) { afterMetaChanged() } }
        }
        btnMore.setOnClickListener { showMore() }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) curTime.text = fmtTime(progress.toLong() * 1000)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                dragging = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                dragging = false
                val p = PlayerHub.player(this@PlayerActivity)
                p.seekTo((sb?.progress ?: 0).toLong() * 1000)
            }
        })

        // 旋转屏幕会重建 Activity，翻到哪一页不保存就会"转到歌词页、一横屏就弹回封面"
        // 旧版本存下的 1（歌词）/2（波形）现在都合并到同一页
        if ((savedInstanceState?.getInt(KEY_PAGE, Page.COVER.ordinal) ?: Page.COVER.ordinal) != Page.COVER.ordinal) {
            showPage(Page.MIX)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_PAGE, if (inited) currentPage().ordinal else Page.COVER.ordinal)
    }

    private companion object {
        const val KEY_PAGE = "playerPage"
        const val REQ_RECORD = 4003
        const val KEY_RECORD_ASKED = "record_asked"
    }

    /**
     * 就两页：封面（这块区域只放封面）、歌词＋波形（合并成一页，不显示封面）。
     * 左右滑任意一个方向都是在这两页之间翻，不再有"三页循环"。
     */
    private enum class Page { COVER, MIX }

    /**
     * 当前页。不能只看 lyricsPage 的 visibility：收起/展开是 140ms 淡入淡出动画，
     * 这段时间里 visibility 还是旧的——旋转保存会存错页，连着滑两次会卡在同一页
     */
    private var page = Page.COVER

    private fun currentPage(): Page = if (inited) page else Page.COVER

    private fun showPage(p: Page) {
        if (!inited) return
        page = p
        when (p) {
            Page.MIX -> {
                wave.setColor(accent)
                hideOverlay(coverLayer)      // 歌词页不显示封面，连模糊底之外的图都收掉
                openMixOverlay()
                ensureWavePermissionThenStart()
                // 第一次划过来时歌词还没建过：先让页面淡入，下一帧再建行，别在切页当下卡一下
                val t = currentTrack()
                if (t != null) {
                    if (lyricViews.isEmpty()) {
                        lyricsPage.post {
                            if (!isFinishing && !isDestroyed && currentPage() == Page.MIX) buildLyrics(t)
                        }
                    } else {
                        buildLyrics(t)
                    }
                } else {
                    refreshMixTitle()
                }
            }
            Page.COVER -> {
                hideOverlay(lyricsPage)
                showCoverLayer()
                stopVisualizer()
            }
        }
    }

    /** 从合并页回到封面页时把封面层淡回来 */
    private fun showCoverLayer() {
        if (coverLayer.visibility == View.VISIBLE && coverLayer.alpha >= 1f) return
        coverLayer.animate().cancel()
        coverLayer.visibility = View.VISIBLE
        if (coverLayer.alpha >= 1f) return
        coverLayer.alpha = 0f
        coverLayer.animate().alpha(1f).setDuration(140).start()
    }

    private fun hideOverlay(v: View) {
        if (v.visibility != View.VISIBLE) return
        v.animate().cancel()
        v.animate().alpha(0f).setDuration(140).withEndAction { v.visibility = View.GONE }.start()
    }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** 合并页标题：歌名 + 当前波形画法，切样式/切歌时同步更新 */
    private fun refreshMixTitle() {
        if (!::lyricsTitle.isInitialized) return
        val name = cc.fornow.music.ui.WaveView.styleName(wave.style)
        val t = currentTrack()
        val text = if (t != null) "${t.displayTitle} · $name" else "歌词 · $name"
        // syncUi 每次进度刷新都会调到这里，文本没变就不用再 setText 触发一次测量布局
        if (text == mixTitleText) return
        mixTitleText = text
        lyricsTitle.text = text
    }

    /** @param byUser 用户点了提示文字：这时一定要真去要权限，不能被"问过一次"挡住 */
    private fun ensureWavePermissionThenStart(byUser: Boolean = false) {
        if (hasRecordPermission()) {
            startVisualizer()
            return
        }
        val sp = getSharedPreferences("xy_music", MODE_PRIVATE)
        val asked = sp.getBoolean(KEY_RECORD_ASKED, false)
        waveHint.text = "拾音波形需要「麦克风」权限（只读本机播放的波形，不录音、不上传）\n点这里授予"
        waveHint.visibility = View.VISIBLE
        // 自动进这一页时只弹一次；用户主动点这行字则每次都去要，
        // 否则拒绝过一次之后这个入口就是死的
        if (byUser || !asked) {
            sp.edit().putBoolean(KEY_RECORD_ASKED, true).apply()
            runCatching { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD) }
        }
    }

    /** 系统设置里这个应用的详情页：权限被"不再询问"拒掉之后唯一的出路 */
    private fun openRecordSettings() {
        runCatching {
            startActivity(
                Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
        }.onFailure {
            cc.fornow.music.ui.Dialogs.toast(this, "打不开系统设置，请到「设置 - 应用 - 权限」里开启麦克风")
        }
    }

    private fun startVisualizer() {
        if (visualizer != null) return
        waveHint.visibility = View.GONE
        val sid = runCatching { PlayerHub.player(this).audioSessionId }.getOrDefault(0)
        attachVisualizer(sid)
        if (sid <= 0) {
            // ExoPlayer 刚起来时 audioSessionId 常常还是 0，这时候只能挂到全局输出混音上。
            // 400ms 后如果它拿到了自己的会话，重建一次，波形才真正跟着这首歌的那一路输出走
            mainHandler.removeCallbacks(rebindVisualizer)
            mainHandler.postDelayed(rebindVisualizer, 400)
        }
    }

    /** 会话从 0 变成真实值后重挂一次；用字段持有，Activity 销毁时能 remove 掉 */
    private val rebindVisualizer = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        if (!inited || currentPage() != Page.MIX) return@Runnable
        if (visualizerFailAt > 0 &&
            android.os.SystemClock.uptimeMillis() - visualizerFailAt < VISUALIZER_RETRY_MS
        ) return@Runnable
        val now = runCatching { PlayerHub.player(this).audioSessionId }.getOrDefault(0)
        if (now > 0 && now != visualizerSession) {
            releaseVisualizer()
            attachVisualizer(now)
        }
    }

    /** 把 Visualizer 挂到指定的音频会话上（0 = 全局输出混音） */
    private fun attachVisualizer(sid: Int) {
        runCatching {
            // 拿得到本播放器的 audioSession 就只读它，拿不到退回 0（输出混音）
            val v = if (sid > 0) android.media.audiofx.Visualizer(sid)
            else android.media.audiofx.Visualizer(0)
            // 取最大抓取长度（一般 1024）：128 个点的波形只覆盖几毫秒，
            // 换算成电平会抖成噪点，看不出跟歌的关系
            val range = android.media.audiofx.Visualizer.getCaptureSizeRange()
            v.captureSize = if (range[1] >= 1024) 1024 else range[1]
            v.setDataCaptureListener(
                object : android.media.audiofx.Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        vis: android.media.audiofx.Visualizer?,
                        waveform: ByteArray?,
                        samplingRate: Int
                    ) {
                        // 回调在 Visualizer 自己的线程上：只算电平，绘制丢给主线程
                        waveform?.let { wave.submitWave(it) }
                    }

                    override fun onFftDataCapture(
                        vis: android.media.audiofx.Visualizer?,
                        fft: ByteArray?,
                        samplingRate: Int
                    ) {
                        // 频谱柱要的是频段能量，波形算不出来，得单独开 FFT 回调
                        fft?.let { wave.submitFft(it) }
                    }
                },
                android.media.audiofx.Visualizer.getMaxCaptureRate(),
                true,
                true
            )
            v.enabled = true
            visualizer = v
            visualizerSession = sid
            visualizerFailAt = 0L
            waveHint.visibility = View.GONE
        }.onFailure {
            // 部分 ROM 会直接拒绝：如实提示，不要装成"已开启"，也别马上重试
            visualizerFailAt = android.os.SystemClock.uptimeMillis()
            waveHint.text = "这台设备不支持读取音频波形（${it.javaClass.simpleName}）"
            waveHint.visibility = View.VISIBLE
        }
    }

    private fun stopVisualizer() {
        releaseVisualizer()
        if (inited) wave.reset()
    }

    private fun releaseVisualizer() {
        visualizer?.let { v ->
            runCatching { v.enabled = false }
            runCatching { v.release() }
        }
        visualizer = null
        visualizerSession = -1
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_RECORD) return
        if (hasRecordPermission()) {
            if (currentPage() == Page.MIX) startVisualizer()
        } else {
            val canAskAgain = runCatching {
                shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            }.getOrDefault(false)
            // 文案与点击行为保持一致：还能问就写"再授权一次"，否则写"查看怎么开启"
            waveHint.text = if (canAskAgain) {
                "没有「麦克风」权限，拾音波形无法显示\n点这里再授权一次"
            } else {
                // 选了"不再询问"就再也弹不出系统框了，只能指路系统设置，否则用户以为这功能坏了
                "没有「麦克风」权限，拾音波形无法显示\n点这里查看怎么开启"
            }
            waveHint.visibility = View.VISIBLE
        }
    }

    private val gesture by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                // 正在拖进度条时横向手势归 SeekBar，别把页面翻走
                if (dragging) return false
                val a = e1 ?: return false
                val dx = e2.x - a.x
                val dy = e2.y - a.y
                // 以横向为主、且有足够距离才算翻页，避免误触
                if (kotlin.math.abs(dx) < dp(70)) return false
                if (kotlin.math.abs(dx) < kotlin.math.abs(dy) * 1.4f) return false
                // 只有两页（封面 / 歌词+波形）：左右滑任意方向都在两页之间翻
                when (currentPage()) {
                    Page.COVER -> showPage(Page.MIX)
                    Page.MIX -> showPage(Page.COVER)
                }
                return true
            }
        })
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (inited) runCatching { gesture.onTouchEvent(ev) }
        return super.dispatchTouchEvent(ev)
    }

    private fun currentTrack(): Track? = PlayerHub.current(this)

    private fun afterMetaChanged() {
        if (!inited) return
        // 重读补全记录 + 整表重排放后台，回来再刷界面（几千首时主线程同步做会卡一下）
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { Library.refreshMeta() }
            if (isFinishing || isDestroyed) return@launch
            coverKey = null   // 封面可能换了，强制重载
            syncUi()
            if (currentPage() == Page.MIX) currentTrack()?.let { buildLyrics(it) }
        }
    }

    private fun showMore() {
        val t = currentTrack() ?: return
        val popup = PopupMenu(this, btnMore)
        popup.menu.add(0, 1, 0, "补全信息")
        popup.menu.add(0, 2, 1, "歌曲信息")
        popup.menu.add(0, 3, 2, "查看歌词")
        // 文案按"实际有没有在显示"给：设置里开着但浮窗被系统取消（权限被撤/被回收）时，
        // 以前这里仍写「关闭桌面歌词」，点了却什么也关不掉
        val overlayShown = cc.fornow.music.play.DesktopLyrics.isShowing || App.settings.desktopLyrics
        popup.menu.add(0, 4, 3, if (overlayShown) "关闭桌面歌词" else "桌面歌词")
        popup.menu.add(0, 5, 4, if (SleepTimer.isActive) "睡眠定时（剩 ${SleepTimer.remainingMinutes} 分钟）" else "睡眠定时")
        popup.menu.add(0, 6, 5, "播放速度")
        popup.menu.add(0, 7, 6, "均衡器")
        if (cc.fornow.music.data.TagWriter.isSupported(t)) {
            popup.menu.add(0, 8, 7, "写入文件标签（MP3）")
        }
        popup.menu.add(0, 9, 8, if (cc.fornow.music.data.Collect.isFavorite(t.path)) "取消收藏" else "收藏")
        popup.menu.add(0, 10, 9, "加入播放列表")
        popup.menu.add(0, 11, 10, "歌词校准")
        popup.menu.add(0, 12, 11, "播放队列（${PlayerHub.queue.size} 首）")
        // 浮窗被拖到边角/换屏后找不回来时用得上，所以只在桌面歌词开着时给这一项
        if (overlayShown) popup.menu.add(0, 13, 12, "桌面歌词位置复位")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> Dialogs.enrich(this, t) { afterMetaChanged() }
                2 -> Dialogs.showInfo(this, t) { afterMetaChanged() }
                3 -> Dialogs.showLyrics(this, t) { afterMetaChanged() }
                4 -> toggleDesktopLyrics()
                5 -> Dialogs.sleepTimer(this)
                6 -> Dialogs.playbackSpeed(this)
                7 -> EqPanel.show(this)
                8 -> Dialogs.writeTags(this, t, ::requestTagWrite)
                9 -> Dialogs.toggleFavorite(this, t) { afterMetaChanged() }
                10 -> Dialogs.addToPlaylist(this, t) { afterMetaChanged() }
                11 -> Dialogs.lyricOffset(this, t) { afterMetaChanged() }
                12 -> QueueSheet.show(this)
                13 -> {
                    if (cc.fornow.music.play.DesktopLyrics.resetPosition()) {
                        Dialogs.toast(this, "桌面歌词位置已复位")
                    } else {
                        Dialogs.toast(this, "桌面歌词没在显示，下次打开会在默认位置")
                    }
                }
            }
            true
        }
        runCatching { popup.show() }
    }

    /** Android 11+ 写别人的音乐文件必须先拿 MediaStore 的写入授权；老系统走存储写权限 */
    private fun requestTagWrite(t: Track) {
        if (Build.VERSION.SDK_INT < 30) {
            val perm = Manifest.permission.WRITE_EXTERNAL_STORAGE
            if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
                pendingTagTrack = null
                Dialogs.runWrite(this, t) { afterMetaChanged() }
            } else {
                pendingTagTrack = t
                writePermLauncher.launch(perm)
            }
            return
        }
        runCatching {
            val pi = android.provider.MediaStore.createWriteRequest(
                contentResolver, listOf(Uri.parse(t.uri))
            )
            pendingTagTrack = t
            tagWriteLauncher.launch(
                androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build()
            )
        }.onFailure {
            Dialogs.toast(this, "无法申请写入权限：${it.message}")
        }
    }

    /** 桌面歌词开关：没有悬浮窗权限就先申请，授权回来自动打开 */
    private fun toggleDesktopLyrics() {
        // 判"关"要看浮窗实际在不在显示：设置里 true 但浮窗早被系统收掉时，
        // 以前点「关闭」只会再走一遍关闭流程、界面上像没反应；反过来
        // 设置里 false 而浮窗还在（异常状态）时，点「关闭」却会去开启
        if (App.settings.desktopLyrics || DesktopLyrics.isShowing) {
            App.settings.desktopLyrics = false
            DesktopLyrics.hide()
            Dialogs.toast(this, "桌面歌词已关闭")
            return
        }
        if (!DesktopLyrics.canDraw(this)) {
            requestOverlayPermission()
            return
        }
        enableDesktopLyrics()
    }

    private fun enableDesktopLyrics() {
        App.settings.desktopLyrics = true
        if (DesktopLyrics.show(this)) {
            Dialogs.toast(this, "桌面歌词已开启：可拖动位置，双击收起")
        } else {
            App.settings.desktopLyrics = false
            Dialogs.toast(this, "桌面歌词没能显示，可能是系统拦截了悬浮窗，请检查权限后重试")
        }
    }

    /** 悬浮窗权限没有"运行时弹窗"，只能引导到系统页面；说明清楚为什么需要，别让人莫名其妙 */
    private fun requestOverlayPermission() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("需要「显示在其他应用上层」权限")
            .setMessage(
                "桌面歌词要浮在其他应用上面，得先打开这个权限。\n\n" +
                    "点「去开启」→ 在系统页面里把「允许显示在其他应用上层」打开，返回后会自动开启桌面歌词。"
            )
            .setPositiveButton("去开启") { _, _ ->
                awaitingOverlay = true
                runCatching {
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:$packageName")
                        )
                    )
                }.onFailure {
                    awaitingOverlay = false
                    Dialogs.toast(this, "打不开系统权限页，请到「设置 → 应用 → 特殊权限」里手动打开")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        if (!inited) return
        // 刚从系统权限页回来：授权了就把桌面歌词接上，没授权说清楚，别让人以为按钮坏了
        if (awaitingOverlay) {
            awaitingOverlay = false
            if (DesktopLyrics.canDraw(this)) enableDesktopLyrics()
            else Dialogs.toast(this, "还没授予「显示在其他应用上层」权限，桌面歌词没有打开")
            return
        }
        // 设置里是开的但没显示（进程重建/被系统收掉浮窗），补一次
        if (App.settings.desktopLyrics && !DesktopLyrics.isShowing && DesktopLyrics.canDraw(this)) {
            DesktopLyrics.show(this)
        }
    }

    private fun syncUi() {
        if (!inited) return
        val p = PlayerHub.player(this)
        val t = currentTrack()
        if (currentPage() == Page.MIX) refreshMixTitle()
        if (t != null) {
            // 播放/暂停/缓冲/临时中断都会走 onEvents → syncUi，同一首歌这几秒里要被刷十几遍。
            // 以前每一遍都无条件 setText ×2、setImageResource、setColorFilter ×2、setMax，
            // 每个都会各自触发一次测量或重绘，绝大多数是白画
            if (t.displayTitle != titleText) {
                titleText = t.displayTitle
                title.text = t.displayTitle
            }
            val sub = subKeyOf(t)
            if (sub != subTextKey) {
                subTextKey = sub
                val parts = ArrayList<String>()
                parts.add(t.displayArtist)
                // displayAlbum 在没专辑时会兜底成"未知专辑"，别把它当专辑名显示出来
                if (!isUnknown(t.meta?.album ?: t.album)) parts.add(t.displayAlbum)
                if (t.displayYear > 0) parts.add(t.displayYear.toString())
                artist.text = parts.joinToString(" · ")
            }
            val key = t.path + "|" + t.meta?.coverPath.orEmpty()
            if (key != coverKey) {
                coverKey = key
                loadPlayerCover(t)
                // 皮肤色取这张封面的主色
                applySkinIfNeeded(t)
            }
            // 歌词页开着就每次都试一次：buildLyrics 自己按「路径+歌词原文」早退，
            // 但以前这句挂在封面 key 变化里，补全拿到新歌词而封面没变时永远不刷新
            if (currentPage() == Page.MIX) {
                // 从设置页回来改了歌词字号：已建好的行是按旧字号量的，
                // 内容键没变的早退会把它挡掉，这里主动作废一次让 buildLyrics 重排
                val ls = App.settings.lyricScale
                if (ls != lyricScaleShown) builtKey = null
                buildLyrics(t)
            }
        }
        val active = PlayerHub.isActiveNow()
        if (active != playIconActive) {
            playIconActive = active
            btnPlay.setImageResource(if (active) R.drawable.ic_pause else R.drawable.ic_play)
        }
        val shuffle = p.shuffleModeEnabled
        if (shuffle != shuffleOn) {
            shuffleOn = shuffle
            btnShuffle.setColorFilter(if (shuffle) accent else 0xFF83838E.toInt())
        }
        // 循环三态：图标本身要能区分「列表循环」和「单曲循环」
        val rm = p.repeatMode
        if (rm != repeatModeShown) {
            repeatModeShown = rm
            btnRepeat.setImageResource(
                if (rm == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat
            )
            btnRepeat.contentDescription = when (rm) {
                Player.REPEAT_MODE_ONE -> "单曲循环"
                Player.REPEAT_MODE_ALL -> "列表循环"
                else -> "顺序播放"
            }
            btnRepeat.setColorFilter(
                if (rm == Player.REPEAT_MODE_OFF) 0xFF83838E.toInt() else accent
            )
        }
        val duration = if (p.duration > 0) p.duration else (t?.duration ?: 0L)
        val durText = fmtTime(duration)
        if (durText != totalText) {
            totalText = durText
            totalTime.text = durText
        }
        if (!dragging) {
            val mx = (duration / 1000).toInt().coerceAtLeast(0)
            if (mx != seekMax) {
                seekMax = mx
                seek.max = mx
            }
        }
        syncProgress()
    }

    /** 副标题只由这几项拼成：任何一项变了才需要重建字符串 */
    private fun subKeyOf(t: Track): String =
        t.path + '\u0001' + t.displayArtist + '\u0001' + t.displayAlbum + '\u0001' + t.displayYear

    private fun syncProgress() {
        if (!inited) return
        val p = PlayerHub.player(this)
        val pos = p.currentPosition.coerceAtLeast(0)
        updateLyricHighlight(pos)
        if (dragging) return
        // 500ms 一个 tick，秒数每两个 tick 才变一次；以前每个 tick 都无条件 setText、
        // 都写一次 SeekBar 的 progress（内部会 invalidate 整条进度条），一半是白做
        val txt = fmtTime(pos)
        if (txt != lastPosText) {
            lastPosText = txt
            curTime.text = txt
        }
        val sec = (pos / 1000).toInt().coerceAtLeast(0)
        if (sec != lastSeekSec) {
            lastSeekSec = sec
            seek.progress = sec
        }
    }

    /** 上一次真正写进界面的进度文本/秒数，用来跳过无变化的刷新 */
    private var lastPosText: String? = null
    private var lastSeekSec = -1

    override fun onStart() {
        super.onStart()
        if (!inited) return
        PlayerHub.addUiListener(listener)
        syncUi()
        restartTicker()
        // 从后台回来还停在波形页：把波形重新接上
        if (currentPage() == Page.MIX) ensureWavePermissionThenStart()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(rebindVisualizer)
        super.onDestroy()
    }

    override fun onStop() {
        // 播放页在前台时 MainActivity 已经 stop 过了，它那次 capturePos 记的是旧进度；
        // 这里补一次，冷启动「继续播放」才落在真正听到的位置
        cc.fornow.music.play.PlayerHub.capturePos()
        handler.removeCallbacks(ticker)
        stopVisualizer()
        dragging = false   // 拖到一半被电话/切后台打断，别让进度一直冻住
        if (inited) PlayerHub.removeUiListener(listener)
        super.onStop()
    }

    /**
     * 播放页大封面：方形容器里不再有底色边框，所以没有真封面时就整块隐藏，
     * 而不是留一个灰方块（列表/迷你条仍用 loadCover 显示底色，那里需要占位）。
     */
    private fun loadPlayerCover(t: Track) {
        val src = cc.fornow.music.util.Covers.source(t)
        if (src == null) {
            cover.setImageDrawable(null)
            cover.visibility = View.GONE
            return
        }
        cover.visibility = View.VISIBLE
        cover.load(src) { crossfade(180) }
    }

    // ---------------- 滚动歌词 ----------------

    private fun openLyricsPage() = showPage(Page.MIX)

    private fun openMixOverlay() {
        val t = currentTrack() ?: return
        // 已经完整显示就不用重来
        if (lyricsPage.visibility == View.VISIBLE && lyricsPage.alpha >= 1f) return
        // 上一次「收起」的动画可能还在跑：不取消的话，它的 withEndAction 会在这次打开之后
        // 把歌词页又设成 GONE——快速来回划一下就会出现"划了没反应"
        lyricsPage.animate().cancel()
        buildLyrics(t)
        lyricsPage.alpha = 0f
        lyricsPage.visibility = View.VISIBLE
        lyricsPage.animate().alpha(1f).setDuration(160).start()
        updateLyricHighlight(PlayerHub.player(this).currentPosition, force = true)
        // 歌词页刚从 GONE 变回可见的这一帧，滚动区还没测量完（height=0），
        // scrollToLine 会直接放弃，于是划开时停在顶部而不是当前正在唱的那一行。
        // 等一次布局再定位，和首次建行时的那次 post 一个道理
        lyricsScroll.post {
            updateLyricHighlight(PlayerHub.player(this@PlayerActivity).currentPosition, force = true)
        }
    }

    private fun closeLyricsPage() = showPage(Page.COVER)

    /** 已建好的歌词对应哪一份内容：同一首同一份歌词不重复建视图 */
    private var builtKey: String? = null

    /** 播放页歌词字号：跟设置页那四档走（小/标准/大/特大） */
    private fun lyricBaseSp(): Float = when (App.settings.lyricScale) {
        0 -> 13f
        2 -> 16.5f
        3 -> 19f
        else -> 14.5f
    }

    /** 当前正在唱的那一行比其余行大一号，跟着基础字号一起缩放 */
    private fun lyricActiveSp(): Float = lyricBaseSp() + 2.5f

    /** 上次建行用的字号档位：设置页改过之后已建好的行要按新字重量一次 */
    private var lyricScaleShown = -1

    private fun buildLyrics(t: Track) {
        val rawNow = t.lyricsRaw
        // 划开/划回歌词页、补全后刷新界面都会走到这里。一首 300 行的歌词要 new 300 个
        // TextView，每次都重建的话划开有明显停顿；内容没变就复用已建好的行，
        // 只把标题和高亮刷新一下（校准偏移变了也会走到这里，高亮会按新偏移重算）
        // 键里直接放歌词原文而不是 hashCode：两份歌词撞哈希就会复用上一份的行视图，
        // 表现成"换了歌词但页面上还是旧词"（Lyrics.parseCached 之前踩过同一个坑）
        val key = t.path + "|" + (rawNow ?: "")
        // 早退只看内容键。以前还要求 lyricViews 非空，可"无歌词"和"纯文本歌词"这两个分支
        // 建出来的行虽然进了 lyricViews 却不会被 count 之外的地方记住——syncUi 在歌词页
        // 可见时每次都调 buildLyrics，于是每次 onEvents（播放中一秒十几次）都把整段文本
        // removeAllViews 再重建一遍；那个"联网获取歌词"按钮更是点着点着就被换掉了
        if (key == builtKey) {
            refreshMixTitle()
            updateLyricHighlight(PlayerHub.player(this).currentPosition, force = true)
            return
        }
        builtKey = key
        lyricScaleShown = App.settings.lyricScale
        lyricsBox.removeAllViews()
        lyricViews.clear()
        lyricIndex = -1
        refreshMixTitle()
        val raw = t.lyricsRaw
        if (raw.isNullOrBlank()) {
            lyricLines = emptyList()
            addFetchLyricsButton(t)
            return
        }
        val lines = Lyrics.parseCached(raw)
        if (lines.isEmpty()) {
            // 只有纯文本（没有时间轴）就没法滚动，整段静态展示
            lyricLines = emptyList()
            addPlainText(stripLrc(raw))
            return
        }
        lyricLines = lines
        for (l in lines) {
            val tv = TextView(this).apply {
                text = l.text
                gravity = android.view.Gravity.CENTER
                setTextColor(0xFF83838E.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, lyricBaseSp())
                setLineSpacing(dp(3).toFloat(), 1.15f)
                // 行内上下留白随字号一起伸缩，特大米字不会挤成一坨
                val padY = (dp(9) * lyricBaseSp() / 14.5f).toInt()
                setPadding(dp(2), padY, dp(2), padY)
                // 长按复制这一句：想分享歌词/记一句词时，长按比截图强
                setOnLongClickListener {
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as? android.content.ClipboardManager
                    if (cm != null && l.text.isNotBlank()) {
                        cm.setPrimaryClip(
                            android.content.ClipData.newPlainText("lyric", l.text)
                        )
                        Dialogs.toast(this@PlayerActivity, "已复制这一句")
                    }
                    true
                }
                setOnClickListener {
                    // 显示用的时间轴是「原始时间 + 校准偏移」，点行跳转要跳回真实播放位置，
                    // 否则校准过 ±500ms 的歌，点哪一行都差半秒
                    val off = cc.fornow.music.util.lyricOffsetOf(t)
                    val target = (l.timeMs + off).coerceAtLeast(0L)
                    PlayerHub.player(this@PlayerActivity).seekTo(target)
                    // 暂停时 ticker 是停的，不手动刷一次的话高亮和滚动会停在上一行
                    syncProgress()
                    updateLyricHighlight(target, force = true)
                }
            }
            lyricsBox.addView(
                tv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            lyricViews.add(tv)
        }
        updateLyricHighlight(PlayerHub.player(this).currentPosition, force = true)
        // 视图还没测量时 top/height 都是 0，这里等一次布局再定位，避免首屏停在最上面
        lyricsBox.post { updateLyricHighlight(PlayerHub.player(this).currentPosition, force = true) }
    }

    /** 没有歌词时给一个可直接点的「联网获取歌词」，省得绕回播放页 */
    private fun addFetchLyricsButton(t: Track) {
        val btn = TextView(this).apply {
            text = "联网获取歌词"
            gravity = android.view.Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setTextColor(accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = androidx.core.content.ContextCompat.getDrawable(
                this@PlayerActivity, R.drawable.bg_button
            )
            setOnClickListener {
                if (isFinishing) return@setOnClickListener
                text = "正在检索…"
                isEnabled = false
                lifecycleScope.launch {
                    // 网络库抛异常时以前会直接冒到 lifecycleScope 的默认处理器，
                    // 按钮就永远停在「正在检索…」且再也点不动，只能关掉页面重开
                    val ok = runCatching { Enricher.fetchLyrics(t) }.getOrDefault(false)
                    if (isFinishing || isDestroyed) return@launch
                    if (ok) {
                        Dialogs.toast(this@PlayerActivity, "歌词已获取")
                        buildLyrics(t)
                    } else {
                        text = "联网获取歌词"
                        isEnabled = true
                        Dialogs.toast(this@PlayerActivity, "多源都没找到这首歌的歌词，可换首试试")
                    }
                }
            }
        }
        lyricsBox.addView(
            btn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        lyricViews.add(btn)
    }

    private fun addPlainText(text: String) {
        val tv = TextView(this).apply {
            this.text = text
            gravity = android.view.Gravity.CENTER
            setTextColor(0xFFE8E8EE.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(4).toFloat(), 1.25f)
            setPadding(dp(2), dp(9), dp(2), dp(9))
        }
        // 不带 LayoutParams 的话是 WRAP_CONTENT：一整段无时间轴的歌词会被挤成窄窄一条，
        // 长句既不撑满也不居中，和上面的逐行歌词对不齐
        lyricsBox.addView(
            tv,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        lyricViews.add(tv)
    }

    private fun updateLyricHighlight(posMs: Long, force: Boolean = false) {
        if (lyricLines.isEmpty() || lyricsPage.visibility != View.VISIBLE) return
        val offset = cc.fornow.music.util.lyricOffsetOf(currentTrack())
        val idx = Lyrics.indexAt(lyricLines, posMs - offset)
        if (idx == lyricIndex && !force) return
        if (lyricIndex in lyricViews.indices) styleLine(lyricViews[lyricIndex], false)
        lyricIndex = idx
        if (idx in lyricViews.indices) {
            styleLine(lyricViews[idx], true)
            scrollToLine(lyricViews[idx])
        }
    }

    private fun styleLine(tv: TextView, active: Boolean) {
        if (active) {
            tv.setTextColor(accent)
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, lyricActiveSp())
            tv.setTypeface(null, Typeface.BOLD)
            tv.alpha = 1f
        } else {
            tv.setTextColor(0xFF83838E.toInt())
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, lyricBaseSp())
            tv.setTypeface(null, Typeface.NORMAL)
            tv.alpha = 0.92f
        }
    }

    /** 自动滚动的时间窗，用来区分"程序滚的"和"用户手滚的" */
    private var autoScrollUntil = 0L

    private fun scrollToLine(tv: TextView) {
        if (System.currentTimeMillis() < userScrollUntil) return
        if (lyricsScroll.height <= 0 || tv.height <= 0) return
        val target = tv.top + tv.height / 2 - lyricsScroll.height / 2
        autoScrollUntil = System.currentTimeMillis() + 600
        lyricsScroll.smoothScrollTo(0, target.coerceAtLeast(0))
    }

    // ---------------- 皮肤色（封面主色） ----------------

    private fun applySkinIfNeeded(t: Track) {
        val key = t.path + "|" + t.meta?.coverPath.orEmpty() + "|" + t.albumId
        if (key == skinKey && !skinPending) return
        skinKey = key
        val appCtx = applicationContext
        lifecycleScope.launch {
            // 主色和 24×24 糊底一起在后台算，两张都是小图，不占主线程
            val c = withContext(Dispatchers.IO) { Skin.accentFor(appCtx, t) }
            val blur = withContext(Dispatchers.IO) { tinyCover(t) }
            if (isFinishing || isDestroyed) return@launch
            // 算主色的这几十到几百毫秒里可能已经切歌了：只对还是这首的时候生效。
            // 不校验的话，上一首的协程晚一步回来就把主色和糊底盖到下一首上，
            // 而 skinKey 早就记成新的了，再也不会纠正（主题色停在上一首）
            if (skinKey != key) return@launch
            // Skin 只把真算出来的颜色进缓存：peek 为空说明封面还没抽出来，
            // 记下来让 ticker 过几秒再试（抽完 Skin.invalidate 会把旧结论作废）
            skinPending = cc.fornow.music.util.Skin.peek(t) == null
            skinRetryTicks = 0
            applyAccent(c)
            // 直接塞 24×24，ImageView 的 fitXY + 双线性插值负责糊开：
            // 不引 RenderScript（已废弃）、不写卷积，代价就是一次小图解码
            coverBlur.setImageBitmap(blur)
        }
    }

    /** 取封面缩略图（24×24）：解码时先降采样，避免为了糊底把整张大图读进来 */
    private fun tinyCover(t: Track): android.graphics.Bitmap? = runCatching {
        val src = cc.fornow.music.util.Covers.source(t) ?: return@runCatching null
        val raw = when (src) {
            is java.io.File -> {
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(src.absolutePath, opts)
                if (opts.outWidth <= 0) return@runCatching null
                var scale = 1
                while (opts.outWidth / scale > 96) scale *= 2
                android.graphics.BitmapFactory.decodeFile(
                    src.absolutePath,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = scale }
                )
            }
            is Uri -> contentResolver.openInputStream(src)?.use { input ->
                android.graphics.BitmapFactory.decodeStream(
                    input, null,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 }
                )
            }
            else -> null
        } ?: return@runCatching null
        val tiny = android.graphics.Bitmap.createScaledBitmap(raw, 24, 24, true)
        if (tiny !== raw) raw.recycle()
        tiny
    }.getOrNull()

    private fun applyAccent(color: Int) {
        if (!inited) return
        accent = color
        // 全 App 主题跟着走：存下来，其他页面在各自 onResume 按这个色重染
        cc.fornow.music.util.Themer.set(applicationContext, color)
        // 背景跟着封面主色走一层柔和光晕（从上往下淡出），深色底上提气氛，
        // 不引 Palette 之外的任何新东西，颜色直接来自已有的封面取色缓存
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        if (::wave.isInitialized) wave.setColor(color)
        skinGlow.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                android.graphics.Color.argb(64, r, g, b),
                android.graphics.Color.argb(26, r, g, b),
                android.graphics.Color.argb(0, r, g, b)
            )
        )
        // 封面的环境光阴影也跟着主色走（setOutlineAmbientShadowColor 是 API 28 起才有的）
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            cover.outlineAmbientShadowColor = color
        }
        btnPlay.backgroundTintList = ColorStateList.valueOf(color)
        seek.progressTintList = ColorStateList.valueOf(color)
        seek.thumbTintList = ColorStateList.valueOf(color)
        curTime.setTextColor(color)
        val p = PlayerHub.player(this)
        if (p.shuffleModeEnabled) btnShuffle.setColorFilter(color)
        if (p.repeatMode != Player.REPEAT_MODE_OFF) btnRepeat.setColorFilter(color)
        if (lyricIndex in lyricViews.indices) styleLine(lyricViews[lyricIndex], true)
    }
}
