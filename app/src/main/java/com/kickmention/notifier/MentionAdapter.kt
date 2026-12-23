package com.kickmention.notifier

import android.content.Intent
import android.net.Uri
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.kickmention.notifier.databinding.ItemMentionBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MentionAdapter : ListAdapter<MentionRecord, MentionAdapter.VH>(DiffCallback) {

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale("tr", "TR"))

    inner class VH(private val binding: ItemMentionBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: MentionRecord) {
            binding.tvSender.text = item.sender
            binding.tvKeyword.text = item.matchedKeyword
            binding.tvTime.text = if (item.timestampMs > 0L) {
                timeFormat.format(Date(item.timestampMs))
            } else ""
            binding.tvContent.text = item.content

            binding.root.setOnClickListener {
                val url = "https://kick.com/${item.channelSlug}"
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                it.context.startActivity(intent)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemMentionBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    private object DiffCallback : DiffUtil.ItemCallback<MentionRecord>() {
        override fun areItemsTheSame(oldItem: MentionRecord, newItem: MentionRecord): Boolean =
            oldItem.id == newItem.id && oldItem.timestampMs == newItem.timestampMs

        override fun areContentsTheSame(oldItem: MentionRecord, newItem: MentionRecord): Boolean =
            oldItem == newItem
    }
}
