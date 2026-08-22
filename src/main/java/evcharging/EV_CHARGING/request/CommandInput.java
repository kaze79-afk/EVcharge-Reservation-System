package evcharging.EV_CHARGING.request;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import tools.jackson.databind.json.JsonMapper;

/** Fingerprint a validated business target and its semantic fields before taking locks. */
public final class CommandInput {
    private static final JsonMapper JSON = new JsonMapper();
    private final String hash;

    public CommandInput(String target, Map<String, ?> fields) {
        if (target == null || target.isBlank()) throw new ApiError.Failure(ApiError.INVALID_REQUEST);
        byte[] canonical = JSON.writeValueAsBytes(List.of(target, normalize(fields)));
        try {
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    String hash() {
        return hash;
    }

    public static List<Long> distinctSortedIds(List<Long> ids) {
        if (ids == null || ids.isEmpty() || ids.stream().anyMatch(id -> id == null || id <= 0)
                || ids.stream().distinct().count() != ids.size()) {
            throw new ApiError.Failure(ApiError.INVALID_REQUEST);
        }
        return ids.stream().sorted().toList();
    }

    private static Object normalize(Object value) {
        if (value instanceof Map<?, ?> fields) {
            var sorted = new TreeMap<String, Object>();
            fields.forEach((key, field) -> {
                if (!(key instanceof String name)) throw new IllegalArgumentException("Expected string field names");
                sorted.put(name, normalize(field));
            });
            return sorted;
        }
        if (value instanceof List<?> items) return items.stream().map(CommandInput::normalize).toList();
        if (value == null || value instanceof String || value instanceof Boolean
                || value instanceof Long || value instanceof Integer) return value;
        throw new IllegalArgumentException("Convert fields to canonical values before hashing");
    }
}
