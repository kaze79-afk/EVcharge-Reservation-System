package evcharging.EV_CHARGING.identity;

import java.io.IOException;
import java.util.UUID;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import tools.jackson.databind.json.JsonMapper;

enum IdentityError {
    INVALID_REQUEST(400, "Check the request fields."),
    INVALID_PROOF(400, "Request a new verification email."),
    UNAUTHENTICATED(401, "Sign in again."),
    FORBIDDEN(403, "Access denied."),
    CSRF(403, "Fetch a fresh CSRF token."),
    EMAIL_TAKEN(409, "Email already registered."),
    UNAVAILABLE(503, "Please try again later.");

    final int status;
    final String message;

    IdentityError(int status, String message) {
        this.status = status;
        this.message = message;
    }

    record Body(String code, String message, UUID correlationId) {}

    Body body() {
        return new Body(name(), message, UUID.randomUUID());
    }

    void write(HttpServletResponse response, JsonMapper json) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), body());
    }

    static class Failure extends RuntimeException {
        final IdentityError error;

        Failure(IdentityError error) {
            super(error.name());
            this.error = error;
        }
    }
}

@RestControllerAdvice
class IdentityAdvice {
    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    ResponseEntity<IdentityError.Body> invalid() {
        return ResponseEntity.badRequest().body(IdentityError.INVALID_REQUEST.body());
    }

    @ExceptionHandler(IdentityError.Failure.class)
    ResponseEntity<IdentityError.Body> failure(IdentityError.Failure failure) {
        return ResponseEntity.status(failure.error.status).body(failure.error.body());
    }
}
