package dev.sof.messenger.ui

import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import dev.sof.messenger.data.StoredMessage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatAdapter : RecyclerView.Adapter<ChatAdapter.Holder>() {

    private val items = mutableListOf<StoredMessage>()
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    class Holder(val container: LinearLayout, val bubble: TextView, val meta: TextView) :
        RecyclerView.ViewHolder(container)

    fun submit(messages: List<StoredMessage>) {
        items.clear()
        items.addAll(messages)
        notifyDataSetChanged()
    }

    fun append(message: StoredMessage) {
        items.add(message)
        notifyItemInserted(items.size - 1)
    }

    fun update(id: String, block: (StoredMessage) -> Unit) {
        val index = items.indexOfFirst { it.id == id }
        if (index >= 0) {
            block(items[index])
            notifyItemChanged(index)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val context = parent.context
        val container = LinearLayout(context)
        container.orientation = LinearLayout.VERTICAL
        val params = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        params.bottomMargin = Ui.dp(context, 6)
        container.layoutParams = params

        val bubble = Ui.text(context, "", 14f, Ui.TEXT)
        bubble.setTextIsSelectable(true)
        val pad = Ui.dp(context, 10)
        bubble.setPadding(pad, pad, pad, pad)

        val meta = Ui.text(context, "", 10f, Ui.MUTED)
        container.addView(bubble)
        container.addView(meta)
        return Holder(container, bubble, meta)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val message = items[position]
        val context = holder.container.context
        holder.bubble.background = Ui.rounded(
            if (message.outgoing) Ui.OUT_BUBBLE else Ui.IN_BUBBLE, 12, context
        )
        val body = when {
            message.kind != "file" -> message.body
            message.progress >= 0 && message.fileSize > 0 ->
                "файл: ${message.fileName}\n${percent(message.progress, message.fileSize)}"
            else -> "файл: ${message.fileName}"
        }
        holder.bubble.text = body
        holder.container.gravity = if (message.outgoing) Gravity.END else Gravity.START
        val status = when (message.status) {
            "pending" -> " · в очереди"
            "sent" -> " · отправлено"
            "delivered" -> " · доставлено"
            "received" -> " · получено"
            "corrupt" -> " · повреждён"
            "failed" -> " · не доставлено"
            else -> ""
        }
        holder.meta.text = timeFormat.format(Date(message.ts)) + status
    }

    private fun percent(done: Long, total: Long): String {
        if (total <= 0) return ""
        val value = (done * 100 / total).toInt()
        return "$value% (${done / 1024} / ${total / 1024} КБ)"
    }

    override fun getItemCount(): Int = items.size
}
