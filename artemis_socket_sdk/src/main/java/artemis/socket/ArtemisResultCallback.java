package artemis.socket;

/** Result of one live call, consent, or invitation request. Called once, on the main thread. */
public interface ArtemisResultCallback<T> {
    void onSuccess(T result);

    void onFailure(ArtemisOmnichannelException error);
}
