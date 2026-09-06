package evcharging.EV_CHARGING;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.*;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.refund.RefundWorker;
import evcharging.EV_CHARGING.request.CommandInput;
import evcharging.EV_CHARGING.request.ReplaySafeCommands;
import evcharging.EV_CHARGING.request.RequestIds;
import evcharging.EV_CHARGING.reservation.CheckoutExpiry;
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
class CheckoutHttpTests {
    private final HttpClient client = HttpClient.newHttpClient();
    private final JsonMapper json = new JsonMapper();
    private final TimeZone original = TimeZone.getDefault();
    private final PostgreSQLContainer postgres = new PostgreSQLContainer(EvChargingApplicationTests.POSTGRES)
            .withDatabaseName("checkout_test").withPassword(UUID.randomUUID().toString());
    private ConfigurableApplicationContext context;
    private JdbcTemplate db;
    private String base;
    private long station;
    private long charger;
    private List<Long> slots;
    private User driver;

    private record User(long id, String token) {}

    @BeforeAll
    void start(@TempDir Path inbox) {
        postgres.start();
        context = EvChargingApplicationTests.boot(postgres, inbox, "-", "-");
        db = context.getBean(JdbcTemplate.class);
        base = "http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port")
                + "/api";
        station = db.queryForObject("""
                insert into ev_mvp.station(owner_id,name,address,locality,city,pin_code,support_phone,state)
                values (?,'Test','Road','Park','Pune','411001','1234567890','ACTIVE') returning id
                """, Long.class, user("STATION_OWNER").id());
    }

    @AfterAll
    void stop() {
        if (context != null) context.close();
        postgres.close();
        TimeZone.setDefault(original);
    }

    @BeforeEach
    void setup() {
        driver = user("DRIVER");
        charger = db.queryForObject("""
                insert into ev_mvp.charger(station_id,physical_code,label,connector,supply,max_kw,fee_paise,
                                           tariff_paise_per_kwh,state,version)
                values (?,?,'First','CCS2','DC',60,5000,1800,'ACTIVE',4) returning id
                """, Long.class, station, UUID.randomUUID().toString());
        db.update("insert into ev_mvp.charger_hours select ?,tick from ev_mvp.slot_template", charger);
        db.queryForObject("select ev_mvp.fill_calendar(?)", Integer.class, charger);
        slots = db.queryForList("""
                select id from ev_mvp.availability_interval where charger_id=?
                order by starts_at limit 48 offset 96
                """, Long.class, charger);
    }

    private User user(String role) {
        long id = db.queryForObject("""
                insert into ev_mvp.app_user(email,password_hash,display_name,verified_at)
                values (?, 'fixture', 'Test', now()) returning id
                """, Long.class, UUID.randomUUID() + "@example.test");
        db.update("insert into ev_mvp.user_role values (?,?)", id, role);
        var header = JwsHeader.with(MacAlgorithm.HS256).type("JWT").build();
        var claims = JwtClaimsSet.builder().subject(Long.toString(id)).issuedAt(Instant.now())
                .issuer("evcharge").audience(List.of("evcharge-api")).expiresAt(Instant.now().plusSeconds(300))
                .claim("token_use", "access").build();
        String jwt = context.getBean(JwtEncoder.class).encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new User(id, jwt);
    }

    private String body(List<Long> ids) {
        return json.writeValueAsString(Map.of("chargerId", Long.toString(charger), "acceptedChargerVersion", 4,
                "intervalIds", ids.stream().map(Object::toString).toList()));
    }

    private HttpResponse<String> request(User actor, String path, UUID key, String body) throws Exception {
        return api(actor, "/checkouts" + path, key, body);
    }

    private HttpResponse<String> api(User actor, String path, UUID key, String body) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + actor.token());
        if (key != null) builder.header("Idempotency-Key", key.toString());
        if (body != null) builder.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode expect(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return json.readTree(response.body());
    }

    @Test
    void lostResponseRecoversOriginalQuoteAndSchedule() throws Exception {
        UUID key = UUID.randomUUID();
        var selection = slots.subList(0, 3);
        var hold = expect(request(driver, "", key, body(selection.reversed())), 201);
        assertThat(hold.get("state").asString()).isEqualTo("ON_HOLD");
        assertThat(hold.get("totalPaise").asLong()).isEqualTo(15000);
        assertThat(hold.get("items").size()).isEqualTo(3);
        assertThat(hold.get("items").get(0).get("intervalId").asString()).isEqualTo(selection.getFirst().toString());
        assertThat(Instant.parse(hold.get("expiresAt").asString()))
                .isEqualTo(Instant.parse(hold.get("heldAt").asString()).plusSeconds(300));
        db.update("update ev_mvp.charger set fee_paise=6000,tariff_paise_per_kwh=1900,version=5 where id=?", charger);
        var replay = expect(request(driver, "", key, body(selection)), 200);
        assertThat(replay.get("reservationId")).isEqualTo(hold.get("reservationId"));
        assertThat(replay.get("items")).isEqualTo(hold.get("items"));
        assertThat(replay.get("tariffPaisePerKwh").asLong()).isEqualTo(1800);
        assertThat(replay.get("acceptedChargerVersion").asLong()).isEqualTo(4);
        assertThat(replay.get("expiresAt")).isEqualTo(hold.get("expiresAt"));
        assertThat(expect(request(driver, "", key, body(selection.subList(0, 2))), 409)
                .get("code").asString()).isEqualTo("KEY_REUSED");
    }

    private HttpResponse<String> hold(User actor, List<Long> ids) throws Exception {
        return request(actor, "", UUID.randomUUID(), body(ids));
    }

    private List<HttpResponse<String>> race(List<User> users, List<List<Long>> groups) throws Exception {
        var barrier = new CyclicBarrier(users.size());
        try (var pool = Executors.newFixedThreadPool(users.size())) {
            var calls = new java.util.ArrayList<Future<HttpResponse<String>>>();
            for (int i = 0; i < users.size(); i++) {
                User actor = users.get(i);
                var group = groups.get(i);
                calls.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return hold(actor, group);
                }));
            }
            var responses = new java.util.ArrayList<HttpResponse<String>>();
            for (var call : calls) responses.add(call.get(30, TimeUnit.SECONDS));
            return responses;
        }
    }

    private int count(String table) {
        return db.queryForObject("select count(*) from ev_mvp." + table + " where charger_id=?", Integer.class, charger);
    }

    @Test
    void fiftyDriversOneWinner() throws Exception {
        singleWinner(50);
    }

    @Test
    void twentyFourEligibleDriversOneClaim() throws Exception {
        singleWinner(24);
    }

    private void singleWinner(int size) throws Exception {
        var users = java.util.stream.IntStream.range(0, size).mapToObj(i -> user("DRIVER")).toList();
        var results = race(users, java.util.Collections.nCopies(size, List.of(slots.getFirst())));
        assertThat(results).filteredOn(r -> r.statusCode() == 201).hasSize(1);
        assertThat(results).filteredOn(r -> r.statusCode() == 409).hasSize(size - 1)
                .allSatisfy(r -> assertThat(json.readTree(r.body()).get("code").asString()).isEqualTo("GROUP_UNAVAILABLE"));
        assertThat(count("reservation")).isOne();
        assertThat(count("reservation_item")).isOne();
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.reservation_item i
                join ev_mvp.reservation r on r.id=i.reservation_id
                join ev_mvp.api_request a on a.result_id=r.id and a.actor_id=r.driver_id
                where i.interval_id=? and i.state='ON_HOLD' and r.state='ON_HOLD' and a.operation='HOLD_SLOTS'
                """, Integer.class, slots.getFirst())).isOne();
    }

    @Test
    void overlappingReversedGroupsNeverSplit() throws Exception {
        var users = List.of(driver, user("DRIVER"));
        var groups = List.of(slots.subList(5, 7).reversed(), slots.subList(6, 8).reversed());
        var results = race(users, groups);
        assertThat(results).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(201, 409);
        int winner = results.getFirst().statusCode() == 201 ? 0 : 1;
        assertThat(count("reservation")).isOne();
        assertThat(count("reservation_item")).isEqualTo(2);
        assertThat(db.queryForList("""
                select i.interval_id from ev_mvp.reservation_item i join ev_mvp.reservation r on r.id=i.reservation_id
                where r.charger_id=? and r.driver_id=? and i.state='ON_HOLD'
                """, Long.class, charger, users.get(winner).id())).containsExactlyInAnyOrderElementsOf(groups.get(winner));
        assertThat(db.queryForObject("select count(*) from ev_mvp.api_request where actor_id=?",
                Integer.class, users.get(1 - winner).id())).isZero();
    }

    @Test
    void disjointIntervalSucceedsWhileAnotherIsBlocked() throws Exception {
        var other = user("DRIVER");
        try (var pool = Executors.newSingleThreadExecutor();
             var connection = context.getBean(javax.sql.DataSource.class).getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement(
                    "select pg_backend_pid() from ev_mvp.availability_interval where id=? for update")) {
                lock.setLong(1, slots.getFirst());
                var result = lock.executeQuery();
                assertThat(result.next()).isTrue();
                int blocker = result.getInt(1);
                var waiting = pool.submit(() -> hold(driver, slots.subList(0, 1)));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                boolean blocked;
                do {
                    blocked = db.queryForObject("""
                            select exists(select from pg_stat_activity where datname=current_database()
                                and ? = any(pg_blocking_pids(pid)))
                            """, Boolean.class, blocker);
                } while (!blocked && System.nanoTime() < deadline);
                assertThat(blocked).isTrue();
                expect(hold(other, slots.subList(1, 2)), 201);
                assertThat(waiting.isDone()).isFalse();
                connection.rollback();
                expect(waiting.get(10, TimeUnit.SECONDS), 201);
            } finally {
                connection.rollback();
            }
        }
        assertThat(count("reservation")).isEqualTo(2);
    }

    @Test
    void quoteChangeRequiresExplicitAcceptance() throws Exception {
        db.update("update ev_mvp.charger set version=5,fee_paise=6200 where id=?", charger);
        var group = slots.subList(0, 2);
        var error = expect(hold(driver, group), 409);
        assertThat(error.get("code").asString()).isEqualTo("QUOTE_CHANGED");
        assertThat(error.get("recovery").get("feePaise").asLong()).isEqualTo(6200);
        assertThat(error.get("recovery").get("chargerVersion").asLong()).isEqualTo(5);
        assertThat(count("reservation")).isZero();
        String accepted = body(group).replace("\"acceptedChargerVersion\":4", "\"acceptedChargerVersion\":5");
        var updated = expect(request(driver, "", UUID.randomUUID(), accepted), 201);
        assertThat(updated.get("totalPaise").asLong()).isEqualTo(12400);
    }

    @Test
    void rejectsInvalidOrHiddenGroupsAndOverflow() throws Exception {
        var group = slots.subList(0, 2);
        expect(request(driver, "", null, body(group)), 400);
        expect(hold(driver, List.of()), 400);
        expect(hold(driver, List.of(slots.getFirst(), slots.getFirst())), 400);
        expect(request(driver, "", UUID.randomUUID(), body(group).replace("{", "{\"totalPaise\":1,")), 400);
        expect(request(driver, "", UUID.randomUUID(), body(group)
                .replace("\"acceptedChargerVersion\":4", "\"acceptedChargerVersion\":4.5")), 400);
        expect(hold(driver, List.of(slots.get(0), slots.get(2))), 409);
        expect(hold(driver, List.of(Long.MAX_VALUE)), 409);
        long hidden = db.queryForObject("""
                select id from ev_mvp.availability_interval where charger_id=? order by starts_at desc limit 1
                """, Long.class, charger);
        expect(hold(driver, List.of(hidden)), 409);
        long foreign = db.queryForObject("""
                insert into ev_mvp.charger(station_id,physical_code,label,connector,supply,max_kw,fee_paise,
                                           tariff_paise_per_kwh,state)
                values (?,?,'Other','CCS2','DC',60,5000,1800,'ACTIVE') returning id
                """, Long.class, station, UUID.randomUUID().toString());
        db.queryForObject("select ev_mvp.fill_calendar(?)", Integer.class, foreign);
        long other = db.queryForObject("""
                select id from ev_mvp.availability_interval where charger_id=? order by starts_at limit 1 offset 97
                """, Long.class, foreign);
        expect(hold(driver, List.of(slots.getFirst(), other)), 409);
        db.update("update ev_mvp.charger set fee_paise=? where id=?", Long.MAX_VALUE, charger);
        assertThat(expect(hold(driver, group), 400).get("code").asString()).isEqualTo("TOTAL_OVERFLOW");
        assertThat(count("reservation")).isZero();
        assertThat(count("reservation_item")).isZero();
        assertThat(db.queryForObject("select count(*) from ev_mvp.api_request where actor_id=?",
                Integer.class, driver.id())).isZero();
    }

    @Test
    void onlyDriverCanReadAndWithdraw() throws Exception {
        var group = slots.subList(0, 2);
        var other = user("DRIVER");
        expect(hold(user("STATION_OWNER"), group), 403);
        UUID holdKey = UUID.randomUUID();
        var original = expect(request(driver, "", holdKey, body(group)), 201);
        String path = "/" + original.get("reservationId").asString();
        expect(request(user("STATION_OWNER"), path + "/pay", UUID.randomUUID(), ""), 403);
        expect(request(other, path, null, null), 404);
        expect(request(other, path + "/withdraw", UUID.randomUUID(), ""), 404);
        expect(request(driver, path + "/withdraw", UUID.randomUUID(), "{\"state\":\"CONVERTED\"}"), 400);
        assertThat(expect(request(driver, path, null, null), 200).get("state").asString()).isEqualTo("ON_HOLD");
        UUID cancelKey = UUID.randomUUID();
        var result = expect(request(driver, path + "/withdraw", cancelKey, ""), 200);
        assertThat(result.get("state").asString()).isEqualTo("CANCELLED");
        assertThat(result.get("endReason").asString()).isEqualTo("WITHDRAWN");
        assertThat(result.get("items").get(1).get("state").asString()).isEqualTo("CANCELLED");
        expect(request(driver, path + "/withdraw", cancelKey, ""), 200);
        expect(request(driver, path + "/withdraw", UUID.randomUUID(), ""), 409);
        var replay = expect(request(driver, "", holdKey, body(group)), 200);
        assertThat(replay.get("state").asString()).isEqualTo("CANCELLED");
        expect(hold(other, group), 201);
        assertThat(count("reservation_item")).isEqualTo(4);
        db.update("insert into ev_mvp.user_role values (?, 'STATION_OWNER')", driver.id());
        db.update("delete from ev_mvp.user_role where user_id=? and role='DRIVER'", driver.id());
        expect(request(driver, "", holdKey, body(group)), 403);
        expect(request(driver, path, null, null), 403);
    }

    // Insert a legitimate historical checkout using PH03's request scope. V1 forbids
    // rewriting the clock of a live hold, and the expiry job is stopped in this fixture.
    private long overdue(UUID key) {
        var input = new CommandInput("/api/checkouts", Map.of("chargerId", charger, "intervalIds",
                slots.subList(0, 2), "acceptedChargerVersion", 4L));
        var actor = new Actor(driver.id(), java.util.Set.of("DRIVER"));
        var operation = new ReplaySafeCommands.Operation("HOLD_SLOTS", "DRIVER", "RESERVATION", 201);
        return context.getBean(ReplaySafeCommands.class).execute(actor, operation,
                new RequestIds(key, UUID.randomUUID()), input, () -> {
                    long id = db.queryForObject("""
                            insert into ev_mvp.reservation(driver_id,charger_id,held_at,first_start,expires_at,state,
                                                           connector,supply,max_kw,tariff_paise_per_kwh,accepted_version)
                            select ?,charger_id,now()-interval '6 minutes',starts_at,now()-interval '1 minute',
                                   'ON_HOLD','CCS2','DC',60,1800,4
                            from ev_mvp.availability_interval where id=? returning id
                            """, Long.class, driver.id(), slots.getFirst());
                    for (long slot : slots.subList(0, 2)) {
                        db.update("""
                                insert into ev_mvp.reservation_item(reservation_id,interval_id,charger_id,fee_paise,state)
                                values (?,?,?,5000,'ON_HOLD')
                                """, id, slot, charger);
                    }
                    return id;
                }, id -> id).body();
    }

    private void assertExpired(long id) {
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.reservation r join ev_mvp.reservation_item i on r.id=i.reservation_id
                where r.id=? and r.state='EXPIRED' and i.state='EXPIRED' and r.end_reason='TIMEOUT'
                  and i.ended_at=r.ended_at and r.ended_at>=r.expires_at
                """, Integer.class, id)).isEqualTo(2);
    }

    @Test
    void stoppedSweepAndStaleWorkerCannotStealNewHold() throws Exception {
        UUID key = UUID.randomUUID();
        long old = overdue(key);
        var other = user("DRIVER");
        var fresh = expect(hold(other, slots.subList(1, 3)), 201);
        assertExpired(old);
        assertThat(db.queryForObject("select ev_mvp.expire_hold(?)", Boolean.class, old)).isFalse();
        var replay = expect(request(driver, "", key, body(slots.subList(0, 2))), 200);
        assertThat(replay.get("reservationId").asString()).isEqualTo(Long.toString(old));
        assertThat(replay.get("state").asString()).isEqualTo("EXPIRED");
        assertThat(count("reservation")).isEqualTo(2);
        assertThat(count("reservation_item")).isEqualTo(4);
        assertThat(db.queryForList("""
                select interval_id from ev_mvp.reservation_item where reservation_id=? and state='ON_HOLD'
                order by interval_id
                """, Long.class, Long.parseLong(fresh.get("reservationId").asString())))
                .isEqualTo(slots.subList(1, 3));
    }

    @Test
    void readAndReplayExpireOverdueCheckoutOnAccess() throws Exception {
        long id = overdue(UUID.randomUUID());
        expect(request(user("DRIVER"), "/" + id, null, null), 404);
        assertThat(db.queryForObject("select state from ev_mvp.reservation where id=?", String.class, id))
                .isEqualTo("ON_HOLD");
        var expired = expect(request(driver, "/" + id, null, null), 200);
        assertThat(expired.get("state").asString()).isEqualTo("EXPIRED");
        assertExpired(id);
        UUID key = UUID.randomUUID();
        long another = overdue(key);
        var replay = expect(request(driver, "", key, body(slots.subList(0, 2))), 200);
        assertThat(replay.get("state").asString()).isEqualTo("EXPIRED");
        assertExpired(another);
    }

    @Test
    void lateWithdrawalCommitsExpiryWithoutClaimingSuccess() throws Exception {
        long id = overdue(UUID.randomUUID());
        UUID key = UUID.randomUUID();
        var expired = expect(request(driver, "/" + id + "/withdraw", key, ""), 409);
        assertThat(expired.get("code").asString()).isEqualTo("CHECKOUT_EXPIRED");
        assertExpired(id);
        assertThat(db.queryForObject("select count(*) from ev_mvp.api_request where request_key=?",
                Integer.class, key)).isZero();
    }

    @Test
    void repeatedSweepOnlyReleasesOverdueGroups() throws Exception {
        long id = overdue(UUID.randomUUID());
        var live = expect(hold(driver, slots.subList(2, 4)), 201);
        var job = context.getBean(CheckoutExpiry.class);
        job.sweep();
        job.sweep();
        assertExpired(id);
        var current = expect(request(driver, "/" + live.get("reservationId").asString(), null, null), 200);
        assertThat(current.get("state").asString()).isEqualTo("ON_HOLD");
        assertThat(current.get("items")).isEqualTo(live.get("items"));
    }

    @Test
    void delayedWithdrawalCannotCancelConvertedItems() throws Exception {
        var hold = expect(hold(driver, slots.subList(0, 2)), 201);
        long id = Long.parseLong(hold.get("reservationId").asString());
        // Fixture only, following checks.sql. Conversion already won before withdrawal arrives.
        context.getBean(org.springframework.transaction.support.TransactionTemplate.class)
                .executeWithoutResult(status -> {
                    db.update("update ev_mvp.reservation set pay_started_at=now() where id=?", id);
                    db.update("""
                            insert into ev_mvp.payment_order(reservation_id,created_at,total_paise,payment_state,
                                                             gateway_payment_id,paid_at,paid_paise)
                            values (?,now(),10000,'PAID','fixture',now(),10000)
                            """, id);
                    db.update("update ev_mvp.reservation set state='CONVERTED',ended_at=now() where id=?", id);
                    db.update("update ev_mvp.reservation_item set state='BOOKED',booked_at=now() where reservation_id=?", id);
                });
        var response = expect(request(driver, "/" + id + "/withdraw", UUID.randomUUID(), ""), 409);
        assertThat(response.get("code").asString()).isEqualTo("CHECKOUT_ENDED");
        assertThat(db.queryForObject("select ev_mvp.expire_hold(?)", Boolean.class, id)).isFalse();
        var current = expect(request(driver, "/" + id, null, null), 200);
        assertThat(current.get("state").asString()).isEqualTo("CONVERTED");
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.reservation_item where reservation_id=? and state='BOOKED'
                """, Integer.class, id)).isEqualTo(2);
    }

    @Test
    void rechecksSalesRulesAfterDiscovery() throws Exception {
        var group = slots.subList(0, 2);
        db.update("delete from ev_mvp.charger_hours where charger_id=? and tick=1", charger);
        expect(hold(driver, group), 409);
        db.update("insert into ev_mvp.charger_hours values (?,1)", charger);
        db.update("""
                insert into ev_mvp.restriction(station_id,charger_id,kind,from_at,reason,created_by)
                select id,?,'PAUSE_SALES',now(),'fixture',owner_id from ev_mvp.station where id=?
                """, charger, station);
        expect(hold(driver, group), 409);
        db.update("update ev_mvp.charger set state='RETIRING' where id=?", charger);
        expect(hold(driver, group), 409);
        assertThat(count("reservation")).isZero();
        assertThat(count("reservation_item")).isZero();
    }

    private JsonNode pay(String reservation, UUID key) throws Exception {
        return expect(request(driver, "/" + reservation + "/pay", key, ""), 200);
    }

    private JsonNode detail(String id) throws Exception {
        return expect(api(driver, "/orders/" + id, null, null), 200);
    }

    @Test
    void gapThenTwoCancellationsReturnExactlyThreeFees() throws Exception {
        String reservation = expect(hold(driver, slots.subList(0, 3)), 201).get("reservationId").asString();
        var payKey = UUID.randomUUID();
        var paid = pay(reservation, payKey);
        String id = paid.get("orderId").asString();
        assertThat(paid.get("paymentState").asString()).isEqualTo("PAID");
        assertThat(paid.get("paidPaise").asLong()).isEqualTo(15000);
        expect(request(driver, "/" + reservation + "/withdraw", UUID.randomUUID(), ""), 409);
        assertThat(detail(id).get("displayState").asString()).isEqualTo("PAID");

        // Simulate a single disruption without implementing PH10 owner operations.
        assertThat(db.queryForObject("""
                select ev_mvp.cancel_items(id,'FIXTURE',first_start+interval '30 minutes',first_start+interval '1 hour')
                from ev_mvp.reservation where id=?
                """, Integer.class, Long.valueOf(reservation))).isOne();
        var worker = context.getBean(RefundWorker.class);
        worker.sweep();
        var partial = detail(id);
        assertThat(partial.get("displayState").asString()).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(partial.get("refundedPaise").asLong()).isEqualTo(5000);
        var items = partial.get("items");
        assertThat(items.size()).isEqualTo(3);
        assertThat(items.get(0).get("state").asString()).isEqualTo("BOOKED");
        assertThat(items.get(1).get("state").asString()).isEqualTo("CANCELLED");
        assertThat(items.get(1).get("refundState").asString()).isEqualTo("SUCCEEDED");
        assertThat(items.get(2).get("state").asString()).isEqualTo("BOOKED");
        var path = "/orders/" + id + "/cancel-remaining";
        expect(api(driver, path, UUID.randomUUID(), "{\"itemId\":1}"), 400);
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var barrier = new CyclicBarrier(2);
        UUID winner;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return api(driver, path, first, "");
            });
            var b = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return api(driver, path, second, "");
            });
            var left = a.get(25, TimeUnit.SECONDS);
            var right = b.get(25, TimeUnit.SECONDS);
            assertThat(List.of(left.statusCode(), right.statusCode())).containsExactlyInAnyOrder(200, 409);
            assertThat(expect(left.statusCode() == 409 ? left : right, 409).get("code").asString())
                    .isEqualTo("NO_REMAINING_BOOKINGS");
            winner = left.statusCode() == 200 ? first : second;
        }
        var pending = pay(reservation, payKey);
        assertThat(pending.get("displayState").asString()).isEqualTo("REFUND_PENDING");
        assertThat(pending.get("refundedPaise").asLong()).isEqualTo(5000);
        assertThat(pending.get("outstandingPaise").asLong()).isEqualTo(10000);
        worker.sweep();
        var complete = expect(api(driver, path, winner, ""), 200);
        assertThat(complete.get("paymentState").asString()).isEqualTo("PAID");
        assertThat(complete.get("displayState").asString()).isEqualTo("REFUNDED");
        assertThat(complete.get("refundedPaise").asLong()).isEqualTo(15000);
        assertThat(complete.get("outstandingPaise").asLong()).isZero();
        assertThat(db.queryForObject("""
                select count(*)=3 and sum(amount_paise)=15000 from ev_mock.refund
                where payment_id=(select payment_id from ev_mock.payment where order_id=?)
                """, Boolean.class, Long.valueOf(id))).isTrue();
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.refund r join ev_mvp.outbox w on w.refund_id=r.id
                where r.order_id=? and r.state='SUCCEEDED' and w.done_at is not null
                """, Integer.class, Long.valueOf(id))).isEqualTo(3);
    }

    @Test
    void privateHistoryAndPayRejectForeignAndBrowserClaims() throws Exception {
        var other = user("DRIVER");
        String reservation = expect(hold(driver, slots.subList(0, 1)), 201).get("reservationId").asString();
        var path = "/" + reservation + "/pay";
        expect(request(other, path, UUID.randomUUID(), ""), 404);
        expect(request(driver, path, null, ""), 400);
        expect(request(driver, path, UUID.randomUUID(), "{\"success\":true}"), 400);
        expect(request(driver, path + "?success=true", null, null), 403);
        assertThat(orderCount()).isZero();
        var key = UUID.randomUUID();
        var order = pay(reservation, key);
        String id = order.get("orderId").asString();
        assertThat(order.has("merchantRef")).isFalse();
        assertThat(order.has("gatewayPaymentId")).isFalse();
        expect(api(other, "/orders/" + id, null, null), 404);
        expect(api(other, "/orders/" + id + "/cancel-remaining", UUID.randomUUID(), ""), 404);
        assertThat(expect(api(other, "/orders", null, null), 200).get("orders").size()).isZero();
        assertThat(expect(api(driver, "/orders", null, null), 200).get("orders").get(0)
                .get("orderId").asString()).isEqualTo(id);
        assertThat(expect(api(driver, "/orders?before=" + id, null, null), 200).get("orders").size()).isZero();
        expect(api(driver, "/orders?before=0", null, null), 400);
        expect(request(driver, path + "?success=false", null, null), 403);
        assertThat(pay(reservation, UUID.randomUUID()).get("orderId").asString()).isEqualTo(id);
        assertThat(detail(id).get("paymentState").asString()).isEqualTo("PAID");
        assertThat(orderCount()).isOne();
        db.update("insert into ev_mvp.user_role values (?, 'STATION_OWNER')", driver.id());
        db.update("delete from ev_mvp.user_role where user_id=? and role='DRIVER'", driver.id());
        expect(request(driver, path, key, ""), 403);
        expect(api(driver, "/orders/" + id, null, null), 403);
    }

    private int orderCount() {
        return db.queryForObject("""
                select count(*) from ev_mvp.payment_order o join ev_mvp.reservation r on r.id=o.reservation_id
                where r.driver_id=?
                """, Integer.class, driver.id());
    }
}
