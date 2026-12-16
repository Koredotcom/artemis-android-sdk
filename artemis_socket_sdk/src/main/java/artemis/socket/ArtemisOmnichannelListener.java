package artemis.socket;

import java.util.List;

/** Live call events, delivered on the main thread. */
public interface ArtemisOmnichannelListener {
    /**
     * The app joined a live call, or joined again after a lost connection. Replace the shown lines
     * with {@code transcript}. {@code mayHaveGap} is true when lines from the time offline can be missing.
     */
    default void onLiveSessionJoined(String sessionId, List<ArtemisOmnichannel.TranscriptItem> transcript,
            List<ArtemisOmnichannel.Participant> participants, boolean isRejoin, boolean mayHaveGap) { }

    /** A line was added, or an existing line with the same ID changed. */
    default void onLiveTranscriptItem(ArtemisOmnichannel.TranscriptItem item) { }

    default void onLiveParticipantsChanged(List<ArtemisOmnichannel.Participant> participants) { }

    /** A message sent with {@code sendLiveMessage} did not reach the call. */
    default void onLiveMessageFailed(String messageId, ArtemisOmnichannelException error) { }

    /**
     * The app no longer follows the call. Called once per joined call. The reason is {@code left},
     * {@code disconnected}, {@code voice_detached}, {@code replaced}, a Runtime reason, or the
     * lower-case code of a failed rejoin.
     */
    default void onLiveSessionEnded(String sessionId, String reason) { }
}
