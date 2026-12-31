package cc.fornow.music.ui

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import cc.fornow.music.App
import cc.fornow.music.R
import cc.fornow.music.data.Library
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class FoldersFragment : Fragment(R.layout.fragment_folders) {

    private lateinit var adapter: FolderAdapter
    private lateinit var list: RecyclerView
    private lateinit var hint: TextView
    private lateinit var modeBtn: TextView
    private lateinit var batchBtn: TextView
    private lateinit var searchInput: android.widget.EditText
    private lateinit var clearSearch: View
    /** 目录搜索关键词：目录多的用户（几百个）找某个目录只能一路划 */
    private var query = ""
    /**
     * 当前适配器里真正显示的那一份列表（可能是过滤后的子集）。
     * 点击/长按回调给的是适配器下标，必须按这一份取，
     * 不能再去查 Library.folders —— 搜索状态下两者对不上，点第 0 行会改到另一个目录。
     */
    private var shownFolders: List<cc.fornow.music.data.FolderEntry> = emptyList()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        list = view.findViewById(R.id.list)
        hint = view.findViewById(R.id.hint)
        modeBtn = view.findViewById(R.id.modeBtn)
        batchBtn = view.findViewById(R.id.batchBtn)
        batchBtn.setOnClickListener { batchMenu() }

        adapter = FolderAdapter(
            onToggle = { index -> toggle(index) },
            onLongPress = { index, anchor -> folderMenu(index, anchor) }
        )
        list.layoutManager = LinearLayoutManager(requireContext())
        list.setHasFixedSize(true)
        (list.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)
            ?.supportsChangeAnimations = false
        list.adapter = adapter

        modeBtn.setOnClickListener { switchMode() }

        searchInput = view.findViewById(R.id.folderSearch)
        clearSearch = view.findViewById(R.id.btnClearFolderSearch)
        clearSearch.setOnClickListener {
            searchInput.setText("")
            if (query.isNotEmpty()) {
                query = ""
                clearSearch.visibility = View.GONE
                refresh()
            }
        }
        // 目录只有几十上百个，不必加防抖，直接按输入即时过滤
        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val q = s?.toString()?.trim().orEmpty()
                if (q == query) return
                query = q
                clearSearch.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                refresh()
            }
        })

        view.findViewById<View>(R.id.btnRescanFolders).setOnClickListener {
            (activity as? MainActivity)?.rescanLibrary { ok, all ->
                if (!isAdded) return@rescanLibrary
                refresh()
                Dialogs.toast(requireContext(), "扫描完成：$ok 首可播放 / 共 $all 个音频文件")
            }
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    /** 页签 show/hide 切换不会走 onResume，重新显示时补一次 */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && ::adapter.isInitialized) refresh()
    }

    /** 别的页签拿到权限/扫描完之后，用来就地刷新 */
    fun refreshNow() {
        if (isAdded && ::adapter.isInitialized) refresh()
    }

    private fun refresh() {
        if (!isAdded) return
        val s = App.settings
        val q = query
        val shown = if (q.isEmpty()) Library.folders
        else Library.folders.filter {
            it.name.contains(q, ignoreCase = true) || it.path.contains(q, ignoreCase = true)
        }
        shownFolders = shown
        if (q.isNotEmpty()) {
            hint.text = if (shown.isEmpty())
                "没有名字或路径含「$q」的文件夹"
            else
                "匹配「$q」的文件夹 ${shown.size} 个 · 点一下切换保留/屏蔽"
        } else when {
            // 有权限但一个音频都没扫到，就别再让人去「授予权限」了，那不是说错了吗
            Library.permissionDenied ->
                hint.text = "读不到系统媒体库。先到「歌曲」页点一下授予「音乐和音频」权限，再回来点下面的「重新扫描媒体库」。"
            !Library.scannedOnce ->
                hint.text = "还没有扫描过本地音频。点下面的「重新扫描媒体库」开始第一次扫描。"
            Library.allTracks.isEmpty() ->
                hint.text = "扫描已完成，但手机媒体库里没有可识别的音频文件。可以点下面的「重新扫描媒体库」再试一次。"
            Library.folders.isEmpty() -> {
                // 黑名单把全部目录都屏蔽过之后列表本身也会空掉：这里必须给出撤回入口，
                // 否则看着像"文件夹页坏了"
                val n = if (s.onlySelectedFolders) s.includedFolders.size else s.excludedFolders.size
                hint.text = if (n > 0)
                    "当前规则下没有可用的音频，文件夹列表为空。点右上「批量 → 全部取消」可以清空规则重来。"
                else
                    "当前过滤规则下没有可用的音频，文件夹列表为空。"
            }
            s.onlySelectedFolders -> {
                hint.text = "白名单模式：只保留选中的文件夹（含子目录）。点一下切换选中。"
            }
            else -> {
                hint.text = "黑名单模式：屏蔽的文件夹（含子目录）不出现在歌曲列表。点一下切换屏蔽。"
            }
        }
        modeBtn.text = if (s.onlySelectedFolders) "白名单" else "黑名单"
        adapter.submit(shown, s.onlySelectedFolders)
    }

    /**
     * 批量改文件夹规则。
     * 白名单模式下一个目录一个目录点太慢（尤其第一次用、几十个目录时），
     * 这里给三个动作：全选（白名单=全部保留 / 黑名单=全部屏蔽）、全部取消、反转。
     * 只认当前列表里真实存在的目录，避免把早就删掉的旧路径一起写进设置。
     */
    private fun batchMenu() {
        val white = App.settings.onlySelectedFolders
        val all = Library.folders.map { it.path }
        val popup = android.widget.PopupMenu(requireContext(), batchBtn)
        popup.menu.add(0, 1, 0, if (white) "全部保留（${all.size} 个）" else "全部屏蔽（${all.size} 个）")
        popup.menu.add(0, 2, 1, "全部取消")
        popup.menu.add(0, 3, 2, "反转选择")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    applyBatch(all)
                    Dialogs.toast(
                        requireContext(),
                        if (white) "已保留全部 ${all.size} 个文件夹" else "已屏蔽全部 ${all.size} 个文件夹"
                    )
                }
                2 -> {
                    applyBatch(emptyList())
                    Dialogs.toast(requireContext(), "已清空文件夹规则")
                }
                3 -> {
                    val cur = if (white) App.settings.includedFolders else App.settings.excludedFolders
                    applyBatch(all.filter { it !in cur })
                    Dialogs.toast(requireContext(), "已反转选择：${all.count { it !in cur }} 个")
                }
            }
            true
        }
        runCatching { popup.show() }
    }

    private fun applyBatch(paths: List<String>) {
        val s = App.settings
        val set = paths.toMutableSet()
        if (s.onlySelectedFolders) s.includedFolders = set else s.excludedFolders = set
        rescan()
    }

    /** 长按文件夹：直接按这个目录建队列播放，或整目录收进播放列表 */
    private fun folderMenu(index: Int, anchor: View) {
        val f = shownFolders.getOrNull(index) ?: return
        val tracks = Library.tracks.filter {
            it.path.startsWith(f.path.trimEnd('/') + "/")
        }
        if (tracks.isEmpty()) {
            Dialogs.toast(requireContext(), "「${f.name}」当前没有可播放的歌曲（可能全被过滤或隐藏）")
            return
        }
        val popup = android.widget.PopupMenu(requireContext(), anchor)
        popup.menu.add(0, 1, 0, "播放此文件夹（${tracks.size} 首）")
        popup.menu.add(0, 2, 1, "随机播放此文件夹")
        popup.menu.add(0, 3, 2, "整个文件夹加入播放列表")
        popup.menu.add(0, 4, 3, "只保留这个文件夹")
        popup.menu.add(0, 5, 4, "复制这个文件夹的路径")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                5 -> Dialogs.copyText(requireContext(), f.path)
                1, 2 -> {
                    // 随机播放要在建队列时就带上随机模式，播起来之后再打开不会重置当前顺序。
                    // 注意 ExoPlayer 的 shuffle 只决定"下一首是谁"，startIndex 仍是原列表下标，
                    // 传 0 的话每次都从那首开始 —— 随机播放要自己挑一个起点才对
                    val shuffle = item.itemId == 2
                    val start = if (shuffle) tracks.indices.random() else 0
                    cc.fornow.music.play.PlayerHub.play(
                        requireContext(), tracks, start, shuffle = shuffle
                    )
                    (activity as? MainActivity)?.openPlayer()
                }
                3 -> addFolderToPlaylist(tracks)
                4 -> onlyThisFolder(f)
            }
            true
        }
        runCatching { popup.show() }
    }

    /**
     * 把筛选一口气收成"只留这个目录"。
     * 只设白名单是不够的：黑名单里若还留着它的某个子目录（甚至它自己），
     * 那个目录在排除阶段会先被挡掉，白名单也就形同虚设 —— 所以要把被它覆盖的排除项一起清掉。
     */
    private fun onlyThisFolder(f: cc.fornow.music.data.FolderEntry) {
        val s = App.settings
        s.includedFolders = mutableSetOf(f.path)
        s.excludedFolders = s.excludedFolders
            .filterNot { Library.folderUnder(it, f.path) }
            .toMutableSet()
        s.onlySelectedFolders = true
        Dialogs.toast(requireContext(), "已改为只保留「${f.name}」（含子目录）")
        rescan()
    }

    private fun addFolderToPlaylist(tracks: List<cc.fornow.music.data.Track>) {
        val names = cc.fornow.music.data.Collect.playlistNames()
        val items = ArrayList<String>()
        items.add("＋ 新建播放列表")
        items.addAll(names)
        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle("把 ${tracks.size} 首歌加入")
            .setItems(items.toTypedArray()) { _, which ->
                if (which == 0) {
                    Dialogs.createPlaylist(requireActivity() as androidx.appcompat.app.AppCompatActivity) { name ->
                        pushAll(name, tracks)
                    }
                } else {
                    pushAll(names[which - 1], tracks)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pushAll(name: String, tracks: List<cc.fornow.music.data.Track>) {
        // 一个文件夹上千首，主线程逐首 addTo 会卡一下；歌单又是 400ms 合并写，
        // 加完不退一次盘的话，马上退后台/被划掉这批就没写下去
        viewLifecycleOwner.lifecycleScope.launch {
            val added = withContext(Dispatchers.IO) {
                var n = 0
                tracks.forEach { if (cc.fornow.music.data.Collect.addTo(name, it.path)) n++ }
                runCatching { cc.fornow.music.data.Collect.flushNow() }
                n
            }
            if (!isAdded) return@launch
            Dialogs.toast(
                requireContext(),
                if (added == 0) "这些歌本来就都在「$name」里" else "已加入「$name」：新增 $added 首"
            )
        }
    }

    private fun toggle(index: Int) {
        val f = shownFolders.getOrNull(index) ?: return
        val s = App.settings
        // 被上级目录的规则盖住时，单点这一层不会有任何变化，说清楚免得以为点坏了
        val coveredByParent = if (s.onlySelectedFolders)
            s.includedFolders.any { it != f.path && Library.folderUnder(f.path, it) }
        else
            s.excludedFolders.any { it != f.path && Library.folderUnder(f.path, it) }
        if (coveredByParent) {
            Dialogs.toast(
                requireContext(),
                if (s.onlySelectedFolders) "「${f.name}」已随上级目录一起保留，请先在上层目录取消"
                else "「${f.name}」的上级目录已被屏蔽，请先取消上级目录"
            )
            return
        }
        if (s.onlySelectedFolders) {
            val set = s.includedFolders
            if (!set.remove(f.path)) set.add(f.path)
            s.includedFolders = set
        } else {
            val set = s.excludedFolders
            if (!set.remove(f.path)) set.add(f.path)
            s.excludedFolders = set
        }
        rescan()
    }

    private fun switchMode() {
        val s = App.settings
        s.onlySelectedFolders = !s.onlySelectedFolders
        if (s.onlySelectedFolders && s.includedFolders.isEmpty()) {
            Dialogs.toast(requireContext(), "已切成白名单：歌曲列表会先空着，点下面的「未选」把要保留的文件夹选上")
        }
        rescan()
    }

    private fun rescan() {
        viewLifecycleOwner.lifecycleScope.launch {
            // 只是改了文件夹规则，用内存里的曲库重算，不必再查一遍 MediaStore
            withContext(Dispatchers.IO) { Library.rebuild(App.settings) }
            refresh()
            (activity as? MainActivity)?.refreshLibraryViews()
        }
    }
}
