package artemis.socket;

import com.google.gson.*;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import okhttp3.*;

/** Runtime HTTP calls for consent, leaving a live call, and invitations. Codes, tokens, and answers are never logged. */
final class OmnichannelApi {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private final ArtemisSocketClient client;
    private final OkHttpClient http;

    OmnichannelApi(ArtemisSocketClient client) {
        this.client = client;
        http = client.httpClient().newBuilder().followRedirects(false).followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS).build();
    }

    /** Path below the project's omnichannel routes. */
    String projectPath(String path) {
        return "/api/projects/" + ArtemisSocketClient.encode(client.projectId()) + "/omnichannel/" + path;
    }

    /** The callback runs on a background thread. A null body sends GET. */
    <T> void send(String path, JsonObject body, Function<JsonObject, T> parse, ArtemisResultCallback<T> callback) {
        client.withToken((token, error) -> {
            if (error != null) { callback.onFailure(tokenFailure(error)); return; }
            Request.Builder request = new Request.Builder().url(client.httpEndpoint() + path).header("X-SDK-Token", token);
            if (body != null) request.post(RequestBody.create(body.toString(), JSON));
            http.newCall(request.build()).enqueue(new Callback() {
                @Override public void onFailure(Call call, IOException failure) {
                    callback.onFailure(failure instanceof java.io.InterruptedIOException
                        ? new ArtemisOmnichannelException("REQUEST_TIMEOUT", "Runtime did not answer in time", true)
                        : new ArtemisOmnichannelException("NETWORK_ERROR", "Could not reach Runtime", true));
                }
                @Override public void onResponse(Call call, Response response) {
                    T result;
                    try (Response closing = response) { result = parse.apply(read(closing)); }
                    catch (ArtemisOmnichannelException failure) { callback.onFailure(failure); return; }
                    catch (IOException failure) { onFailure(call, failure); return; }
                    callback.onSuccess(result);
                }
            });
        });
    }

    private static JsonObject read(Response response) throws IOException {
        String text = response.body() == null ? "" : response.body().string();
        JsonObject json = new JsonObject();
        try {
            JsonElement parsed = JsonParser.parseString(text);
            if (parsed.isJsonObject()) json = parsed.getAsJsonObject();
        } catch (JsonParseException ignored) { }
        if (!response.isSuccessful() || LiveJson.isFalse(json, "success"))
            throw ArtemisOmnichannelException.from(LiveJson.object(json, "error"), "REQUEST_FAILED",
                "Runtime refused the request with status " + response.code(), response.code() == 429 || response.code() == 503);
        return LiveJson.objectOrEmpty(json, "data");
    }

    private static ArtemisOmnichannelException tokenFailure(Exception error) {
        if (error instanceof ArtemisSocketClient.ProjectMismatch)
            return new ArtemisOmnichannelException("PROJECT_MISMATCH", error.getMessage(), false);
        if (error instanceof ArtemisSocketClient.HttpFailure) {
            int status = ((ArtemisSocketClient.HttpFailure) error).status;
            return new ArtemisOmnichannelException("AUTHENTICATION_FAILED", "Runtime refused the sign-in with status " + status,
                status == 429 || status >= 500);
        }
        return error instanceof IOException
            ? new ArtemisOmnichannelException("NETWORK_ERROR", "Could not reach Runtime", true)
            : new ArtemisOmnichannelException("AUTHENTICATION_FAILED", "The SDK could not sign in", false);
    }
}
