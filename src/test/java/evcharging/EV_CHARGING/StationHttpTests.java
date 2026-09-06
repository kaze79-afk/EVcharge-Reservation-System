package evcharging.EV_CHARGING;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StationHttpTests {
    private static final String SITE = """
            {"name":"West","address":"Road","locality":"Park","city":"Pune",
             "pinCode":"411001","supportPhone":"+919876543210"}
            """.strip();
    private static final String UNIT = """
            {"physicalCode":"B1","label":"First","connector":"Type 2","supply":"AC",
             "maxKw":7.50,"feePaise":5000,"tariffPaisePerKwh":0,"ticks":[47,0]}
            """.strip();

    private final HttpClient client = HttpClient.newHttpClient();
    private final JsonMapper json = new JsonMapper();
    private final TimeZone original = TimeZone.getDefault();
    private final PostgreSQLContainer postgres = new PostgreSQLContainer(EvChargingApplicationTests.POSTGRES)
            .withDatabaseName("station_test").withPassword(UUID.randomUUID().toString());
    private ConfigurableApplicationContext context;
    private JdbcTemplate db;
    private String base;
    private String owner;

    @BeforeAll
    void start(@TempDir Path directory) {
        postgres.start();
        context = EvChargingApplicationTests.boot(postgres, directory);
        db = context.getBean(JdbcTemplate.class);
        base = "http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port")
                + "/api/owner/stations";
    }

    @AfterAll
    void stop() {
        if (context != null) context.close();
        postgres.close();
        TimeZone.setDefault(original);
    }

    @BeforeEach
    void signIn() {
        owner = token("STATION_OWNER");
    }

    private String token(String role) {
        long id = db.queryForObject("""
                insert into ev_mvp.app_user(email,password_hash,display_name,verified_at)
                values (?, 'fixture', 'Test', now()) returning id
                """, Long.class, UUID.randomUUID() + "@example.test");
        db.update("insert into ev_mvp.user_role values (?,?)", id, role);
        var header = JwsHeader.with(MacAlgorithm.HS256).type("JWT").build();
        var claims = JwtClaimsSet.builder().subject(Long.toString(id)).issuedAt(Instant.now())
                .issuer("evcharge").audience(List.of("evcharge-api")).expiresAt(Instant.now().plusSeconds(300))
                .claim("token_use", "access").build();
        return context.getBean(JwtEncoder.class).encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    private JsonNode call(String token, String method, String path, String body, int expected) throws Exception {
        return send(token, method, path, body, expected, UUID.randomUUID());
    }

    private JsonNode send(String token, String method, String path, String body, int expected, UUID key) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .header("Idempotency-Key", key.toString())
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
        return json.readTree(response.body());
    }

    @Test
    void contactTextRoundTripsAcrossTwoSites() throws Exception {
        for (String phone : List.of("+919876543210", "+91 98765-43210")) {
            String body = SITE.replace("411001", "012345").replace("+919876543210", phone);
            String path = "/" + call(owner, "POST", "", body, 201).get("id").asString();
            var saved = call(owner, "GET", path, "", 200);
            assertThat(saved.get("pinCode").asString()).isEqualTo("012345");
            assertThat(saved.get("supportPhone").asString()).isEqualTo(phone);
        }
    }

    private String site() throws Exception {
        var station = call(owner, "POST", "", SITE, 201);
        assertThat(station.get("state").asString()).isEqualTo("DRAFT");
        assertThat(station.get("zone").asString()).isEqualTo("Asia/Kolkata");
        return "/" + station.get("id").asString();
    }

    @Test
    void stationVersionGuardsEdits() throws Exception {
        String path = site();
        String edit = SITE.replace("West", "East").replace("{", "{\"version\":0,");
        assertThat(call(owner, "PUT", path, edit, 200).get("version").asLong()).isOne();
        assertThat(call(owner, "PUT", path, edit, 409).get("code").asString()).isEqualTo("STALE_VERSION");
        assertThat(call(owner, "GET", path, "", 200).get("name").asString()).isEqualTo("East");
    }

    private String create(String site) throws Exception {
        var unit = call(owner, "POST", site + "/chargers", UNIT, 201);
        assertThat(unit.get("ticks").toString()).isEqualTo("[0,47]");
        assertThat(unit.get("state").asString()).isEqualTo("DRAFT");
        return site + "/chargers/" + unit.get("id").asString();
    }

    private String edit(int version) {
        return UNIT.replace("{", "{\"version\":" + version + ",");
    }

    @Test
    void ownerAndParentMustMatchEvenOnReplay() throws Exception {
        String site = site();
        String path = create(site);
        String other = token("STATION_OWNER");
        call(other, "GET", site, "", 403);
        call(other, "PUT", site, SITE.replace("{", "{\"version\":0,"), 403);
        call(other, "POST", site + "/chargers", UNIT, 403);
        call(other, "GET", path, "", 403);
        call(other, "PUT", path, edit(0), 403);
        String wrongParent = site() + path.substring(site.length());
        call(owner, "GET", wrongParent, "", 403);
        call(owner, "PUT", wrongParent, edit(0), 403);
        call(token("DRIVER"), "POST", "", SITE, 403);

        UUID key = UUID.randomUUID();
        send(owner, "PUT", path, edit(0), 200, key);
        long id = Long.parseLong(site.substring(1));
        long user = db.queryForObject("select owner_id from ev_mvp.station where id=?", Long.class, id);
        db.update("insert into ev_mvp.user_role values (?, 'DRIVER')", user);
        db.update("delete from ev_mvp.user_role where user_id=? and role='STATION_OWNER'", user);
        send(owner, "PUT", path, edit(0), 403, key);
        call(owner, "GET", path, "", 403);
        call(owner, "POST", "", SITE, 403);
    }

    @Test
    void hoursGuardVersionAndReplayReturnsLatest() throws Exception {
        String collection = site() + "/chargers";
        UUID key = UUID.randomUUID();
        var first = send(owner, "POST", collection, UNIT, 201, key);
        String path = collection + "/" + first.get("id").asString();
        var changed = call(owner, "PUT", path, edit(0).replace("47,0", "20"), 200);
        assertThat(changed.get("version").asLong()).isOne();
        assertThat(changed.get("ticks").toString()).isEqualTo("[20]");
        var stale = call(owner, "PUT", path, edit(0).replace("5000", "6000"), 409);
        assertThat(stale.get("code").asString()).isEqualTo("STALE_VERSION");
        assertThat(send(owner, "POST", collection, UNIT.replace("47,0", "0,47"), 200, key)).isEqualTo(changed);
        assertThat(send(owner, "POST", collection, UNIT.replace("5000", "6000"), 409, key)
                .get("code").asString()).isEqualTo("KEY_REUSED");
        assertThat(call(owner, "POST", collection, UNIT.replace("B1", " b1 "), 409)
                .get("code").asString()).isEqualTo("DUPLICATE_CODE");
        call(owner, "POST", collection, UNIT.replace("B1", "B2"), 201);
        create(site());
    }

    @Test
    void invalidUnitsAndTicksNeverCreateCapacity() throws Exception {
        String collection = site() + "/chargers";
        for (String ticks : List.of("-1", "48", "0,0", "1.2", "null")) {
            call(owner, "POST", collection, UNIT.replace("47,0", ticks), 400);
        }
        for (String fee : List.of("0", "-1", "2.5", "9223372036854775808")) {
            call(owner, "POST", collection, UNIT.replace("5000", fee), 400);
        }
        call(owner, "POST", collection, UNIT.replace(":0,", ":-1,"), 400);
        call(owner, "POST", collection, UNIT.replace("7.50", "0"), 400);
        call(owner, "POST", collection, UNIT.replace("7.50", "7.501"), 400);
        call(owner, "POST", collection, UNIT.replace("AC", "OTHER"), 400);
        call(owner, "POST", collection, UNIT.replace("{", "{\"state\":\"ACTIVE\","), 400);
        call(owner, "POST", "", SITE.replace("{", "{\"ownerId\":1,"), 400);
        call(owner, "POST", collection, UNIT, 201);
    }

    @Test
    void liveChangesAreLimitedToPricesAndLabel() throws Exception {
        String site = site();
        String path = create(site);
        long id = Long.parseLong(site.substring(1));
        // Direct fixture states only. No activation endpoint.
        db.update("update ev_mvp.station set state='ACTIVE' where id=?", id);
        db.update("update ev_mvp.charger set state='ACTIVE' where station_id=?", id);
        call(owner, "PUT", site, SITE.replace("{", "{\"version\":0,"), 409);
        call(owner, "PUT", path, edit(0).replace("47,0", "1"), 409);
        call(owner, "PUT", path, edit(0).replace("AC", "DC"), 409);
        call(owner, "PUT", path, edit(0).replace("B1", "B2"), 409);
        var updated = call(owner, "PUT", path, edit(0).replace("First", "New").replace("5000", "6000"), 200);
        assertThat(updated.get("label").asString()).isEqualTo("New");
        assertThat(updated.get("feePaise").asLong()).isEqualTo(6000);
        db.update("update ev_mvp.station set state='RETIRING' where id=?", id);
        call(owner, "PUT", path, edit(1), 409);
        call(owner, "POST", site + "/chargers", UNIT.replace("B1", "B2"), 409);
    }

    @Test
    void failedHoursWriteRollsBackWholeEdit() throws Exception {
        String path = create(site());
        var original = call(owner, "GET", path, "", 200);
        UUID key = UUID.randomUUID();
        String change = edit(0).replace("47,0", "21").replace("5000", "6200");
        db.execute("alter table ev_mvp.charger_hours add constraint fixture_failure check(tick <> 21) not valid");
        try {
            send(owner, "PUT", path, change, 500, key);
        } finally {
            db.execute("alter table ev_mvp.charger_hours drop constraint fixture_failure");
        }
        assertThat(call(owner, "GET", path, "", 200)).isEqualTo(original);
        assertThat(db.queryForObject("select count(*) from ev_mvp.api_request where request_key=?",
                Integer.class, key)).isZero();
        assertThat(send(owner, "PUT", path, change, 200, key).get("version").asLong()).isOne();
    }

    @Test
    void concurrentEditsHaveOneWinner() throws Exception {
        String path = create(site());
        var start = new java.util.concurrent.CyclicBarrier(2);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var attempts = List.of(12, 35).stream().map(tick -> pool.submit(() -> {
                var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + owner).header("Content-Type", "application/json")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .PUT(HttpRequest.BodyPublishers.ofString(edit(0).replace("47,0", tick.toString()))).build();
                start.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return client.send(request, HttpResponse.BodyHandlers.ofString());
            })).toList();
            var a = attempts.getFirst().get(15, java.util.concurrent.TimeUnit.SECONDS);
            var b = attempts.getLast().get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(List.of(a.statusCode(), b.statusCode())).containsExactlyInAnyOrder(200, 409);
            var persisted = call(owner, "GET", path, "", 200);
            assertThat(persisted.get("version").asLong()).isOne();
            assertThat(persisted.get("ticks").toString()).isEqualTo(a.statusCode() == 200 ? "[12]" : "[35]");
        }
    }

    @Test
    void activationRequiresOwnerVersionAndHours() throws Exception {
        String site = site();
        String charger = create(site);
        String activate = "/activate";
        String body = "{\"version\":0}";
        call(owner, "POST", charger + activate, body, 409);
        call(token("STATION_OWNER"), "POST", site + activate, body, 403);
        var station = call(owner, "POST", site + activate, body, 200);
        assertThat(station.get("version").asLong()).isOne();
        assertThat(station.get("state").asString()).isEqualTo("ACTIVE");
        call(token("STATION_OWNER"), "POST", charger + activate, body, 403);
        call(owner, "POST", charger + activate, "{\"version\":1}", 409);
        call(owner, "POST", charger + activate, "{}", 400);
        UUID key = UUID.randomUUID();
        var active = send(owner, "POST", charger + activate, body, 200, key);
        assertThat(active.get("state").asString()).isEqualTo("ACTIVE");
        assertThat(active.get("version").asLong()).isOne();
        assertThat(send(owner, "POST", charger + activate, body, 200, key)).isEqualTo(active);
        assertThat(db.queryForObject("select count(*) from ev_mvp.availability_interval where charger_id=?",
                Integer.class, Long.parseLong(active.get("id").asString()))).isEqualTo(384);
        var empty = call(owner, "POST", site + "/chargers", UNIT.replace("47,0", "").replace("B1", "B2"), 201);
        call(owner, "POST", site + "/chargers/" + empty.get("id").asString() + activate, body, 409);
    }

    @Test
    void invalidContactAndLocationCannotCreate() throws Exception {
        for (var invalid : List.of(SITE.replace("Pune"," "),SITE.replace("411001","0a1001"),
                SITE.replace("+919876543210","12-34"),SITE.replace("{","{\"zone\":\"UTC\","))) {
            call(owner,"POST","",invalid,400);
        }
        call(owner,"POST",site()+"/chargers",UNIT.replace("7.50","-1"),400);
    }
}
