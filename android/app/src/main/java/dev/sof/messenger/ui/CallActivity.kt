package dev.sof.messenger.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import dev.sof.messenger.app.SofRuntime

/** Экран звонка: входящий/исходящий, набор, разговор. Медиа идёт по UDP (AudioEngine). */
class CallActivity : AppCompatActivity(), SofRuntime.Observer {

    companion object {
        const val EXTRA_CALL_ID = "callId"
    }

    private lateinit var titleView: TextView
    private lateinit var stateView: TextView
    private lateinit var acceptButton: Button
    private lateinit var hangupButton: Button

    private var callId: String = ""
    private var incoming = false
    private var finished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        callId = intent.getStringExtra(EXTRA_CALL_ID) ?: ""
        SofRuntime.attach(this)
        SofRuntime.addObserver(this)
        val call = SofRuntime.sessionManager.activeCall
        incoming = call != null && !call.outgoing
        setContentView(build())
        val peer = call?.peer ?: ""
        val name = SofRuntime.store.contact(peer)?.name?.ifBlank { peer } ?: peer
        titleView.text = name
        updateState(if (incoming) "входящий звонок" else "соединение…")
    }

    override fun onDestroy() {
        SofRuntime.removeObserver(this)
        if (!finished && SofRuntime.sessionManager.activeCall != null) {
            SofRuntime.sessionManager.hangup()
        }
        super.onDestroy()
    }

    private fun build(): android.view.View {
        val pad = Ui.dp(this, 20)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Ui.BG)
        root.gravity = android.view.Gravity.CENTER_HORIZONTAL
        root.setPadding(pad, Ui.dp(this, 60), pad, pad)

        titleView = Ui.text(this, "", 26f, Ui.TEXT, true)
        titleView.gravity = android.view.Gravity.CENTER
        root.addView(titleView)

        stateView = Ui.text(this, "", 14f, Ui.ACCENT)
        stateView.gravity = android.view.Gravity.CENTER
        root.addView(stateView)
        root.addView(Ui.spacer(this, 30))

        root.addView(
            Ui.text(
                this,
                "Голос идёт напрямую между устройствами\n(ADPCM 16 кГц, AES-256-GCM, ~72 кбит/с)",
                11f, Ui.MUTED
            )
        )
        root.addView(Ui.spacer(this, 24))

        acceptButton = Ui.button(this, "Принять", Ui.ACCENT) {
            SofRuntime.sessionManager.acceptCall()
            updateState("разговор…")
        }
        acceptButton.visibility = if (incoming) android.view.View.VISIBLE else android.view.View.GONE
        root.addView(acceptButton, LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(Ui.spacer(this, 10))

        hangupButton = Ui.button(this, if (incoming) "Отклонить" else "Отменить", Ui.DANGER) {
            if (incoming && !isActive()) {
                SofRuntime.sessionManager.rejectCall()
            } else {
                SofRuntime.sessionManager.hangup()
            }
            finished = true
            finish()
        }
        root.addView(hangupButton, LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        return root
    }

    private fun isActive(): Boolean = stateView.text.contains("разговор")

    private fun updateState(text: String) {
        if (::stateView.isInitialized) stateView.text = text
    }

    override fun onCallState(state: String) {
        when {
            state == "active" -> {
                updateState("разговор…")
                acceptButton.visibility = android.view.View.GONE
                hangupButton.text = "Завершить"
            }
            state == "outgoing" -> updateState("вызов…")
            state.startsWith("ended") -> {
                updateState("завершён")
                finished = true
                Handler(Looper.getMainLooper()).postDelayed({ if (!isFinishing) finish() }, 1200)
            }
            state == "failed" -> {
                updateState("нет прямого канала — звонок невозможен")
                finished = true
                Handler(Looper.getMainLooper()).postDelayed({ if (!isFinishing) finish() }, 1600)
            }
        }
    }
}
