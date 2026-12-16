package com.artemis.uisdk.sample

import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import artemis.socket.ArtemisOmnichannel
import artemis.socket.ArtemisOmnichannelClient
import artemis.socket.ArtemisOmnichannelException
import artemis.socket.ArtemisOmnichannelListener
import artemis.socket.ArtemisResultCallback
import artemis.socket.ArtemisSocketClient
import artemis.socket.ArtemisSocketListener

/**
 * Finds the customer's live voice call, shows its transcript, and sends typed lines to it. Runtime needs
 * a verified customer, so set CHANNEL_SECRET and VERIFIED_USER_ID in sample-runtime.local.properties.
 *
 * This screen owns a socket client. An app with an open chat can use `handle.omnichannel` instead.
 */
class LiveCallActivity : AppCompatActivity() {
    private val capability = ArtemisOmnichannel.Capability.LIVE_TRANSCRIPT_SYNC
    private lateinit var client: ArtemisSocketClient
    private val live: ArtemisOmnichannelClient get() = client.omnichannel()
    private lateinit var joinButton: Button
    private lateinit var notice: TextView
    private lateinit var lines: TextView
    private lateinit var scroll: ScrollView
    private lateinit var inputRow: LinearLayout

    private val events = object : ArtemisOmnichannelListener {
        override fun onLiveSessionJoined(
            sessionId: String, transcript: List<ArtemisOmnichannel.TranscriptItem>,
            participants: List<ArtemisOmnichannel.Participant>, isRejoin: Boolean, mayHaveGap: Boolean,
        ) = render(if (mayHaveGap) "Some lines may be missing." else "Joined the call.")
        override fun onLiveTranscriptItem(item: ArtemisOmnichannel.TranscriptItem) = render()
        override fun onLiveMessageFailed(messageId: String, error: ArtemisOmnichannelException) =
            render("Message not delivered: ${error.message}")
        override fun onLiveSessionEnded(sessionId: String, reason: String) = render("Live call ended: $reason")
    }
    private val connection = object : ArtemisSocketListener {
        override fun onLog(message: String) = Unit
        override fun onConnecting() = render("Connecting")
        override fun onConnected(sessionId: String) = render("Connected")
        override fun onDisconnected(reason: String) = render("Disconnected")
        override fun onMessage(payload: String) = Unit
        override fun onError(error: Throwable) = render(error.message)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildViews()
        val configuration = try { SampleRuntime.socketConfiguration() } catch (error: IllegalArgumentException) {
            notice.text = error.message
            joinButton.isEnabled = false
            return
        }
        client = ArtemisSocketClient(configuration, connection)
        live.addListener(events) // Before joining, so no line is missed.
        client.connect()
    }

    override fun onStart() {
        super.onStart()
        if (::client.isInitialized) client.resume()
    }

    override fun onDestroy() {
        if (::client.isInitialized) client.shutdown()
        super.onDestroy()
    }

    private fun joinOrLeave() {
        if (live.activeLiveSessionId != null) { live.leaveLiveSession(null); return }
        live.getConsent(capability, result { if (it.isGranted) findCall() else askConsent() })
    }

    private fun askConsent() {
        AlertDialog.Builder(this)
            .setTitle("Show your call here?")
            .setMessage("The app shows the transcript of your voice call while it runs.")
            .setNegativeButton("Not now", null)
            .setPositiveButton("Allow") { _, _ -> live.grantConsent(capability, null, result { findCall() }) }
            .show()
    }

    private fun findCall() = live.discoverLiveSession(result { found ->
        if (found == null) render("No live call found.") else live.joinLiveSession(found.sessionId, result { })
    })

    private fun send(input: EditText) = try {
        live.sendLiveMessage(input.text.toString())
        input.text.clear()
    } catch (error: ArtemisOmnichannelException) {
        render(error.message)
    } catch (error: IllegalArgumentException) {
        render(error.message)
    }

    private fun <T> result(action: (T) -> Unit) = object : ArtemisResultCallback<T> {
        override fun onSuccess(value: T) { if (!isDestroyed) action(value) }
        override fun onFailure(error: ArtemisOmnichannelException) = render(error.message)
    }

    private fun render(message: String? = null) {
        if (isDestroyed) return
        if (message != null) notice.text = message
        val joined = live.activeLiveSessionId != null
        joinButton.text = if (joined) "Leave call" else "Join call"
        inputRow.visibility = if (joined) View.VISIBLE else View.GONE
        if (!joined) return
        lines.text = live.liveTranscript.joinToString("\n\n") { "${it.role}, ${it.inputMode}\n${it.text}" }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun buildViews() {
        val margin = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        joinButton = Button(this).apply { text = "Join call"; setOnClickListener { joinOrLeave() } }
        notice = TextView(this)
        lines = TextView(this).apply { textSize = 16f; setTextIsSelectable(true) }
        scroll = ScrollView(this).apply { addView(lines) }
        val input = EditText(this).apply { hint = "Type to the call"; maxLines = 3 }
        inputRow = LinearLayout(this).apply {
            visibility = View.GONE
            addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(Button(context).apply { text = "Send"; setOnClickListener { send(input) } })
        }
        root.addView(joinButton)
        root.addView(notice)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(inputRow)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left + margin, bars.top + margin, bars.right + margin, bars.bottom + margin)
            insets
        }
        setContentView(root)
    }
}
