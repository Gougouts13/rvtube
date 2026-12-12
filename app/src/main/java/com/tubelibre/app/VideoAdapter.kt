package com.tubelibre.app

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load

class VideoAdapter(private val onClick: (VideoItem) -> Unit) :
    RecyclerView.Adapter<VideoAdapter.VH>() {

    val items = mutableListOf<VideoItem>()

    fun set(list: List<VideoItem>) { items.clear(); items.addAll(list); notifyDataSetChanged() }
    fun add(list: List<VideoItem>) { val s = items.size; items.addAll(list); notifyItemRangeInserted(s, list.size) }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val title: TextView = v.findViewById(R.id.title)
        val channel: TextView = v.findViewById(R.id.channel)
        val duration: TextView = v.findViewById(R.id.duration)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_video, parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, pos: Int) {
        val it = items[pos]
        h.title.text = it.title
        h.channel.text = it.channel
        h.duration.text = Yt.formatDuration(it.durationSec)
        h.thumb.load(it.thumb) { crossfade(true) }
        h.itemView.setOnClickListener { _ -> onClick(it) }
    }
}
