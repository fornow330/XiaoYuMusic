package cc.fornow.music.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import cc.fornow.music.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import cc.fornow.music.R
import cc.fornow.music.data.Collect
import cc.fornow.music.data.FolderEntry
import cc.fornow.music.data.Track
import cc.fornow.music.util.fmtTime
import cc.fornow.music.util.loadCover
import cc.fornow.music.util.Themer

/**
 * 歌曲列表。
 *
 * 用 DiffUtil 增量刷新：以前每次 submit 都 notifyDataSetChanged，几千首时
 * 搜索框每敲一个字整屏重绑，肉眼能看见闪一下。
 */
/** 只更新"在播高亮"用的 payload：切歌时不必整行重绑（封面/标题都会跟着重画一遍） */
private const val PAYLOAD_PLAYING = "playing"
/** 只更新"勾选状态"用的 payload：多选时改一下勾选不该把封面/歌名整行重绑一遍 */
private const val PAYLOAD_SELECT = "select"

class TrackAdapter(
    private val onClick: (Int) -> Unit,
    private val onMore: (Int, View) -> Unit,
    private val onSelect: (Int) -> Unit = {}
) : RecyclerView.Adapter<TrackAdapter.VH>() {

    private val items = ArrayList<Track>()
    /** path -> 行号。playingPath 每次播放状态变化（播放/暂停/缓冲/切歌）都要重绑两行，
     *  以前是两次 items.indexOfFirst 全表遍历，几千首时每次暂停都要扫上万次字符串比较 */
    private val indexOf = HashMap<String, Int>()
    private var selectionMode = false
    private val selected = HashSet<String>()

    /**
     * 上次绑定时这一行显示的内容快照，用来判断要不要重绑。
     * 用 ConcurrentHashMap：diff 在 IO 线程读它，主线程的 onBind 同时在写它。
     * 以前每次 submit 都先 `HashMap(boundInfo)` 拷一份几千项的副本交给后台，
     * 搜索框每敲一个字就白拷一遍；换成并发容器后直接读，一次拷贝都不用做。
     */
    private val boundInfo = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * 一行上会变的所有可见内容。
     * 必须存"快照"而不是比较两个 Track：补全后 meta 是在同一个 Track 对象上原地改的，
     * 直接比较 a/b 永远是相等的，DiffUtil 就会判定"没变"，列表里的歌名封面一直不刷新。
     */
    private fun infoOf(t: Track, fav: Boolean = Collect.isFavorite(t.path)): String = buildString {
        append(t.displayTitle).append('\u0001')
        append(t.displayArtist).append('\u0001')
        append(t.duration).append('\u0001')
        append(t.meta?.coverPath.orEmpty()).append('\u0001')
        append(fav)
    }

    var playingPath: String? = null
        set(value) {
            if (field == value) return
            val old = field
            field = value
            // 只重绑"原来是/现在是"这两行；以前整表 notifyDataSetChanged，
            // 几千首时每次播放状态变化都要重绑一屏甚至整表
            val a = if (old == null) -1 else (indexOf[old] ?: -1)
            val b = if (value == null) -1 else (indexOf[value] ?: -1)
            // 用 payload 只重画"强调色 + 左侧竖条"：以前整行重绑会连封面、收藏前缀一起重画，
            // 切歌那一瞬间列表里两行明显闪一下
            if (a >= 0) notifyItemChanged(a, PAYLOAD_PLAYING)
            if (b >= 0 && b != a) notifyItemChanged(b, PAYLOAD_PLAYING)
        }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 提交序号：后台算 diff 期间又来了新列表时，旧结果直接丢掉 */
    private var submitSeq = 0

    fun submit(list: List<Track>) {
        val target = ArrayList(list)          // 立刻快照，调用方之后改原表也不影响
        val old = ArrayList(items)
        // 首次装载（或清空后重来）没有"增量"可言，同步塞进去，别让页面先闪一帧空白
        if (old.isEmpty()) {
            submitSeq++
            applySnapshot(target, null)
            return
        }
        val seq = ++submitSeq
        // 收藏判断直接走 Collect 的无锁快照（isFavorite 读 volatile 的 favSnap，
        // 不进锁）：以前这里先 favoritePaths().toHashSet() 建一份几千项的集，
        // 每次提交（包括每敲一个搜索字）都白分配一遍
        App.scope.launch {
            // 排队期间已经有更新的提交了，这个连 diff 都不用算
            if (seq != submitSeq) return@launch
            // diff 本身在几千首时要几毫秒到几十毫秒（改排序时是全表位移），
            // 放主线程就是一次丢帧；挪到 IO，算完再回主线程只做 dispatch
            val diff = withContext(Dispatchers.IO) {
                // 新表一行的可见内容只跟这一行有关，先按位置算一遍。
                // 以前是在 areContentsTheSame 里现算 infoOf(b)：DiffUtil 会反复问同一对，
                // 同一个 b 被问几次就 buildString + isFavorite 几次
                val tinfo = Array(target.size) { infoOf(target[it]) }
                DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                    override fun getOldListSize(): Int = old.size
                    override fun getNewListSize(): Int = target.size
                    override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                        old[oldPos].path == target[newPos].path

                    override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                        val a = old[oldPos]
                        return (boundInfo[a.path] ?: infoOf(a)) == tinfo[newPos]
                    }
                }, true)
            }
            mainHandler.post {
                if (seq != submitSeq) return@post
                applySnapshot(target, diff)
            }
        }
    }

    private fun applySnapshot(target: List<Track>, diff: DiffUtil.DiffResult?) {
        items.clear()
        items.addAll(target)
        indexOf.clear()
        target.forEachIndexed { i, t -> indexOf[t.path] = i }
        if (diff != null) diff.dispatchUpdatesTo(this) else notifyDataSetChanged()
        // boundInfo 只增不减会白占内存，但收缩绝不能按"当前过滤结果"来：
        // 搜索时列表只有十几首，一收缩就把几千条绑定快照全清了；快照没了，
        // 下次比较退回"现读旧对象"，而补全是同一对象原地改 meta，现读值=新值，
        // 于是被判成"没变化"，补全出来的歌名/封面在列表里死活不刷新
        if (boundInfo.size > 20000) {
            val alive = HashSet<String>()
            cc.fornow.music.data.Library.allTracks.forEach { alive.add(it.path) }
            items.forEach { alive.add(it.path) }
            boundInfo.keys.removeIf { it !in alive }
        }
    }

    /** 进/出多选，或整批替换选中项 */
    fun setSelection(mode: Boolean, sel: Set<String>) {
        val modeChanged = selectionMode != mode
        val oldSel = HashSet(selected)
        selectionMode = mode
        selected.clear()
        selected.addAll(sel)
        if (modeChanged) {
            // 进出多选要收起/放出「⋮」按钮，整屏重绑是必须的
            notifyDataSetChanged()
            return
        }
        // 只是勾选变了：只重绑状态真的变过的那几行，别整表刷。
        // 而且只走勾选 payload——无 payload 的 notifyItemChanged 会整行重绑，
        // 勾一下就把封面重新 loadCover、标题重设一遍（全选几百首时就是几百次）
        // 变化的行很多（全选/全不选几千首）时，逐行 notifyItemChanged 会排几千条更新操作，
        // 同一次布局里一条条消化掉是肉眼可见的卡顿；这种情况直接发一条整段更新，
        // 反正 payload 只改文字和透明度，多刷几行不可见的没有代价
        var changed = 0
        items.forEachIndexed { i, t ->
            if (oldSel.contains(t.path) != selected.contains(t.path)) changed++
        }
        if (changed > 32) {
            notifyItemRangeChanged(0, items.size, PAYLOAD_SELECT)
        } else {
            items.forEachIndexed { i, t ->
                if (oldSel.contains(t.path) != selected.contains(t.path)) {
                    notifyItemChanged(i, PAYLOAD_SELECT)
                }
            }
        }
    }

    fun get(index: Int): Track? = items.getOrNull(index)

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_track, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) =
        onBindViewHolder(holder, position, mutableListOf())

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        val t = items[position]
        // 同一行在同一帧里被要求刷两次时（比如多选模式下正好切歌），RecyclerView 会把
        // 两个 payload 合到一个 list 里一起送过来。以前只认 payloads[0]，
        // 另一件事就被整个跳过：勾了行却看不到「✓」、透明度也没变，得滚出去再滚回来才对
        val hasPlaying = payloads.contains(PAYLOAD_PLAYING)
        val hasSelect = payloads.contains(PAYLOAD_SELECT)
        if (payloads.isNotEmpty() && (hasPlaying || hasSelect)) {
            if (hasPlaying) {
                // 只更新"是不是这一首在播"相关的两处，其它内容（封面/标题/收藏前缀）都不动
                holder.title.setTextColor(
                    if (t.path == playingPath) Themer.accent else 0xFFF1F1F4.toInt()
                )
                holder.playingBar.visibility =
                    if (t.path == playingPath && !selectionMode) View.VISIBLE else View.INVISIBLE
            }
            if (hasSelect) {
                // 同下面的整行绑定，勾选会影响的三处：右侧「✓/时长」、整行透明度、「⋮」按钮
                val checked = selectionMode && selected.contains(t.path)
                holder.duration.text = if (checked) "✓" else fmtTime(t.duration)
                holder.duration.setTextColor(
                    if (checked) Themer.accent else 0xFF83838E.toInt()
                )
                holder.itemView.alpha = if (checked) 0.6f else 1f
                holder.more.visibility = if (selectionMode) View.GONE else View.VISIBLE
            }
            return
        }
        val fav = Collect.isFavorite(t.path)
        boundInfo[t.path] = infoOf(t)
        // 收藏的加个心形前缀，列表里一眼能看出来
        holder.title.text = if (fav) "♥ ${t.displayTitle}" else t.displayTitle
        holder.title.setTextColor(
            if (t.path == playingPath) Themer.accent else 0xFFF1F1F4.toInt()
        )
        // 上面这两句与 payload 分支保持一致：切歌走 payload 时才不会和整行绑定出现两种颜色
        holder.sub.text = t.displayArtist
        holder.cover.loadCover(t)

        // 正在播放那一行左侧亮一条强调色竖条：只靠文字变色在长列表里不够一眼
        holder.playingBar.visibility =
            if (t.path == playingPath && !selectionMode) View.VISIBLE else View.INVISIBLE

        val checked = selectionMode && selected.contains(t.path)
        holder.duration.text = if (checked) "✓" else fmtTime(t.duration)
        holder.duration.setTextColor(
            if (checked) Themer.accent else 0xFF83838E.toInt()
        )
        holder.more.visibility = if (selectionMode) View.GONE else View.VISIBLE
        holder.itemView.alpha = if (checked) 0.6f else 1f

    }

    /**
     * 三个点击监听器在持有者创建时挂一次就够了，位置一律现取 bindingAdapterPosition。
     * 以前挂在 onBindViewHolder 里：滚一屏、搜一次字都要给每一行重新 new 三个 lambda
     * 再 set 三遍监听器，几百行就是几百次多余分配。
     */
    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        val playingBar: View = v.findViewById(R.id.playingBar)
        val cover: ImageView = v.findViewById(R.id.cover)
        val title: TextView = v.findViewById(R.id.title)
        val sub: TextView = v.findViewById(R.id.sub)
        val duration: TextView = v.findViewById(R.id.duration)
        val more: ImageButton = v.findViewById(R.id.more)

        init {
            v.setOnClickListener {
                val i = bindingAdapterPosition
                if (i == RecyclerView.NO_POSITION) return@setOnClickListener
                if (selectionMode) onSelect(i) else onClick(i)
            }
            more.setOnClickListener { mv ->
                val i = bindingAdapterPosition
                if (i != RecyclerView.NO_POSITION) onMore(i, mv)
            }
            v.setOnLongClickListener {
                val i = bindingAdapterPosition
                if (i == RecyclerView.NO_POSITION) return@setOnLongClickListener false
                // 长按进多选；已经在多选里就是勾选/取消
                onSelect(i)
                true
            }
        }
    }
}

class FolderAdapter(
    private val onToggle: (Int) -> Unit,
    private val onLongPress: (Int, View) -> Unit = { _, _ -> }
) : RecyclerView.Adapter<FolderAdapter.VH>() {

    private val items = ArrayList<FolderEntry>()
    private var whiteList = false

    fun submit(list: List<FolderEntry>, whiteList: Boolean) {
        // 每次进页签、切页签、刷新都会 submit 一次，内容常常一模一样。
        // 这种时候再跑一遍 DiffUtil 并 dispatch 更新，等于让 RecyclerView 白走一次布局：
        // 目录多的用户（几百个目录）切页能摸到一下顿挫
        if (this.whiteList == whiteList && items.size == list.size &&
            list.indices.all { items[it] == list[it] }
        ) return
        val modeChanged = this.whiteList != whiteList
        val old = ArrayList(items)
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = list.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos].path == list[newPos].path
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos] == list[newPos]
        }, true)
        this.whiteList = whiteList
        items.clear()
        items.addAll(list)
        // 切换黑白名单时每一行的右侧文案都变了，直接整表重绑；
        // 以前先 dispatchUpdatesTo 再 notifyDataSetChanged，同一次布局里增量+全量混用，
        // RecyclerView 会抛 "Cannot call this method while RecyclerView is computing a layout"
        if (modeChanged) notifyDataSetChanged() else diff.dispatchUpdatesTo(this)
    }

    fun get(index: Int): FolderEntry? = items.getOrNull(index)

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_folder, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val f = items[position]
        holder.name.text = f.name
        holder.name.alpha = if (f.selected) 1f else 0.45f
        holder.detail.text = "${f.path}  ·  ${f.included}/${f.total} 首可用"
        holder.action.text = when {
            whiteList && f.selected -> "保留中"
            whiteList -> "未选"
            f.selected -> "显示中"
            else -> "已屏蔽"
        }
        holder.action.setTextColor(
            if (f.selected) Themer.accent else 0xFF83838E.toInt()
        )
    }

    /**
     * 监听器在持有者创建时挂一次，位置现取 bindingAdapterPosition。
     * 以前挂在 onBindViewHolder 里：文件夹页一次刷新就是每个目录重新 new 三个 lambda
     * 再 set 三遍监听器，和 TrackAdapter 里已经改掉的做法不一致。
     */
    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val detail: TextView = v.findViewById(R.id.detail)
        val action: TextView = v.findViewById(R.id.action)

        init {
            val click = View.OnClickListener {
                val i = bindingAdapterPosition
                if (i != RecyclerView.NO_POSITION) onToggle(i)
            }
            v.setOnClickListener(click)
            action.setOnClickListener(click)
            v.setOnLongClickListener { view ->
                val i = bindingAdapterPosition
                if (i != RecyclerView.NO_POSITION) onLongPress(i, view)
                true
            }
        }
    }
}
