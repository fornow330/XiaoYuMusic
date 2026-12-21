package cc.fornow.music.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import cc.fornow.music.R
import cc.fornow.music.data.FolderEntry
import cc.fornow.music.data.Track
import cc.fornow.music.util.fmtTime
import cc.fornow.music.util.loadCover

class TrackAdapter(
    private val onClick: (Int) -> Unit,
    private val onMore: (Int, View) -> Unit
) : RecyclerView.Adapter<TrackAdapter.VH>() {

    private val items = ArrayList<Track>()

    var playingPath: String? = null
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    fun submit(list: List<Track>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun get(index: Int): Track? = items.getOrNull(index)

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_track, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val t = items[position]
        // 收藏的加个心形前缀，列表里一眼能看出来
        holder.title.text =
            if (cc.fornow.music.data.Collect.isFavorite(t.path)) "♥ ${t.displayTitle}" else t.displayTitle
        holder.title.setTextColor(
            if (t.path == playingPath) 0xFFB6A2FF.toInt() else 0xFFF1F1F4.toInt()
        )
        holder.sub.text = t.displayArtist
        holder.duration.text = fmtTime(t.duration)
        holder.cover.loadCover(t)
        holder.itemView.setOnClickListener {
            val i = holder.bindingAdapterPosition
            if (i != RecyclerView.NO_POSITION) onClick(i)
        }
        holder.more.setOnClickListener { v ->
            val i = holder.bindingAdapterPosition
            if (i != RecyclerView.NO_POSITION) onMore(i, v)
        }
        holder.itemView.setOnLongClickListener { v ->
            val i = holder.bindingAdapterPosition
            if (i != RecyclerView.NO_POSITION) onMore(i, v)
            true
        }
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.cover)
        val title: TextView = v.findViewById(R.id.title)
        val sub: TextView = v.findViewById(R.id.sub)
        val duration: TextView = v.findViewById(R.id.duration)
        val more: ImageButton = v.findViewById(R.id.more)
    }
}

class FolderAdapter(
    private val onToggle: (Int) -> Unit,
    private val onLongPress: (Int, View) -> Unit = { _, _ -> }
) : RecyclerView.Adapter<FolderAdapter.VH>() {

    private val items = ArrayList<FolderEntry>()
    private var whiteList = false

    fun submit(list: List<FolderEntry>, whiteList: Boolean) {
        this.whiteList = whiteList
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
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
            if (f.selected) 0xFFB6A2FF.toInt() else 0xFF83838E.toInt()
        )
        holder.itemView.setOnClickListener {
            val i = holder.bindingAdapterPosition
            if (i != RecyclerView.NO_POSITION) onToggle(i)
        }
        holder.action.setOnClickListener {
            val i = holder.bindingAdapterPosition
            if (i != RecyclerView.NO_POSITION) onToggle(i)
        }
        holder.itemView.setOnLongClickListener { v ->
            val i = holder.bindingAdapterPosition
            if (i != RecyclerView.NO_POSITION) onLongPress(i, v)
            true
        }
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val detail: TextView = v.findViewById(R.id.detail)
        val action: TextView = v.findViewById(R.id.action)
    }
}
