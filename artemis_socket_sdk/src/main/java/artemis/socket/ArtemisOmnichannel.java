package artemis.socket;

import com.google.gson.*;
import java.util.*;

/** Models for live voice calls, consent, and invitations. {@code toString()} never includes what people said. */
public final class ArtemisOmnichannel {
    private ArtemisOmnichannel() { }

    /** Feature that needs the customer's consent. */
    public enum Capability {
        CROSS_CHANNEL_RECALL("cross_channel_recall"), LIVE_TRANSCRIPT_SYNC("live_transcript_sync");
        final String wireName;
        Capability(String wireName) { this.wireName = wireName; }
    }

    public enum ConsentState { GRANTED, REVOKED, MISSING }

    /** Which transcript lines a live call delivers. */
    public enum TranscriptMode {
        FINAL_ONLY, INTERIM;
        static TranscriptMode parse(String value) {
            return "final_only".equals(value) ? FINAL_ONLY : "interim".equals(value) ? INTERIM : null;
        }
    }

    /** Stored consent of the signed-in customer for one capability. */
    public static final class Consent {
        private final Capability capability;
        private final ConsentState state;
        private final String policyVersion;
        private final Long grantedAtMs, revokedAtMs;

        Consent(JsonObject json, Capability capability) {
            String value = LiveJson.string(json, "state");
            this.capability = capability;
            // An unknown state never counts as consent.
            state = "granted".equals(value) ? ConsentState.GRANTED : "revoked".equals(value) ? ConsentState.REVOKED : ConsentState.MISSING;
            policyVersion = LiveJson.string(json, "policyVersion");
            grantedAtMs = LiveJson.time(json, "grantedAt");
            revokedAtMs = LiveJson.time(json, "revokedAt");
        }
        public Capability getCapability() { return capability; }
        public ConsentState getState() { return state; }
        public boolean isGranted() { return state == ConsentState.GRANTED; }
        /** Null when Runtime did not send it. */
        public String getPolicyVersion() { return policyVersion; }
        public Long getGrantedAtMs() { return grantedAtMs; }
        public Long getRevokedAtMs() { return revokedAtMs; }
        @Override public String toString() { return "Consent(" + capability.wireName + ": " + state + ")"; }
    }

    /** Person, agent, or device attached to a live call. */
    public static final class Participant {
        private final String id, surface, label;
        private final boolean interactive;

        private Participant(String id, JsonObject json) {
            this.id = id;
            String value = LiveJson.string(json, "surface");
            if (value == null) value = LiveJson.string(json, "channel");
            surface = value == null ? "web" : value;
            label = LiveJson.string(json, "label");
            interactive = !LiveJson.isFalse(json, "interactive");
        }
        static Participant parse(JsonElement raw) {
            if (raw == null || !raw.isJsonObject()) return null;
            JsonObject json = raw.getAsJsonObject();
            String id = LiveJson.string(json, "participantId");
            if (id == null) id = LiveJson.string(json, "id");
            return id == null ? null : new Participant(id, json);
        }
        static List<Participant> parseAll(JsonArray raw) {
            List<Participant> result = new ArrayList<>();
            for (JsonElement item : raw) { Participant value = parse(item); if (value != null) result.add(value); }
            return Collections.unmodifiableList(result);
        }
        public String getId() { return id; }
        /** {@code voice}, {@code web}, {@code mobile}, or {@code api}. */
        public String getSurface() { return surface; }
        public boolean isVoice() { return "voice".equals(surface); }
        public boolean isInteractive() { return interactive; }
        /** Null when Runtime did not send it. */
        public String getLabel() { return label; }
        @Override public String toString() { return "Participant(surface: " + surface + ")"; }
    }

    /** A live call that the customer can join. */
    public static final class Discovery {
        private final String sessionId;
        private final List<Participant> participants;
        private final boolean autoJoin;
        private final TranscriptMode transcriptMode;

        Discovery(String sessionId, JsonObject json) {
            this.sessionId = sessionId;
            participants = Participant.parseAll(LiveJson.array(json, "participants"));
            autoJoin = "auto".equals(LiveJson.string(json, "joinMode"));
            transcriptMode = TranscriptMode.parse(LiveJson.string(json, "transcriptMode"));
        }
        public String getSessionId() { return sessionId; }
        public List<Participant> getParticipants() { return participants; }
        /** True when the project wants the app to join without asking. */
        public boolean isAutoJoin() { return autoJoin; }
        /** Null when Runtime did not send it. */
        public TranscriptMode getTranscriptMode() { return transcriptMode; }
        @Override public String toString() { return "Discovery(participants: " + participants.size() + ")"; }
    }

    /** One line of a live call. */
    public static final class TranscriptItem {
        private final String id, sessionId, role, sourceChannel, inputMode, text;
        private final long timestampMs;
        private final Long sequence;
        private final boolean isFinal;
        private final JsonObject payload;

        TranscriptItem(String id, String sessionId, JsonObject json) {
            this.id = id;
            this.sessionId = sessionId;
            payload = json.deepCopy();
            String rawRole = LiveJson.string(json, "role");
            role = "user".equals(rawRole) || "assistant".equals(rawRole) ? rawRole : "system";
            String channel = LiveJson.string(json, "sourceChannel");
            if (channel == null) channel = LiveJson.string(json, "channel");
            sourceChannel = "voice".equals(channel) || "system".equals(channel) ? channel : "text";
            inputMode = inputMode(LiveJson.string(json, "inputMode"));
            String content = LiveJson.string(json, "content");
            if (content == null) content = LiveJson.string(json, "text");
            if (content == null) content = LiveJson.string(LiveJson.object(json, "contentEnvelope"), "text");
            text = content == null ? "" : content;
            Long time = LiveJson.time(json, "timestamp");
            timestampMs = time == null ? System.currentTimeMillis() : time;
            Long number = LiveJson.number(json, "sequence");
            sequence = number != null && number > 0 ? number : null;
            isFinal = !LiveJson.isFalse(json, "final");
        }
        private String inputMode(String raw) {
            if ("speech".equals(raw) || "voice".equals(raw)) return "speech";
            if ("typed".equals(raw)) return "typed";
            if ("system".equals(raw) || "tool".equals(raw) || !"user".equals(role) || "system".equals(sourceChannel)) return "system";
            return "voice".equals(sourceChannel) ? "speech" : "typed";
        }
        static TranscriptItem parse(JsonElement raw) {
            if (raw == null || !raw.isJsonObject()) return null;
            JsonObject json = raw.getAsJsonObject();
            String id = LiveJson.string(json, "id"), sessionId = LiveJson.string(json, "sessionId");
            return id == null || sessionId == null ? null : new TranscriptItem(id, sessionId, json);
        }
        public String getId() { return id; }
        public String getSessionId() { return sessionId; }
        /** {@code user}, {@code assistant}, or {@code system}. */
        public String getRole() { return role; }
        public String getText() { return text; }
        public long getTimestampMs() { return timestampMs; }
        /** Position in the call, or null when Runtime did not send one. */
        public Long getSequence() { return sequence; }
        /** {@code voice}, {@code text}, or {@code system}. */
        public String getSourceChannel() { return sourceChannel; }
        /** {@code speech}, {@code typed}, or {@code system}. */
        public String getInputMode() { return inputMode; }
        /** False while the speaker is still talking and the text can change. */
        public boolean isFinal() { return isFinal; }
        /** The line as Runtime sent it, with rich fields such as {@code richContent} and {@code actions}. */
        public JsonObject getPayload() { return payload.deepCopy(); }
        @Override public String toString() { return "TranscriptItem(id: " + id + ", role: " + role + ", final: " + isFinal + ")"; }
    }

    /**
     * Interaction handed over from a voice call by link, SMS, or notification.
     *
     * <p>An invitation code works once. Store {@link #toJson()} until the customer submits, so an app
     * restart does not lose the interaction.
     */
    public static final class Invitation {
        private final String invitationId, continuationSessionId;
        private final JsonObject interaction, attachmentPolicy;
        private final boolean liveParticipant;
        private final ArtemisOmnichannelException joinError;

        private Invitation(JsonObject json, ArtemisOmnichannelException joinError) {
            invitationId = LiveJson.string(json, "invitationId");
            continuationSessionId = LiveJson.string(json, "continuationSessionId");
            if (invitationId == null || continuationSessionId == null)
                throw new ArtemisOmnichannelException("CONTINUITY_FAILED", "Runtime returned an invalid invitation", false);
            interaction = LiveJson.objectOrEmpty(json, "interaction");
            attachmentPolicy = LiveJson.objectOrEmpty(json, "attachmentPolicy");
            liveParticipant = "live_participant".equals(LiveJson.string(json, "surfaceMode"));
            this.joinError = joinError;
        }
        static Invitation of(JsonObject json, ArtemisOmnichannelException joinError) { return new Invitation(json, joinError); }

        /** Restores an invitation stored with {@link #toJson()}. */
        public static Invitation fromJson(JsonObject json) { return new Invitation(json, null); }
        /** Join tokens are left out. They work once and expire quickly. */
        public JsonObject toJson() {
            JsonObject json = new JsonObject();
            json.addProperty("invitationId", invitationId);
            json.addProperty("continuationSessionId", continuationSessionId);
            json.addProperty("surfaceMode", liveParticipant ? "live_participant" : "interaction_only");
            json.add("interaction", interaction.deepCopy());
            json.add("attachmentPolicy", attachmentPolicy.deepCopy());
            return json;
        }
        public String getInvitationId() { return invitationId; }
        public String getContinuationSessionId() { return continuationSessionId; }
        /** Message, actions, form, or media to show. */
        public JsonObject getInteraction() { return interaction.deepCopy(); }
        /** Files the call asked for. The SDK cannot submit files yet. */
        public JsonObject getAttachmentPolicy() { return attachmentPolicy.deepCopy(); }
        public boolean isAttachmentRequired() { return "required".equals(LiveJson.string(attachmentPolicy, "mode")); }
        /** True when the invitation also lets the customer follow the live call. */
        public boolean isLiveParticipant() { return liveParticipant; }
        /** Why joining the live call failed, or null. The invitation itself still works. */
        public ArtemisOmnichannelException getJoinError() { return joinError; }
        @Override public String toString() { return "Invitation(liveParticipant: " + liveParticipant + ")"; }
    }

    /**
     * The customer's answer to an {@link Invitation}. Keep the same interaction ID when you retry, so
     * Runtime counts the answer once.
     */
    public static final class Submission {
        private final String interactionId;
        private final JsonObject response = new JsonObject();

        private Submission(String interactionId, String kind) {
            if (interactionId == null || interactionId.trim().isEmpty()) throw new IllegalArgumentException("interactionId is required");
            this.interactionId = interactionId.trim();
            response.addProperty("kind", kind);
        }
        public static Submission message(String interactionId, String text) {
            Submission result = new Submission(interactionId, "message");
            result.response.addProperty("text", text);
            return result;
        }
        /** {@code value} can be null. */
        public static Submission action(String interactionId, String actionId, JsonElement value) {
            Submission result = new Submission(interactionId, "action");
            result.response.addProperty("actionId", actionId);
            if (value != null) result.response.add("value", value.deepCopy());
            return result;
        }
        /** {@code actionId} can be null. */
        public static Submission form(String interactionId, String actionId, JsonObject formData) {
            Submission result = new Submission(interactionId, "form");
            if (actionId != null) result.response.addProperty("actionId", actionId);
            result.response.add("formData", formData.deepCopy());
            return result;
        }
        /** {@code value} describes the media, in the form the interaction asked for. */
        public static Submission media(String interactionId, JsonElement value) {
            Submission result = new Submission(interactionId, "media");
            result.response.add("value", value.deepCopy());
            return result;
        }
        /** Restores an answer stored with {@link #toJson()}, so a retry keeps its interaction ID. */
        public static Submission fromJson(JsonObject json) {
            JsonObject response = LiveJson.objectOrEmpty(json, "response");
            Submission result = new Submission(LiveJson.string(json, "interactionId"), LiveJson.string(response, "kind"));
            for (Map.Entry<String, JsonElement> entry : response.entrySet()) result.response.add(entry.getKey(), entry.getValue());
            return result;
        }
        public JsonObject toJson() {
            JsonObject json = new JsonObject();
            json.addProperty("interactionId", interactionId);
            json.add("response", response.deepCopy());
            return json;
        }
        @Override public String toString() { return "Submission(kind: " + LiveJson.string(response, "kind") + ")"; }
    }

    public static final class SubmissionResult {
        private final String submissionId;
        private final boolean resumeQueued;

        SubmissionResult(JsonObject json) {
            String id = LiveJson.string(json, "submissionId");
            submissionId = id == null ? "" : id;
            resumeQueued = "resume_queued".equals(LiveJson.string(json, "status"));
        }
        public String getSubmissionId() { return submissionId; }
        /** True when the call already continues. False when Runtime continues it as soon as it can. */
        public boolean isResumeQueued() { return resumeQueued; }
        @Override public String toString() { return "SubmissionResult(resumeQueued: " + resumeQueued + ")"; }
    }
}
