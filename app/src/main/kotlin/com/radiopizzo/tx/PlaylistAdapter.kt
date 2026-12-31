package com.radiopizzo.tx

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class PlaylistAdapter(
    private val items: MutableList<PlaylistTrack>,
    private val onMoveUp: (Int) -> Unit,
    private val onMoveDown: (Int) -> Unit,
    private val onRemove: (Int) -> Unit
) : RecyclerView.Adapter<PlaylistAdapter.Holder>() {

    private var activeIndex: Int = -1

    fun setActiveIndex(index: Int) {
        activeIndex = index
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_playlist_track, parent, false)
        return Holder(v)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val track = items[position]
        val prefix = if (position == activeIndex) "▶ " else "${position + 1}. "
        holder.title.text = "$prefix${track.title}"

        holder.btnUp.isEnabled = position > 0
        holder.btnDown.isEnabled = position < items.lastIndex

        holder.btnUp.setOnClickListener { onMoveUp(position) }
        holder.btnDown.setOnClickListener { onMoveDown(position) }
        holder.btnRemove.setOnClickListener { onRemove(position) }
    }

    override fun getItemCount(): Int = items.size

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.textTrackTitle)
        val btnUp: Button = view.findViewById(R.id.btnUp)
        val btnDown: Button = view.findViewById(R.id.btnDown)
        val btnRemove: Button = view.findViewById(R.id.btnRemove)
    }
}
