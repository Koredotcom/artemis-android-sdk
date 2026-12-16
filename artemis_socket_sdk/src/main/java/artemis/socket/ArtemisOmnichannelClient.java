package artemis.socket;

import artemis.socket.ArtemisOmnichannel.*;
import com.google.gson.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Follows a live voice call in the app, manages the customer's consent, and opens invitations from a
 * call. Get it from {@link ArtemisSocketClient#omnichannel()}.
 *
 * <p>Live lines and the answers to them arrive through {@link ArtemisOmnichannelListener} and never
 * through {@link ArtemisSocketListener#onMessage}.
 */
public final class ArtemisOmnichannelClient {
    /** Runtime limit for one typed line. */
    public static final int MAX_LIVE_MESSAGE_LENGTH = 4096;
    private static final long DISCOVER_TIMEOUT_MS = 5000, JOIN_TIMEOUT_MS = 10000;
    private static final int MAX_REJOIN_RETRIES = 3;
    /**
     * Runtime sends the last lines and then {@code live_session_ended} after the call leaves. This ends
     * the call locally if that frame never arrives.
     */
    private static final long VOICE_DETACH_GRACE_MS = 5000;

    private static final class Session {
        final String id;
        final LiveTranscript transcript = new LiveTranscript();
        List<Participant> participants = Collections.emptyList();
        String participantId;
        TranscriptMode mode;
        /** False between a lost connection and the confirmed rejoin. */
        boolean attached;
        Session(String id) { this.id = id; }
    }
    private static final class Pending {
        final Session session; final ArtemisResultCallback<String> callback; ScheduledFuture<?> timeout;
        Pending(Session session, ArtemisResultCallback<String> callback) { this.session = session; this.callback = callback; }
    }

    // All state below is guarded by the socket client's lock, so frames and calls never interleave.
    private final ArtemisSocketClient client;
    private final OmnichannelApi api;
    private final LiveReplyFilter replies;
    private final List<ArtemisOmnichannelListener> listeners = new CopyOnWriteArrayList<>();
    private final List<ArtemisResultCallback<Discovery>> discoveries = new ArrayList<>();
    private ScheduledFuture<?> discoveryTimeout, rejoinTask, voiceDetachTask;
    private TranscriptMode discoveredMode;
    private Pending pending;
    private Session active;
    private int connection;

    ArtemisOmnichannelClient(ArtemisSocketClient client) {
        this.client = client;
        api = new OmnichannelApi(client);
        replies = new LiveReplyFilter(new LiveReplyFilter.Output() {
            @Override public void chatFrame(String frame) { client.deliverMessage(frame); }
            @Override public void liveReply(String messageId, JsonObject end, String streamed) { handleReply(messageId, end, streamed); }
        });
    }

    /** Add the listener before joining, so no line is missed. Close the result to remove it. */
    public AutoCloseable addListener(ArtemisOmnichannelListener listener) {
        if (listener == null) throw new IllegalArgumentException("listener is required");
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    // ---- Consent

    public void getConsent(Capability capability, ArtemisResultCallback<Consent> callback) {
        require(capability, callback);
        api.send(api.projectPath("consent?capability=" + capability.wireName), null, data -> new Consent(data, capability), onMain(callback));
    }

    /** Call this only after the customer agreed. {@code policyVersion} can be null. */
    public void grantConsent(Capability capability, String policyVersion, ArtemisResultCallback<Consent> callback) {
        require(capability, callback);
        JsonObject body = new JsonObject();
        body.addProperty("capability", capability.wireName);
        if (policyVersion != null) body.addProperty("policyVersion", policyVersion);
        api.send(api.projectPath("consent/grant"), body, data -> new Consent(data, capability), onMain(callback));
    }

    public void revokeConsent(Capability capability, ArtemisResultCallback<Consent> callback) {
        require(capability, callback);
        JsonObject body = new JsonObject();
        body.addProperty("capability", capability.wireName);
        api.send(api.projectPath("consent/revoke"), body, data -> new Consent(LiveJson.object(data, "consent"), capability), onMain(callback));
    }

    // ---- Live calls

    /** Null when the app follows no call. Stays set while the app joins again after a lost connection. */
    public String getActiveLiveSessionId() { synchronized (client) { return active == null ? null : active.id; } }
    /** Null when the app follows no call. */
    public TranscriptMode getTranscriptMode() { synchronized (client) { return active == null ? null : active.mode; } }
    /** All known lines of the call in order. */
    public List<TranscriptItem> getLiveTranscript() {
        synchronized (client) { return active == null ? Collections.emptyList() : active.transcript.items(); }
    }
    public List<Participant> getLiveParticipants() {
        synchronized (client) { return active == null ? Collections.emptyList() : active.participants; }
    }

    /** Looks for a live call of this customer. The result is null when there is none or Runtime does not answer. */
    public void discoverLiveSession(ArtemisResultCallback<Discovery> callback) {
        requireCallback(callback);
        synchronized (client) {
            if (!client.isConnected()) { fail(callback, notConnected()); return; }
            discoveries.add(onMain(callback));
            if (discoveries.size() > 1) return;
            JsonObject frame = frame("discover_live_session");
            frame.addProperty("sessionId", client.getSessionId());
            try { client.sendFrame(frame); }
            catch (IllegalStateException rejected) { finishDiscovery(null, notConnected()); return; }
            discoveryTimeout = client.schedule(() -> finishDiscovery(null, null), DISCOVER_TIMEOUT_MS);
        }
    }

    /** Follows the call. The result is the session ID; the lines arrive through {@code onLiveSessionJoined}. */
    public void joinLiveSession(String sessionId, ArtemisResultCallback<String> callback) { joinLiveSession(sessionId, null, callback); }

    /** {@code joinToken} comes from your backend. It works once. */
    public void joinLiveSession(String sessionId, String joinToken, ArtemisResultCallback<String> callback) {
        requireCallback(callback);
        if (sessionId == null || sessionId.trim().isEmpty()) throw new IllegalArgumentException("sessionId is required");
        synchronized (client) { join(sessionId.trim(), joinToken, onMain(callback)); }
    }

    /**
     * Stops following the call. The call itself continues. The SDK then replaces its connection, because
     * Runtime keeps sending the transcript to a joined one.
     */
    public void leaveLiveSession(ArtemisResultCallback<Void> callback) {
        ArtemisResultCallback<Void> result = callback == null ? null : onMain(callback);
        synchronized (client) {
            Session session = active != null ? active : pending == null ? null : pending.session;
            boolean connected = client.isConnected();
            int leftConnection = connection;
            failJoin(new ArtemisOmnichannelException("LIVE_SESSION_LEFT", "The app left", false));
            exit("left");
            if (session == null || !connected) { if (result != null) result.onSuccess(null); return; }
            if (session.participantId == null) { finishLeaving(leftConnection, result); return; }
            JsonObject body = new JsonObject();
            body.addProperty("participantId", session.participantId);
            api.send(api.projectPath("live-session/" + ArtemisSocketClient.encode(session.id) + "/detach"), body, data -> null,
                new ArtemisResultCallback<Void>() {
                    @Override public void onSuccess(Void ignored) { finishLeaving(leftConnection, result); }
                    // Replacing the connection detaches the app as well.
                    @Override public void onFailure(ArtemisOmnichannelException error) { finishLeaving(leftConnection, result); }
                });
        }
    }

    private void finishLeaving(int leftConnection, ArtemisResultCallback<Void> result) {
        synchronized (client) {
            if (leftConnection == connection && active == null && pending == null) client.reconnectNow();
        }
        if (result != null) result.onSuccess(null);
    }

    /**
     * Sends a typed line to the call. The line and its answer arrive as transcript items. Returns the ID
     * that the line will have.
     *
     * @throws ArtemisOmnichannelException when the app is not joined, or is joining again
     */
    public String sendLiveMessage(String text) {
        if (text == null || text.trim().isEmpty() || text.length() > MAX_LIVE_MESSAGE_LENGTH)
            throw new IllegalArgumentException("A live message needs 1 to " + MAX_LIVE_MESSAGE_LENGTH + " characters");
        synchronized (client) {
            if (active == null) throw new ArtemisOmnichannelException("LIVE_SESSION_NOT_JOINED", "Join a live call first", false);
            if (!client.isConnected()) throw notConnected();
            if (!active.attached)
                throw new ArtemisOmnichannelException("LIVE_SESSION_REJOINING", "The app is joining the live call again", true);
            String messageId = UUID.randomUUID().toString();
            JsonObject frame = frame("typed_interrupt");
            frame.addProperty("messageId", messageId);
            frame.addProperty("text", text);
            frame.addProperty("sessionId", active.id);
            try { client.sendFrame(frame); } catch (IllegalStateException rejected) { throw notConnected(); }
            replies.track(messageId, true);
            return messageId;
        }
    }

    // ---- Invitations

    /** Opens the code from an invitation link. A code works once, so store the result. */
    public void openInvitation(String code, ArtemisResultCallback<Invitation> callback) { open("exchange", "code", code, callback); }

    /** Opens the reference from a push notification. */
    public void openInvitationNotification(String reference, ArtemisResultCallback<Invitation> callback) {
        open("resolve", "notificationReference", reference, callback);
    }

    public void submitInvitation(Invitation invitation, Submission submission, ArtemisResultCallback<SubmissionResult> callback) {
        requireCallback(callback);
        if (invitation == null || submission == null) throw new IllegalArgumentException("invitation and submission are required");
        JsonObject body = submission.toJson();
        body.addProperty("continuationSessionId", invitation.getContinuationSessionId());
        api.send("/api/v1/sdk/continuity/invitations/" + ArtemisSocketClient.encode(invitation.getInvitationId()) + "/submissions",
            body, SubmissionResult::new, onMain(callback));
    }

    private void open(String route, String key, String value, ArtemisResultCallback<Invitation> callback) {
        requireCallback(callback);
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(key + " is required");
        JsonObject body = new JsonObject();
        body.addProperty(key, value.trim());
        body.addProperty("surface", "mobile");
        ArtemisResultCallback<Invitation> result = onMain(callback);
        api.send("/api/v1/sdk/continuity/invitations/" + route, body, data -> {
            Invitation.of(data, null); // Rejects an invalid answer before the app joins.
            return data;
        }, new ArtemisResultCallback<JsonObject>() {
            @Override public void onFailure(ArtemisOmnichannelException error) { result.onFailure(error); }
            @Override public void onSuccess(JsonObject data) {
                JsonObject grant = LiveJson.object(data, "joinGrant");
                String sessionId = LiveJson.string(grant, "sessionId");
                if (sessionId == null) { result.onSuccess(Invitation.of(data, null)); return; }
                synchronized (client) {
                    join(sessionId, LiveJson.string(grant, "token"), new ArtemisResultCallback<String>() {
                        @Override public void onSuccess(String joined) { result.onSuccess(Invitation.of(data, null)); }
                        // The code is used up, so a failed join must not lose the invitation.
                        @Override public void onFailure(ArtemisOmnichannelException error) { result.onSuccess(Invitation.of(data, error)); }
                    });
                }
            }
        });
    }

    // ---- Hooks for the socket client, which holds its lock for every call below

    /** True while the app follows a call, also between a lost connection and the rejoin. */
    boolean isFollowing() { return active != null; }

    void trackChatMessage(String messageId) { replies.track(messageId, false); }

    void handleConnected() {
        connection++;
        if (active != null) rejoin(active, 0);
    }

    void handleDisconnected(boolean willReconnect) {
        ArtemisSocketClient.cancel(rejoinTask);
        ArtemisSocketClient.cancel(voiceDetachTask);
        if (active != null) active.attached = false;
        replies.clear();
        finishDiscovery(null, notConnected());
        failJoin(notConnected());
        if (!willReconnect) exit("disconnected");
    }

    /** Returns true when the frame must not reach the normal chat. */
    boolean handleFrame(String type, JsonObject frame, String raw) {
        switch (type) {
            case "live_session_discovered": {
                JsonObject data = LiveJson.object(frame, "data");
                if (data == null) data = frame;
                String id = LiveJson.string(data, "sessionId");
                Discovery found = id == null ? null : new Discovery(id, data);
                discoveredMode = found == null ? null : found.getTranscriptMode();
                finishDiscovery(found, null);
                return true;
            }
            case "live_session_not_found": finishDiscovery(null, null); return true;
            case "live_session_discovery_error":
                finishDiscovery(null, ArtemisOmnichannelException.from(LiveJson.object(frame, "error"),
                    "LIVE_SESSION_DISCOVERY_FAILED", "Live call discovery failed", false));
                return true;
            case "live_session_joined": handleJoined(frame); return true;
            case "live_session_join_error":
                failJoin(ArtemisOmnichannelException.from(LiveJson.object(frame, "error"), "JOIN_FAILED", "Could not join the live call", false));
                return true;
            case "transcript_item":
                addItem(TranscriptItem.parse(frame.has("item") ? frame.get("item") : frame));
                return true;
            case "transcript_backfill":
                for (JsonElement item : LiveJson.array(frame, "items")) addItem(TranscriptItem.parse(item));
                return true;
            case "participant_attached":
            case "participant_detached": handleParticipant("participant_attached".equals(type), frame); return true;
            case "live_session_ended": handleEnded(frame); return true;
            default: return replies.handle(type, frame, raw);
        }
    }

    // ---- State

    private void join(String id, String joinToken, ArtemisResultCallback<String> callback) {
        if (!client.isConnected()) { callback.onFailure(notConnected()); return; }
        if (pending != null) {
            callback.onFailure(new ArtemisOmnichannelException("JOIN_IN_PROGRESS", "Another join is in progress", true));
            return;
        }
        JsonObject frame = frame("join_live_session");
        frame.addProperty("targetSessionId", id);
        if (joinToken != null) frame.addProperty("joinToken", joinToken);
        frame.addProperty("surface", "mobile");
        pending = new Pending(active != null && active.id.equals(id) ? active : new Session(id), callback);
        try { client.sendFrame(frame); } catch (IllegalStateException rejected) { failJoin(notConnected()); return; }
        pending.timeout = client.schedule(() -> failJoin(new ArtemisOmnichannelException("JOIN_TIMEOUT",
            "Runtime did not confirm the join in time", true)), JOIN_TIMEOUT_MS);
    }

    private void rejoin(Session session, int attempt) {
        // Join tokens work once. Runtime lets a known participant back without one.
        join(session.id, null, new ArtemisResultCallback<String>() {
            @Override public void onSuccess(String joined) { }
            @Override public void onFailure(ArtemisOmnichannelException error) {
                if (active != session || !client.isConnected()) return;
                if (error.isRetryable() && attempt < MAX_REJOIN_RETRIES) {
                    rejoinTask = client.schedule(() -> {
                        if (active == session && !session.attached && client.isConnected()) rejoin(session, attempt + 1);
                    }, 1000L << attempt);
                    return;
                }
                exit("SESSION_NOT_ACTIVE".equals(error.getCode()) ? "session_ended" : error.getCode().toLowerCase(Locale.ROOT));
            }
        });
    }

    private void handleJoined(JsonObject frame) {
        Pending join = pending;
        if (join == null || !join.session.id.equals(LiveJson.string(frame, "sessionId"))) return;
        pending = null;
        ArtemisSocketClient.cancel(join.timeout);
        Session session = join.session;
        boolean isRejoin = active == session;
        if (!isRejoin) exit("replaced");

        session.participantId = LiveJson.string(frame, "participantId");
        session.participants = Participant.parseAll(LiveJson.array(frame, "participants"));
        TranscriptMode mode = TranscriptMode.parse(LiveJson.string(frame, "transcriptMode"));
        if (mode != null) session.mode = mode;
        else if (session.mode == null) session.mode = discoveredMode == null ? TranscriptMode.FINAL_ONLY : discoveredMode;
        session.attached = true;
        List<TranscriptItem> backfill = new ArrayList<>();
        for (JsonElement raw : LiveJson.array(frame, "backfill")) {
            TranscriptItem item = TranscriptItem.parse(raw);
            if (item != null && item.getSessionId().equals(session.id)) backfill.add(item);
        }
        boolean mayHaveGap = session.transcript.mergeBackfill(backfill) && isRejoin;
        if (session.mode == TranscriptMode.FINAL_ONLY) session.transcript.removeInterim();

        active = session;
        ArtemisSocketClient.cancel(rejoinTask);
        ArtemisSocketClient.cancel(voiceDetachTask);
        client.markActivity(); // Stops the idle timer while the app follows the call.
        List<TranscriptItem> lines = session.transcript.items();
        List<Participant> people = session.participants;
        emit(listener -> listener.onLiveSessionJoined(session.id, lines, people, isRejoin, mayHaveGap));
        join.callback.onSuccess(session.id);
    }

    private void addItem(TranscriptItem item) {
        if (item == null) return;
        Session session = active != null && active.id.equals(item.getSessionId()) ? active
            : pending != null && pending.session.id.equals(item.getSessionId()) ? pending.session : null;
        if (session == null || !item.isFinal() && session.mode == TranscriptMode.FINAL_ONLY) return;
        replies.settleLive(item.getId());
        TranscriptItem stored = session.transcript.upsert(item);
        // Lines that arrive before the join is confirmed are in its transcript.
        if (stored != null && session == active) emit(listener -> listener.onLiveTranscriptItem(stored));
    }

    private void handleParticipant(boolean attached, JsonObject frame) {
        Session session = active;
        if (session == null || !session.id.equals(LiveJson.string(frame, "sessionId"))) return;
        Participant participant = Participant.parse(frame.has("participant") ? frame.get("participant") : frame);
        if (participant == null) return;
        List<Participant> next = new ArrayList<>(session.participants);
        next.removeIf(item -> item.getId().equals(participant.getId()));
        if (attached) next.add(participant);
        List<Participant> people = session.participants = Collections.unmodifiableList(next);
        emit(listener -> listener.onLiveParticipantsChanged(people));
        if (!participant.isVoice()) return;
        ArtemisSocketClient.cancel(voiceDetachTask);
        if (people.stream().noneMatch(Participant::isVoice))
            voiceDetachTask = client.schedule(() -> { if (active == session) exit("voice_detached"); }, VOICE_DETACH_GRACE_MS);
    }

    private void handleEnded(JsonObject frame) {
        String id = LiveJson.string(frame, "sessionId"), reason = LiveJson.string(frame, "reason");
        if (pending != null && pending.session.id.equals(id))
            failJoin(new ArtemisOmnichannelException("SESSION_NOT_ACTIVE", "The live call ended", false));
        if (active != null && active.id.equals(id)) exit(reason == null ? "session_ended" : reason);
    }

    private void handleReply(String messageId, JsonObject end, String streamed) {
        Session session = active;
        if (session == null) return;
        if ("failed".equals(LiveJson.string(end, "status"))) {
            ArtemisOmnichannelException error = ArtemisOmnichannelException.from(LiveJson.object(end, "error"),
                "TYPED_INTERRUPT_FAILED", "The message was not delivered", false);
            emit(listener -> listener.onLiveMessageFailed(messageId, error));
            return;
        }
        String responseId = LiveJson.string(end, "messageId"), text = LiveJson.string(end, "fullText");
        if (text == null) text = LiveJson.string(end, "text");
        if (text == null) text = LiveJson.string(end, "content");
        if (text == null) text = streamed;
        if (responseId == null || text.isEmpty() && !LiveTranscript.isRich(end)) return;
        JsonObject line = end.deepCopy();
        // Runtime numbers chat turns and live lines separately, so the chat sequence is left out.
        for (String key : new String[]{"type", "fullText", "status", "sequence", "executionId"}) line.remove(key);
        line.addProperty("id", responseId);
        line.addProperty("role", "assistant");
        if (!text.isEmpty()) line.addProperty("content", text);
        addItem(new TranscriptItem(responseId, session.id, line));
    }

    private void finishDiscovery(Discovery result, ArtemisOmnichannelException error) {
        ArtemisSocketClient.cancel(discoveryTimeout);
        List<ArtemisResultCallback<Discovery>> waiting = new ArrayList<>(discoveries);
        discoveries.clear();
        for (ArtemisResultCallback<Discovery> callback : waiting)
            if (error == null) callback.onSuccess(result); else callback.onFailure(error);
    }

    private void failJoin(ArtemisOmnichannelException error) {
        Pending join = pending;
        if (join == null) return;
        pending = null;
        ArtemisSocketClient.cancel(join.timeout);
        join.callback.onFailure(error);
    }

    private void exit(String reason) {
        Session session = active;
        if (session == null) return;
        active = null;
        discoveredMode = null;
        ArtemisSocketClient.cancel(rejoinTask);
        ArtemisSocketClient.cancel(voiceDetachTask);
        replies.clearLive();
        if (client.isConnected()) client.markActivity(); // Starts the idle timer again.
        emit(listener -> listener.onLiveSessionEnded(session.id, reason));
    }

    private static JsonObject frame(String type) {
        JsonObject frame = new JsonObject();
        frame.addProperty("type", type);
        return frame;
    }

    private void emit(java.util.function.Consumer<ArtemisOmnichannelListener> event) {
        client.post(() -> { for (ArtemisOmnichannelListener listener : listeners) event.accept(listener); });
    }

    private <T> void fail(ArtemisResultCallback<T> callback, ArtemisOmnichannelException error) { client.post(() -> callback.onFailure(error)); }

    private <T> ArtemisResultCallback<T> onMain(ArtemisResultCallback<T> callback) {
        return new ArtemisResultCallback<T>() {
            @Override public void onSuccess(T result) { client.post(() -> callback.onSuccess(result)); }
            @Override public void onFailure(ArtemisOmnichannelException error) { client.post(() -> callback.onFailure(error)); }
        };
    }

    private static ArtemisOmnichannelException notConnected() {
        return new ArtemisOmnichannelException("SDK_NOT_CONNECTED", "The SDK is not connected", true);
    }
    private static void require(Capability capability, ArtemisResultCallback<?> callback) {
        requireCallback(callback);
        if (capability == null) throw new IllegalArgumentException("capability is required");
    }
    private static void requireCallback(ArtemisResultCallback<?> callback) {
        if (callback == null) throw new IllegalArgumentException("callback is required");
    }
}
