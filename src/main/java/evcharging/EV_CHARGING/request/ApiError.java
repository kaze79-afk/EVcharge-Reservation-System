package evcharging.EV_CHARGING.request;

import java.io.IOException;
import java.util.UUID;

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
    NOT_FOUND(404, "This resource is not available."),
    STALE_VERSION(409, "Reload the latest configuration before editing."),
    DUPLICATE_CODE(409, "This physical code already exists at the station."),
    INVALID_KEY(400, "Supply one UUID in the Idempotency-Key header."),
    KEY_REUSED(409, "Use a new key for a changed request."),
    CONFLICT(409, "Refresh the resource before trying a new action."),
    RETRY_EXHAUSTED(503, "Retry this action later with the same key."),
    INTERNAL_ERROR(500, "The request could not be completed."),
    INVALID_REQUEST(400, "Check the request fields."),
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

    record Body(String code, String message, UUID correlationId) {}

    Body body(HttpServletRequest request) {
        return new Body(name(), message, CorrelationFilter.id(request));
    }

    public void write(HttpServletRequest request, HttpServletResponse response, JsonMapper json) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), body(request));
    }

    public static class Failure extends RuntimeException {
        final ApiError error;

        public Failure(ApiError error) {
            super(error.name());
            this.error = error;
        }
    }
}

@RestControllerAdvice
class ApiAdvice {
    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiError.Body> invalid(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiError.INVALID_REQUEST.body(request));
    }

    @ExceptionHandler(ApiError.Failure.class)
    ResponseEntity<ApiError.Body> failure(ApiError.Failure failure, HttpServletRequest request) {
        return ResponseEntity.status(failure.error.status).body(failure.error.body(request));
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ApiError.Body> databaseFailure(HttpServletRequest request) {
        return ResponseEntity.internalServerError().body(ApiError.INTERNAL_ERROR.body(request));
    }
}
