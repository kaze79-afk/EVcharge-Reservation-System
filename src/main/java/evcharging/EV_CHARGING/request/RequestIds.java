package evcharging.EV_CHARGING.request;

import java.util.Objects;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

public record RequestIds(UUID key, UUID correlationId) {
    public RequestIds {
        Objects.requireNonNull(key);
        Objects.requireNonNull(correlationId);
    }

    public static RequestIds from(HttpServletRequest request) {
        var headers = request.getHeaders("Idempotency-Key");
        String value = headers.hasMoreElements() ? headers.nextElement() : "";
        if (headers.hasMoreElements() || !value.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
            throw new ApiError.Failure(ApiError.INVALID_KEY);
        }
        return new RequestIds(UUID.fromString(value), CorrelationFilter.id(request));
    }
}
