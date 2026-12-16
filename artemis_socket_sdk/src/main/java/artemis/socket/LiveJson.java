package artemis.socket;

import com.google.gson.*;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.*;

/** Tolerant reads of Runtime JSON. A missing or wrong type reads as absent. */
final class LiveJson {
    private LiveJson() { }

    static String string(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return null;
        String text = value.getAsString();
        return text.trim().isEmpty() ? null : text;
    }
    static JsonObject object(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }
    static JsonObject objectOrEmpty(JsonObject object, String key) {
        JsonObject value = object(object, key);
        return value == null ? new JsonObject() : value.deepCopy();
    }
    static JsonArray array(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        return value != null && value.isJsonArray() ? value.getAsJsonArray() : new JsonArray();
    }
    static boolean isTrue(JsonObject object, String key) { return Boolean.TRUE.equals(bool(object, key)); }
    static boolean isFalse(JsonObject object, String key) { return Boolean.FALSE.equals(bool(object, key)); }
    private static Boolean bool(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean() ? value.getAsBoolean() : null;
    }
    static Long number(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber() ? value.getAsLong() : null;
    }
    /** Milliseconds, from a number or an ISO 8601 text. */
    static Long time(JsonObject object, String key) {
        Long number = number(object, key);
        String text = number == null ? string(object, key) : null;
        if (text == null) return number;
        for (String pattern : new String[]{"yyyy-MM-dd'T'HH:mm:ss.SSSXXX", "yyyy-MM-dd'T'HH:mm:ssXXX"}) {
            try { return new SimpleDateFormat(pattern, Locale.ROOT).parse(text).getTime(); }
            catch (ParseException ignored) { }
        }
        return null;
    }
}
