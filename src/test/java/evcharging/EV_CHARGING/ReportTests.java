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
import java.util.UUID;

import evcharging.EV_CHARGING.inventory.InventoryMaintenance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class ReportTests extends PaymentFixture {
    private final HttpClient client = HttpClient.newHttpClient();
    private final JsonMapper json = new JsonMapper();
    private long station;
    private String owner;
    private String base;

    @BeforeEach
    void signIn() {
        station = db.queryForObject("select station_id from ev_mvp.charger where id=?", Long.class, charger);
        owner = token(db.queryForObject("select owner_id from ev_mvp.station where id=?", Long.class, station));
        base = "http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port")
                + "/api/owner/stations/" + station;
    }

    private String token(long id) {
        var header = JwsHeader.with(MacAlgorithm.HS256).type("JWT").build();
        var claims = JwtClaimsSet.builder().subject(Long.toString(id)).issuedAt(Instant.now())
                .issuer("evcharge").audience(List.of("evcharge-api")).expiresAt(Instant.now().plusSeconds(300))
                .claim("token_use", "access").build();
        return context.getBean(JwtEncoder.class).encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    private JsonNode report(String actor, String period, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + "/report?" + period)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + actor).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return json.readTree(response.body());
    }

    private void time(String instant) {
        db.update("update public.payment_clock set decision=?::timestamptz", instant);
    }

    private long book(int day) {
        time("2024-12-31T23:59:59+05:30");
        db.update("update ev_mvp.charger set fee_paise=5000 where id=?", charger);
        db.queryForObject("select ev_mvp.fill_calendar(?)", Integer.class, charger);
        long id = db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                    where charger_id=? and local_day=date '2025-01-01'+? and tick between 20 and 22 order by tick),4)
                """, Long.class, driver.id(), charger, charger, day);
        db.queryForObject("select ev_mvp.start_payment(?,?)", Long.class, driver.id(), id);
        db.queryForObject("""
                select ev_mvp.apply_capture(merchant_ref,gen_random_uuid()::text,total_paise,currency,ev_mvp.clock_timestamp())
                from ev_mvp.payment_order where reservation_id=?
                """, String.class, id);
        return id;
    }

    @Test
    void equalOrdersAndThreeItemsUseSeparateGrains() throws Exception {
        book(0);
        book(1);
        var december = report(owner, "month=2024-12", 200);
        assertThat(december.get("grossPaise").asLong()).isEqualTo(30000);
        assertThat(december.get("paidOrders").asInt()).isEqualTo(2);
        assertThat(december.get("scheduledItems").asInt()).isZero();
        var january = report(owner, "year=2025", 200);
        assertThat(january.get("scheduledItems").asInt()).isEqualTo(6);
        assertThat(january.get("peakTicks").toString()).isEqualTo("[20,21,22]");
    }

    @Test
    void scopeAndPeriodAreValidated() throws Exception {
        report(token(user("STATION_OWNER").id()), "year=2025", 403);
        report(token(driver.id()), "year=2025", 403);
        for (String query : List.of("year=2025&year=2024", "month=2025-13", "year=2025&month=2025-01",
                "from=2025-01-01", "from=2025-02-01&until=2025-02-01", "from=2025-02-29&until=2025-03-02")) {
            report(owner, query, 400);
        }
        var empty = report(owner, "year=2025", 200);
        assertThat(empty.get("zone").asString()).isEqualTo("Asia/Kolkata");
        assertThat(empty.get("currency").asString()).isEqualTo("INR");
        assertThat(empty.get("peakTicks").size()).isZero();
    }

    private void cancelFirst(long id) {
        assertThat(db.queryForObject("""
                select ev_mvp.cancel_items(id,'LOSS',first_start,first_start+interval '30 minutes')
                from ev_mvp.reservation where id=?
                """, Integer.class, id)).isOne();
    }

    @Test
    void concurrentReportsSeeCommittedRefundAtLocalMidnight() throws Exception {
        long id = book(0);
        book(1);
        cancelFirst(id);
        time("2025-01-01T00:00:00+05:30");
        var lease = db.queryForMap("""
                select w.id,w.lease_token from ev_mvp.claim_returns(100) w
                join ev_mvp.refund f on f.id=w.refund_id where f.reservation_id=?
                """, id);
        String january = "from=2025-01-01&until=2025-02-01";
        // Hold the writer open on an independent connection while both HTTP readers complete.
        try (var connection = db.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement("select ev_mvp.finish_return(?,?,?)")) {
                statement.setObject(1, lease.get("id"));
                statement.setObject(2, lease.get("lease_token"));
                statement.setString(3, UUID.randomUUID().toString());
                try (var result = statement.executeQuery()) {
                    assertThat(result.next() && result.getBoolean(1)).isTrue();
                }
                for (var snapshot : race(() -> report(owner, january, 200))) {
                    assertThat(snapshot.get("returnedPaise").asLong()).isZero();
                    assertThat(snapshot.get("currentOutstandingPaise").asLong()).isEqualTo(5000);
                }
                connection.commit();
            } finally {
                connection.rollback();
            }
        }
        var after = report(owner, january, 200);
        assertThat(after.get("netPaise").asLong()).isEqualTo(-5000);
        assertThat(after.get("currentOutstandingPaise").asLong()).isZero();
        assertThat(after.get("scheduledItems").asInt()).isEqualTo(5);
        assertThat(after.get("peakTicks").toString()).isEqualTo("[21,22]");
        assertThat(report(owner, "year=2024", 200).get("netPaise").asLong()).isEqualTo(30000);
        var both = report(owner, "from=2024-12-31&until=2025-01-02", 200);
        assertThat(both.get("netPaise").asLong()).isEqualTo(25000);
        assertThat(both.get("scheduledItems").asInt()).isEqualTo(2);
    }

    @Test
    void maintenancePreservesHistoryAndBoundsCleanup() throws Exception {
        long id = book(0);
        cancelFirst(id);
        restoreTime();
        var jobs = context.getBean(InventoryMaintenance.class);
        var sql = Files.readString(Path.of("docs/engineering/job-status.sql"));
        assertThat(db.queryForList(sql).stream().map(row -> row.get("job")))
                .contains("elapsed", "unused interval", "return delivery");
        jobs.finishElapsed();
        jobs.finishElapsed();
        assertThat(db.queryForList("select state from ev_mvp.reservation_item where reservation_id=?",
                String.class, id)).containsExactlyInAnyOrder("ELAPSED", "ELAPSED", "CANCELLED");
        String count = "select count(*) from ev_mvp.availability_interval where local_day<date '2025-02-01'";
        int before = db.queryForObject(count, Integer.class);
        jobs.prune();
        assertThat(db.queryForObject(count, Integer.class)).isEqualTo(before - 5);
        // Continue through the referenced days on this disposable database.
        db.queryForObject("select ev_mvp.prune_unused_intervals(date '2025-02-01',5000)", Integer.class);
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.reservation_item i join ev_mvp.availability_interval a on a.id=i.interval_id
                where i.reservation_id=? and i.booked_at is not null
                """, Integer.class, id)).isEqualTo(3);
        var report = report(owner, "year=2025", 200);
        assertThat(report.get("scheduledItems").asInt()).isEqualTo(2);
        assertThat(report.get("currentOutstandingPaise").asLong()).isEqualTo(5000);
        assertThat(db.queryForObject("""
                select count(*) from pg_indexes where schemaname='ev_mvp' and indexname in
                ('cash_in','cash_out','refund_due','calendar_cleanup','interval_history','booked_by_interval','interval_by_start')
                """, Integer.class)).isEqualTo(7);
    }

    @Test
    void interruptedClaimLastsThroughItsScheduledEnd() throws Exception {
        long id = book(0);
        time("2025-01-01T10:10:00+05:30");
        db.queryForObject("""
                select ev_mvp.restrict_service(owner_id,id,?,'OUTAGE',ev_mvp.clock_timestamp(),null,'Repair')
                from ev_mvp.station where id=?
                """, Long.class, charger, station);
        var jobs = context.getBean(InventoryMaintenance.class);
        String claim = "select state from ev_mvp.reservation_item where reservation_id=? and interrupted_at is not null";
        jobs.finishElapsed();
        assertThat(db.queryForObject(claim, String.class, id)).isEqualTo("BOOKED");
        time("2025-01-01T10:30:00+05:30");
        jobs.finishElapsed();
        assertThat(db.queryForObject(claim, String.class, id)).isEqualTo("ELAPSED");
        var january = report(owner, "month=2025-01", 200);
        assertThat(january.get("scheduledItems").asInt()).isOne();
        assertThat(january.get("currentOutstandingPaise").asLong()).isEqualTo(10000);
    }
}
