package dev.sof.messenger.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.sof.messenger.app.SofRuntime
import dev.sof.messenger.data.Contact
import dev.sof.messenger.data.StoredMessage

class MainActivity : AppCompatActivity(), SofRuntime.Observer {

    private lateinit var list: RecyclerView
    private lateinit var adapter: ContactsAdapter
    private lateinit var subtitle: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SofRuntime.attach(this)
        SofRuntime.ensureStarted(this)
        SofRuntime.addObserver(this)
        askPermissions()
        setContentView(build())
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        SofRuntime.removeObserver(this)
        super.onDestroy()
    }

    private fun build(): View {
        val pad = Ui.dp(this, 14)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        root.setPadding(pad, pad, pad, pad)

        root.addView(Ui.text(this, "SoF", 24f, Ui.TEXT, true))
        subtitle = Ui.text(this, "", 12f, Ui.MUTED)
        root.addView(subtitle)
        root.addView(Ui.spacer(this, 10))

        adapter = ContactsAdapter { contact -> openChat(contact) }
        list = RecyclerView(this)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        root.addView(
            list,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        val buttons = Ui.row(this)
        buttons.addView(
            Ui.button(this, "＋ Контакт") { addContactDialog() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        buttons.addView(
            Ui.button(this, "Мой номер") { showMyCard() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        buttons.addView(
            Ui.button(this, "Настройки") { startActivity(Intent(this, SettingsActivity::class.java)) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(buttons)

        val buttons2 = Ui.row(this)
        buttons2.addView(
            Ui.button(this, "📞 Позвонить по номеру", Ui.ACCENT) { callByNumberDialog() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(buttons2)
        return root
    }

    private fun refresh() {
        if (!::adapter.isInitialized) return
        adapter.submit(SofRuntime.contacts())
        val identity = SofRuntime.identity.number
        val summary = SofRuntime.sessionManager.statusSummary()
        val push = if (SofRuntime.fcmToken.isNotBlank()) "push готов" else "push не настроен"
        subtitle.text = "$identity · $summary · $push"
    }

    private fun openChat(contact: Contact) {
        startActivity(
            Intent(this, ChatActivity::class.java).putExtra(ChatActivity.EXTRA_PEER, contact.number)
        )
    }

    private fun addContactDialog() {
        val input = Ui.edit(this, "SOF1:…  (карточка собеседника)", multiline = true)
        val container = Ui.column(this)
        val pad = Ui.dp(this, 12)
        container.setPadding(pad, pad, pad, pad)
        container.addView(
            Ui.text(
                this,
                "Попросите собеседника открыть «Мой номер» → «Копировать» и пришлите вам карточку.",
                12f, Ui.MUTED
            )
        )
        container.addView(input)
        AlertDialog.Builder(this)
            .setTitle("Добавить контакт")
            .setView(container)
            .setPositiveButton("Добавить") { _, _ ->
                val contact = SofRuntime.addContactFromText(input.text.toString())
                if (contact == null) {
                    toast("Карточка не распознана")
                } else {
                    toast("Контакт «${contact.name}» добавлен")
                    refresh()
                }
            }
            .setNeutralButton("Мой номер") { _, _ -> showMyCard() }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /**
     * Набор по номеру: позвонить можно любому, чей номер известен, даже без карточки.
     * Если ключа собеседника ещё нет — приложение само «познакомится» через free-сервер.
     */
    private fun callByNumberDialog() {
        val input = Ui.edit(this, "SOF-XXXX-XXXX-XXXX-XXXX", numeric = false)
        input.setSingleLine(true)
        val container = Ui.column(this)
        val pad = Ui.dp(this, 12)
        container.setPadding(pad, pad, pad, pad)
        container.addView(
            Ui.text(
                this,
                "Введите номер собеседника. Карточка не обязательна: ключ подтянется " +
                    "через бесплатный сервер, а звонок пойдёт напрямую.",
                12f, Ui.MUTED
            )
        )
        container.addView(input)
        AlertDialog.Builder(this)
            .setTitle("Позвонить по номеру")
            .setView(container)
            .setPositiveButton("Позвонить") { _, _ ->
                val typed = input.text.toString()
                val number = SofRuntime.normalizeNumber(typed)
                if (number == null) {
                    toast("Номер должен выглядеть как SOF-XXXX-XXXX-XXXX-XXXX")
                    return@setPositiveButton
                }
                if (number == SofRuntime.identity.number) {
                    toast("Это ваш собственный номер")
                    return@setPositiveButton
                }
                val callId = SofRuntime.callNumber(number)
                if (callId == null) {
                    toast("Не удалось начать звонок: занято или нет канала")
                    return@setPositiveButton
                }
                startActivity(
                    Intent(this, CallActivity::class.java).putExtra(CallActivity.EXTRA_CALL_ID, callId)
                )
                refresh()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showMyCard() {
        val card = SofRuntime.myCard()
        val container = Ui.column(this)
        val pad = Ui.dp(this, 14)
        container.setPadding(pad, pad, pad, pad)
        container.addView(Ui.text(this, SofRuntime.identity.number, 20f, Ui.ACCENT, true))
        container.addView(
            Ui.text(this, "Передайте эту карточку собеседнику — по ней он добавит вас.", 12f, Ui.MUTED)
        )
        container.addView(Ui.spacer(this, 8))
        val cardView = Ui.text(this, card, 10f, Ui.TEXT)
        cardView.setTextIsSelectable(true)
        container.addView(cardView)
        container.addView(Ui.spacer(this, 8))
        container.addView(Ui.text(this, "Отпечаток ключа: ${SofRuntime.identity.fingerprint}", 11f, Ui.MUTED))
        AlertDialog.Builder(this)
            .setTitle("Мой номер")
            .setView(container)
            .setPositiveButton("Копировать") { _, _ -> copyToClipboard(card) }
            .setNeutralButton("Поделиться") { _, _ -> shareText(card) }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun askPermissions() {
        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = wanted.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 42)
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("SoF", text))
        toast("Скопировано")
    }

    private fun shareText(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "Передать карточку SoF"))
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun onMessage(peer: String, message: StoredMessage) {
        refresh()
    }

    override fun onStatus(peer: String, id: String, status: String) {
        refresh()
    }

    override fun onPeerStatus(number: String, online: Boolean) {
        refresh()
    }
}
