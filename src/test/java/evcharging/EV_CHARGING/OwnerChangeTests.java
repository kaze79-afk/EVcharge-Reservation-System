package evcharging.EV_CHARGING;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import evcharging.EV_CHARGING.payment.Gateway;
import evcharging.EV_CHARGING.refund.RefundWorker;
import evcharging.EV_CHARGING.request.CommandTransactions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class OwnerChangeTests extends PaymentFixture {
    private final HttpClient client = HttpClient.newHttpClient();
    private final JsonMapper json = new JsonMapper();
    private long station;
    private String owner;
    private String base;

    @BeforeEach
    void signIn() {
        // Other tests leave synthetic obligations without provider records. Keep them out of this case's batch.
        db.update("update ev_mvp.outbox set next_run_at='infinity' where done_at is null");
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

    private JsonNode send(String actor, String path, String body, int expected, UUID key) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + actor).header("Content-Type", "application/json")
                .header("Idempotency-Key", key.toString());
        if (body != null) request.POST(HttpRequest.BodyPublishers.ofString(body));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
        return json.readTree(response.body());
    }

    private JsonNode call(String path, String body, int expected) throws Exception {
        return send(owner, path, body, expected, UUID.randomUUID());
    }

    private String block(String kind) {
        return """
                {"action":"%s","chargerId":"%d","version":4,"fromAt":"2025-01-01T00:00:00Z","reason":"Safety"}
                """.formatted(kind, charger);
    }

    private JsonNode preview(String change) throws Exception {
        return call("/changes/preview", change, 200);
    }

    private String confirm(String change, JsonNode preview, boolean emergency) {
        return """
                {"change":%s,"previewToken":"%s","emergency":%s}
                """.formatted(change, preview.get("previewToken").asString(), emergency);
    }

    @Test
    void newHoldInvalidatesPlanAndEmergencyCannotExpandScope() throws Exception {
        String change = block("OUTAGE");
        var plan = preview(change);
        assertThat(plan.at("/impact/heldItems").asInt()).isEqualTo(2);
        db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                    where charger_id=? order by starts_at limit 1 offset 100),4)
                """, Long.class, user("DRIVER").id(), charger, charger);
        assertThat(call("/changes", confirm(change, plan, false), 409).get("code").asString())
                .isEqualTo("IMPACT_CHANGED");
        call("/changes", confirm(block("MAINTENANCE"), plan, true), 409);
        assertThat(db.queryForObject("select count(*) from ev_mvp.restriction where station_id=?",
                Integer.class, station)).isZero();
        call("/changes", confirm(change, plan, true), 200);
        assertThat(db.queryForObject("select count(*) from ev_mvp.reservation_item where charger_id=? and state='CANCELLED'",
                Integer.class, charger)).isEqualTo(3);
    }

    private JsonNode apply(String change) throws Exception {
        return call("/changes", confirm(change, preview(change), false), 200);
    }

    private String unit(String action, int version, String fields) {
        return """
                {"action":"%s","chargerId":"%d","version":%d,"reason":"Repair"%s}
                """.formatted(action, charger, version, fields);
    }

    private String site(String action, int version) {
        return """
                {"action":"%s","version":%d,"reason":"Closing"}
                """.formatted(action, version);
    }

    private String firstOnly(String kind) {
        Instant start = db.queryForObject("select first_start from ev_mvp.reservation where id=?",
                java.sql.Timestamp.class, reservation).toInstant();
        return unit(kind, 4, ",\"fromAt\":\"" + start + "\",\"untilAt\":\"" + start.plusSeconds(1800) + "\"");
    }

    private void states(String... expected) {
        assertThat(db.queryForList("""
                select i.state from ev_mvp.reservation_item i join ev_mvp.availability_interval a on a.id=i.interval_id
                where i.reservation_id=? order by a.starts_at
                """, String.class, reservation)).containsExactly(expected);
    }

    private boolean available(int offset) {
        return db.queryForObject("""
                select can_hold from ev_mvp.interval_options(?,clock_timestamp()) order by starts_at limit 1 offset ?
                """, Boolean.class, charger, offset);
    }

    @Test
    void authorityAndVersionsProtectEveryRoute() throws Exception {
        String change = block("OUTAGE");
        String other = token(user("STATION_OWNER").id());
        send(other, "/changes/preview", change, 403, UUID.randomUUID());
        send(other, "/service", null, 403, UUID.randomUUID());
        send(token(driver.id()), "/changes/preview", change, 403, UUID.randomUUID());
        call("/changes/preview", unit("HOURS", 4, ",\"ticks\":[2,2]"), 400);
        call("/changes/preview", unit("HOURS", 4, ",\"ticks\":[1.5]"), 400);
        call("/changes/preview", unit("HOURS", 3, ",\"ticks\":[]"), 409);
        call("/changes/preview", unit("MAINTENANCE", 4, ",\"fromAt\":\"2026-09-03\""), 400);
        String body = confirm(change, preview(change), false);
        call("/changes", body.replace("false", "1"), 400);
        send(other, "/changes", body, 403, UUID.randomUUID());
        UUID key = UUID.randomUUID();
        var id = send(owner, "/changes", body, 200, key).at("/restriction/id").asString();
        String path = "/restrictions/" + id + "/lift";
        send(other, path, "{\"version\":0}", 403, UUID.randomUUID());
        call(path, "{\"version\":1}", 409);
        call(path, "{\"version\":0}", 200);
        call(path, "{\"version\":0}", 409);
        assertThat(send(owner, "/changes", body, 200, key).at("/restriction/version").asInt()).isOne();
        assertThat(db.queryForObject("select count(*) from ev_mvp.restriction where station_id=?",
                Integer.class, station)).isOne();
    }

    @Test
    void pauseAndRemovedHoursProtectExistingPay() throws Exception {
        var pause = apply(block("PAUSE_SALES"));
        assertThat(available(100)).isFalse();
        assertThat(apply(unit("HOURS", 4, ",\"ticks\":[]")).at("/charger/version").asLong()).isEqualTo(5);
        payments.pay(driver, key(), reservation);
        states("BOOKED", "BOOKED");
        call("/restrictions/" + pause.at("/restriction/id").asString() + "/lift", "{\"version\":0}", 200);
        assertThat(available(100)).isFalse();
        assertThat(apply(unit("HOURS", 5, ",\"ticks\":[4]")).at("/charger/version").asLong()).isEqualTo(6);
        assertThat(available(100)).isTrue();
    }

    @Test
    void overlappingRulesLiftIndependentlyAndSettlementSurvivesReopening() throws Exception {
        payments.pay(driver, key(), reservation);
        String first = firstOnly("MAINTENANCE");
        var plan = preview(first);
        assertThat(plan.at("/impact/refundPaise").asLong()).isEqualTo(5001);
        var maintenance = call("/changes", confirm(first, plan, false), 200);
        var pause = apply(block("PAUSE_SALES"));
        states("CANCELLED", "BOOKED");
        var dashboard = call("/service", null, 200);
        assertThat(dashboard.get("restrictions").size()).isEqualTo(2);
        assertThat(dashboard.at("/facts/outstandingPaise").asLong()).isEqualTo(5001);
        call("/restrictions/" + maintenance.at("/restriction/id").asString() + "/lift", "{\"version\":0}", 200);
        assertThat(available(96)).isFalse();
        call("/restrictions/" + pause.at("/restriction/id").asString() + "/lift", "{\"version\":0}", 200);
        assertThat(available(96)).isTrue();
        states("CANCELLED", "BOOKED");
        context.getBean(RefundWorker.class).sweep();
        var ref = db.queryForObject("""
                select merchant_ref from ev_mvp.refund where reservation_id=? and state='SUCCEEDED'
                """, UUID.class, reservation);
        assertThat(gateway.lookupRefund(ref).orElseThrow().request().amountPaise()).isEqualTo(5001);
        assertThat(db.queryForObject("select ev_mvp.cancel_remaining(?,?)", Integer.class, driver.id(), reservation))
                .isOne();
        context.getBean(RefundWorker.class).sweep();
        assertThat(db.queryForObject("""
                select sum(amount_paise) from ev_mvp.refund where reservation_id=? and state='SUCCEEDED'
                """, Long.class, reservation)).isEqualTo(10002);
    }

    @Test
    void equipmentChangeCannotResurrectAnUnpaidGroup() throws Exception {
        assertThat(preview(firstOnly("MAINTENANCE")).at("/impact/cancellations").asInt()).isEqualTo(2);
        String fields = ",\"connector\":\"CCS2\",\"supply\":\"DC\",\"maxKw\":60";
        call("/changes/preview", unit("EQUIPMENT", 4, fields), 409);
        var original = preview(block("OUTAGE"));
        apply(unit("EQUIPMENT", 4, fields.replace("CCS2", "CHAdeMO")));
        call("/changes", confirm(block("OUTAGE"), original, true), 409);
        apply(unit("EQUIPMENT", 5, fields));
        states("CANCELLED", "CANCELLED");
        assertThat(available(96)).isTrue();
        assertThat(call("/service", null, 200).get("restrictions").size()).isZero();
    }

    @Test
    void interruptionRetainsCurrentClaimAndQueuesOnlyFutureMoney() throws Exception {
        // Create a paid booking just before this real tick using the disposable V1 clock.
        db.update("""
                update public.payment_clock set decision=(select max(starts_at)-interval '10 minutes'
                  from ev_mvp.availability_interval where charger_id=? and starts_at<=clock_timestamp())
                """, charger);
        reservation = db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                  where charger_id=? and starts_at>=ev_mvp.clock_timestamp() order by starts_at limit 2),4)
                """, Long.class, driver.id(), charger, charger);
        startPay();
        capture();
        restoreTime();
        states("BOOKED", "BOOKED");
        String outage = block("OUTAGE");
        var plan = preview(outage);
        assertThat(plan.at("/impact/interruptions").asInt()).isOne();
        assertThat(plan.at("/impact/refundPaise").asLong()).isEqualTo(5001);
        call("/changes", confirm(outage, plan, false), 200);
        states("BOOKED", "CANCELLED");
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.reservation_item i join ev_mvp.audit_event e on e.resource_id=i.id::text
                where i.reservation_id=? and i.interrupted_at is not null and e.event_type='INTERRUPTION_REVIEW'
                """, Integer.class, reservation)).isOne();
        assertThat(call("/service", null, 200).at("/facts/outstandingPaise").asLong()).isEqualTo(5001);
    }

    @Test
    void honorThenFinalizeOnlyAfterCommitmentsAreResolved() throws Exception {
        assertThat(apply(unit("RETIRE_HONOR", 4, "")).at("/charger/state").asString()).isEqualTo("RETIRING");
        payments.pay(driver, key(), reservation);
        states("BOOKED", "BOOKED");
        assertThat(available(100)).isFalse();
        call("/changes/preview", unit("FINALIZE", 5, ""), 409);
        apply(unit("OUTAGE", 5, ",\"fromAt\":\"2025-01-01T00:00:00Z\""));
        assertThat(apply(unit("FINALIZE", 5, "")).at("/charger/state").asString()).isEqualTo("RETIRED");
        states("CANCELLED", "CANCELLED");
    }

    @Test
    void crossingServiceStartDuringSettlementRollsBackRoutineChange() throws Exception {
        payments.pay(driver, key(), reservation);
        String change = block("OUTAGE");
        var request = confirm(change, preview(change), false);
        // Only V1 sees the advanced clock. Model the tick starting after the application recheck.
        db.update("update public.payment_clock set decision=(select first_start from ev_mvp.reservation where id=?)",
                reservation);
        assertThat(call("/changes", request, 409).get("code").asString()).isEqualTo("IMPACT_CHANGED");
        states("BOOKED", "BOOKED");
        assertThat(db.queryForObject("select count(*) from ev_mvp.refund where reservation_id=?",
                Integer.class, reservation)).isZero();
        assertThat(call("/service", null, 200).get("restrictions").size()).isZero();
    }

    private void startPay() {
        db.queryForObject("select ev_mvp.start_payment(?,?)", Long.class, driver.id(), reservation);
    }

    private String capture() {
        return db.queryForObject("""
                select ev_mvp.apply_capture(merchant_ref,gen_random_uuid()::text,total_paise,currency,ev_mvp.clock_timestamp())
                from ev_mvp.payment_order where reservation_id=?
                """, String.class, reservation);
    }

    private int blockedBy(int blocker) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            var pids = db.queryForList("""
                    select pid from pg_stat_activity where datname=current_database() and ?=any(pg_blocking_pids(pid))
                    """, Integer.class, blocker);
            if (!pids.isEmpty()) return pids.getFirst();
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        } while (System.nanoTime() < deadline);
        throw new AssertionError("No transaction waited behind " + blocker);
    }

    private int pid() {
        return db.queryForObject("select pg_backend_pid()", Integer.class);
    }

    private void driverWins(String change, Runnable write) throws Exception {
        var body = confirm(change, preview(change), false);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var response = context.getBean(CommandTransactions.class).execute(() -> {
                write.run();
                var ownerRequest = pool.submit(() -> call("/changes", body, 409));
                blockedBy(pid());
                return ownerRequest;
            });
            assertThat(response.get(15, TimeUnit.SECONDS).get("code").asString()).isEqualTo("IMPACT_CHANGED");
        }
        assertThat(db.queryForObject("select count(*) from ev_mvp.restriction where station_id=?",
                Integer.class, station)).isZero();
    }

    private <T> T ownerWins(String change, Callable<T> competing) throws Exception {
        var body = confirm(change, preview(change), false);
        try (var pool = Executors.newFixedThreadPool(2)) {
            // Pause the real HTTP transaction before commit. Verify both edges of the lock chain.
            var work = context.getBean(CommandTransactions.class).execute(() -> {
                db.execute("lock table ev_mvp.audit_event in share mode");
                var ownerRequest = pool.submit(() -> call("/changes", body, 200));
                int ownerPid = blockedBy(pid());
                var second = pool.submit(competing);
                blockedBy(ownerPid);
                return java.util.Map.entry(ownerRequest, second);
            });
            work.getKey().get(15, TimeUnit.SECONDS);
            return work.getValue().get(15, TimeUnit.SECONDS);
        }
    }

    private long extraHold() {
        return db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                    where charger_id=? order by starts_at limit 1 offset 100),4)
                """, Long.class, driver.id(), charger, charger);
    }

    @Test
    void holdWinnerForcesFreshProtectedPreview() throws Exception {
        driverWins(block("OUTAGE"), this::extraHold);
        assertThat(available(100)).isFalse();
        assertThat(preview(block("OUTAGE")).at("/impact/heldItems").asInt()).isEqualTo(3);
    }

    @Test
    void outageWinnerRejectsWaitingHold() throws Exception {
        assertThat(ownerWins(block("OUTAGE"), () -> {
            try {
                extraHold();
                return "unexpected success";
            } catch (org.springframework.dao.DataAccessException rejected) {
                return rejected.getMostSpecificCause().getMessage();
            }
        })).contains("Unavailable or nonconsecutive group");
        states("CANCELLED", "CANCELLED");
    }

    @Test
    void captureWinnerChangesRefundEstimate() throws Exception {
        startPay();
        String change = firstOnly("OUTAGE");
        driverWins(change, this::capture);
        states("BOOKED", "BOOKED");
        assertThat(preview(change).at("/impact/refundPaise").asInt()).isEqualTo(5001);
    }

    @Test
    void outageWinnerKeepsSiblingAndReturnsLostItemOnCapture() throws Exception {
        startPay();
        var charge = db.queryForObject("""
                select * from ev_mvp.payment_order where reservation_id=?
                """, (rs, n) -> new Gateway.Charge(rs.getObject("merchant_ref", UUID.class),
                rs.getLong("id"), rs.getLong("total_paise"), rs.getString("currency")), reservation);
        var change = firstOnly("OUTAGE");
        assertThat(preview(change).at("/impact/possibleRefundPaise").asInt()).isEqualTo(5001);
        ownerWins(change, () -> gateway.pay(charge));
        states("CANCELLED", "BOOKED");
        assertThat(db.queryForObject("select sum(amount_paise) from ev_mvp.refund where reservation_id=?",
                Long.class, reservation)).isEqualTo(5001);
    }

    @Test
    void stationClosureStopsWaitingGeneratorAndNewSupply() throws Exception {
        payments.pay(driver, key(), reservation);
        var close = site("RETIRE_CLOSE", 0);
        var before = preview(close);
        long draft = db.queryForObject("""
                insert into ev_mvp.charger(station_id,physical_code,label,connector,supply,max_kw,fee_paise,
                    tariff_paise_per_kwh) values (?,'B','Second','CCS2','DC',60,5001,1800) returning id
                """, Long.class, station);
        call("/changes", confirm(close, before, true), 409);
        assertThat(ownerWins(close, () -> db.queryForObject("select ev_mvp.fill_calendar(?)",
                Integer.class, draft))).isZero();
        assertThat(db.queryForObject("select count(*) from ev_mvp.charger where station_id=? and state='RETIRED'",
                Integer.class, station)).isEqualTo(2);
        states("CANCELLED", "CANCELLED");
        assertThat(call("/service", null, 200).at("/facts/outstandingPaise").asLong()).isEqualTo(10002);
        call("/chargers", """
                {"physicalCode":"C","label":"Third","connector":"CCS2","supply":"DC","maxKw":60,
                 "feePaise":5001,"tariffPaisePerKwh":1800,"ticks":[1]}
                """, 409);
        call("/chargers/" + draft + "/activate", "{\"version\":1}", 409);
    }

    @Test
    void stationDatePauseCoversLaterInventoryOnlyUntilLocalMidnight() throws Exception {
        String date = db.queryForObject("select (first_start at time zone 'Asia/Kolkata')::date::text"
                + " from ev_mvp.reservation where id=?", String.class, reservation);
        String change = """
                {"action":"PAUSE_SALES","version":0,"reason":"Access",
                 "fromAt":"%sT00:00:00+05:30","untilAt":"%sT00:00:00+05:30"}
                """.formatted(date, java.time.LocalDate.parse(date).plusDays(1));
        var pause = apply(change);
        String id = call("/chargers", """
                {"physicalCode":"D","label":"Later","connector":"CCS2","supply":"DC","maxKw":60,
                 "feePaise":5001,"tariffPaisePerKwh":1800,"ticks":[0,47]}
                """, 201).get("id").asString();
        call("/chargers/" + id + "/activate", "{\"version\":0}", 200);
        charger = Long.parseLong(id);
        assertThat(available(95)).isTrue();
        assertThat(available(96)).isFalse();
        assertThat(available(143)).isFalse();
        assertThat(available(144)).isTrue();
        call("/restrictions/" + pause.at("/restriction/id").asString() + "/lift", "{\"version\":0}", 200);
        assertThat(available(96)).isTrue();
    }

    @Test
    void nestedIdsCannotCrossStationsEvenForAnAuthorizedParent() throws Exception {
        String change = block("MAINTENANCE");
        var id = apply(change).at("/restriction/id").asString();
        long other = user("STATION_OWNER").id();
        long another = db.queryForObject("""
                insert into ev_mvp.station(owner_id,name,address,locality,city,pin_code,support_phone,state)
                values (?,'Elsewhere','Road','Park','Pune','411001','1234567890','ACTIVE') returning id
                """, Long.class, other);
        base = base.substring(0, base.lastIndexOf('/') + 1) + another;
        owner = token(other);
        call("/changes/preview", change, 403);
        call("/restrictions/" + id + "/lift", "{\"version\":0}", 403);
    }

    @Test
    void stationHonorBlocksSupplyAndClosePreservesLateMoney() throws Exception {
        startPay();
        assertThat(apply(site("RETIRE_HONOR", 0)).at("/station/state").asString()).isEqualTo("RETIRING");
        call("/changes/preview", unit("HOURS", 5, ",\"ticks\":[0]"), 409);
        call("/chargers", """
                {"physicalCode":"E","label":"Extra","connector":"CCS2","supply":"DC","maxKw":60,
                 "feePaise":5001,"tariffPaisePerKwh":1800,"ticks":[1]}
                """, 409);
        assertThat(apply(site("RETIRE_CLOSE", 1)).at("/station/state").asString()).isEqualTo("RETIRED");
        states("CANCELLED", "CANCELLED");
        assertThat(call("/service", null, 200).at("/facts/outstandingPaise").asLong()).isZero();
        capture();
        assertThat(call("/service", null, 200).at("/facts/outstandingPaise").asLong()).isEqualTo(10002);
    }

    @Test
    void pauseWaitsForHoldAndPreservesIt() throws Exception {
        driverWins(block("PAUSE_SALES"), this::extraHold);
        apply(block("PAUSE_SALES"));
        assertThat(db.queryForObject("select count(*) from ev_mvp.reservation_item where charger_id=? and state='ON_HOLD'",
                Integer.class,charger)).isEqualTo(3);
    }

    @Test
    void waitingHoldCannotCrossPause() throws Exception {
        boolean rejected = ownerWins(block("PAUSE_SALES"), () -> {
            try {
                extraHold();
                return false;
            } catch (org.springframework.dao.DataAccessException expected) {
                return expected.getMostSpecificCause().getMessage().contains("Unavailable");
            }
        });
        assertThat(rejected).isTrue();
        states("ON_HOLD","ON_HOLD");
    }

    @Test
    void firstPayVersusClosureBothOrders() throws Exception {
        driverWins(block("OUTAGE"),this::startPay);
        assertThat(preview(block("OUTAGE")).at("/impact/payStartedItems").asInt()).isEqualTo(2);
        apply(block("OUTAGE"));
        capture();
        states("CANCELLED","CANCELLED");
        assertThat(call("/service",null,200).at("/facts/outstandingPaise").asLong()).isEqualTo(10002);
        // Lift, create a new checkout and force the other ordering.
        String id = call("/service",null,200).at("/restrictions/0/id").asString();
        call("/restrictions/"+id+"/lift","{\"version\":0}",200);
        reservation = extraHold();
        boolean rejected = ownerWins(block("OUTAGE"), () -> {
            try {
                startPay();
                return false;
            } catch (org.springframework.dao.DataAccessException expected) {
                return expected.getMostSpecificCause().getMessage().contains("eligible");
            }
        });
        assertThat(rejected).isTrue();
        states("CANCELLED");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"CCS2,AC,60","Type2,DC,60","CCS2,DC,55"})
    void equipmentLossAcrossPaymentStates(String connector, String supply, int power) throws Exception {
        payments.pay(driver,key(),reservation);
        long paid = reservation;
        reservation = extraHold();
        startPay();
        long unpaid = db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                  where charger_id=? order by starts_at limit 1 offset 105),4)
                """,Long.class,driver.id(),charger,charger);
        apply(unit("EQUIPMENT",4,",\"connector\":\""+connector+"\",\"supply\":\""+supply+"\",\"maxKw\":"+power));
        states("CANCELLED");
        capture();
        reservation = paid;
        states("CANCELLED","CANCELLED");
        reservation = unpaid;
        states("CANCELLED");
        assertThat(call("/service",null,200).at("/facts/outstandingPaise").asLong()).isEqualTo(15003);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void retirementBlocksActivationAndCreation(boolean create) throws Exception {
        String body = """
                {"physicalCode":"Z","label":"Later","connector":"CCS2","supply":"DC",
                 "maxKw":60,"feePaise":5000,"tariffPaisePerKwh":1800,"ticks":[1]}
                """;
        String path = create ? "/chargers" : "/chargers/"+call("/chargers",body,201).get("id").asString()+"/activate";
        ownerWins(site("RETIRE_HONOR",0), () -> call(path,create ? body : "{\"version\":0}",409));
        assertThat(db.queryForObject("select count(*) from ev_mvp.charger where station_id=? and state in ('ACTIVE','DRAFT')",
                Integer.class, station)).isZero();
    }
}
