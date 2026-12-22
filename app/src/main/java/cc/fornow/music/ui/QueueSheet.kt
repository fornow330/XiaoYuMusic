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
            setPadding(0, 6.dp(activity), 0, 6.dp(activity))
            clipToPadding = false
        }
        val adapter = QueueAdapter(items) { pos ->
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

        MaterialAlertDialogBuilder(activity)
            .setTitle("播放队列（${items.size} 首）")
            .setMessage("拖动右侧图标排序，向左滑删除，点一首直接播放")
            .setView(rv)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun Int.dp(activity: AppCompatActivity): Int =
        (this * activity.resources.displayMetrics.density).toInt()

    @SuppressLint("NotifyDataSetChanged")
    private class QueueAdapter(
        private val items: MutableList<Track>,
        private val onJump: (Int) -> Unit
    ) : RecyclerView.Adapter<QueueAdapter.VH>() {

        var onStartDrag: ((RecyclerView.ViewHolder) -> Unit)? = null

        fun move(from: Int, to: Int) {
            items.add(to, items.removeAt(from))
            notifyItemMoved(from, to)
            // 只重绑跨度内的行去更新序号：拖动过程中 notifyDataSetChanged 会被 RecyclerView
            // 判成"正在布局时改数据"，个别机型直接抛 IllegalStateException
            notifyItemRangeChanged(minOf(from, to), kotlin.math.abs(to - from) + 1)
        }

        fun remove(pos: Int) {
            items.removeAt(pos)
            notifyItemRemoved(pos)
            if (pos < items.size) notifyItemRangeChanged(pos, items.size - pos)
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
            val playing = t.path == PlayerHub.mediaIdOf()
            holder.title.setTextColor(
                if (playing) 0xFFB6A2FF.toInt() else 0xFFF1F1F4.toInt()
            )
            holder.sub.text = if (playing) "正在播放 · ${t.displayArtist}" else t.displayArtist
            holder.itemView.setOnClickListener { onJump(holder.bindingAdapterPosition) }
            holder.drag.setOnTouchListener { _, _ ->
                // 手指按在右侧图标上才开始拖动；吃掉事件，免得松手时又触发"跳到这首"
                onStartDrag?.invoke(holder)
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
