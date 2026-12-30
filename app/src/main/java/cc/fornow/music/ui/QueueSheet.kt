package cc.fornow.music.ui

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import cc.fornow.music.R
import cc.fornow.music.data.Track
import cc.fornow.music.play.PlayerHub

/**
 * 播放队列：看得到、拖得动、删得掉。
 *
 * 竞品（Poweramp 的动态队列、Musicolet 的多队列）核心就在这一步：
 * 点歌之后队列完全不可见，想"下一首换成别的"没有任何入口。
 */
object QueueSheet {

    fun show(activity: AppCompatActivity) {
        val queue = PlayerHub.queue
        if (queue.isEmpty()) {
            Dialogs.toast(activity, "队列是空的，先放一首歌")
            return
        }
        val items = ArrayList(queue)
        val rv = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            setHasFixedSize(true)
            (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)
                ?.supportsChangeAnimations = false
            setPadding(0, 6.dp(activity), 0, 6.dp(activity))
            clipToPadding = false
        }
        // 对话框里的 RecyclerView 以前是 wrap_content：它会把每一行都量一遍，
        // 队列有几千首时光打开这个弹窗就要建几千个 ViewHolder。给一个屏高 55% 的定高，
        // 它才只测可见的十几行。
        val dm = activity.resources.displayMetrics
        val box = android.widget.FrameLayout(activity)
        box.addView(
            rv,
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                (dm.heightPixels * 0.55f).toInt()
            )
        )
        val adapter = QueueAdapter(activity, items) { pos ->
            PlayerHub.jumpToQueue(activity, pos)
            Dialogs.toast(activity, "已跳到第 ${pos + 1} 首")
        }
        rv.adapter = adapter

        // 拖动排序 + 左滑移除
        val touch = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun getMovementFlags(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int =
                makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, ItemTouchHelper.START)

            override fun onMove(
                rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder
            ): Boolean {
                val from = vh.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                if (!PlayerHub.moveInQueue(from, to)) return false
                adapter.move(from, to)
                return true
            }

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val pos = vh.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return
                if (!PlayerHub.removeFromQueue(pos)) {
                    adapter.notifyItemChanged(pos)
                    Dialogs.toast(activity, "队列里只剩这一首了，不能删")
                    return
                }
                adapter.remove(pos)
            }

            override fun isLongPressDragEnabled(): Boolean = false
        })
        touch.attachToRecyclerView(rv)

        // 长按右侧图标进入拖动：普通条目长按留给"点击跳转"，避免误拖
        adapter.onStartDrag = { vh -> touch.startDrag(vh) }
        // 长按这一行：「下一首播放」——队列里排着一堆歌时，最想要的就是把某一首提到
        // 马上要放的位置，以前只能一行行拖着往上挪
        adapter.onLongPress = { anchor, pos ->
            val t = items.getOrNull(pos)
            if (t != null) {
                val popup = android.widget.PopupMenu(activity, anchor)
                popup.menu.add(0, 1, 0, "下一首播放")
                popup.menu.add(0, 2, 1, "从队列移除")
                popup.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        1 -> {
                            if (PlayerHub.insertNext(activity, t)) {
                                Dialogs.toast(activity, "下一首：「${t.displayTitle}」")
                            } else {
                                Dialogs.toast(activity, "插播失败")
                            }
                        }
                        2 -> {
                            if (PlayerHub.removeFromQueue(pos)) adapter.remove(pos)
                            else Dialogs.toast(activity, "队列里只剩这一首了，不能删")
                        }
                    }
                    true
                }
                runCatching { popup.show() }
            }
        }

        val dlg = MaterialAlertDialogBuilder(activity)
            .setTitle(titleOf(items))
            .setMessage("拖动右侧图标排序，向左滑删除，点一首直接播放")
            .setView(box)
            .setPositiveButton("关闭", null)
            .create()
        // 删掉一首后标题里的数量要跟着变，不然"（10 首）"配着一个 9 行的列表
        adapter.onCountChanged = { dlg.setTitle(titleOf(items)) }
        // 队列开着的时候自动播到下一首，「正在播放」那行的高亮要跟着走，
        // 以前只有重新打开弹窗才会更新，看着像高亮卡在上一首
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                adapter.refreshPlaying()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                adapter.refreshPlaying()
            }
        }
        PlayerHub.addUiListener(listener)
        dlg.setOnDismissListener { PlayerHub.removeUiListener(listener) }
        dlg.show()
    }

    /** 标题带上总时长：排一列歌时最想知道的就是"这一批还要听多久" */
    private fun titleOf(items: List<Track>): String {
        var ms = 0L
        items.forEach { ms += it.duration }
        val t = if (ms > 0) " · " + cc.fornow.music.util.fmtTime(ms) else ""
        return "播放队列（${items.size} 首$t）"
    }

    private fun Int.dp(activity: AppCompatActivity): Int =
        (this * activity.resources.displayMetrics.density).toInt()

    @SuppressLint("NotifyDataSetChanged")
    private class QueueAdapter(
        private val ctx: android.content.Context,
        private val items: MutableList<Track>,
        private val onJump: (Int) -> Unit
    ) : RecyclerView.Adapter<QueueAdapter.VH>() {

        var onStartDrag: ((RecyclerView.ViewHolder) -> Unit)? = null
        /** 长按某行：传锚点 View 和该行在队列里的下标 */
        var onLongPress: ((View, Int) -> Unit)? = null
        /** 列表条数变了（删除/拖动不会变条数，只有删除会）——给外面刷标题用 */
        var onCountChanged: (() -> Unit)? = null
        /**
         * 上一次画出来的"正在播放"行下标：只有它变了才重绑，别整表刷。
         * 这里记下标而不是路径：队列里同一首歌可以被加两次（从文件夹加一遍、又手动加一遍），
         * 按路径找只会点亮第一处，第二处明明是当前这首却不高亮
         */
        private var playingIndex = -1

        /** 换歌/暂停后重画高亮（由播放器回调驱动，见 show()） */
        fun refreshPlaying() {
            val now = PlayerHub.currentIndex(ctx)
            if (now == playingIndex) return
            val old = playingIndex
            playingIndex = now
            // 只重绑"旧的那一行 + 新的那一行"：整表刷会让拖动/滑动中的行抖一下
            if (old in items.indices) notifyItemChanged(old)
            if (now in items.indices) notifyItemChanged(now)
        }

        /**
         * 顺序变了以后缓存的下标就过期了：删掉当前播放前面的一首、或把当前这首拖到别处，
         * 播放器里的下标记跟着变，而界面还按旧下标高亮，看上去"高亮停在别人身上"
         */
        private fun invalidatePlaying() {
            playingIndex = -1
            refreshPlaying()
        }

        fun move(from: Int, to: Int) {
            items.add(to, items.removeAt(from))
            notifyItemMoved(from, to)
            // 只重绑跨度内的行去更新序号：拖动过程中 notifyDataSetChanged 会被 RecyclerView
            // 判成"正在布局时改数据"，个别机型直接抛 IllegalStateException
            notifyItemRangeChanged(minOf(from, to), kotlin.math.abs(to - from) + 1)
            invalidatePlaying()
        }

        fun remove(pos: Int) {
            items.removeAt(pos)
            notifyItemRemoved(pos)
            if (pos < items.size) notifyItemRangeChanged(pos, items.size - pos)
            invalidatePlaying()
            onCountChanged?.invoke()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_queue, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val t = items[position]
            holder.no.text = "${position + 1}."
            holder.title.text = t.displayTitle
            // 按队列下标判，不按路径：同一首歌在队列里出现两次时路径会把两行都点亮
            val playing = position == PlayerHub.currentIndex(ctx)
            holder.title.setTextColor(
                if (playing) cc.fornow.music.util.Themer.accent else 0xFFF1F1F4.toInt()
            )
            holder.sub.text = if (playing) "正在播放 · ${t.displayArtist}" else t.displayArtist
            holder.itemView.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                // 行正在被移除时 position 是 NO_POSITION，直接用会变成"已跳到第 0 首"
                if (pos != RecyclerView.NO_POSITION) onJump(pos)
            }
            holder.itemView.setOnLongClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onLongPress?.invoke(holder.itemView, pos)
                // 吃掉长按：不然松手时还会被当成一次点击，直接跳去放了这一首
                true
            }
            holder.drag.setOnTouchListener { _, e ->
                // 只在按下时起拖：以前每个 MOVE 事件都调一次 startDrag，
                // ItemTouchHelper 会把同一个 ViewHolder 反复重新选中，拖动会抖/跳
                if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                    onStartDrag?.invoke(holder)
                }
                // 吃掉事件，免得松手时又触发"跳到这首"
                true
            }
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val no: TextView = v.findViewById(R.id.no)
            val title: TextView = v.findViewById(R.id.title)
            val sub: TextView = v.findViewById(R.id.sub)
            val drag: View = v.findViewById(R.id.drag)
        }
    }
}
