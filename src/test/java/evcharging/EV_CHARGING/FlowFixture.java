package evcharging.EV_CHARGING;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class FlowFixture {
    private final TimeZone previous = TimeZone.getDefault();
    final PostgreSQLContainer postgres = new PostgreSQLContainer(EvChargingApplicationTests.POSTGRES)
            .withDatabaseName("flow_test").withPassword(UUID.randomUUID().toString());
    private final String key = Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));
    private final String mockKey = Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));
    final HttpClient client = HttpClient.newHttpClient();
    final JsonMapper json = new JsonMapper();
    ConfigurableApplicationContext context;
    JdbcTemplate db;
    private Path mail;
    String base, owner, driver, other;
    long station, charger;
    LocalDate day;
    List<String> slots;

    @BeforeAll
    void start(@TempDir Path inbox) throws Exception {
        mail = inbox;
        postgres.start();
        boot();
        owner = account("owner");
        driver = account("driver");
        other = account("driver");
        db.execute("create table public.flow_clock(t timestamptz)");
        db.execute("""
                create function ev_mvp.clock_timestamp() returns timestamptz language sql volatile as
                $$ select coalesce((select t from public.flow_clock), pg_catalog.clock_timestamp()) $$
                """);
    }

    void boot() {
        boot("CAPTURE");
    }

    void boot(String mode) {
        if (context != null) context.close();
        context = EvChargingApplicationTests.boot(postgres, mail, "-", "-", "--evcharge.jwt-key=" + key,
                "--evcharge.mock.key=" + mockKey, "--evcharge.mock.mode=" + mode);
        db = context.getBean(JdbcTemplate.class);
        base = "http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port") + "/api";
    }

    @AfterAll
    void stop() {
        if (context != null) context.close();
        postgres.close();
        TimeZone.setDefault(previous);
    }

    private String account(String role) throws Exception {
        String email = UUID.randomUUID() + "@example.test";
        var csrf = send(null, "/auth/csrf", "GET", null, null);
        String cookie = csrf.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
        String token = json.readTree(csrf.body()).get("token").asString();
        var credentials = Map.of("email", email, "password", UUID.randomUUID().toString());
        var signup = new HashMap<>(credentials);
        signup.put("displayName", "Fixture");
        auth("register/" + role, signup, token, cookie, 201);
        try (var messages = Files.list(mail)) {
            var file = messages.findFirst().orElseThrow();
            var lines = Files.readAllLines(file);
            assertThat(lines.getFirst()).isEqualTo(email);
            auth("verify", Map.of("token", lines.getLast()), token, cookie, 204);
            Files.delete(file);
        }
        return json.readTree(auth("login", credentials, token, cookie, 200)).get("accessToken").asString();
    }

    private String auth(String path, Object body, String token, String cookie, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + "/auth/" + path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type","application/json").header("X-XSRF-TOKEN", token).header("Cookie", cookie)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(status);
        return response.body();
    }

    HttpResponse<String> send(String actor, String path, String method, UUID key, Object body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30));
        if (actor != null) request.header("Authorization", "Bearer " + actor);
        if (key != null) request.header("Idempotency-Key", key.toString());
        if (body != null) request.header("Content-Type", "application/json");
        String data = body instanceof String text ? text : json.writeValueAsString(body);
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(data));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    JsonNode api(String actor, String path, Object body, int status) throws Exception {
        var response = send(actor, path, body == null ? "GET" : "POST", UUID.randomUUID(), body);
        assertThat(response.statusCode()).as(path + " " + response.body()).isEqualTo(status);
        return json.readTree(response.body());
    }

    String site() {
        return "/owner/stations/" + station;
    }

    @BeforeEach
    void prepare() throws Exception {
        db.update("delete from public.flow_clock");
        day = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(1);
        String name = UUID.randomUUID().toString();
        station = Long.parseLong(api(owner, "/owner/stations", Map.of("name", name, "address", "Road",
                "locality", "Park", "city", "Pune", "pinCode", "411001", "supportPhone", "+919876543210"),
                201).get("id").asString());
        charger = Long.parseLong(api(owner, site() + "/chargers", Map.of("physicalCode", "B1", "label", "One",
                "connector", "CCS2", "supply", "DC", "maxKw", 60, "feePaise", 5000, "tariffPaisePerKwh", 1800,
                "ticks", List.of(24,25,26)), 201).get("id").asString());
        api(owner, site() + "/activate", Map.of("version", 0), 200);
        api(owner, site() + "/chargers/" + charger + "/activate", Map.of("version", 0), 200);
        var search = api(null, "/stations?q=" + name + "&mode=FULL&from=" + day + "T12:00&durationMinutes=90", null, 200);
        assertThat(search.at("/matches/0/charger/chargerId").asString()).isEqualTo(Long.toString(charger));
        var grid = grid();
        slots = List.of(24,25,26).stream().map(i -> grid.get(i).get("intervalId").asString()).toList();
    }

    JsonNode grid() throws Exception {
        return api(null, "/stations/" + station + "/chargers/" + charger + "/intervals?date=" + day, null, 200)
                .get("intervals");
    }

    Map<String,Object> selection(List<String> ids) {
        return Map.of("chargerId", Long.toString(charger), "intervalIds", ids, "acceptedChargerVersion", 1);
    }

    String hold(String actor, List<String> ids) throws Exception {
        return "/checkouts/" + api(actor, "/checkouts", selection(ids), 201).get("reservationId").asString();
    }

    JsonNode report() throws Exception {
        return api(owner, site() + "/report?from=" + day.minusDays(2) + "&until=" + day.plusDays(2), null, 200);
    }

    void change(Object change) throws Exception {
        var preview = api(owner, site() + "/changes/preview", change, 200);
        api(owner, site() + "/changes", Map.of("change", change, "previewToken",
                preview.get("previewToken").asString(), "emergency", false), 200);
    }
}
