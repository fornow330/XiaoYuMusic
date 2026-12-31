package cc.fornow.music.ui

import android.Manifest
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.lifecycle.lifecycleScope
import cc.fornow.music.App
import cc.fornow.music.R
import cc.fornow.music.data.Library
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import cc.fornow.music.data.Collect
import cc.fornow.music.play.PlayerHub
import cc.fornow.music.util.audioPermission
import cc.fornow.music.util.hasAudioPermission
import cc.fornow.music.util.loadCover
import com.google.android.material.bottomnavigation.BottomNavigationView

class MainActivity : AppCompatActivity() {

    private lateinit var container: FrameLayout
    private lateinit var miniPlayer: LinearLayout
    private lateinit var miniCover: ImageView
    private lateinit var miniTitle: TextView
    private lateinit var miniArtist: TextView
    private lateinit var miniPlay: ImageButton
    private lateinit var miniNext: ImageButton
    private lateinit var miniProgress: android.widget.ProgressBar
    private lateinit var miniProgressTouch: android.view.View
    private lateinit var bottomNav: BottomNavigationView

    /** 迷你条进度每 400ms 刷一次；播放页有它自己的 ticker，这里只服务列表页 */
    private val miniProgressHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val miniProgressTick = object : Runnable {
        override fun run() {
            syncMiniProgress()
            miniProgressHandler.postDelayed(this, 400L)
        }
    }

    // 迷你条左右滑动切歌：这里自己记起点，不用 GestureDetector 的 onFling，
    // 因为手指在只 50dp 高的条上一划位移够但速度常常达不到 fling 阈值
    private var miniDownX = 0f
    private var miniDownY = 0f
    private var miniSwiped = false
    private var miniProgDownX = 0f
    private var miniProgStart = 0
    private var miniProgDragging = false
    /** 上一次切歌的时间：连续快速滑动会把播放器连着重建，声音会断在这几百毫秒里 */
    private var lastSkipAt = 0L

    private var currentTab = -1
    private var miniBound = false
    private var miniCoverKey: String? = null
    // 迷你播放条每次播放事件都会刷一遍（缓冲状态变化、切歌、暂停），文本/图标没变就别再
    // setText/setImageResource：后者会连带着一次 measure+draw，事件密集时白掉帧
    private var miniTextCache: String? = null
    private var miniPlaying: Boolean? = null
    private var miniHighlighted: String? = null

    /**
     * 主题色跟随封面用的键。以前列表页的主色只在 onResume 重染：
     * 停在歌曲列表时从通知栏或耳机线控切歌，底部导航、选中项、播放按钮全是上一首的颜色，
     * 必须切走再回来才更新。现在切歌就同步一次。
     */
    private var themeKey: String? = null

    /** 这首歌的主色还没算出来（封面是异步抽的）：key 不变也要过几秒补算一次 */
    @Volatile
    private var themePending = false
    @Volatile
    private var themeRetryAt = 0L
    private val themeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val themeRetry = Runnable { updateMini() }

    private companion object {
        const val KEY_TAB = "tab"
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val granted = result[audioPermission()] ?: hasAudioPermission(this)
            if (granted) {
                // 在文件夹页/设置页授权时，那两个页签也得跟着刷新，不然要等切页才认账
                (supportFragmentManager.findFragmentByTag("f1") as? FoldersFragment)?.refreshNow()
                (supportFragmentManager.findFragmentByTag("f2") as? SettingsFragment)?.refreshInfo()
                notifySongsChanged()
            } else {
                showPermissionHelp()
            }
            updateMini()
        }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = updateMini()
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = updateMini()
        override fun onPlaybackStateChanged(playbackState: Int) = updateMini()
        override fun onPlayerError(error: PlaybackException) {
            // 格式不支持（比如某些 ape / midi）时别一声不响地停住
            Dialogs.toast(this@MainActivity, "这首歌无法播放（${error.errorCodeName}），可能格式不受支持")
            updateMini()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC

        container = findViewById(R.id.container)
        miniPlayer = findViewById(R.id.miniPlayer)
        miniCover = findViewById(R.id.miniCover)
        miniTitle = findViewById(R.id.miniTitle)
        miniArtist = findViewById(R.id.miniArtist)
        miniPlay = findViewById(R.id.miniPlay)
        miniNext = findViewById(R.id.miniNext)
        miniProgress = findViewById(R.id.miniProgress)
        miniProgressTouch = findViewById(R.id.miniProgressTouch)
        bottomNav = findViewById(R.id.bottomNav)

        applyInsets()

        bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_songs -> showTab(0)
                R.id.nav_folders -> showTab(1)
                R.id.nav_settings -> showTab(2)
            }
            true
        }

        // 通知栏/锁屏点了「喜欢」时，列表星标和迷你播放条要立刻跟上
        cc.fornow.music.data.Collect.onFavoriteChanged = favCallback

        miniPlayer.setOnClickListener { miniTap() }
        // 长按迷你条：当前这首的完整菜单（收藏、加歌单、看歌词、信息…），
        // 不用再进播放页点「更多」绕一圈
        miniPlayer.setOnLongClickListener {
            val t = PlayerHub.current(this) ?: resumeTrack()
            if (t == null) {
                false
            } else {
                Dialogs.trackMenu(this, miniPlayer, t, onChanged = { updateMini() })
                true
            }
        }
        // 进度条左右拖动 = 调播放进度（松手才 seek，拖的时候只动进度条）。
        // 它上面 10dp 的透明区就是为这个留的手感，2dp 细线本身按不住
        miniProgressTouch.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    miniProgDownX = ev.x
                    miniProgStart = miniProgress.progress
                    miniProgDragging = false
                    v.isPressed = true
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - miniProgDownX
                    if (!miniProgDragging && kotlin.math.abs(dx) > 6f) miniProgDragging = true
                    if (miniProgDragging && v.width > 0) {
                        val delta = (dx / v.width * miniProgress.max).toInt()
                        val target = (miniProgStart + delta).coerceIn(0, miniProgress.max)
                        miniProgress.progress = target
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    if (miniProgDragging) {
                        val p = PlayerHub.exoOrNull
                        val dur = p?.duration ?: 0L
                        if (p != null && dur > 0L) {
                            runCatching {
                                p.seekTo(miniProgress.progress.toLong() * dur / miniProgress.max)
                            }
                        }
                        miniProgDragging = false
                        // 让 ticker 下一拍别把手指刚放下的位置又按旧进度画回去
                        miniProgressHandler.removeCallbacks(miniProgressTick)
                        miniProgressHandler.postDelayed(miniProgressTick, 400L)
                    }
                    true
                }
                else -> true
            }
        }
        // 左右滑：往左滑下一首、往右滑上一首。
        // 滑动判定成功就吃掉整个手势，否则抬手时会误触发"点击进播放页"
        miniPlayer.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    miniDownX = ev.x
                    miniDownY = ev.y
                    miniSwiped = false
                    v.isPressed = true
                    // 必须吃掉 DOWN：不消费的话系统不再把 MOVE/UP 送给这条迷你条，
                    // 滑动永远判定不到（只有点击能进播放页）。点击在 UP 里手动补 performClick
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - miniDownX
                    val dy = ev.y - miniDownY
                    if (!miniSwiped && kotlin.math.abs(dx) > 110f &&
                        kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f
                    ) {
                        miniSwiped = true
                        v.isPressed = false
                        skipBy(dx < 0)
                    }
                    miniSwiped
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    val r = miniSwiped
                    miniSwiped = false
                    // 滑过就不点，没滑就补一次点击（DOWN 阶段被我们接管了，click 不会自己来）
                    if (!r && ev.actionMasked == android.view.MotionEvent.ACTION_UP) v.performClick()
                    r
                }
                else -> false
            }
        }
        miniCover.setOnClickListener { miniTap() }
        miniPlay.setOnClickListener {
            if (PlayerHub.current(this) == null) {
                // 占位态（只显示「继续上次播放」）下队列是空的：直接 toggle 只会把播放器
                // 建出来又没东西可放，点了像没反应。这里按“继续上次播放”处理
                val t = resumeTrack()
                if (t != null) {
                    PlayerHub.resume(this, t, cc.fornow.music.data.LastPlay.pos())
                    updateMini()
                } else {
                    Dialogs.toast(this, "还没有可以继续播放的歌，在列表里点一首开始")
                }
            } else {
                PlayerHub.toggle(this)
                updateMini()
            }
        }
        miniNext.setOnClickListener {
            // 占位状态（上次播放）也让它接上去放，别只弹一句"还没有队列"
            skipBy(true)
        }
        // 再点一次当前页签「歌曲」：滚到正在播放的那一行（几千首时靠手滑找不到）
        bottomNav.setOnItemReselectedListener { item ->
            if (item.itemId == R.id.nav_songs) {
                (supportFragmentManager.findFragmentByTag("f0") as? SongsFragment)?.scrollToPlaying()
            }
        }

        // 旋转屏幕后回到原来的页签。
        // 注意：BottomNavigationView 默认就选中了第一项，把 selectedItemId 设成同一个值
        // 不会触发 OnItemSelectedListener，所以必须显式 showTab 一次，否则启动白屏。
        // 页面在"还没定过页签"时被系统重建（分屏切换、多窗口首次启动）会存下 -1，
        // 恢复后 showTab(-1) 会和初始 currentTab 相等直接 return，界面一片空白
        val startTab = (savedInstanceState?.getInt(KEY_TAB, 0) ?: 0).coerceIn(0, 2)
        bottomNav.selectedItemId = when (startTab) {
            1 -> R.id.nav_folders
            2 -> R.id.nav_settings
            else -> R.id.nav_songs
        }
        showTab(startTab)
        applyAccent()

        if (!hasAudioPermission(this)) {
            askPermissions()
        }
    }

    override fun onResume() {
        super.onResume()
        // 播放页可能刚按新封面换了主色，回到列表页在这里统一跟上
        applyAccent()
        miniProgressHandler.removeCallbacks(miniProgressTick)
        miniProgressHandler.post(miniProgressTick)
    }

    override fun onPause() {
        super.onPause()
        // 列表页不可见时没必要每 400ms 读一次播放器
        miniProgressHandler.removeCallbacks(miniProgressTick)
    }

    /** 迷你条顶部的进度：0～max(1000) 按当前曲目时长换算 */
    private fun syncMiniProgress() {
        if (!miniBound) return
        // 拖动中不要用播放器的位置盖掉手指的位置
        if (miniProgDragging) return
        val p = PlayerHub.exoOrNull
        val dur = p?.duration ?: 0L
        val pos = p?.currentPosition ?: 0L
        val v = if (dur > 0L) ((pos.toDouble() / dur) * miniProgress.max).toInt() else 0
        val clamped = runCatching { v.coerceIn(0, miniProgress.max) }.getOrDefault(0)
        if (clamped != miniProgress.progress) miniProgress.progress = clamped
    }

    /** 全 App 主题色：遍历打了 accent_* tag 的控件 + 底部导航的选中色 */
    /** 设置页恢复备份后也会调：整页按新的主题色重染（含底栏选中色） */
    internal fun applyAccent() {
        val c = cc.fornow.music.util.Themer.accent
        cc.fornow.music.util.Themer.tintTree(window.decorView)
        val off = 0xFF83838E.toInt()
        val states = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(c, off)
        )
        bottomNav.itemIconTintList = states
        bottomNav.itemTextColor = states
        bottomNav.itemRippleColor = ColorStateList.valueOf(cc.fornow.music.util.Themer.withAlpha(30))
        // 迷你条进度也跟主题色（ProgressBar 不在 accent tag 的染色范围里）
        if (::miniProgress.isInitialized) {
            miniProgress.progressTintList = ColorStateList.valueOf(c)
        }
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(container) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, bars.top, 0, 0)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(bottomNav) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, bars.bottom)
            insets
        }
    }

    fun askPermissions() {
        val perms = ArrayList<String>()
        if (!hasAudioPermission(this)) perms.add(audioPermission())
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (perms.isEmpty()) {
            notifySongsChanged()
            return
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    /** 权限被拒（含"不再询问"）时给一条能走通的路，别让用户一直点授权 */
    private fun showPermissionHelp() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("需要「音乐和音频」权限")
            .setMessage("没有这个权限就读不到本机歌曲。\n如果系统不再弹授权框，请到「设置 → 应用 → 小羽音乐 → 权限」里手动打开。")
            .setPositiveButton("去设置") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:$packageName")
                        )
                    )
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private val favRefresh = android.os.Handler(android.os.Looper.getMainLooper())
    private var lastFavPath: String? = null
    /** 存成字段：注销时按引用比较，别把重建后新实例刚挂上的回调清掉 */
    private val favCallback: (String) -> Unit = { path ->
        runOnUiThread {
            lastFavPath = path
            // 批量收藏（多选几百首）时逐首刷整表会卡：合并成 200ms 一次
            favRefresh.removeCallbacks(favRefreshRunnable)
            favRefresh.postDelayed(favRefreshRunnable, 200)
        }
    }
    private val favRefreshRunnable = Runnable {
        notifySongsChanged()
        if (PlayerHub.current(this@MainActivity)?.path == lastFavPath) updateMini()
    }

    override fun onDestroy() {
        favRefresh.removeCallbacks(favRefreshRunnable)
        themeHandler.removeCallbacks(themeRetry)
        // 回调闭包抓着 Activity，不注销的话旋转/退出后旧界面会被回调到。
        // 只注销"自己挂的那一个"：新实例先 onCreate 挂好、旧实例后 onDestroy 的情况下，
        // 无条件置空会把新界面的回调清掉，收藏星标就再也不刷新了
        if (cc.fornow.music.data.Collect.onFavoriteChanged === favCallback) {
            cc.fornow.music.data.Collect.onFavoriteChanged = null
        }
        super.onDestroy()
    }

    fun requestMusicPermission() {
        askPermissions()
    }

    private fun notifySongsChanged() {
        val f = supportFragmentManager.findFragmentByTag("f0")
        if (f is SongsFragment) f.onLibraryChanged()
    }

    private var scanningLibrary = false

    /** 歌曲页/文件夹页共用的「重新扫描媒体库」，扫完把三个页签一起刷新 */
    fun rescanLibrary(onDone: ((Int, Int) -> Unit)? = null) {
        if (scanningLibrary) {
            Dialogs.toast(this, "正在扫描中，请稍候…")
            return
        }
        if (!hasAudioPermission(this)) {
            askPermissions()
            return
        }
        scanningLibrary = true
        Dialogs.toast(this, "正在扫描媒体库…")
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { Library.scan(applicationContext, App.settings) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 权限被收回、存储卷被卸载时 MediaStore 查询会抛异常。
                // 以前只有 finally，异常直接冒到 lifecycleScope 的默认处理器，应用当场崩；
                // 这里吞成一条提示，用户还能自己去设置里重新授权
                Dialogs.toast(this@MainActivity, "扫描失败：${e.message ?: "未知错误"}")
                return@launch
            } finally {
                scanningLibrary = false
            }
            notifySongsChanged()
            (supportFragmentManager.findFragmentByTag("f1") as? FoldersFragment)?.refreshNow()
            (supportFragmentManager.findFragmentByTag("f2") as? SettingsFragment)?.refreshInfo()
            updateMini()
            if (Library.permissionDenied) {
                // 没有权限时查询会返回空，报“扫描完成 0 首”会让人以为手机里真没歌
                Dialogs.toast(
                    this@MainActivity,
                    if (hasAudioPermission(this@MainActivity))
                        "读不到系统媒体库，稍后重试；仍不行请重启手机后再扫描"
                    else "没读到媒体库，请先授予「音乐和音频」权限"
                )
                askPermissions()
                return@launch
            }
            onDone?.invoke(Library.tracks.size, Library.allTracks.size)
        }
    }

    fun refreshLibraryViews() {
        notifySongsChanged()
        updateMini()
    }

    private fun showTab(index: Int) {
        if (index == currentTab) return
        currentTab = index
        val tag = "f$index"
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()
        fm.fragments.forEach { tx.hide(it) }
        val existing = fm.findFragmentByTag(tag)
        if (existing == null) {
            val f: Fragment = when (index) {
                0 -> SongsFragment()
                1 -> FoldersFragment()
                else -> SettingsFragment()
            }
            tx.add(R.id.container, f, tag)
        } else {
            tx.show(existing)
        }
        tx.commitAllowingStateLoss()
        if (index == 0) notifySongsChanged()
    }

    fun openPlayer() {
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    /** 迷你条点一下：没在播但有上次记录时用来"继续播放"，否则进播放页 */
    private fun miniTap() {
        if (PlayerHub.current(this) == null) {
            val t = resumeTrack()
            if (t != null) {
                PlayerHub.resume(this, t, cc.fornow.music.data.LastPlay.pos())
                updateMini()
                return
            }
        }
        openPlayer()
    }

    /**
     * 切歌统一入口（迷你条滑动、迷你条按钮、播放页共用逻辑里的本地版）。
     * 350ms 内重复触发会被吃掉：连着滑两下会连着 setMediaItems/seek，
     * 播放器正在重建的那一段就是用户听到的"卡一下、然后没声音"
     */
    private fun skipBy(next: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastSkipAt < 350L) return
        lastSkipAt = now
        // 迷你条还停在"继续上次播放"的占位时，队列是空的：先接着上次那首播起来
        ensurePlaying()
        if (next) {
            if (!PlayerHub.next(this)) Dialogs.toast(this, "已经是最后一首了")
        } else {
            if (!PlayerHub.prev(this)) Dialogs.toast(this, "已经是第一首了")
        }
    }

    /** 迷你条停在上次记录的占位态时把它真正播起来；已在播则什么都不做 */
    private fun ensurePlaying(): Boolean {
        if (PlayerHub.current(this) != null) return true
        val t = resumeTrack() ?: return false
        PlayerHub.resume(this, t, cc.fornow.music.data.LastPlay.pos())
        updateMini()
        return true
    }

    /** 上次播放的歌：优先当前过滤后的曲库，被隐藏/被规则挡掉的再退回全量里找 */
    private fun resumeTrack(): cc.fornow.music.data.Track? {
        val p = cc.fornow.music.data.LastPlay.path() ?: return null
        return Library.tracks.firstOrNull { it.path == p }
            ?: Library.allTracks.firstOrNull { it.path == p }
    }

    private fun updateMini() {
        if (!miniBound) return
        val track = PlayerHub.current(this)
        if (track == null) {
            // 没有在播的歌：若上次听过且文件还在，就把这条显示成「继续播放」，
            // 冷启动后不用回列表里重新找那首（点它直接接着上次的进度放）
            val last = resumeTrack()
            if (last == null) {
                miniPlayer.visibility = View.GONE
                miniCoverKey = null
                miniTextCache = null
                miniHighlighted = null
                miniPlaying = null
                return
            }
            miniPlayer.visibility = View.VISIBLE
            val pos = cc.fornow.music.data.LastPlay.pos()
            val text = "resume\u0001" + last.path + "\u0001" + pos / 1000L
            if (text != miniTextCache) {
                miniTextCache = text
                miniTitle.text = last.displayTitle
                miniArtist.text = if (pos > 0)
                    "继续上次播放 · " + cc.fornow.music.util.fmtTime(pos)
                else "继续上次播放"
            }
            val rkey = last.path + "|" + last.meta?.coverPath.orEmpty()
            if (rkey != miniCoverKey) {
                miniCoverKey = rkey
                miniCover.loadCover(last)
            }
            // 占位不是"在播"：图标固定成播放键，也不去点亮列表里的当前行；
            // 「下一首」在没有队列时点了没意义，一起置灰
            if (miniPlaying != false) {
                miniPlaying = false
                miniPlay.setImageResource(R.drawable.ic_play)
                miniNext.alpha = 0.4f
            }
            miniHighlighted = null
            return
        }
        miniPlayer.visibility = View.VISIBLE
        if (miniNext.alpha != 1f) miniNext.alpha = 1f
        // 切歌/暂停都在这里过一遍，进度条不用等下一次 ticker
        syncMiniProgress()
        val text = track.displayTitle + "\u0001" + track.displayArtist
        if (text != miniTextCache) {
            miniTextCache = text
            miniTitle.text = track.displayTitle
            miniArtist.text = track.displayArtist
        }
        val key = track.path + "|" + track.meta?.coverPath.orEmpty()
        if (key != miniCoverKey) {
            miniCoverKey = key
            miniCover.loadCover(track)
        }
        // 缓冲中也算"在播"，否则刚点播放时图标还显示成三角
        val playing = PlayerHub.isActiveNow()
        if (playing != miniPlaying) {
            miniPlaying = playing
            miniPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        }
        // 高亮一次要遍历整个歌曲列表找上下两行，事件密集时（缓冲/播放状态来回切）
        // 同一首歌会被反复扫几千项，路径没变就跳过
        if (track.path != miniHighlighted) {
            miniHighlighted = track.path
            val songs = supportFragmentManager.findFragmentByTag("f0")
            if (songs is SongsFragment) songs.highlightPlaying(track.path)
        }
        syncTheme(track)
    }

    /**
     * 全 App 主色跟随当前封面的主色。
     * 播放页自己算完后会写进 Themer，这里只补「播放页不在前台时切歌」的那一半：
     * 后台算一次主色（命中播放页/通知栏已算好的缓存就不再解码），变了才重染当前界面。
     */
    private fun syncTheme(t: cc.fornow.music.data.Track?) {
        val key = t?.let { it.path + "|" + it.meta?.coverPath.orEmpty() + "|" + it.albumId }
        if (key == themeKey) {
            // 封面刚抽出来的那一轮：key 没变，但 Skin 里的旧结论已被作废，
            // 3 秒后自己再算一次，否则底栏/选中项会一直停在默认紫
            if (themePending && System.currentTimeMillis() >= themeRetryAt) {
                themePending = false
                t?.let { startThemeSync(it, key) }
            }
            return
        }
        themeKey = key
        themePending = false
        if (t == null) return
        startThemeSync(t, key)
    }

    private fun startThemeSync(t: cc.fornow.music.data.Track, key: String?) {
        val appCtx = applicationContext
        App.scope.launch {
            val c = cc.fornow.music.util.Skin.accentFor(appCtx, t)
            // 取色期间可能又切了歌：此时 themeKey 已经是新歌的，上一首的颜色晚一步回来
            // 会把界面刷成上一首的主色，而且之后同一首新歌不会再触发同步
            if (themeKey != key) return@launch
            // Skin 只缓存真算出来的颜色：为空说明封面还没抽出来，等几秒再补
            if (cc.fornow.music.util.Skin.peek(t) == null) {
                themePending = true
                themeRetryAt = System.currentTimeMillis() + 3000
                // 列表页没有自己的刷新计时器，靠播放器事件不一定在 3 秒后还有一次：
                // 自己排一次 updateMini，到点重新走 syncTheme
                runOnUiThread { themeHandler.postDelayed(themeRetry, 3000) }
                return@launch
            }
            if (c == cc.fornow.music.util.Themer.accent) return@launch
            cc.fornow.music.util.Themer.set(appCtx, c)
            runOnUiThread { if (!isFinishing && !isDestroyed) applyAccent() }
        }
    }

    override fun onStart() {
        super.onStart()
        miniBound = true
        // 走 PlayerHub 的统一注册：播放器还没建时先记下来，建好再挂，
        // 不要为了"听事件"在 App 一启动就 new 一个 ExoPlayer
        PlayerHub.addUiListener(playerListener)
        updateMini()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, currentTab)
    }

    override fun onStop() {
        miniBound = false
        // 退到后台先记一次进度：进程随时可能被系统回收，下次冷启动才能"继续播放"
        PlayerHub.capturePos()
        // 从没播过歌的时候播放器并不存在，别为了摘监听把它创建出来
        PlayerHub.removeUiListener(playerListener)
        // 收藏/歌单是合并写（400ms 一次），退到后台时补一次落盘，免得这窗口里被杀就丢改动
        Collect.flushNow()
        // 补全出来的歌名/歌手/歌词/封面记录同样有 400ms 合并窗口，
        // 以前这里只落 Collect，补完信息马上按 Home 再被回收，整批补全结果就没了
        App.scope.launch { cc.fornow.music.data.MetaStore.flush() }
        super.onStop()
    }
}
