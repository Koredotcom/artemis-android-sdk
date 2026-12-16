package artemis.socket;

import com.google.gson.JsonObject;
import java.util.*;

/**
 * Keeps the answers to typed live lines out of the normal chat.
 *
 * <p>Runtime usually does not say which message an answer belongs to. It runs turns in order, so an
 * answer belongs to the oldest open message. The frames are held until {@code response_end}, which
 * can name another message.
 */
final class LiveReplyFilter {
    private static final int MAX_OPEN_MESSAGES = 50;

    interface Output {
        /** Send a held or corrected frame to the normal chat. */
        void chatFrame(String frame);
        void liveReply(String messageId, JsonObject responseEnd, String streamedText);
    }
    private static final class Open {
        final String id; final boolean live;
        Open(String id, boolean live) { this.id = id; this.live = live; }
    }
    /** An answer that belongs to a live line. Its owner stays known after the transcript settles the line. */
    private static final class Held {
        final String owner; boolean discard;
        Held(String owner) { this.owner = owner; }
        final List<String> frames = new ArrayList<>(); final StringBuilder text = new StringBuilder();
    }
    private final Output output;
    private final List<Open> open = new ArrayList<>();
    private final Map<String, Held> held = new HashMap<>();
    private String lastLiveResponse;

    LiveReplyFilter(Output output) { this.output = output; }

    void track(String messageId, boolean live) {
        open.add(new Open(messageId, live));
        // Some chat messages never get an answer, for example while a person handles the chat.
        if (open.size() > MAX_OPEN_MESSAGES) open.remove(0);
    }
    /** The transcript showed this line, so no answer frame is owed. */
    void settleLive(String messageId) { open.removeIf(item -> item.live && item.id.equals(messageId)); }
    /** The call ended. The rest of an answer that still streams is dropped. */
    void clearLive() { open.removeIf(item -> item.live); for (Held reply : held.values()) reply.discard = true; }
    void clear() { open.clear(); held.clear(); lastLiveResponse = null; }

    /** Returns true when the frame must not reach the normal chat. */
    boolean handle(String type, JsonObject payload, String raw) {
        String responseId = LiveJson.string(payload, "messageId");
        switch (type) {
            case "response_start":
                if (responseId == null || open.isEmpty() || !open.get(0).live) return false;
                held.computeIfAbsent(responseId, key -> new Held(open.get(0).id)).frames.add(raw);
                return true;
            case "response_chunk": {
                Held reply = held.get(responseId);
                if (reply == null) return false;
                reply.frames.add(raw);
                String text = LiveJson.string(payload, "chunk");
                if (text == null) text = LiveJson.string(payload, "content");
                reply.text.append(text == null ? "" : text);
                return true;
            }
            case "response_end": return end(responseId, payload);
            case "error": return error(payload);
            case "execution_cancelled": {
                String requestId = LiveJson.string(payload, "requestMessageId");
                if (requestId != null) open.removeIf(item -> requestId.equals(item.id));
                Held reply = held.remove(responseId);
                if (reply != null) settleLive(reply.owner);
                return reply != null;
            }
            default: return false;
        }
    }

    private boolean end(String responseId, JsonObject payload) {
        String requestId = LiveJson.string(payload, "requestMessageId");
        String code = LiveJson.string(LiveJson.object(payload, "error"), "code");
        Held reply = held.remove(responseId);
        String liveId = null;
        if (requestId != null) {
            // The named request wins over the guess from the order.
            Open owner = find(item -> requestId.equals(item.id));
            if (owner == null) owner = find(item -> !item.live && item.id == null);
            if (owner != null) open.remove(owner);
            if (owner != null && owner.live || reply != null && reply.owner.equals(requestId)) liveId = requestId;
        } else if (reply != null) {
            liveId = reply.owner;
            settleLive(liveId);
        } else {
            boolean refusedLine = code != null && code.startsWith("TYPED_INTERRUPT");
            Open owner = find(item -> item.live == refusedLine);
            if (owner != null) { open.remove(owner); if (owner.live) liveId = owner.id; }
        }
        if (liveId == null) {
            if (reply != null) for (String frame : reply.frames) output.chatFrame(frame);
            return false;
        }
        if (reply == null && responseId != null) {
            // The chat already shows an empty answer for this ID. An empty end removes it.
            JsonObject empty = new JsonObject();
            empty.addProperty("type", "response_end"); empty.addProperty("messageId", responseId);
            empty.addProperty("fullText", ""); empty.addProperty("status", "completed");
            output.chatFrame(empty.toString());
        }
        lastLiveResponse = responseId;
        if (reply == null || !reply.discard) output.liveReply(liveId, payload, reply == null ? "" : reply.text.toString());
        return true;
    }

    private boolean error(JsonObject payload) {
        String responseId = LiveJson.string(payload, "responseMessageId");
        if (responseId != null && responseId.equals(lastLiveResponse)) { lastLiveResponse = null; return true; }
        // This frame can repeat a failure that response_end already settled.
        if (!LiveJson.isTrue(payload, "displayedInResponse")) {
            Open owner = find(item -> !item.live);
            if (owner != null) open.remove(owner);
        }
        return false;
    }

    private Open find(java.util.function.Predicate<Open> test) {
        for (Open item : open) if (test.test(item)) return item;
        return null;
    }
}
