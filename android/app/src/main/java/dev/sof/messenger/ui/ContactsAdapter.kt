package dev.sof.messenger.ui

import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import dev.sof.messenger.app.SofRuntime
import dev.sof.messenger.data.Contact

class ContactsAdapter(
    private val onClick: (Contact) -> Unit
) : RecyclerView.Adapter<ContactsAdapter.Holder>() {

    private val items = mutableListOf<Contact>()

    class Holder(
        val container: LinearLayout,
        val name: TextView,
        val meta: TextView,
        val preview: TextView
    ) : RecyclerView.ViewHolder(container)

    fun submit(contacts: List<Contact>) {
        items.clear()
        items.addAll(contacts)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val context = parent.context
        val card = Ui.card(context)
        val layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        layoutParams.bottomMargin = Ui.dp(context, 8)
        card.layoutParams = layoutParams

        val name = Ui.text(context, "", 16f, Ui.TEXT, true)
        val meta = Ui.text(context, "", 11f, Ui.MUTED)
        val preview = Ui.text(context, "", 12f, Ui.TEXT)
        preview.maxLines = 1
        card.addView(name)
        card.addView(meta)
        card.addView(preview)
        return Holder(card, name, meta, preview)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val contact = items[position]
        holder.name.text = contact.name.ifBlank { contact.number }
        val online = SofRuntime.sessionManager.statusText(contact.number)
        holder.meta.text = "${contact.number} · $online"
        val last = SofRuntime.store.lastMessage(contact.number)
        holder.preview.text = when {
            last == null -> "нет сообщений — нажмите, чтобы начать"
            last.kind == "file" -> "файл: ${last.fileName ?: last.body}"
            else -> last.body
        }
        holder.container.setOnClickListener { onClick(contact) }
    }

    override fun getItemCount(): Int = items.size
}
