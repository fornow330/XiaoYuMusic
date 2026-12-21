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

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        list = view.findViewById(R.id.list)
        hint = view.findViewById(R.id.hint)
        modeBtn = view.findViewById(R.id.modeBtn)

        adapter = FolderAdapter { index -> toggle(index) }
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter

        modeBtn.setOnClickListener { switchMode() }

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
        when {
            Library.permissionDenied || Library.allTracks.isEmpty() ->
                hint.text = "还没有扫描到音频。先到「歌曲」页授予「音乐和音频」权限并扫描。"
            Library.folders.isEmpty() ->
                hint.text = "当前过滤规则下没有可用的音频，文件夹列表为空。"
            s.onlySelectedFolders -> {
                hint.text = "白名单模式：只保留选中的文件夹（含子目录）。点一下切换选中。"
            }
            else -> {
                hint.text = "黑名单模式：屏蔽的文件夹（含子目录）不出现在歌曲列表。点一下切换屏蔽。"
            }
        }
        modeBtn.text = if (s.onlySelectedFolders) "白名单" else "黑名单"
        adapter.submit(Library.folders, s.onlySelectedFolders)
    }

    private fun toggle(index: Int) {
        val f = Library.folders.getOrNull(index) ?: return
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
