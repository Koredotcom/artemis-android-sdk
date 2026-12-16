package artemis.socket;

import artemis.socket.ArtemisOmnichannel.TranscriptItem;
import com.google.gson.*;
import java.util.*;

/** Keeps the lines of one live call unique and in order. */
final class LiveTranscript {
    private static final String[] RICH_LISTS = {"citations", "renderables", "attachmentIds"};
    private static final String[] RICH_OBJECTS = {"richContent", "actions", "contentEnvelope"};
    private final Map<String, TranscriptItem> byId = new HashMap<>();

    List<TranscriptItem> items() {
        List<TranscriptItem> result = new ArrayList<>(byId.values());
        // Runtime's sequence decides the order. A line without one keeps the place its time gives it.
        result.sort(LiveTranscript::compareTime);
        List<TranscriptItem> sequenced = new ArrayList<>();
        for (TranscriptItem item : result) if (item.getSequence() != null) sequenced.add(item);
        sequenced.sort(Comparator.comparing(TranscriptItem::getSequence).thenComparing(LiveTranscript::compareTime));
        Iterator<TranscriptItem> next = sequenced.iterator();
        for (int i = 0; i < result.size(); i++) if (result.get(i).getSequence() != null) result.set(i, next.next());
        return Collections.unmodifiableList(result);
    }

    /** Adds or updates a line. Returns the stored line, or null when the candidate is a duplicate or older. */
    TranscriptItem upsert(TranscriptItem candidate) {
        TranscriptItem current = byId.get(candidate.getId());
        if (current == null) { byId.put(candidate.getId(), candidate); return candidate; }
        if (current.isFinal() && !candidate.isFinal()) return null;
        boolean sameStage = current.isFinal() == candidate.isFinal();
        Long before = current.getSequence(), after = candidate.getSequence();
        if (sameStage && before != null && after != null && after < before) return null;
        boolean rich = isRich(candidate.getPayload());
        if (!rich && sameStage && current.getText().equals(candidate.getText()) && (after == null || after.equals(before))) return null;

        // Live lines carry text only. They must not erase the rich fields of a reply already stored under the same ID.
        JsonObject merged = current.getPayload();
        JsonObject metadata = LiveJson.objectOrEmpty(merged, "metadata");
        JsonObject update = candidate.getPayload();
        for (Map.Entry<String, JsonElement> entry : LiveJson.objectOrEmpty(update, "metadata").entrySet())
            metadata.add(entry.getKey(), entry.getValue());
        for (Map.Entry<String, JsonElement> entry : update.entrySet())
            if (!entry.getValue().isJsonNull() && !isEmptyArray(entry.getValue())) merged.add(entry.getKey(), entry.getValue());
        if (metadata.size() > 0) merged.add("metadata", metadata);
        merged.addProperty("content", candidate.getText());
        merged.addProperty("timestamp", before != null && after == null ? current.getTimestampMs() : candidate.getTimestampMs());
        if (after == null && before != null) merged.addProperty("sequence", before);
        merged.addProperty("final", candidate.isFinal());
        TranscriptItem stored = new TranscriptItem(candidate.getId(), candidate.getSessionId(), merged);
        byId.put(stored.getId(), stored);
        return stored;
    }

    void removeInterim() { byId.values().removeIf(item -> !item.isFinal()); }

    /**
     * Adds the lines Runtime returned after a reconnect. Returns true when lines between the last known
     * line and the backfill can be missing.
     */
    boolean mergeBackfill(List<TranscriptItem> backfill) {
        boolean known = false, overlaps = false;
        Long last = null, first = null;
        for (TranscriptItem item : byId.values()) {
            if (!item.isFinal()) continue;
            known = true;
            if (item.getSequence() != null && (last == null || item.getSequence() > last)) last = item.getSequence();
        }
        for (TranscriptItem item : backfill) {
            TranscriptItem stored = byId.get(item.getId());
            if (stored != null && stored.isFinal()) overlaps = true;
            if (item.getSequence() != null && (first == null || item.getSequence() < first)) first = item.getSequence();
        }
        boolean continues = last != null && first != null && first <= last + 1;
        for (TranscriptItem item : backfill) upsert(item);
        return known && !backfill.isEmpty() && !overlaps && !continues;
    }

    static boolean isRich(JsonObject payload) {
        for (String key : RICH_LISTS) if (LiveJson.array(payload, key).size() > 0) return true;
        JsonObject metadata = LiveJson.object(payload, "metadata");
        for (String key : RICH_OBJECTS) if (present(payload, key) || present(metadata, key)) return true;
        return false;
    }
    private static boolean present(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        return value != null && !value.isJsonNull() && !isEmptyArray(value);
    }
    private static boolean isEmptyArray(JsonElement value) { return value.isJsonArray() && value.getAsJsonArray().size() == 0; }
    private static int compareTime(TranscriptItem a, TranscriptItem b) {
        int byTime = Long.compare(a.getTimestampMs(), b.getTimestampMs());
        return byTime != 0 ? byTime : a.getId().compareTo(b.getId());
    }
}
