package dev.sof.messenger.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.sof.messenger.app.SofRuntime
import dev.sof.messenger.data.StoredMessage
import java.io.File

class ChatActivity : AppCompatActivity(), SofRuntime.Observer {

    companion object {
        const val EXTRA_PEER = "peer"
    }

    private lateinit var peer: String
    private lateinit var adapter: ChatAdapter
    private lateinit var listView: RecyclerView
    private lateinit var statusView: TextView
    private lateinit var input: TextView

    private val pickFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) sendPickedFile(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        peer = intent.getStringExtra(EXTRA_PEER) ?: ""
        if (peer.isBlank()) {
            finish()
            return
        }
        SofRuntime.attach(this)
        SofRuntime.ensureStarted(this)
        SofRuntime.addObserver(this)
        setContentView(build())
        reload()
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    override fun onDestroy() {
        SofRuntime.removeObserver(this)
        super.onDestroy()
    }

    private fun build(): android.view.View {
        val pad = Ui.dp(this, 12)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        root.setPadding(pad, pad, pad, pad)

        val contact = SofRuntime.store.contact(peer)
        root.addView(Ui.text(this, contact?.name?.ifBlank { peer } ?: peer, 18f, Ui.TEXT, true))
        statusView = Ui.text(this, "", 11f, Ui.MUTED)
        root.addView(statusView)

        adapter = ChatAdapter()
        listView = RecyclerView(this)
        listView.layoutManager = LinearLayoutManager(this)
        listView.adapter = adapter
        root.addView(
            listView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        val inputRow = Ui.row(this)
        input = Ui.edit(this, "Сообщение…")
        inputRow.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputRow.addView(Ui.button(this, "📎") { pickFile.launch("*/*") })
        inputRow.addView(Ui.button(this, "→") { sendText() })
        root.addView(inputRow)

        val actions = Ui.row(this)
        actions.addView(
            Ui.button(this, "📞 Звонок", Ui.ACCENT) { startCall() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        actions.addView(
            Ui.button(this, "Код безопасности") { showSafetyCode() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(actions)
        return root
    }

    private fun reload() {
        adapter.submit(SofRuntime.store.messages(peer))
        if (adapter.itemCount > 0) listView.scrollToPosition(adapter.itemCount - 1)
        updateStatus()
    }

    private fun updateStatus() {
        if (!::statusView.isInitialized) return
        val contact = SofRuntime.store.contact(peer)
        val channel = SofRuntime.sessionManager.statusText(peer)
        val verify = if (contact?.verified == true) "ключ сверен" else "ключ не сверен"
        statusView.text = "$peer · $channel · $verify"
    }

    private fun sendText() {
        val body = input.text.toString().trim()
        if (body.isEmpty()) return
        input.text = ""
        SofRuntime.sessionManager.sendText(peer, body)
        adapter.append(
            StoredMessage(
                id = "local",
                peer = peer,
                ts = System.currentTimeMillis(),
                outgoing = true,
                kind = "text",
                body = body,
                status = "pending"
            )
        )
        listView.scrollToPosition(adapter.itemCount - 1)
    }

    private fun sendPickedFile(uri: Uri) {
        try {
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "file.bin"
            val target = File(cacheDir, "send_${System.currentTimeMillis()}_$name")
            contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            SofRuntime.sessionManager.sendFile(peer, target, name, "application/octet-stream")
            toast("Отправляю файл ($name)")
            reload()
        } catch (e: Exception) {
            toast("Не удалось прочитать файл: ${e.message}")
        }
    }

    private fun startCall() {
        val callId = SofRuntime.sessionManager.startCall(peer)
        if (callId == null) {
            toast("Не удалось позвонить: занято, нет канала и не удалось познакомиться по номеру")
            return
        }
        startActivity(Intent(this, CallActivity::class.java).putExtra(CallActivity.EXTRA_CALL_ID, callId))
    }

    private fun showSafetyCode() {
        val contact = SofRuntime.store.contact(peer)
        val code = contact?.let { SofRuntime.safetyCode(it) }
        val container = Ui.column(this)
        val pad = Ui.dp(this, 14)
        container.setPadding(pad, pad, pad, pad)
        if (code == null) {
            container.addView(
                Ui.text(this, "Нет публичного ключа собеседника: добавьте его карточку.", 13f, Ui.DANGER)
            )
        } else {
            container.addView(Ui.text(this, code, 26f, Ui.ACCENT, true))
            container.addView(
                Ui.text(
                    this,
                    "Сверьте эти 12 цифр с собеседником по другому каналу (голосом). " +
                        "Совпало — ключи подлинные, MITM исключён.",
                    12f, Ui.MUTED
                )
            )
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Код безопасности")
            .setView(container)
            .setPositiveButton("Сверил") { _, _ ->
                contact?.let {
                    it.verified = true
                    SofRuntime.store.upsertContact(it)
                    updateStatus()
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun onMessage(messagePeer: String, message: StoredMessage) {
        if (messagePeer != peer) return
        reload()
    }

    override fun onStatus(statusPeer: String, id: String, status: String) {
        if (statusPeer != peer) return
        reload()
    }

    override fun onProgress(progressPeer: String, id: String, done: Long, total: Long) {
        if (progressPeer != peer) return
        adapter.update(id) { message ->
            message.progress = done
        }
    }

    override fun onPeerStatus(number: String, online: Boolean) {
        if (number == peer) updateStatus()
    }
}
