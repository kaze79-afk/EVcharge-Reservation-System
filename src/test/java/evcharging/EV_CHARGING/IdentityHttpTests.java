package evcharging.EV_CHARGING;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.identity.ActorAccess;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IdentityHttpTests {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper json = new JsonMapper();
    private final TimeZone originalZone = TimeZone.getDefault();
    private final PostgreSQLContainer database = new PostgreSQLContainer(EvChargingApplicationTests.POSTGRES)
            .withDatabaseName("identity_test").withPassword(UUID.randomUUID().toString());
    private ConfigurableApplicationContext context;
    private JdbcTemplate db;
    private String base;
    private String csrfCookie;
    private String csrfToken;
    @TempDir static Path inbox;

    @BeforeAll
    void start() throws Exception {
        database.start();
        context = EvChargingApplicationTests.boot(database, inbox);
        db = context.getBean(JdbcTemplate.class);
        base = "http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port") + "/api";
        var response = send(request("/auth/csrf").GET());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Set-Cookie").orElseThrow())
                .contains("HttpOnly", "Secure", "SameSite=Strict", "Path=/");
        csrfCookie = cookie(response, "__Host-csrf");
        csrfToken = json.readTree(response.body()).get("token").asString();
    }

    @AfterAll
    void stop() {
        if (context != null) context.close();
        database.close();
        TimeZone.setDefault(originalZone);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15));
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String cookie(HttpResponse<String> response, String name) {
        return response.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith(name + "=")).findFirst().orElseThrow().split(";", 2)[0];
    }

    private HttpResponse<String> post(String path, String body, String refresh) throws Exception {
        return send(request("/auth/" + path).header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", csrfToken)
                .header("Cookie", refresh == null ? csrfCookie : csrfCookie + "; " + refresh)
                .POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    private String credentials(String email) {
        return json.writeValueAsString(Map.of("email", email, "password", "a long test password"));
    }

    private HttpResponse<String> register(String email, String role) throws Exception {
        String body = json.writeValueAsString(Map.of("email", email, "password", "a long test password",
                "displayName", "Test"));
        return post("register/" + role, body, null);
    }

    @Test
    void authenticationDatabaseFailureUsesSafeCorrelatedError() throws Exception {
        String token = access(signedIn("db-error@example.test", "driver"));
        // Simulate an unavailable role lookup only in this suite's disposable database.
        db.execute("alter table ev_mvp.user_role rename to unavailable_role");
        try {
            var response = me(token);
            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.body()).doesNotContain("user_role", "SQL", token);
            var error = json.readTree(response.body());
            assertThat(error.get("code").asString()).isEqualTo("INTERNAL_ERROR");
            assertThat(response.headers().firstValue("X-Correlation-ID"))
                    .contains(error.get("correlationId").asString());
        } finally {
            db.execute("alter table ev_mvp.unavailable_role rename to user_role");
        }
    }

    @Test
    void normalizedDuplicate() throws Exception {
        assertThat(register("  Alice@example.test  ", "driver").statusCode()).isEqualTo(201);
        assertThat(register("alice@EXAMPLE.test", "owner").statusCode()).isEqualTo(409);
        assertThat(db.queryForObject("select count(*) from ev_mvp.app_user where email='alice@example.test'",
                Integer.class)).isOne();
    }

    private String readProof(String email) throws Exception {
        try (var messages = Files.list(inbox)) {
            for (Path file : messages.toList()) {
                var lines = Files.readAllLines(file);
                if (lines.getFirst().equals(email)) {
                    Files.delete(file);
                    return lines.getLast();
                }
            }
        }
        throw new AssertionError("Verification email missing");
    }

    private int verify(String token) throws Exception {
        return post("verify", json.writeValueAsString(Map.of("token", token)), null).statusCode();
    }

    private HttpResponse<String> login(String email) throws Exception {
        return post("login", credentials(email), null);
    }

    private HttpResponse<String> signedIn(String email, String role) throws Exception {
        var registration = register(email, role);
        assertThat(registration.statusCode()).isEqualTo(201);
        assertThat(registration.body()).isEmpty();
        assertThat(verify(readProof(email))).isEqualTo(204);
        var login = login(email);
        assertThat(login.statusCode()).isEqualTo(200);
        return login;
    }

    private String access(HttpResponse<String> login) {
        return json.readTree(login.body()).get("accessToken").asString();
    }

    private HttpResponse<String> me(String bearer) throws Exception {
        return send(request("/me").header("Authorization", "Bearer " + bearer).GET());
    }

    @Test
    void proofExpiryReplayAndResend() throws Exception {
        String email = "proof@example.test";
        assertThat(register(" PROOF@example.test ", "owner").statusCode()).isEqualTo(201);
        assertThat(login(email).statusCode()).isEqualTo(401);
        String old = readProof(email);
        assertThat(db.update("""
                update ev_mvp.email_verification set expires_at=clock_timestamp()-interval '1 second'
                where user_id=(select id from ev_mvp.app_user where email=?) and token_hash<>?
                """, email, old)).isOne();
        assertThat(verify(old)).isEqualTo(400);
        assertThat(post("resend", credentials(" Proof@example.test "), null).statusCode()).isEqualTo(204);
        String proof = readProof(email);
        assertThat(verify(proof)).isEqualTo(204);
        assertThat(verify(proof)).isEqualTo(400);
        assertThat(login(email).statusCode()).isEqualTo(200);
    }

    @Test
    void roleAndAccountChangesApplyToExistingTokens() throws Exception {
        String email = "owner@example.test";
        var login = signedIn(email, "owner");
        String bearer = access(login);
        var profile = me(bearer);
        assertThat(profile.statusCode()).isEqualTo(200);
        assertThat(json.readTree(profile.body()).get("roles").get(0).asString()).isEqualTo("STATION_OWNER");
        long id = Long.parseLong(json.readTree(profile.body()).get("id").asString());
        var actor = new Actor(id, Set.of("STATION_OWNER"));
        actor.requireOwner("STATION_OWNER", id);
        assertThrows(AccessDeniedException.class, () -> actor.requireOwner("STATION_OWNER", id + 1));
        var tx = context.getBean(TransactionTemplate.class);
        var access = context.getBean(ActorAccess.class);
        tx.executeWithoutResult(status -> access.lockRole(actor, "STATION_OWNER"));
        db.update("insert into ev_mvp.user_role values (?, 'DRIVER')", id);
        db.update("delete from ev_mvp.user_role where user_id=? and role='STATION_OWNER'", id);
        assertThrows(AccessDeniedException.class, () ->
                tx.executeWithoutResult(status -> access.lockRole(actor, "STATION_OWNER")));
        assertThat(me(bearer).body()).contains("DRIVER").doesNotContain("STATION_OWNER");
        assertThat(send(request("/private").header("Authorization", "Bearer " + bearer).GET())
                .statusCode()).isEqualTo(403);
        db.update("delete from ev_mvp.user_role where user_id=?", id);
        assertThat(me(bearer).statusCode()).isEqualTo(401);
        db.update("insert into ev_mvp.user_role values (?, 'DRIVER')", id);
        db.update("update ev_mvp.app_user set disabled_at=clock_timestamp() where id=?", id);
        assertThat(me(bearer).statusCode()).isEqualTo(401);
        assertThat(login(email).statusCode()).isEqualTo(401);
        assertThat(post("refresh", "", cookie(login, "__Host-refresh")).statusCode()).isEqualTo(401);
    }

    @Test
    void rejectsRoleInjectionAndInvalidCredentials() throws Exception {
        var input = Map.of("email", "bad@example.test", "password", "a long test password",
                "displayName", "Test", "roles", List.of("ADMIN"));
        var invalid = post("register/driver", json.writeValueAsString(input), null);
        assertThat(invalid.statusCode()).isEqualTo(400);
        assertThat(invalid.body()).contains("INVALID_REQUEST", "correlationId").doesNotContain("password", "ADMIN");
        assertThat(invalid.headers().firstValue("X-Correlation-ID"))
                .contains(json.readTree(invalid.body()).get("correlationId").asString());
        var denied = send(request("/me").header("X-Correlation-ID", "untrusted").GET());
        assertThat(denied.statusCode()).isEqualTo(401);
        var correlation = UUID.fromString(denied.headers().firstValue("X-Correlation-ID").orElseThrow());
        assertThat(json.readTree(denied.body()).get("correlationId").asString()).isEqualTo(correlation.toString());
        assertThat(post("register/owner", "{}", null).statusCode()).isEqualTo(400);
        assertThat(register("admin@example.test", "admin").statusCode()).isIn(401, 403);
        assertThat(send(request("/me").GET()).statusCode()).isEqualTo(401);
        String email = "driver@example.test";
        var login = signedIn(email, "driver");
        assertThat(me(access(login)).body()).contains("DRIVER").doesNotContain("ADMIN", "STATION_OWNER");
        assertThat(post("login", credentials(email).replace("long", "wrong"), null).statusCode()).isEqualTo(401);
        assertThat(db.queryForObject("select password_hash <> ? from ev_mvp.app_user where email=?",
                Boolean.class, "a long test password", email)).isTrue();
    }

    @Test
    void rejectsWrongTokenTypeAndClaims() throws Exception {
        var login = signedIn("token@example.test", "driver");
        String id = json.readTree(me(access(login)).body()).get("id").asString();
        assertThat(me(cookie(login, "__Host-refresh").split("=")[1]).statusCode()).isEqualTo(401);
        var encoder = context.getBean(JwtEncoder.class);
        var header = JwsHeader.with(MacAlgorithm.HS256).type("JWT").build();
        for (String invalid : List.of("issuer", "audience", "expired", "refresh", "signature")) {
            var claims = JwtClaimsSet.builder().subject(id).issuedAt(Instant.now().minusSeconds(120))
                    .issuer(invalid.equals("issuer") ? "other" : "evcharge")
                    .audience(List.of(invalid.equals("audience") ? "other" : "evcharge-api"))
                    .expiresAt(Instant.now().plusSeconds(invalid.equals("expired") ? -1 : 60))
                    .claim("token_use", invalid.equals("refresh") ? "refresh" : "access").build();
            String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
            if (invalid.equals("signature")) {
                int start = token.lastIndexOf('.') + 1;
                token = token.substring(0, start) + (token.charAt(start) == 'A' ? 'B' : 'A') + token.substring(start + 1);
            }
            assertThat(me(token).statusCode()).as(invalid).isEqualTo(401);
        }
    }

    @Test
    void cookieCsrfRotationAndLogout() throws Exception {
        String email = "cookie@example.test";
        var login = signedIn(email, "driver");
        String refresh = cookie(login, "__Host-refresh");
        assertThat(login.headers().allValues("Set-Cookie")).anySatisfy(value ->
                assertThat(value).startsWith("__Host-refresh=").contains("Path=/", "HttpOnly", "Secure", "SameSite=Strict")
                        .doesNotContain("Domain="));
        assertThat(login.body().contains(refresh.split("=")[1])).isFalse();
        for (String path : List.of("refresh", "logout", "login")) {
            var denied = send(request("/auth/" + path).header("Cookie", csrfCookie + "; " + refresh)
                    .POST(HttpRequest.BodyPublishers.noBody()));
            assertThat(denied.statusCode()).isEqualTo(403);
            assertThat(denied.body()).contains("CSRF");
        }
        var forged = send(request("/auth/refresh").header("Cookie", csrfCookie + "; " + refresh)
                .header("X-XSRF-TOKEN", "invalid").POST(HttpRequest.BodyPublishers.noBody()));
        assertThat(forged.statusCode()).isEqualTo(403);
        var next = post("refresh", "", refresh);
        assertThat(next.statusCode()).isEqualTo(200);
        String rotated = cookie(next, "__Host-refresh");
        assertThat(rotated.equals(refresh)).isFalse();
        var logout = post("logout", "", rotated);
        assertThat(logout.statusCode()).isEqualTo(204);
        assertThat(logout.headers().firstValue("Set-Cookie").orElseThrow()).contains("Max-Age=0");
        assertThat(post("refresh", "", rotated).statusCode()).isEqualTo(401);
    }

    @Test
    void expiredRefreshAndAncestorReplay() throws Exception {
        String email = "ancestor@example.test";
        String expired = cookie(signedIn(email, "driver"), "__Host-refresh");
        assertThat(db.update("""
                update ev_mvp.refresh_session set expires_at=clock_timestamp()-interval '1 second'
                where user_id=(select id from ev_mvp.app_user where email=?) and token_hash<>?
                """, email, expired.split("=")[1])).isOne();
        assertThat(post("refresh", "", expired).statusCode()).isEqualTo(401);
        String first = cookie(login(email), "__Host-refresh");
        String second = cookie(post("refresh", "", first), "__Host-refresh");
        String third = cookie(post("refresh", "", second), "__Host-refresh");
        assertThat(post("refresh", "", first).statusCode()).isEqualTo(401);
        assertThat(post("refresh", "", third).statusCode()).isEqualTo(401);
    }

    @Test
    void concurrentRefreshCommitsReplayRevocation() throws Exception {
        String email = "race@example.test";
        String first = cookie(signedIn(email, "driver"), "__Host-refresh");
        String independent = cookie(login(email), "__Host-refresh");
        var start = new CyclicBarrier(2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            Callable<HttpResponse<String>> race = () -> {
                start.await(5, TimeUnit.SECONDS);
                return post("refresh", "", first);
            };
            var left = workers.submit(race);
            var right = workers.submit(race);
            var results = List.of(left.get(20, TimeUnit.SECONDS), right.get(20, TimeUnit.SECONDS));
            assertThat(results.stream().map(HttpResponse::statusCode).toList()).containsExactlyInAnyOrder(200, 401);
            var winner = results.stream().filter(r -> r.statusCode() == 200).findFirst().orElseThrow();
            assertThat(db.queryForObject("""
                    select count(*) from ev_mvp.refresh_session old
                    join ev_mvp.refresh_session successor on successor.id=old.replaced_by
                    join ev_mvp.app_user u on u.id=old.user_id
                    where u.email=? and old.family_id=successor.family_id and old.revoked_at is not null
                    and successor.revoked_at is not null
                    """, Integer.class, email)).isOne();
            assertThat(post("refresh", "", cookie(winner, "__Host-refresh")).statusCode()).isEqualTo(401);
            assertThat(post("refresh", "", independent).statusCode()).isEqualTo(200);
        }
    }

    private List<Integer> simultaneous(Callable<Integer> first, Callable<Integer> second) throws Exception {
        var gate = new CyclicBarrier(2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var left = workers.submit(() -> { gate.await(5,TimeUnit.SECONDS); return first.call(); });
            var right = workers.submit(() -> { gate.await(5,TimeUnit.SECONDS); return second.call(); });
            return List.of(left.get(20,TimeUnit.SECONDS),right.get(20,TimeUnit.SECONDS));
        }
    }

    @Test
    void concurrentRegistrationAndProofConsumption() throws Exception {
        String email = "same@example.test";
        assertThat(simultaneous(() -> register(email,"driver").statusCode(),
                () -> register(" SAME@example.test ","owner").statusCode())).containsExactlyInAnyOrder(201,409);
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.app_user u join ev_mvp.user_role r on u.id=r.user_id where email=?
                """, Integer.class,email)).isOne();
        String proof = readProof(email);
        assertThat(verify("x".repeat(43))).isEqualTo(400);
        assertThat(simultaneous(() -> verify(proof), () -> verify(proof))).containsExactlyInAnyOrder(204,400);
        assertThat(verify(proof)).isEqualTo(400);
    }

    @Test
    void invalidRegistrationAndAccountIsolation() throws Exception {
        for (String input : List.of(credentials("bad"),credentials("invalid@example.test").replace("a long test password","short"),
                credentials("invalid@example.test").replace("a long test password","a".repeat(129)))) {
            var response = post("register/owner",input.replace("{","{\"displayName\":\"Test\","),null);
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(response.body()).doesNotContain("password","short");
        }
        assertThat(login("invalid@example.test").statusCode()).isEqualTo(401);
        for (String role : List.of("owner","driver")) {
            var response = signedIn("salt-"+role+"@example.test",role);
            var profile = me(access(response));
            assertThat(profile.statusCode()).isEqualTo(200);
            assertThat(profile.body()).contains(role.equals("driver") ? "DRIVER" : "STATION_OWNER")
                    .doesNotContain("password", "refresh", "proof");
            assertThat(post("logout","",cookie(response,"__Host-refresh")).statusCode()).isEqualTo(204);
            assertThat(me(access(response)).statusCode()).isEqualTo(200);
        }
        assertThat(db.queryForObject("select count(distinct password_hash) from ev_mvp.app_user where email like 'salt-%'",
                Integer.class)).isEqualTo(2);
        var preflight = send(request("/auth/refresh").header("Origin","https://foreign.invalid")
                .header("Access-Control-Request-Method","POST").method("OPTIONS",HttpRequest.BodyPublishers.noBody()));
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
    }
}
