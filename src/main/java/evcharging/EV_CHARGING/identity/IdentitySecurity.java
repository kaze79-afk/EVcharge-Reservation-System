package evcharging.EV_CHARGING.identity;

import evcharging.EV_CHARGING.request.ApiError;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfException;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
class IdentitySecurity {
    static final String ISSUER = "evcharge";
    static final String AUDIENCE = "evcharge-api";

    @Bean
    PasswordEncoder passwords() {
        return new Pbkdf2PasswordEncoder("", 16, 600_000,
                Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256);
    }

    @Bean
    SecretKeySpec signingKey(Environment environment) {
        String configured = environment.getProperty("evcharge.jwt-key");
        byte[] bytes;
        if (configured == null && environment.matchesProfiles("local", "test")) {
            bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
        } else {
            if (configured == null) throw new IllegalStateException("Missing EVCHARGE_JWT_KEY");
            bytes = Base64.getDecoder().decode(configured);
            if (bytes.length < 32) throw new IllegalStateException("JWT key requires at least 32 bytes");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Bean
    JwtEncoder encoder(SecretKeySpec key) {
        return NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
    }

    @Bean
    JwtDecoder decoder(SecretKeySpec key) {
        var decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        OAuth2TokenValidator<Jwt> accessOnly = jwt -> {
            if ("JWT".equals(jwt.getHeaders().get("typ")) && "access".equals(jwt.getClaim("token_use"))
                    && jwt.getAudience() != null && jwt.getAudience().contains(AUDIENCE)
                    && jwt.getExpiresAt() != null && jwt.getExpiresAt().isAfter(Instant.now())
                    && jwt.getSubject() != null && validSubject(jwt.getSubject())) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
        };
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(ISSUER), accessOnly));
        return decoder;
    }

    private boolean validSubject(String subject) {
        try {
            return Long.parseLong(subject) > 0;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private HttpSecurity defaults(HttpSecurity http, JsonMapper json) throws Exception {
        return http.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((req, res, ex) -> ApiError.UNAUTHENTICATED.write(req, res, json))
                        .accessDeniedHandler((req, res, ex) -> {
                            var error = ex instanceof CsrfException ? ApiError.CSRF : ApiError.FORBIDDEN;
                            error.write(req, res, json);
                        }));
    }

    @Bean
    @Order(1)
    SecurityFilterChain browser(HttpSecurity http, JsonMapper json) throws Exception {
        var csrf = new CookieCsrfTokenRepository();
        csrf.setCookieName("__Host-csrf");
        csrf.setCookieCustomizer(cookie -> cookie.path("/").httpOnly(true).secure(true).sameSite("Strict"));
        return defaults(http, json).securityMatcher("/api/auth/**")
                .csrf(config -> config.csrfTokenRepository(csrf))
                .authorizeHttpRequests(routes -> routes
                        .requestMatchers(HttpMethod.GET, "/api/auth/csrf").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/register/driver", "/api/auth/register/owner",
                                "/api/auth/verify", "/api/auth/resend", "/api/auth/login",
                                "/api/auth/refresh", "/api/auth/logout").permitAll()
                        .anyRequest().denyAll())
                .build();
    }

    @Bean
    SecurityFilterChain api(HttpSecurity http, JsonMapper json, ActorAccess access) throws Exception {
        return defaults(http, json).csrf(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(routes -> routes.requestMatchers(HttpMethod.GET, "/api/me")
                        .authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/checkouts", "/api/checkouts/*/withdraw",
                                "/api/checkouts/*/pay", "/api/orders/*/cancel-remaining")
                        .hasRole("DRIVER")
                        .requestMatchers(HttpMethod.GET, "/api/orders", "/api/orders/*").hasRole("DRIVER")
                        .requestMatchers(HttpMethod.GET, "/api/checkouts/*").hasRole("DRIVER")
                        .requestMatchers(HttpMethod.GET, "/api/stations", "/api/stations/*",
                                "/api/stations/*/chargers/*/intervals",
                                "/api/stations/*/chargers/*/intervals/*").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/owner/stations",
                                "/api/owner/stations/*/changes/preview", "/api/owner/stations/*/changes",
                                "/api/owner/stations/*/restrictions/*/lift",
                                "/api/owner/stations/*/activate", "/api/owner/stations/*/chargers/*/activate",
                                "/api/owner/stations/*/chargers").hasRole("STATION_OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/owner/stations/*",
                                "/api/owner/stations/*/service", "/api/owner/stations/*/report",
                                "/api/owner/stations/*/chargers/*").hasRole("STATION_OWNER")
                        .requestMatchers(HttpMethod.PUT, "/api/owner/stations/*",
                                "/api/owner/stations/*/chargers/*").hasRole("STATION_OWNER")
                        .anyRequest().denyAll())
                .oauth2ResourceServer(resource -> resource
                        .authenticationEntryPoint((req, res, ex) -> ApiError.UNAUTHENTICATED.write(req, res, json))
                        .jwt(config -> config.jwtAuthenticationConverter(jwt -> {
                            Actor actor = access.current(Long.parseLong(jwt.getSubject()));
                            var authorities = actor.roles().stream()
                                    .map(role -> new SimpleGrantedAuthority("ROLE_" + role)).toList();
                            return UsernamePasswordAuthenticationToken.authenticated(actor, null, authorities);
                        })))
                .build();
    }
}
