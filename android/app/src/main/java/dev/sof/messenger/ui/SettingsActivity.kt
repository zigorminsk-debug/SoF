package dev.sof.messenger.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import dev.sof.messenger.app.SofRuntime
import dev.sof.messenger.core.Logx
import dev.sof.messenger.data.AppSettings

/** Настройки: номер и карточка, транспорт, Google Push, идентичность, диагностика. */
class SettingsActivity : AppCompatActivity() {

    private lateinit var nameInput: TextView
    private lateinit var tcpInput: TextView
    private lateinit var udpInput: TextView
    private lateinit var discoveryCheck: CheckBox
    private lateinit var relayCheck: CheckBox
    private lateinit var rendezvousCheck: CheckBox
    private lateinit var brokersInput: TextView
    private lateinit var stunInput: TextView
    private lateinit var firebaseInput: TextView
    private lateinit var serviceAccountInput: TextView
    private lateinit var tokenView: TextView
    private lateinit var logView: TextView

    private lateinit var settings: AppSettings

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SofRuntime.attach(this)
        settings = SofRuntime.settings()
        setContentView(build())
    }

    private fun build(): android.view.View {
        val pad = Ui.dp(this, 14)
        val root = Ui.column(this)
        root.setBackgroundColor(Ui.BG)
        root.setPadding(pad, pad, pad, pad)

        root.addView(Ui.text(this, "Настройки", 22f, Ui.TEXT, true))
        root.addView(Ui.text(this, SofRuntime.buildLabel, 11f, Ui.MUTED))
        root.addView(Ui.spacer(this, 10))

        // --- номер и карточка
        val identityCard = Ui.card(this)
        identityCard.addView(Ui.text(this, "Мой номер", 14f, Ui.ACCENT, true))
        identityCard.addView(Ui.text(this, SofRuntime.identity.number, 20f, Ui.TEXT, true))
        identityCard.addView(
            Ui.text(this, "Отпечаток: ${SofRuntime.identity.fingerprint}", 10f, Ui.MUTED)
        )
        val cardButtons = Ui.row(this)
        cardButtons.addView(Ui.button(this, "Копировать карточку") {
            copy(SofRuntime.myCard())
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        cardButtons.addView(Ui.button(this, "Поделиться") {
            share(SofRuntime.myCard())
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        identityCard.addView(cardButtons)
        root.addView(identityCard)
        root.addView(Ui.spacer(this, 10))

        // --- профиль и транспорт
        val transport = Ui.card(this)
        transport.addView(Ui.text(this, "Профиль и транспорт", 14f, Ui.ACCENT, true))
        nameInput = Ui.edit(this, "Имя, которое видят собеседники")
        nameInput.text = settings.displayName
        transport.addView(nameInput)
        val ports = Ui.row(this)
        tcpInput = Ui.edit(this, "TCP-порт", numeric = true)
        tcpInput.text = settings.tcpPort.toString()
        udpInput = Ui.edit(this, "UDP-порт", numeric = true)
        udpInput.text = settings.udpPort.toString()
        ports.addView(tcpInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        ports.addView(udpInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        transport.addView(ports)
        discoveryCheck = CheckBox(this)
        discoveryCheck.setTextColor(Ui.TEXT)
        discoveryCheck.text = "LAN-обнаружение (multicast)"
        discoveryCheck.isChecked = settings.discoveryEnabled
        transport.addView(discoveryCheck)
        relayCheck = CheckBox(this)
        relayCheck.setTextColor(Ui.TEXT)
        relayCheck.text = "Разрешить релей через пиров"
        relayCheck.isChecked = settings.relayEnabled
        transport.addView(relayCheck)
        transport.addView(Ui.button(this, "Сохранить профиль", Ui.ACCENT) { saveTransport() })
        root.addView(transport)
        root.addView(Ui.spacer(this, 10))

        // --- бесплатные публичные серверы (рандеву)
        val free = Ui.card(this)
        free.addView(Ui.text(this, "Бесплатные серверы (создание пары)", 14f, Ui.ACCENT, true))
        free.addView(
            Ui.text(
                this,
                "Своего сервера нет: STUN узнаёт внешний адрес, публичные MQTT-брокеры передают " +
                    "офферы и зашифрованные кадры, когда прямой канал недоступен. Брокер видит только " +
                    "хеш номера и шифротекст — ключи остаются у собеседников.",
                10f, Ui.MUTED
            )
        )
        rendezvousCheck = CheckBox(this)
        rendezvousCheck.setTextColor(Ui.TEXT)
        rendezvousCheck.text = "Использовать бесплатные серверы для пары"
        rendezvousCheck.isChecked = settings.rendezvousEnabled
        free.addView(rendezvousCheck)
        brokersInput = Ui.edit(this, "MQTT-брокеры через запятую", multiline = true)
        brokersInput.text = settings.brokers
        free.addView(brokersInput)
        stunInput = Ui.edit(this, "STUN-серверы через запятую", multiline = true)
        stunInput.text = settings.stunServers
        free.addView(stunInput)
        free.addView(Ui.button(this, "Сохранить серверы", Ui.ACCENT) { saveRendezvous() })
        root.addView(free)
        root.addView(Ui.spacer(this, 10))

        // --- Google Push
        val push = Ui.card(this)
        push.addView(Ui.text(this, "Google Push (FCM)", 14f, Ui.ACCENT, true))
        push.addView(
            Ui.text(
                this,
                "Свой Firebase-проект, package dev.sof.messenger. Клиентские параметры нужны для приёма, " +
                    "service account — для отправки побудок. Подробности: docs/SETUP_PUSH.md",
                10f, Ui.MUTED
            )
        )
        firebaseInput = Ui.edit(
            this,
            "{\"projectId\":\"…\",\"applicationId\":\"1:…:android:…\",\"apiKey\":\"AIza…\",\"gcmSenderId\":\"…\"}",
            multiline = true
        )
        firebaseInput.text = settings.firebaseClientJson
        push.addView(firebaseInput)
        serviceAccountInput = Ui.edit(this, "Service account JSON (для отправки push)", multiline = true)
        serviceAccountInput.text = settings.serviceAccountJson
        push.addView(serviceAccountInput)
        push.addView(Ui.button(this, "Сохранить push-настройки", Ui.ACCENT) { savePush() })
        tokenView = Ui.text(this, tokenLabel(), 10f, Ui.MUTED)
        push.addView(tokenView)
        root.addView(push)
        root.addView(Ui.spacer(this, 10))

        // --- идентичность
        val identity = Ui.card(this)
        identity.addView(Ui.text(this, "Перенос идентичности", 14f, Ui.ACCENT, true))
        identity.addView(
            Ui.text(
                this,
                "Экспорт даёт строку SOFID1:… — это приватный ключ. Перенесите на второе устройство " +
                    "(Windows/Android) и удалите из буфера. Импорт заменит номер на устройстве.",
                10f, Ui.MUTED
            )
        )
        val idRow = Ui.row(this)
        idRow.addView(Ui.button(this, "Экспорт") {
            AlertDialog.Builder(this)
                .setTitle("Экспорт идентичности")
                .setMessage(SofRuntime.identityExport())
                .setPositiveButton("Копировать") { _, _ -> copy(SofRuntime.identityExport()) }
                .setNegativeButton("Закрыть", null)
                .show()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        idRow.addView(Ui.button(this, "Импорт") { importIdentityDialog() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        identity.addView(idRow)
        root.addView(identity)
        root.addView(Ui.spacer(this, 10))

        // --- диагностика
        val diagnostics = Ui.card(this)
        diagnostics.addView(Ui.text(this, "Диагностика", 14f, Ui.ACCENT, true))
        logView = Ui.text(this, Logx.snapshot().takeLast(40).joinToString("\n"), 9f, Ui.MUTED)
        val logButtons = Ui.row(this)
        logButtons.addView(Ui.button(this, "Обновить лог") {
            logView.text = Logx.snapshot().takeLast(60).joinToString("\n")
            tokenView.text = tokenLabel()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        logButtons.addView(Ui.button(this, "Копировать лог") {
            copy(Logx.snapshot().joinToString("\n"))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        diagnostics.addView(logButtons)
        diagnostics.addView(logView)
        root.addView(diagnostics)

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Ui.BG)
        scroll.addView(root)
        return scroll
    }

    private fun tokenLabel(): String =
        if (SofRuntime.fcmToken.isBlank()) {
            "FCM-токен: нет (push не настроен или ещё не получен)"
        } else {
            "FCM-токен: ${SofRuntime.fcmToken}"
        }

    private fun saveTransport() {
        settings = settings.copy(
            displayName = nameInput.text.toString().trim(),
            tcpPort = tcpInput.text.toString().toIntOrNull() ?: 47544,
            udpPort = udpInput.text.toString().toIntOrNull() ?: 47545,
            discoveryEnabled = discoveryCheck.isChecked,
            relayEnabled = relayCheck.isChecked
        )
        SofRuntime.saveSettings(settings)
        toast("Профиль сохранён")
    }

    private fun saveRendezvous() {
        settings = settings.copy(
            rendezvousEnabled = rendezvousCheck.isChecked,
            brokers = brokersInput.text.toString().trim(),
            stunServers = stunInput.text.toString().trim()
        )
        SofRuntime.saveSettings(settings)
        toast("Серверы сохранены, канал перезапущен")
    }

    private fun savePush() {
        settings = settings.copy(
            firebaseClientJson = firebaseInput.text.toString().trim(),
            serviceAccountJson = serviceAccountInput.text.toString().trim()
        )
        SofRuntime.saveSettings(settings)
        tokenView.text = tokenLabel()
        toast("Push-настройки сохранены. Перезапустите приложение для регистрации токена.")
    }

    private fun importIdentityDialog() {
        val input = Ui.edit(this, "SOFID1:…", multiline = true)
        val container = Ui.column(this)
        val pad = Ui.dp(this, 12)
        container.setPadding(pad, pad, pad, pad)
        container.addView(
            Ui.text(this, "Внимание: номер и все чаты на этом устройстве будут заменены.", 11f, Ui.DANGER)
        )
        container.addView(input)
        AlertDialog.Builder(this)
            .setTitle("Импорт идентичности")
            .setView(container)
            .setPositiveButton("Импортировать") { _, _ ->
                if (SofRuntime.importIdentity(input.text.toString())) {
                    toast("Идентичность импортирована: ${SofRuntime.identity.number}")
                    recreate()
                } else {
                    toast("Не удалось: строка не распознана")
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun copy(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("SoF", text))
        toast("Скопировано в буфер")
    }

    private fun share(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "Передать карточку SoF"))
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}
