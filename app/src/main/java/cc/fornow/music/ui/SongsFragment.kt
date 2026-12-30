package cc.fornow.music.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import cc.fornow.music.App
import cc.fornow.music.R
import cc.fornow.music.data.Collect
import cc.fornow.music.data.Enricher
import cc.fornow.music.data.Library
import cc.fornow.music.data.MetaStore
import cc.fornow.music.data.Track
import cc.fornow.music.play.PlayerHub
import cc.fornow.music.util.hasAudioPermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SongsFragment : Fragment(R.layout.fragment_songs) {

    private lateinit var adapter: TrackAdapter
    private lateinit var list: RecyclerView
    private lateinit var searchInput: EditText
    private lateinit var sortBtn: TextView
    private lateinit var filterBtn: TextView
    private lateinit var emptyView: View
    private lateinit var emptyText: TextView
    private lateinit var btnClearSearch: android.widget.ImageView

    private var shown: List<Track> = emptyList()
    /** 0 = 全部，1 = 收藏，2 = 某个歌单 */
    private var filterKind = 0
    private var filterPlaylist: String? = null
    /** filterKind == 5 时的目录（只看某个文件夹） */
    private var filterFolder: String? = null
    private var query = ""
    private var loading = false
    /** 有权限但还是读不到媒体库（少数机型安全策略），避免反复自动重扫 */
    private var scanFailed = false

    // ---- 多选 ----
    private lateinit var selBar: View
    private lateinit var selCount: TextView
    private var selecting = false
    private var selectingCallback: androidx.activity.OnBackPressedCallback? = null
    private val selected = LinkedHashSet<String>()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        list = view.findViewById(R.id.list)
        searchInput = view.findViewById(R.id.searchInput)
        sortBtn = view.findViewById(R.id.sortBtn)
        filterBtn = view.findViewById(R.id.btnFilter)
        emptyView = view.findViewById(R.id.emptyView)
        emptyText = view.findViewById(R.id.emptyText)
        btnClearSearch = view.findViewById(R.id.btnClearSearch)

        adapter = TrackAdapter(
            onClick = { i -> playFrom(i) },
            onMore = { i, anchor ->
                val t = shown.getOrNull(i) ?: return@TrackAdapter
                Dialogs.trackMenu(
                    requireActivity(), anchor, t,
                    onChanged = {
                        Library.refreshMetaAsync(viewLifecycleOwner.lifecycleScope) {
                            if (isAdded) applyData()
                        }
                    },
                    // 听到某张专辑/某个目录的歌，常想直接听这一整个目录：
                    // 以前只能去文件夹页翻那一条，现在菜单里一步到位
                    onFolderOnly = { dir ->
                        if (dir == filterFolder && filterKind == 5) {
                            Dialogs.toast(requireContext(), "已经只看这个文件夹了")
                        } else {
                            filterFolder = dir
                            setFilter(5, null)
                        }
                    },
                    // 正在按歌单筛选时，菜单里给一项「从该歌单移除」
                    removeFromPlaylist = if (filterKind == 2) filterPlaylist else null
                )
            },
            onSelect = { i -> toggleSelect(i) }
        )
        list.layoutManager = LinearLayoutManager(requireContext())
        // 行高固定（单行标题 + 单行副标题），固定尺寸能让 RecyclerView 跳过重测
        list.setHasFixedSize(true)
        // 关掉"内容变化"的交叉淡入：补全歌名/封面时整屏几十行一起闪，很难看，也白费重绘
        (list.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)
            ?.supportsChangeAnimations = false
        list.adapter = adapter

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                // 有内容才露出「×」：以前想清空只能长按全选删，输入法收起后还得再点回输入框
                if (::btnClearSearch.isInitialized) {
                    btnClearSearch.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
                }
                // 每敲一个字就整表过滤 + DiffUtil 比对，几千首时会明显跟不上手；
                // 合并成 180ms 一次，输入停下来才真正筛
                list.removeCallbacks(searchDebounce)
                list.postDelayed(searchDebounce, 180)
            }
        })
        // 旋转屏幕/切语言后 EditText 的文字由系统恢复，但 query 字段是新实例的默认值 ""，
        // 不先对一次就会出现"框里写着关键词、列表却是全部歌曲"
        query = searchInput.text?.toString().orEmpty()
        btnClearSearch.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
        btnClearSearch.setOnClickListener {
            searchInput.setText("")
            // 清空后焦点留着，方便接着输入别的；列表在 TextWatcher 里已经重排
        }

        filterBtn.setOnClickListener { showFilterMenu() }
        updateFilterLabel()

        sortBtn.text = sortLabel(App.settings.sortMode)
        sortBtn.setOnClickListener { cycleSort() }
        // 顶部这个按钮现在只刷新歌曲信息（重读补全结果/重排列表），不再重扫媒体库
        view.findViewById<View>(R.id.btnRefreshInfo).setOnClickListener { refreshSongInfo() }

        // 多选操作条
        selBar = view.findViewById(R.id.selBar)
        selCount = view.findViewById(R.id.selCount)
        view.findViewById<View>(R.id.selCancel).setOnClickListener { exitSelection() }
        view.findViewById<View>(R.id.selAll).setOnClickListener {
            // 已经是"全选"状态就反过来取消全选：以前这个按钮只会越点越满，
            // 想清空选择只能一行行点回去（几百首时根本取消不掉）
            val all = shown.map { it.path }
            val allPicked = all.isNotEmpty() && selected.size == all.size && selected.containsAll(all)
            selected.clear()
            if (!allPicked) selected.addAll(all)
            if (selected.isEmpty()) exitSelection() else syncSelection()
        }
        view.findViewById<View>(R.id.selFav).setOnClickListener { batchFavorite() }
        view.findViewById<View>(R.id.selPlaylist).setOnClickListener {
            Dialogs.addManyToPlaylist(requireActivity() as AppCompatActivity, selectedTracks()) {
                applyFilter()
            }
        }
        view.findViewById<View>(R.id.selHide).setOnClickListener { batchHide() }

        emptyView.setOnClickListener {
            if (!hasAudioPermission(requireContext())) (activity as? MainActivity)?.requestMusicPermission()
        }

        if (Library.scannedOnce) {
            applyData()
        } else if (runCatching { Library.seedFromCache(requireContext()) }.getOrDefault(false)) {
            // 上次扫到的列表先摆出来（不再白屏等 MediaStore），紧接着后台重扫一遍覆盖
            applyData()
            scan()
        } else {
            scan()
        }

        // 多选状态下按返回键应该先退出多选，而不是把整个应用关掉
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : androidx.activity.OnBackPressedCallback(false) {
                override fun handleOnBackPressed() {
                    exitSelection()
                }
            }.also { cb ->
                selectingCallback = cb
            }
        )
    }

    override fun onResume() {
        super.onResume()
        if (Library.scannedOnce) {
            applyData()
            adapter.playingPath = PlayerHub.mediaIdOf()
        }
    }

    override fun onDestroyView() {
        runCatching { list.removeCallbacks(searchDebounce) }
        // 补全线程以 isAdded 为条件，页面销毁后标记必须复位，否则下次进来永远不自动补全
        autoRunning = false
        selecting = false
        selected.clear()
        selectingCallback = null
        enrichStop = true
        super.onDestroyView()
    }

    /** 页签是 show/hide 切换的，onResume 不会再走，这里补一次刷新 */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        // 切走页签就退出多选：留着选中态回来，容易在看不见的列表上误批量操作
        if (hidden && selecting) exitSelection()
        if (!hidden && Library.scannedOnce && ::adapter.isInitialized) applyData()
    }

    fun onLibraryChanged() {
        if (!isAdded) return
        // 只在"一次都没扫过"时补扫；没权限时也重扫等于每次收藏变化都弹一遍
        // 「扫描完成/失败」的 toast，界面状态交给 applyData 里的提示
        if (!Library.scannedOnce) {
            scan()
            return
        }
        applyData()
    }

    fun highlightPlaying(path: String?) {
        // 主界面 onStart 就会调这里，但此时页签可能还没建过视图（或视图已销毁），
        // 直接碰 lateinit 的 adapter 会抛 UninitializedPropertyAccessException
        if (!::adapter.isInitialized || view == null) return
        adapter.playingPath = path
    }

    /**
     * 再点一次底部「歌曲」页签时调用：滚到正在播放的那一行。
     * 列表几千首时手动找当前曲基本不可能，这是最常见的做法（网易云 / QQ 音乐同款交互）。
     */
    fun scrollToPlaying() {
        if (!isAdded || !::adapter.isInitialized) return
        val path = PlayerHub.mediaIdOf()
        if (path == null) {
            Dialogs.toast(requireContext(), "还没有在播的歌")
            return
        }
        val i = shown.indexOfFirst { it.path == path }
        if (i < 0) {
            // 当前曲被搜索词/筛选挡住时，滚不过去也不能一声不响
            Dialogs.toast(requireContext(), "当前播放的歌不在这个列表里（可能被搜索或筛选挡住了）")
            return
        }
        (list.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(i, 0)
        highlightPlaying(path)
    }

    private fun sortLabel(mode: Int): String = when (mode) {
        1 -> "歌手"
        2 -> "最近"
        3 -> "时长"
        else -> "标题"
    }

    private fun cycleSort() {
        val next = (App.settings.sortMode + 1) % 4
        App.settings.sortMode = next
        // 按钮文字先改，用户马上有反馈；重排本身别放主线程
        sortBtn.text = sortLabel(next)
        // resort 要拿 Collator 比几千首，同步做在点一下的主线程上会卡几百毫秒
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) { Library.resort(next) }
            if (!isAdded) return@launch
            applyFilter()
        }
    }

    private fun refreshSongInfo() {
        if (!isAdded) return
        // 重读补全记录 + 整表按当前排序重排，几千首时放主线程会明显卡一下
        Library.refreshMetaAsync(viewLifecycleOwner.lifecycleScope) {
            if (!isAdded) return@refreshMetaAsync
            applyData()
            Dialogs.toast(requireContext(), "歌曲信息已刷新：${Library.tracks.size} 首")
        }
    }

    /** 搜索输入防抖：见 afterTextChanged */
    private val searchDebounce = Runnable { if (isAdded) applyFilter() }

    private fun scan() {
        val ctx = requireContext()
        if (!hasAudioPermission(ctx)) {
            list.visibility = View.GONE
            emptyView.visibility = View.VISIBLE
            emptyText.text = "需要「音乐和音频」权限才能扫描本地歌曲\n点这里授权"
            return
        }
        if (loading) return
        loading = true
        scanFailed = false
        emptyView.visibility = View.GONE

        val appCtx = ctx.applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { Library.scan(appCtx, App.settings) }
            } finally {
                // 扫描被取消也要把标记放掉，否则「重新扫描」以后永远没反应
                loading = false
            }
            scanFailed = Library.permissionDenied
            if (!isAdded) return@launch
            applyData()
            if (!Library.permissionDenied) {
                Dialogs.toast(
                    requireContext(),
                    "扫描完成：${Library.tracks.size} 首可播放 / 共 ${Library.allTracks.size} 个音频文件"
                )
            }
        }
    }

    private fun applyData() {
        if (!isAdded) return
        // 空态点击：没权限就去要权限；有权限只是媒体库读不到，就点一下重扫
        // （以前这句只做权限申请，有权限时点了什么都不会发生，提示里却写着"点这里再试"）
        emptyView.setOnClickListener {
            if (!hasAudioPermission(requireContext())) (activity as? MainActivity)?.requestMusicPermission()
            else if (Library.permissionDenied) scan()
        }
        // 上次扫的时候没权限、现在拿到了：直接补一次扫描，别让页面卡在"请授权"
        if (Library.permissionDenied) {
            val granted = hasAudioPermission(requireContext())
            if (granted && !scanFailed && !loading) {
                scan()
                return
            }
            // 已经扫到过歌（权限是后来被收回、或媒体库这一下读不到）就照常把列表显示出来，
            // 不能整页换成"需要权限"，否则看着就像曲库被清空了
            if (Library.tracks.isNotEmpty()) {
                applyFilter()
                return
            }
            list.visibility = View.GONE
            emptyView.visibility = View.VISIBLE
            emptyText.text = if (granted)
                "扫描媒体库失败\n系统媒体库暂时读不到，点这里再试一次"
            else
                "需要「音乐和音频」权限才能扫描本地歌曲\n点这里授权"
            return
        }
        applyFilter()
        adapter.playingPath = PlayerHub.mediaIdOf()
    }

    /**
     * 当前筛选下的基础列表（未叠加搜索词）。
     * 收藏/歌单也要过一遍当前过滤：被隐藏或被文件夹规则排除的歌不该从收藏页"复活"。
     * allowed 用路径集合一次建好，避免每首走一遍 List.contains 变成 O(n²)。
     */
    private fun baseList(): List<Track> = when (filterKind) {
        // 收藏页/歌单页以前直接拿 Collect 里的顺序，于是顶部的排序按钮在这两页完全没反应；
        // 而且 Collect 里存的是自己的 Track 实例，补全后的新标题/封面到不了列表。
        // 改成"按 Library.tracks 的顺序过滤"，顺序跟着排序走、实例也是新的，还是一次遍历
        // 收藏档直接读 Collect 的无锁快照：以前先 favoriteTracks()（整库 associateBy +
        // mapNotNull）再 mapTo 一个几千项 HashSet，敲一个字就白跑两遍全表
        1 -> Library.tracks.filter { Collect.isFavorite(it.path) }
        // 最常播放：按次数降序，次数相同按歌名排。快照只取一次，
        // 别在比较器里逐首去问 PlayCount（那是几千次加锁）
        4 -> {
            val cnt = cc.fornow.music.data.PlayCount.snapshot()
            Library.tracks.filter { (cnt[it.path] ?: 0) > 0 }
                .sortedWith(
                    compareByDescending<Track> { cnt[it.path] ?: 0 }
                        .thenBy { it.displayTitle.lowercase(java.util.Locale.ROOT) }
                )
        }
        // 最近播放：按"最近听的在最上面"排，不走顶部排序按钮（这一档本身就是时间序）。
        // 用曲库当前可见的实例查一遍，隐藏/被规则排除的歌不会从这一档"复活"，
        // 已经删掉的路径也自然落空
        3 -> {
            val byPath = HashMap<String, Track>(Library.tracks.size * 2)
            for (t in Library.tracks) byPath[t.path] = t
            cc.fornow.music.data.Recent.list().mapNotNull { byPath[it] }
        }
        // 最近添加：只看这 7 天里新进库的歌，按加入时间倒序（最新的在最上面）。
        // 和顶部的「按日期排序」不同：那一个仍会把几年的老歌全排出来，
        // 刚下载几十首新歌时想找它们还得一路往下翻，这一档直接把范围收窄成"新歌"
        6 -> {
            val cut = System.currentTimeMillis() / 1000 - 7L * 86400L
            Library.tracks.filter { it.dateAdded > cut }
                .sortedWith(
                    compareByDescending<Track> { it.dateAdded }
                        .thenBy { it.displayTitle.lowercase(java.util.Locale.ROOT) }
                )
        }
        // 只看某个文件夹（含子目录）：歌还是走 Library.tracks 的顺序，所以顶部排序照样生效
        5 -> {
            val dir = filterFolder
            if (dir.isNullOrBlank()) Library.tracks
            else Library.tracks.filter { Library.folderUnder(it.path, dir) }
        }
        2 -> {
            val inList = (filterPlaylist?.let { Collect.tracksOf(it) } ?: emptyList())
                .mapTo(HashSet()) { it.path }
            Library.tracks.filter { inList.contains(it.path) }
        }
        else -> Library.tracks
    }

    private fun updateFilterLabel() {
        if (!::filterBtn.isInitialized) return
        filterBtn.text = when (filterKind) {
            1 -> "收藏"
            2 -> filterPlaylist ?: "歌单"
            3 -> "最近播放"
            4 -> "最常播放"
            6 -> "最近添加"
            5 -> filterFolder?.substringAfterLast('/')?.ifBlank { "文件夹" } ?: "文件夹"
            else -> "全部"
        }
        filterBtn.setTextColor(
            if (filterKind == 0) 0xFFF1F1F4.toInt() else cc.fornow.music.util.Themer.accent
        )
    }

    private fun showFilterMenu() {
        val popup = android.widget.PopupMenu(requireContext(), filterBtn)
        popup.menu.add(0, 100, 0, "全部歌曲  (${Library.tracks.size})")
        popup.menu.add(0, 101, 1, "收藏  (${Collect.favoritesCount()})")
        popup.menu.add(0, 102, 2, "最近播放  (${cc.fornow.music.data.Recent.count()})")
        popup.menu.add(0, 103, 3, "最常播放  (${cc.fornow.music.data.PlayCount.count()})")
        // 「近 7 天」数字在开菜单时算一次：只遍历一遍 list，几秒的代价换来"到底有没有新歌"一眼可见
        val weekCut = System.currentTimeMillis() / 1000 - 7L * 86400L
        val weekNew = Library.tracks.count { it.dateAdded > weekCut }
        popup.menu.add(0, 105, 4, "最近添加  (近 7 天 $weekNew 首)")
        val names = Collect.playlistNames()
        names.forEachIndexed { i, n ->
            popup.menu.add(0, 200 + i, 4 + i, "$n  (${Collect.playlistSize(n)})")
        }
        popup.menu.add(0, 300, 5 + names.size, "＋ 新建播放列表")
        popup.menu.add(0, 301, 6 + names.size, "清除最近播放记录")
        popup.menu.add(0, 302, 7 + names.size, "清除播放次数统计")
        popup.setOnMenuItemClickListener { item ->
            when {
                item.itemId == 100 -> setFilter(0, null)
                item.itemId == 101 -> setFilter(1, null)
                item.itemId == 102 -> setFilter(3, null)
                item.itemId == 103 -> setFilter(4, null)
                item.itemId == 105 -> setFilter(6, null)
                item.itemId == 302 -> {
                    cc.fornow.music.data.PlayCount.clear()
                    Dialogs.toast(requireContext(), "已清空播放次数统计")
                    if (filterKind == 4) applyFilter() else updateFilterLabel()
                }
                item.itemId == 301 -> {
                    cc.fornow.music.data.Recent.clear()
                    Dialogs.toast(requireContext(), "已清除最近播放记录")
                    if (filterKind == 3) applyFilter() else updateFilterLabel()
                }
                item.itemId == 300 -> Dialogs.createPlaylist(requireActivity() as AppCompatActivity) { name ->
                    // 新建后直接切过去，省得再点一次菜单
                    refreshBase()
                    setFilter(2, name)
                }
                item.itemId >= 200 -> {
                    val n = names.getOrNull(item.itemId - 200)
                    if (n != null) setFilter(2, n)
                }
            }
            true
        }
        runCatching { popup.show() }
    }

    private fun setFilter(kind: Int, playlist: String?) {
        filterKind = kind
        filterPlaylist = playlist
        updateFilterLabel()
        applyFilter()
    }

    /** 歌单/收藏内容可能刚被改过，重新取一次并刷新数字 */
    private fun refreshBase() {
        if (filterKind == 5 && filterFolder.isNullOrBlank()) {
            filterKind = 0
            updateFilterLabel()
        }
        if (filterKind == 2 && filterPlaylist != null && Collect.playlistNames().none { it == filterPlaylist }) {
            // 歌单被删掉了，退回全部，别停在一个空列表上
            filterKind = 0
            filterPlaylist = null
            updateFilterLabel()
        }
    }

    /**
     * 输入过程中的 base 缓存。
     * 以前每敲一个字都重算一遍 base：收藏档要过几千首、最近档要建一份路径表、
     * 最常播放档还要整表排序，180ms 一次全部白跑。键里带上会让 base 变的所有东西，
     * 空搜索词时不用缓存（那时本来就要重算一次，缓存只会让收藏变动看起来慢半拍）。
     */
    private var baseCache: List<Track>? = null
    private var baseCacheKey: String? = null

    private fun cachedBase(): List<Track> {
        val key = buildString {
            append(filterKind).append('|').append(filterPlaylist.orEmpty())
                .append('|').append(filterFolder.orEmpty())
                .append('|').append(App.settings.sortMode)
                .append('|').append(System.identityHashCode(Library.tracks))
                .append('|').append(Collect.favoritesCount())
                .append('|').append(cc.fornow.music.data.Recent.count())
                .append('|').append(cc.fornow.music.data.PlayCount.count())
            if (filterPlaylist != null) append('|').append(Collect.playlistSize(filterPlaylist!!))
        }
        if (key == baseCacheKey) baseCache?.let { return it }
        val b = baseList()
        baseCache = b
        baseCacheKey = key
        return b
    }

    private fun applyFilter() {
        refreshBase()
        val q = query.trim()
        // 以前这里给每档都传一个"全部曲库路径"的 HashSet，再在 baseList 里对它 contains，
        // 恒为 true：敲字时每 180ms 就白建一次几千项的集合，已经去掉
        val base = if (q.isEmpty()) baseList() else cachedBase()
        // 预先把搜索词转成小写，和 Track.searchKey（全小写串）直接比：
        // 每次按键对几千首各做 4 次 ignoreCase 比较会明显卡输入
        // 必须和 searchKey 用同一个 Locale.ROOT：一边跟系统 Locale 转、一边按 ROOT 转，
        // 土耳其语这类 Locale 下 "I" 会被转成 "ı"，索引里却是 "i"，搜索直接什么都搜不到
        val qLower = q.lowercase(java.util.Locale.ROOT)
        // 空格分隔的多个词按"全部命中"处理：「周杰伦 晴天」能收窄到那一首，
        // 以前整串（含空格）当子串比，几乎什么都搜不到
        val tokens = qLower.split(' ').filter { it.isNotEmpty() }
        shown = when {
            tokens.isEmpty() -> base
            tokens.size == 1 -> base.filter { it.searchKey.contains(tokens[0]) }
            else -> base.filter { t ->
                var hit = true
                for (i in tokens.indices) {
                    if (!t.searchKey.contains(tokens[i])) { hit = false; break }
                }
                hit
            }
        }
        if (selecting) {
            val alive = shown.mapTo(HashSet()) { it.path }
            selected.retainAll(alive)
            if (selected.isEmpty()) selecting = false
            syncSelection()
        }
        adapter.submit(shown)
        // 隐藏集合的 getter 每次调用都要复制两遍取出来，下面同一个判断里要用两次，先取一次
        val hiddenNow = App.settings.hiddenPaths
        if (shown.isEmpty()) {
            list.visibility = View.GONE
            emptyView.visibility = View.VISIBLE
            emptyText.text = when {
                // 搜索词优先：在收藏里搜不到，不能提示成"还没有收藏"
                q.isNotEmpty() -> "没有找到「$q」"
                filterKind == 1 -> "还没有收藏的歌曲（或都被过滤/隐藏了）\n在歌曲右侧「⋮」里点「收藏」"
                filterKind == 2 -> "歌单「${filterPlaylist.orEmpty()}」还是空的\n在歌曲菜单里「加入播放列表」"
                filterKind == 3 -> "还没有播放记录\n随便放一首歌，这里就会记下来"
                filterKind == 4 -> "还没有播放次数\n同一首歌听过一遍，就会按次数排在这里"
                filterKind == 6 -> "近 7 天没有新加入的歌\n刚下载的歌去「文件夹」页点「重新扫描媒体库」就会出现在这里"
                filterKind == 5 -> "「${filterFolder?.substringAfterLast('/').orEmpty()}」里没有可播放的歌\n可能都被过滤或隐藏了"
                App.settings.onlySelectedFolders && App.settings.includedFolders.isEmpty() ->
                    "现在是白名单模式，还没有选任何文件夹\n去「文件夹」页点选要保留的目录"
                Library.allTracks.isEmpty() ->
                    "还没有扫描到音频\n去「文件夹」页点「重新扫描媒体库」，或先授予「音乐和音频」权限"
                hiddenNow.isNotEmpty() ->
                    "当前没有可显示的歌曲\n有 ${hiddenNow.size} 首被单独隐藏了，去「设置 → 隐藏的歌曲」可以恢复"
                else ->
                    "当前过滤规则下没有歌曲\n去「设置」里把最短时长调低，或放宽排除关键词和文件夹规则"
            }
        } else {
            list.visibility = View.VISIBLE
            emptyView.visibility = View.GONE
            maybeAutoEnrich()
        }
    }

    private var autoRunning = false
    /** 页面销毁后置位：后台补全线程用它退出，不要在 IO 线程里去读 isAdded */
    @Volatile
    private var enrichStop = false
    private val autoTried = HashSet<String>()

    /** 补全记录被清空后，之前"试过就不再试"的名单也要清掉，否则这一轮里自动补全永远不再碰它们 */
    fun onMetaCleared() {
        autoTried.clear()
        applyData()
    }

    private fun maybeAutoEnrich() {
        if (!App.settings.autoEnrich || autoRunning || !isAdded) return
        // 「手动」填过的歌 autoEnrich 会直接跳过：留在候选里只会把这批 24 个名额全吃掉，
        // 结果真正缺信息的歌一首都没补到
        val todo = shown.filter {
            it.meta?.source != "手动" &&
                // 本地已有 .lrc 的歌不算缺歌词，别每轮都去联网白抓一遍
                (
                    it.meta?.coverPath.isNullOrBlank() ||
                        (it.meta?.lyrics.isNullOrBlank() && it.lrcPath == null)
                    ) &&
                !autoTried.contains(it.path)
        }.take(24)
        if (todo.isEmpty()) return
        autoRunning = true
        enrichStop = false
        todo.forEach { autoTried.add(it.path) }
        // 记录"真的跑完"的路径。以前启动前就把 24 首全标进 autoTried，
        // 协程被取消（切页签、开播放页）时这些歌既没补也没机会再补，
        // 每切一次页签就白吃掉 24 个名额
        val finished = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val appCtx = requireContext().applicationContext
        // lifecycle 已经是 DESTROYED 时 launch 出来的协程体一次都不会执行（连 finally 也不跑），
        // autoRunning 就会永久停在 true，这一页此后自动补全再也不启动
        if (!viewLifecycleOwner.lifecycle.currentState.isAtLeast(
                androidx.lifecycle.Lifecycle.State.STARTED
            )
        ) {
            todo.forEach { autoTried.remove(it.path) }
            autoRunning = false
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val changed = java.util.concurrent.atomic.AtomicBoolean(false)
            val queue = java.util.concurrent.ConcurrentLinkedQueue(todo)
            // 整个流程包在 try/finally 里：切页签/开播放页会让这个 lifecycleScope 取消，
            // 以前 autoRunning 只在正常跑完才复位，被取消就永远停在 true，
            // 之后自动补全再也不会启动（页面是 show/hide 复用，不会重建 Fragment）
            try {
                coroutineScope {
                    repeat(4) {
                        launch(Dispatchers.IO) {
                            // 只读这个 volatile 标记：isAdded 是 Fragment 的主线程状态，
                            // 在 IO 线程里读既不准也不该读
                            while (!enrichStop) {
                                val t = queue.poll() ?: break
                                runCatching { if (Enricher.autoEnrich(appCtx, t)) changed.set(true) }
                                finished.add(t.path)
                            }
                        }
                    }
                }
                withContext(Dispatchers.IO) { MetaStore.flush() }
                if (changed.get() && isAdded) {
                    // refreshMeta 会整表重排，别在主线程做
                    withContext(Dispatchers.IO) { Library.refreshMeta() }
                    if (isAdded) applyFilter()
                }
            } finally {
                // 没轮到就被打断的放回队列，下次进来还能补
                val doneSet = finished.toHashSet()
                todo.forEach { if (!doneSet.contains(it.path)) autoTried.remove(it.path) }
                autoRunning = false
            }
        }
    }

    // ---------------- 多选 ----------------

    private fun toggleSelect(index: Int) {
        val t = shown.getOrNull(index) ?: return
        if (!selecting) {
            selecting = true
            selected.clear()
        }
        if (!selected.add(t.path)) selected.remove(t.path)
        if (selected.isEmpty()) exitSelection() else syncSelection()
    }

    private fun syncSelection() {
        if (!::selBar.isInitialized) return
        adapter.setSelection(selecting, selected)
        selBar.visibility = if (selecting) View.VISIBLE else View.GONE
        if (selecting) selCount.text = "已选 ${selected.size} 首"
        // 只有多选时才拦截返回键
        selectingCallback?.isEnabled = selecting
    }

    private fun exitSelection() {
        selecting = false
        selected.clear()
        syncSelection()
    }

    private fun selectedTracks(): List<Track> = shown.filter { selected.contains(it.path) }

    private fun batchFavorite() {
        val list = selectedTracks()
        if (list.isEmpty()) return
        val allFav = list.all { Collect.isFavorite(it.path) }
        // 全是已收藏 → 整批取消；否则整批收藏，本来就在的不动。
        // 一次交给 Collect 改完：以前逐首 toggle 会重建几百次收藏快照、排几百次写盘
        val changed = Collect.setFavorite(list.map { it.path }, fav = !allFav)
        // 报"改动了几首"，不是"选了几首"：选中里本来就有收藏时，说已收藏 N 首是错的
        Dialogs.toast(
            requireContext(),
            if (allFav) "已取消收藏 $changed 首"
            else if (changed == 0) "这 ${list.size} 首都已经收藏了"
            else "已收藏 $changed 首（${list.size - changed} 首原本就在）"
        )
        // 批量收藏改的是几十上百条，全在 400ms 合并窗口里，退后台就可能整批丢
        App.scope.launch { runCatching { Collect.flushNow() } }
        applyFilter()
        // 底部迷你条的喜欢图标、设置页「收藏 N 首」都靠这个入口刷新
        (activity as? MainActivity)?.refreshLibraryViews()
    }

    private fun batchHide() {
        val list = selectedTracks()
        if (list.isEmpty()) return
        val hidden = App.settings.hiddenPaths
        list.forEach { hidden.add(it.path) }
        App.settings.hiddenPaths = hidden
        exitSelection()
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) { Library.rebuild(App.settings) }
            if (!isAdded) return@launch
            applyFilter()
            Dialogs.toast(
                requireContext(),
                "已隐藏 ${list.size} 首（设置页「隐藏的歌曲」可全部恢复）"
            )
        }
    }

    private fun playFrom(index: Int) {
        val track = shown.getOrNull(index) ?: return
        PlayerHub.play(requireContext(), shown, index)
        adapter.playingPath = track.path
        (activity as? MainActivity)?.openPlayer()
    }
}
