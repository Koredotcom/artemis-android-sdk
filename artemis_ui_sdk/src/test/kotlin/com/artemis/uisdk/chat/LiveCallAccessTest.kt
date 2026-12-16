package com.artemis.uisdk.chat

import android.os.Looper
import artemis.socket.ArtemisOmnichannel
import artemis.socket.ArtemisOmnichannelException
import artemis.socket.ArtemisOmnichannelListener
import artemis.socket.ArtemisResultCallback
import artemis.socket.UiSocketFixture
import com.artemis.uisdk.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Live calls reached through the UI SDK, and the connection check when the app returns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LiveCallAccessTest {
    private val wire = UiSocketFixture()
    private lateinit var handle: ArtemisUiHandle
    private lateinit var vm: ArtemisChatViewModel
    private val calls = CopyOnWriteArrayList<String>()
    private val listener = object : ArtemisOmnichannelListener {
        override fun onLiveSessionJoined(
            sessionId: String, transcript: List<ArtemisOmnichannel.TranscriptItem>,
            participants: List<ArtemisOmnichannel.Participant>, isRejoin: Boolean, mayHaveGap: Boolean,
        ) { assertSame(Looper.getMainLooper(), Looper.myLooper()); calls += "joined $sessionId" }
        override fun onLiveTranscriptItem(item: ArtemisOmnichannel.TranscriptItem) { calls += item.text }
        override fun onLiveMessageFailed(messageId: String, error: ArtemisOmnichannelException) { calls += error.code }
        override fun onLiveSessionEnded(sessionId: String, reason: String) { calls += "ended $reason" }
    }

    @Before fun start() {
        handle = ArtemisUI.initialize(RuntimeEnvironment.getApplication(), ArtemisUIConfig(
            ArtemisConnectionConfig("https://runtime.example.com", "project", "pk", channelName = "mobile"),
        ))
        handle.addOmnichannelListener(listener)
        assertNull(handle.omnichannel)
        vm = ArtemisChatViewModel(handle, wire::create); handle.chatViewModel = vm
        vm.start(); await { wire.socket != null }
        synchronized(wire.client) { }
        wire.receive("""{"type":"session_start","sessionId":"session"}""")
        await { vm.state.value.connectionStatus == ConnectionStatus.CONNECTED }
        vm.javaClass.getDeclaredMethod("setState", ChatUiState::class.java).apply { isAccessible = true }
            .invoke(vm, vm.state.value.copy(isOffline = false)) // Robolectric has no network.
    }
    @After fun close() { handle.close(); ShadowLooper.idleMainLooper() }
    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < end) { ShadowLooper.idleMainLooper(); Thread.sleep(5) }
        ShadowLooper.idleMainLooper(); assertTrue("Timed out. Calls: $calls", condition())
    }
    private fun join() {
        handle.omnichannel!!.joinLiveSession("live", object : ArtemisResultCallback<String> {
            override fun onSuccess(result: String) { calls += "done" }
            override fun onFailure(error: ArtemisOmnichannelException) { calls += error.code }
        })
        wire.receive("""{"type":"live_session_joined","sessionId":"live","participantId":"app","participants":[],"backfill":[]}""")
        await { calls.contains("done") }
    }

    @Test fun hostFollowsACallAndTheChatStaysClean() {
        join()
        val id = handle.omnichannel!!.sendLiveMessage("to the call")
        wire.receive("""{"type":"response_start","messageId":"answer"}""")
        wire.receive("""{"type":"transcript_item","id":"$id","sessionId":"live","role":"user","content":"to the call"}""")
        wire.receive("""{"type":"response_end","messageId":"answer","fullText":"from the call"}""")
        wire.receive("""{"type":"live_session_ended","sessionId":"live","reason":"completed"}""")
        await { calls.contains("ended completed") }
        assertEquals(listOf("joined live", "done", "to the call", "from the call", "ended completed"), calls)
        assertTrue(vm.state.value.messages.isEmpty()); assertFalse(vm.state.value.isTyping)
        assertNull(vm.state.value.errorMessage)
    }
    @Test fun aRefusedLineLeavesNoEmptyAnswerInTheChat() {
        join(); assertTrue(vm.sendText("chat question"))
        handle.omnichannel!!.sendLiveMessage("to the call")
        val error = """"error":{"code":"TYPED_INTERRUPT_SESSION_INACTIVE","message":"No call"}"""
        wire.receive("""{"type":"response_start","messageId":"fail"}""")
        wire.receive("""{"type":"response_end","messageId":"fail","fullText":"No call","status":"failed",$error}""")
        wire.receive("""{"type":"error","message":"No call","responseMessageId":"fail","displayedInResponse":true}""")
        await { calls.contains("TYPED_INTERRUPT_SESSION_INACTIVE") }
        assertEquals(listOf("chat question"), vm.state.value.messages.map { it.text })
        assertNull(vm.state.value.errorMessage)
    }
    @Test fun closingTheChatEndsTheCall() {
        join(); vm.closeSession("USER"); await { calls.contains("ended disconnected") }
        assertNull(handle.omnichannel)
    }
    @Test fun aLongAbsenceReplacesASilentSocket() {
        val first = wire.socket
        returnAfter(10); assertSame("A short absence keeps the socket", first, wire.socket)
        returnAfter(60, agentCall = true); assertSame("An agent call keeps the socket", first, wire.socket)
        returnAfter(60); await { wire.socket !== first }
        assertEquals("The token is reused", 1, wire.requests.count { it.endsWith("/init") })
    }
    @Test fun aLongAbsenceKeepsTheSocketThatOwesAReply() {
        val first = wire.socket
        assertTrue(vm.sendText("slow question")); returnAfter(60)
        assertSame(first, wire.socket)
        wire.receive("""{"type":"response_start","messageId":"reply"}""")
        wire.receive("""{"type":"response_end","messageId":"reply","fullText":"slow answer"}""")
        await { vm.state.value.messages.lastOrNull()?.text == "slow answer" }
        returnAfter(60); await { wire.socket !== first }
    }
    @Test fun aLongAbsenceKeepsASocketThatStillReceives() {
        val first = wire.socket
        vm.enteredBackground(); ShadowSystemClock.advanceBy(Duration.ofSeconds(60)); vm.returnedToForeground(false)
        Thread.sleep(50); ShadowLooper.idleMainLooper(); assertSame(first, wire.socket)
    }
    private fun returnAfter(seconds: Long, agentCall: Boolean = false) {
        wire.silence(); vm.enteredBackground()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds)); vm.returnedToForeground(agentCall)
        Thread.sleep(50); ShadowLooper.idleMainLooper()
    }
}
