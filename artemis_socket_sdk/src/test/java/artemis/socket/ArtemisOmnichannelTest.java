package artemis.socket;

import artemis.socket.ArtemisOmnichannel.*;
import com.google.gson.*;
import okhttp3.*;
import okio.ByteString;
import org.junit.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static org.junit.Assert.*;

/** Live calls, consent, and invitations against a scripted Runtime. No test reaches the network. */
public class ArtemisOmnichannelTest {
    private static final String VOICE = "{\"participantId\":\"caller\",\"surface\":\"voice\"}";
    private final Runtime h = new Runtime();

    @After public void cleanup() { h.client.shutdown(); }

    private static JsonObject json(String text) { return JsonParser.parseString(text).getAsJsonObject(); }
    private static String line(String id, Integer sequence, String role, String text, boolean isFinal, String session) {
        JsonObject item = new JsonObject();
        item.addProperty("type", "transcript_item"); item.addProperty("id", id); item.addProperty("sessionId", session);
        item.addProperty("role", role); item.addProperty("content", text); item.addProperty("sourceChannel", "voice");
        if (sequence != null) item.addProperty("sequence", sequence);
        item.addProperty("timestamp", String.format(Locale.ROOT, "2026-01-01T00:00:%02d.000Z", sequence == null ? 59 : sequence));
        item.addProperty("final", isFinal);
        return item.toString();
    }
    private static String line(String id, int sequence) { return line(id, sequence, "user", "text " + id, true, "live-1"); }
    private List<String> ids() {
        List<String> result = new ArrayList<>();
        for (TranscriptItem item : h.live.getLiveTranscript()) result.add(item.getId());
        return result;
    }
    private void connect() throws Exception { h.client.connect(); h.await(h.client::isConnected); }
    private void joined() throws Exception { connect(); assertEquals("live-1", h.join("live-1", null).get()); }

    // ---- Discover and join

    @Test public void findsACallAndJoinsItAsAMobileSurface() throws Exception {
        connect();
        Result<Discovery> found = new Result<>(); h.live.discoverLiveSession(found);
        Discovery discovery = found.get();
        assertEquals("live-1", discovery.getSessionId()); assertFalse(discovery.isAutoJoin());
        assertTrue(discovery.getParticipants().get(0).isVoice());
        assertEquals("live-1", h.join("live-1", "secret").get());
        JsonObject frame = h.sent("join_live_session").get(0);
        assertEquals("mobile", frame.get("surface").getAsString());
        assertEquals("secret", frame.get("joinToken").getAsString());
        assertEquals("session", h.sent("discover_live_session").get(0).get("sessionId").getAsString());
        assertEquals(Arrays.asList("a", "b"), ids());
        assertEquals(Collections.singletonList("joined live-1 lines=2 rejoin=false gap=false"), h.events);
        assertEquals("live-1", h.live.getActiveLiveSessionId());
        assertEquals(TranscriptMode.FINAL_ONLY, h.live.getTranscriptMode());
        assertTrue("Live frames must stay out of onMessage", h.chat.stream().noneMatch(m -> m.contains("live_session")));
    }
    @Test public void discoveryWithoutACallOrAnAnswerIsNull() throws Exception {
        connect();
        h.discovery = "{\"type\":\"live_session_not_found\"}";
        Result<Discovery> none = new Result<>(); h.live.discoverLiveSession(none); assertNull(none.get());
        h.discovery = null;
        Result<Discovery> first = new Result<>(), second = new Result<>();
        h.live.discoverLiveSession(first); h.live.discoverLiveSession(second);
        assertNull(first.get()); assertNull(second.get());
        assertEquals("Parallel calls share one request", 2, h.sent("discover_live_session").size());
    }
    @Test public void refusedDiscoveryAndJoinReportTheRuntimeCode() throws Exception {
        connect();
        h.discovery = "{\"type\":\"live_session_discovery_error\",\"error\":{\"code\":\"CONSENT_REQUIRED\",\"message\":\"No consent\"}}";
        Result<Discovery> found = new Result<>(); h.live.discoverLiveSession(found);
        assertEquals("CONSENT_REQUIRED", found.error().getCode());
        h.joinErrors.add("{\"code\":\"CONSENT_REQUIRED\",\"message\":\"No consent\"}");
        assertEquals("CONSENT_REQUIRED", h.join("live-1", null).error().getCode());
        assertNull(h.live.getActiveLiveSessionId()); assertTrue(h.events.isEmpty());
    }
    @Test public void joinNeedsAConnectionAndOneJoinRunsAtATime() throws Exception {
        assertEquals("SDK_NOT_CONNECTED", h.join("live-1", null).error().getCode());
        connect(); h.answerJoins = false;
        Result<String> first = h.join("live-1", null);
        assertEquals("JOIN_IN_PROGRESS", h.join("live-2", null).error().getCode());
        assertEquals("JOIN_TIMEOUT", first.error().getCode()); assertTrue(first.error().isRetryable());
    }
    @Test public void keepsALineThatArrivesBeforeTheJoinIsConfirmed() throws Exception {
        connect(); h.beforeJoined = line("early", 3);
        h.join("live-1", null).get();
        assertEquals(Arrays.asList("a", "b", "early"), ids());
        assertEquals(1, h.events.size());
    }

    // ---- Transcript

    @Test public void removesDuplicatesAndOrdersBySequence() throws Exception {
        joined();
        h.receive(line("d", 4)); h.receive(line("c", 3)); h.receive(line("c", 3));
        h.receive(line("x", 5, "user", "other", true, "other"));
        assertEquals(Arrays.asList("a", "b", "c", "d"), ids());
        assertEquals(Arrays.asList("item d", "item c"), h.events.subList(1, h.events.size()));
    }
    @Test public void finalOnlyModeDropsInterimLines() throws Exception {
        joined();
        h.receive(line("c", null, "user", "Hel", false, "live-1"));
        assertEquals(Arrays.asList("a", "b"), ids());
        h.receive(line("c", 3, "user", "Hello", true, "live-1"));
        assertEquals("Hello", h.live.getLiveTranscript().get(2).getText());
    }
    @Test public void interimLinesUpdateInPlaceAndTheFinalTextStays() throws Exception {
        h.mode = "interim"; joined();
        h.receive(line("c", null, "user", "Hel", false, "live-1"));
        h.receive(line("c", null, "user", "Hello", false, "live-1"));
        assertFalse(h.live.getLiveTranscript().get(2).isFinal());
        h.receive(line("c", 3, "user", "Hello there", true, "live-1"));
        h.receive(line("c", null, "user", "late", false, "live-1"));
        h.receive(line("d", 4));
        assertEquals(Arrays.asList("a", "b", "c", "d"), ids());
        TranscriptItem stored = h.live.getLiveTranscript().get(2);
        assertEquals("Hello there", stored.getText()); assertTrue(stored.isFinal());
        assertEquals("speech", stored.getInputMode()); assertEquals("voice", stored.getSourceChannel());
        assertEquals(1767225603000L, stored.getTimestampMs());
    }
    @Test public void tracksParticipants() throws Exception {
        joined();
        h.receive("{\"type\":\"participant_attached\",\"sessionId\":\"live-1\",\"participant\":{\"participantId\":\"web\",\"surface\":\"web\"}}");
        assertEquals(2, h.live.getLiveParticipants().size());
        h.receive("{\"type\":\"participant_detached\",\"sessionId\":\"live-1\",\"participant\":{\"participantId\":\"web\",\"surface\":\"web\"}}");
        assertEquals(1, h.live.getLiveParticipants().size());
        assertEquals("live-1", h.live.getActiveLiveSessionId());
    }

    // ---- Typed lines

    @Test public void typedLinesGoToTheCallAndChatMessagesToTheChat() throws Exception {
        joined();
        String id = h.live.sendLiveMessage("hello"); h.client.sendMessage("chat");
        JsonObject frame = h.sent("typed_interrupt").get(0);
        assertEquals(json("{\"type\":\"typed_interrupt\",\"messageId\":\"" + id + "\",\"text\":\"hello\",\"sessionId\":\"live-1\"}"), frame);
        assertEquals("chat", h.sent("chat_message").get(0).get("text").getAsString());
    }
    @Test public void theAnswerStaysOutOfTheChatAndKeepsItsRichPart() throws Exception {
        joined(); h.chat.clear();
        String id = h.live.sendLiveMessage("hello");
        h.receive("{\"type\":\"response_start\",\"messageId\":\"answer\"}");
        // Runtime shows the typed line in the transcript before the answer ends.
        h.receive(line(id, 3, "user", "hello", true, "live-1"));
        h.receive("{\"type\":\"response_chunk\",\"messageId\":\"answer\",\"chunk\":\"Hi\"}");
        h.receive("{\"type\":\"response_end\",\"messageId\":\"answer\",\"fullText\":\"Hi\",\"status\":\"completed\",\"sequence\":1,\"richContent\":{\"markdown\":\"**Hi**\"}}");
        h.receive(line("answer", 4, "assistant", "Hi", true, "live-1"));
        h.receive(line("next", 5));
        assertEquals(Arrays.asList("a", "b", id, "answer", "next"), ids());
        TranscriptItem answer = h.live.getLiveTranscript().get(3);
        assertEquals(Long.valueOf(4), answer.getSequence()); assertEquals("assistant", answer.getRole());
        assertEquals("**Hi**", answer.getPayload().getAsJsonObject("richContent").get("markdown").getAsString());
        assertTrue(h.chat.toString(), h.chat.isEmpty());
    }
    @Test public void aLineThatDidNotReachTheCallIsReported() throws Exception {
        joined(); h.chat.clear();
        String id = h.live.sendLiveMessage("hello");
        h.fail("fail", id, "TYPED_INTERRUPT_DELIVERY_UNCONFIRMED");
        assertEquals("failed " + id + " TYPED_INTERRUPT_DELIVERY_UNCONFIRMED", h.events.get(1));
        assertTrue(h.chat.toString(), h.chat.isEmpty());
    }
    @Test public void aRefusedLineBehindAChatMessageIsStillReported() throws Exception {
        joined(); h.client.sendMessage("chat"); h.chat.clear();
        String id = h.live.sendLiveMessage("hello");
        h.fail("fail", null, "TYPED_INTERRUPT_SESSION_INACTIVE");
        assertEquals("failed " + id + " TYPED_INTERRUPT_SESSION_INACTIVE", h.events.get(1));
        // The chat saw the start, so it gets an empty end that removes the empty answer.
        assertEquals(2, h.chat.size());
        assertEquals("", json(h.chat.get(1)).get("fullText").getAsString());
    }
    @Test public void aPendingLiveLineDoesNotTakeOverAChatReply() throws Exception {
        joined(); h.live.sendLiveMessage("hello");
        h.client.sendMessage("chat", "chat-id", null, null); h.chat.clear();
        h.receive("{\"type\":\"response_start\",\"messageId\":\"reply\"}");
        h.receive("{\"type\":\"response_chunk\",\"messageId\":\"reply\",\"chunk\":\"Chat\"}");
        assertTrue(h.chat.isEmpty());
        h.receive("{\"type\":\"response_end\",\"messageId\":\"reply\",\"fullText\":\"Chat reply\",\"requestMessageId\":\"chat-id\"}");
        List<String> types = new ArrayList<>();
        for (String frame : h.chat) types.add(json(frame).get("type").getAsString());
        assertEquals(Arrays.asList("response_start", "response_chunk", "response_end"), types);
        assertEquals(Arrays.asList("a", "b"), ids());
    }
    @Test public void chatRepliesAreUntouchedWithoutALiveLine() throws Exception {
        joined(); h.client.sendMessage("one", "one", null, null); h.chat.clear();
        h.receive("{\"type\":\"response_start\",\"messageId\":\"reply\"}");
        h.receive("{\"type\":\"response_end\",\"messageId\":\"reply\",\"fullText\":\"Done\"}");
        h.receive("{\"type\":\"error\",\"message\":\"later\"}");
        assertEquals(3, h.chat.size());
    }
    @Test public void anAnswerThatEndsAfterTheCallIsDropped() throws Exception {
        joined(); h.live.sendLiveMessage("hello");
        h.receive("{\"type\":\"response_start\",\"messageId\":\"answer\"}");
        h.receive("{\"type\":\"live_session_ended\",\"sessionId\":\"live-1\"}"); h.chat.clear();
        h.receive("{\"type\":\"response_chunk\",\"messageId\":\"answer\",\"chunk\":\"Hi\"}");
        h.receive("{\"type\":\"response_end\",\"messageId\":\"answer\",\"fullText\":\"Hi\"}");
        assertTrue(h.chat.toString(), h.chat.isEmpty());
    }
    @Test public void checksTheCallAndTheLength() throws Exception {
        connect();
        try { h.live.sendLiveMessage("hello"); fail(); }
        catch (ArtemisOmnichannelException error) { assertEquals("LIVE_SESSION_NOT_JOINED", error.getCode()); }
        h.join("live-1", null).get();
        char[] tooLong = new char[4097]; Arrays.fill(tooLong, 'x');
        for (String text : new String[]{null, " ", new String(tooLong)})
            try { h.live.sendLiveMessage(text); fail(); } catch (IllegalArgumentException expected) { }
    }

    // ---- End and leave

    @Test public void theEndIsReportedOnce() throws Exception {
        joined();
        h.receive("{\"type\":\"live_session_ended\",\"sessionId\":\"other\"}");
        assertEquals("live-1", h.live.getActiveLiveSessionId());
        h.receive("{\"type\":\"live_session_ended\",\"sessionId\":\"live-1\",\"reason\":\"completed\"}");
        h.receive("{\"type\":\"live_session_ended\",\"sessionId\":\"live-1\"}");
        assertEquals(Collections.singletonList("ended completed"), h.events.subList(1, h.events.size()));
        assertTrue(h.live.getLiveTranscript().isEmpty());
    }
    @Test public void lastLinesAfterTheVoiceDetachAreShownAndTheCallEndsAlone() throws Exception {
        joined();
        h.receive("{\"type\":\"participant_detached\",\"sessionId\":\"live-1\",\"participant\":" + VOICE + "}");
        h.receive(line("bye", 3));
        assertEquals(Arrays.asList("a", "b", "bye"), ids());
        h.await(() -> h.events.contains("ended voice_detached"));
    }
    @Test public void leavingDetachesAndReplacesTheConnection() throws Exception {
        joined(); Result<Void> left = new Result<>(); h.live.leaveLiveSession(left); left.get();
        Request detach = h.request("/api/projects/project/omnichannel/live-session/live-1/detach");
        assertEquals("token", detach.header("X-SDK-Token"));
        assertTrue(h.bodies.get(detach).contains("\"participantId\":\"app-1\""));
        h.await(() -> h.sockets.size() == 2 && h.client.isConnected());
        assertEquals("ended left", h.events.get(1));
        assertEquals("No rejoin after leaving", 1, h.sent("join_live_session").size());
    }
    @Test public void leavingWorksWhenTheDetachCallFails() throws Exception {
        joined(); h.status = 500; h.response = "nope";
        Result<Void> left = new Result<>(); h.live.leaveLiveSession(left); left.get();
        h.await(() -> h.sockets.size() == 2 && h.client.isConnected());
        assertNull(h.live.getActiveLiveSessionId());
    }
    @Test public void disconnectEndsTheCallWithoutARejoin() throws Exception {
        joined(); h.client.disconnect();
        assertEquals("ended disconnected", h.events.get(1));
        h.client.connect(); h.await(() -> h.sockets.size() == 2 && h.client.isConnected());
        assertEquals(1, h.sent("join_live_session").size());
    }
    @Test public void endSessionEndsTheCall() throws Exception {
        joined(); h.client.endSession(); assertEquals("ended disconnected", h.events.get(1));
    }

    // ---- Lost connection

    @Test public void joinsAgainWithoutTheUsedTokenAndMergesTheLines() throws Exception {
        connect(); h.join("live-1", "secret").get();
        h.receive(line("c", 3)); h.backfill = "[" + line("c", 3) + "," + line("d", 4) + "]";
        h.drop(); assertEquals("live-1", h.live.getActiveLiveSessionId());
        h.await(() -> h.events.contains("joined live-1 lines=4 rejoin=true gap=false"));
        assertFalse(h.sent("join_live_session").get(1).has("joinToken"));
        assertEquals(Arrays.asList("a", "b", "c", "d"), ids());
    }
    @Test public void reportsAGapWhenTheBackfillIsTooShort() throws Exception {
        joined(); h.backfill = "[" + line("z", 90) + "]"; h.drop();
        h.await(() -> h.events.contains("joined live-1 lines=3 rejoin=true gap=true"));
    }
    @Test public void retriesATemporaryFailureAndRefusesLinesMeanwhile() throws Exception {
        joined(); h.joinErrors.add("{\"code\":\"REDIS_UNAVAILABLE\",\"message\":\"Later\",\"retryable\":true}");
        h.drop();
        try { h.live.sendLiveMessage("lost"); fail(); } catch (ArtemisOmnichannelException error) { assertTrue(error.isRetryable()); }
        h.await(() -> h.sent("join_live_session").size() == 3 && h.events.size() == 2);
        assertEquals("live-1", h.live.getActiveLiveSessionId());
        assertTrue("A live line is never sent again", h.sent("typed_interrupt").isEmpty());
    }
    @Test public void endsWhenTheCallEndedWhileTheAppWasOffline() throws Exception {
        joined(); h.joinErrors.add("{\"code\":\"SESSION_NOT_ACTIVE\",\"message\":\"Ended\"}"); h.drop();
        h.await(() -> h.events.contains("ended session_ended"));
    }
    @Test public void resumeKeepsAFreshSocketAndReplacesAStaleOne() throws Exception {
        h.client.resume(0); assertEquals("Nothing to resume before connect", 0, h.sockets.size());
        joined(); h.client.resume(); assertEquals(1, h.sockets.size());
        h.client.resume(0);
        h.await(() -> h.events.contains("joined live-1 lines=2 rejoin=true gap=false"));
        assertEquals(2, h.sockets.size());
        h.client.disconnect(); h.client.resume(0); assertEquals(2, h.sockets.size());
    }
    @Test public void theIdleTimerStopsDuringTheCallAndStartsAgainAfterIt() throws Exception {
        Runtime idle = new Runtime(ArtemisSocketConfiguration.builder().idleDisconnect(5000, false));
        try {
            idle.client.connect(); idle.await(idle.client::isConnected);
            idle.join("live-1", null).get();
            Thread.sleep(400); // The test clock runs 50 times faster, so this is four idle limits.
            assertTrue(idle.client.isConnected());
            idle.receive("{\"type\":\"live_session_ended\",\"sessionId\":\"live-1\"}");
            idle.await(() -> !idle.client.isConnected());
        } finally { idle.client.shutdown(); }
    }

    // ---- Consent

    @Test public void readsGrantsAndRevokesConsent() throws Exception {
        connect();
        h.response = "{\"success\":true,\"data\":{\"state\":\"granted\",\"policyVersion\":\"v1\",\"grantedAt\":\"2026-01-01T00:00:00.000Z\"}}";
        Result<Consent> read = new Result<>(); h.live.getConsent(Capability.LIVE_TRANSCRIPT_SYNC, read);
        assertTrue(read.get().isGranted()); assertEquals("v1", read.get().getPolicyVersion());
        assertEquals(Long.valueOf(1767225600000L), read.get().getGrantedAtMs());
        Request get = h.request("/api/projects/project/omnichannel/consent");
        assertEquals("GET", get.method()); assertEquals("live_transcript_sync", get.url().queryParameter("capability"));
        Result<Consent> grant = new Result<>(); h.live.grantConsent(Capability.LIVE_TRANSCRIPT_SYNC, "v1", grant);
        assertTrue(grant.get().isGranted());
        assertEquals(json("{\"capability\":\"live_transcript_sync\",\"policyVersion\":\"v1\"}"),
            json(h.bodies.get(h.request("/api/projects/project/omnichannel/consent/grant"))));
        h.response = "{\"success\":true,\"data\":{\"consent\":{\"state\":\"revoked\"}}}";
        Result<Consent> revoke = new Result<>(); h.live.revokeConsent(Capability.LIVE_TRANSCRIPT_SYNC, revoke);
        assertEquals(ConsentState.REVOKED, revoke.get().getState());
        h.response = "{\"success\":true,\"data\":{\"state\":\"maybe\"}}";
        Result<Consent> unknown = new Result<>(); h.live.getConsent(Capability.LIVE_TRANSCRIPT_SYNC, unknown);
        assertFalse(unknown.get().isGranted());
    }
    @Test public void refusalsKeepTheirCodeAndTemporaryOnesAreMarked() throws Exception {
        connect(); h.status = 403; h.response = "{\"success\":false,\"error\":{\"code\":\"IDENTITY_REQUIRED\",\"message\":\"Sign in\"}}";
        Result<Consent> refused = new Result<>(); h.live.getConsent(Capability.LIVE_TRANSCRIPT_SYNC, refused);
        assertEquals("IDENTITY_REQUIRED", refused.error().getCode()); assertFalse(refused.error().isRetryable());
        h.status = 503; h.response = "not json";
        Result<Consent> busy = new Result<>(); h.live.getConsent(Capability.LIVE_TRANSCRIPT_SYNC, busy);
        assertEquals("REQUEST_FAILED", busy.error().getCode()); assertTrue(busy.error().isRetryable());
        h.response = null;
        Result<Consent> offline = new Result<>(); h.live.getConsent(Capability.LIVE_TRANSCRIPT_SYNC, offline);
        assertEquals("NETWORK_ERROR", offline.error().getCode());
    }

    // ---- Invitations

    private static final String INVITATION = "\"invitationId\":\"inv\",\"continuationSessionId\":\"cont\",\"interaction\":{\"kind\":\"form\"},\"attachmentPolicy\":{\"mode\":\"required\"}";

    @Test public void opensACodeAndSubmitsTheAnswer() throws Exception {
        connect(); h.response = "{\"success\":true,\"data\":{" + INVITATION + ",\"surfaceMode\":\"interaction_only\"}}";
        Result<Invitation> opened = new Result<>(); h.live.openInvitation(" code ", opened);
        Invitation invitation = Invitation.fromJson(opened.get().toJson());
        assertEquals("form", invitation.getInteraction().get("kind").getAsString());
        assertTrue(invitation.isAttachmentRequired()); assertFalse(invitation.isLiveParticipant());
        assertEquals(json("{\"code\":\"code\",\"surface\":\"mobile\"}"),
            json(h.bodies.get(h.request("/api/v1/sdk/continuity/invitations/exchange"))));
        h.response = "{\"success\":true,\"data\":{\"submissionId\":\"sub\",\"status\":\"resume_queued\"}}";
        Submission answer = Submission.fromJson(Submission.form("i-1", "submit", json("{\"name\":\"x\"}")).toJson());
        Result<SubmissionResult> sent = new Result<>(); h.live.submitInvitation(invitation, answer, sent);
        assertTrue(sent.get().isResumeQueued());
        assertEquals(json("{\"interactionId\":\"i-1\",\"continuationSessionId\":\"cont\",\"response\":{\"kind\":\"form\",\"actionId\":\"submit\",\"formData\":{\"name\":\"x\"}}}"),
            json(h.bodies.get(h.request("/api/v1/sdk/continuity/invitations/inv/submissions"))));
    }
    @Test public void aNotificationJoinsTheCallAndTheTokenIsNotStored() throws Exception {
        connect(); h.response = "{\"success\":true,\"data\":{" + INVITATION + ",\"surfaceMode\":\"live_participant\",\"joinGrant\":{\"sessionId\":\"live-1\",\"token\":\"secret\"}}}";
        Result<Invitation> opened = new Result<>(); h.live.openInvitationNotification("ref", opened);
        assertTrue(opened.get().isLiveParticipant()); assertNull(opened.get().getJoinError());
        assertFalse(opened.get().toJson().toString().contains("secret"));
        assertTrue(h.bodies.get(h.request("/api/v1/sdk/continuity/invitations/resolve")).contains("\"notificationReference\":\"ref\""));
        assertEquals("secret", h.sent("join_live_session").get(0).get("joinToken").getAsString());
        assertEquals("live-1", h.live.getActiveLiveSessionId());
    }
    @Test public void aFailedJoinKeepsTheUsedUpInvitation() throws Exception {
        h.response = "{\"success\":true,\"data\":{" + INVITATION + ",\"joinGrant\":{\"sessionId\":\"live-1\",\"token\":\"secret\"}}}";
        Result<Invitation> offline = new Result<>(); h.live.openInvitation("code", offline);
        assertEquals("inv", offline.get().getInvitationId());
        assertEquals("SDK_NOT_CONNECTED", offline.get().getJoinError().getCode());
        connect(); h.joinErrors.add("{\"code\":\"SESSION_NOT_ACTIVE\",\"message\":\"Ended\"}");
        Result<Invitation> ended = new Result<>(); h.live.openInvitation("code", ended);
        assertEquals("SESSION_NOT_ACTIVE", ended.get().getJoinError().getCode());
    }
    @Test public void expiredCodesAndInvalidAnswersFail() throws Exception {
        connect(); h.status = 410; h.response = "{\"success\":false,\"error\":{\"code\":\"INVITATION_EXPIRED\",\"message\":\"Expired\"}}";
        Result<Invitation> expired = new Result<>(); h.live.openInvitation("code", expired);
        assertEquals("INVITATION_EXPIRED", expired.error().getCode());
        h.status = 200; h.response = "{\"success\":true,\"data\":{\"joinGrant\":{\"sessionId\":\"live-1\"}}}";
        Result<Invitation> invalid = new Result<>(); h.live.openInvitation("code", invalid);
        assertEquals("CONTINUITY_FAILED", invalid.error().getCode());
        assertTrue(h.sent("join_live_session").isEmpty());
    }
    @Test public void printedObjectsHideWhatPeopleSaid() throws Exception {
        joined(); h.receive(line("c", 3, "user", "my secret", true, "live-1"));
        assertFalse(h.live.getLiveTranscript().toString().contains("my secret"));
        assertFalse(Submission.message("i", "my secret").toString().contains("my secret"));
    }

    private static final class Result<T> implements ArtemisResultCallback<T> {
        private final CountDownLatch done = new CountDownLatch(1);
        private volatile T value; private volatile ArtemisOmnichannelException error; private volatile int calls;
        public synchronized void onSuccess(T result) { calls++; value = result; done.countDown(); }
        public synchronized void onFailure(ArtemisOmnichannelException failure) { calls++; error = failure; done.countDown(); }
        private void finish() throws Exception { assertTrue("No result", done.await(3, TimeUnit.SECONDS)); assertEquals(1, calls); }
        T get() throws Exception { finish(); if (error != null) throw error; return value; }
        ArtemisOmnichannelException error() throws Exception { finish(); assertNotNull("Expected a failure", error); return error; }
    }

    /** Answers the SDK like Runtime. Timers run 50 times faster. */
    private static final class Runtime implements ArtemisSocketListener, ArtemisOmnichannelListener {
        final List<Request> requests = new CopyOnWriteArrayList<>(); final Map<Request, String> bodies = new ConcurrentHashMap<>();
        final List<Fake> sockets = new CopyOnWriteArrayList<>(); final List<JsonObject> frames = new CopyOnWriteArrayList<>();
        final List<String> chat = new CopyOnWriteArrayList<>(), events = new CopyOnWriteArrayList<>();
        final Queue<String> joinErrors = new ConcurrentLinkedQueue<>();
        volatile String mode = "final_only", beforeJoined, backfill = "[" + line("a", 1) + "," + line("b", 2) + "]";
        volatile String discovery = "{\"type\":\"live_session_discovered\",\"sessionId\":\"live-1\",\"joinMode\":\"prompt\",\"transcriptMode\":\"final_only\",\"participants\":[" + VOICE + "]}";
        volatile boolean answerJoins = true; volatile int status = 200; volatile String response = "{\"success\":true,\"data\":{}}";
        final ArtemisSocketClient client; final ArtemisOmnichannelClient live;

        Runtime() { this(ArtemisSocketConfiguration.builder()); }
        Runtime(ArtemisSocketConfiguration.Builder config) {
            OkHttpClient http = new OkHttpClient.Builder().addInterceptor(chain -> {
                Request request = chain.request(); String path = request.url().encodedPath(), body = "";
                if (request.body() != null) { okio.Buffer buffer = new okio.Buffer(); request.body().writeTo(buffer); body = buffer.readUtf8(); }
                bodies.put(request, body); requests.add(request);
                boolean custom = path.contains("/omnichannel/") || path.contains("/continuity/");
                if (custom && response == null) throw new IOException("offline");
                String payload = custom ? response : path.endsWith("ws-ticket") ? "{\"ticket\":\"ticket\"}" : "{\"token\":\"token\",\"expiresIn\":36000,\"projectId\":\"project\"}";
                return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(custom ? status : 200).message("fixture")
                    .body(ResponseBody.create(payload, MediaType.get("application/json"))).build();
            }).build();
            ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1) {
                @Override public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
                    return super.schedule(task, unit.toMillis(delay) / 50, TimeUnit.MILLISECONDS);
                }
            };
            client = new ArtemisSocketClient(config.endpoint("https://runtime.example.com").projectId("project").apiKey("pk").channelName("mobile").build(),
                this, http, (request, listener) -> { Fake socket = new Fake(request, listener); sockets.add(socket); return socket; }, Runnable::run, scheduler);
            live = client.omnichannel(); live.addListener(this);
        }
        Result<String> join(String id, String token) { Result<String> result = new Result<>(); live.joinLiveSession(id, token, result); return result; }
        List<JsonObject> sent(String type) {
            List<JsonObject> result = new ArrayList<>();
            for (JsonObject frame : frames) if (type.equals(frame.get("type").getAsString())) result.add(frame);
            return result;
        }
        Request request(String path) {
            Request found = null;
            for (Request request : requests) if (request.url().encodedPath().equals(path)) found = request;
            assertNotNull("No request to " + path, found); return found;
        }
        void receive(String frame) { Fake socket = sockets.get(sockets.size() - 1); socket.listener.onMessage(socket, frame); }
        void drop() { Fake socket = sockets.get(sockets.size() - 1); socket.listener.onFailure(socket, new IOException("lost"), null); }
        void fail(String responseId, String requestId, String code) {
            receive("{\"type\":\"response_start\",\"messageId\":\"" + responseId + "\"}");
            receive("{\"type\":\"response_end\",\"messageId\":\"" + responseId + "\",\"fullText\":\"Not sent\",\"status\":\"failed\","
                + (requestId == null ? "" : "\"requestMessageId\":\"" + requestId + "\",") + "\"error\":{\"code\":\"" + code + "\",\"message\":\"Not sent\"}}");
            receive("{\"type\":\"error\",\"message\":\"Not sent\",\"responseMessageId\":\"" + responseId + "\",\"displayedInResponse\":true}");
        }
        void await(BooleanSupplier condition) throws Exception {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(5);
            assertTrue("Timed out. Events: " + events, condition.getAsBoolean());
        }
        private void answer(Fake socket, JsonObject frame) {
            String type = frame.get("type").getAsString();
            if (type.equals("discover_live_session") && discovery != null) socket.listener.onMessage(socket, discovery);
            if (!type.equals("join_live_session") || !answerJoins) return;
            if (beforeJoined != null) socket.listener.onMessage(socket, beforeJoined);
            String error = joinErrors.poll();
            socket.listener.onMessage(socket, error != null ? "{\"type\":\"live_session_join_error\",\"success\":false,\"error\":" + error + "}"
                : "{\"type\":\"live_session_joined\",\"sessionId\":" + frame.get("targetSessionId") + ",\"participantId\":\"app-" + sockets.size()
                    + "\",\"backfill\":" + backfill + ",\"participants\":[" + VOICE + "],\"transcriptMode\":\"" + mode + "\"}");
        }
        public void onLog(String message) { } public void onConnecting() { } public void onConnected(String id) { }
        public void onDisconnected(String reason) { } public void onError(Throwable error) { }
        public void onMessage(String payload) { chat.add(payload); }
        public void onLiveSessionJoined(String id, List<TranscriptItem> lines, List<Participant> people, boolean rejoin, boolean gap) {
            events.add("joined " + id + " lines=" + lines.size() + " rejoin=" + rejoin + " gap=" + gap);
        }
        public void onLiveTranscriptItem(TranscriptItem item) { events.add("item " + item.getId()); }
        public void onLiveMessageFailed(String id, ArtemisOmnichannelException error) { events.add("failed " + id + " " + error.getCode()); }
        public void onLiveSessionEnded(String id, String reason) { events.add("ended " + reason); }

        private final class Fake implements WebSocket {
            final Request request; final WebSocketListener listener; final ExecutorService wire = Executors.newSingleThreadExecutor();
            Fake(Request request, WebSocketListener listener) {
                this.request = request; this.listener = listener;
                wire.execute(() -> { synchronized (client) { } listener.onMessage(this, "{\"type\":\"session_start\",\"sessionId\":\"session\"}"); });
            }
            public Request request() { return request; } public long queueSize() { return 0; }
            public boolean send(String text) { JsonObject frame = json(text); frames.add(frame); wire.execute(() -> answer(this, frame)); return true; }
            public boolean send(ByteString bytes) { return true; } public boolean close(int code, String reason) { return true; } public void cancel() { }
        }
    }
}
