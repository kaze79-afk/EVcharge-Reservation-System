package evcharging.EV_CHARGING.request;

import java.io.IOException;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import tools.jackson.databind.json.JsonMapper;

public enum ApiError {
    QUOTE_CHANGED(409, "Review the new terms before starting another checkout."),
    GROUP_UNAVAILABLE(409, "Refresh availability and select a consecutive group on one charger."),
    CHECKOUT_EXPIRED(409, "This checkout has expired."),
    CHECKOUT_ENDED(409, "This checkout can no longer be withdrawn."),
    NO_REMAINING_BOOKINGS(409, "No unstarted bookings remain to cancel. Refresh the order."),
    TOTAL_OVERFLOW(400, "The group fee exceeds the supported amount."),
    NOT_FOUND(404, "This resource is not available."),
    STALE_VERSION(409, "Reload the latest configuration before editing."),
    IMPACT_CHANGED(409, "Preview the service change again before confirming."),
    DUPLICATE_CODE(409, "This physical code already exists at the station."),
    INVALID_KEY(400, "Supply one UUID in the Idempotency-Key header."),
    KEY_REUSED(409, "Use a new key for a changed request."),
    CONFLICT(409, "Refresh the resource before trying a new action."),
    RETRY_EXHAUSTED(503, "Retry this action later with the same key."),
    INTERNAL_ERROR(500, "The request could not be completed."),
    INVALID_REQUEST(400, "Check the request fields."),
    UNSUPPORTED_MEDIA_TYPE(415, "Send the request body as application/json."),
    INVALID_PROOF(400, "Request a new verification email."),
    UNAUTHENTICATED(401, "Sign in again."),
    FORBIDDEN(403, "Access denied."),
    CSRF(403, "Fetch a fresh CSRF token."),
    EMAIL_TAKEN(409, "Email already registered."),
    UNAVAILABLE(503, "Please try again later.");

    final int status;
    final String message;

    ApiError(int status, String message) {
        this.status = status;
        this.message = message;
    }

    public interface Recovery {}

    record Body(String code, String message, UUID correlationId,
                @JsonInclude(JsonInclude.Include.NON_NULL) Recovery recovery) {}

    Body body(HttpServletRequest request) {
        return new Body(name(), message, CorrelationFilter.id(request), null);
    }

    public void write(HttpServletRequest request, HttpServletResponse response, JsonMapper json) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), body(request));
    }

    public static class Failure extends RuntimeException {
        final ApiError error;
        final Recovery recovery;

        public Failure(ApiError error) {
            this(error, null);
        }

        public Failure(ApiError error, Recovery recovery) {
            super(error.name());
            this.error = error;
            this.recovery = recovery;
        }
    }
}

@RestControllerAdvice
class ApiAdvice {
    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ApiError.Body> unsupportedMediaType(HttpServletRequest request) {
        return ResponseEntity.status(415).body(ApiError.UNSUPPORTED_MEDIA_TYPE.body(request));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiError.Body> invalid(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiError.INVALID_REQUEST.body(request));
    }

    @ExceptionHandler(ApiError.Failure.class)
    ResponseEntity<ApiError.Body> failure(ApiError.Failure failure, HttpServletRequest request) {
        var error = failure.error;
        return ResponseEntity.status(error.status).body(new ApiError.Body(
                error.name(), error.message, CorrelationFilter.id(request), failure.recovery));
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ApiError.Body> databaseFailure(HttpServletRequest request) {
        return ResponseEntity.internalServerError().body(ApiError.INTERNAL_ERROR.body(request));
    }
}
