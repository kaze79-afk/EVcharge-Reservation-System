package evcharging.EV_CHARGING.identity;

import evcharging.EV_CHARGING.request.ApiError;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class IdentityController {
    private static final String REFRESH = "__Host-refresh";
    private final Accounts accounts;
    private final Sessions sessions;

    IdentityController(Accounts accounts, Sessions sessions) {
        this.accounts = accounts;
        this.sessions = sessions;
    }

    record Registration(@NotBlank @Email @Size(max = 254) String email,
                        @NotBlank @Size(min = 15, max = 128) String password,
                        @NotBlank @Size(max = 100) String displayName,
                        @Pattern(regexp = "[+]?[0-9]{7,15}") String phone) {
        Registration {
            if (email != null) email = email.strip();
        }
    }

    record Login(@NotBlank @Email @Size(max = 254) String email,
                 @NotBlank @Size(max = 128) String password) {
        Login {
            if (email != null) email = email.strip();
        }
    }

    record Proof(@NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{43}") String token) {}
    record Access(String accessToken, Instant expiresAt) {}
    record Profile(String id, Set<String> roles) {}

    @GetMapping("/auth/csrf")
    Map<String, String> csrf(CsrfToken token) {
        return Map.of("token", token.getToken());
    }

    @PostMapping("/auth/register/driver")
    @ResponseStatus(HttpStatus.CREATED)
    void driver(@Valid @RequestBody Registration form) {
        accounts.register(form, "DRIVER");
    }

    @PostMapping("/auth/register/owner")
    @ResponseStatus(HttpStatus.CREATED)
    void owner(@Valid @RequestBody Registration form) {
        accounts.register(form, "STATION_OWNER");
    }

    @PostMapping("/auth/verify")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void verify(@Valid @RequestBody Proof proof) {
        accounts.verify(proof.token());
    }

    @PostMapping("/auth/resend")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void resend(@Valid @RequestBody Login form) {
        accounts.resend(form);
    }

    @PostMapping("/auth/login")
    Access login(@Valid @RequestBody Login form, HttpServletResponse response) {
        return deliver(sessions.login(accounts.authenticate(form)), response);
    }

    @PostMapping("/auth/refresh")
    Access refresh(@CookieValue(name = REFRESH, required = false) String token, HttpServletResponse response) {
        var grant = sessions.refresh(token);
        if (grant.isEmpty()) {
            cookie(response, "", Duration.ZERO);
            throw new ApiError.Failure(ApiError.UNAUTHENTICATED);
        }
        return deliver(grant.get(), response);
    }

    @PostMapping("/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(@CookieValue(name = REFRESH, required = false) String token, HttpServletResponse response) {
        sessions.logout(token);
        cookie(response, "", Duration.ZERO);
    }

    @GetMapping("/me")
    Profile me(@AuthenticationPrincipal Actor actor) {
        return new Profile(Long.toString(actor.id()), actor.roles());
    }

    private Access deliver(Sessions.Grant grant, HttpServletResponse response) {
        cookie(response, grant.refresh(), Duration.ofDays(7));
        return new Access(grant.accessToken(), grant.expiresAt());
    }

    private void cookie(HttpServletResponse response, String value, Duration lifetime) {
        ResponseCookie cookie = ResponseCookie.from(REFRESH, value).httpOnly(true).secure(true)
                .sameSite("Strict").path("/").maxAge(lifetime).build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }
}
