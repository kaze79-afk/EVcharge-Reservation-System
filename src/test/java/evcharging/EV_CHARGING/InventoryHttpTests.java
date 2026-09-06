package evcharging.EV_CHARGING;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.*;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import evcharging.EV_CHARGING.inventory.CalendarStore;
import evcharging.EV_CHARGING.request.CommandTransactions;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InventoryHttpTests {
    private static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    private final TimeZone original = TimeZone.getDefault();
    private final PostgreSQLContainer postgres = new PostgreSQLContainer(EvChargingApplicationTests.POSTGRES)
            .withDatabaseName("inventory_test").withPassword(UUID.randomUUID().toString())
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements");
    private final HttpClient client = HttpClient.newHttpClient();
    private final JsonMapper json = new JsonMapper();
    private ConfigurableApplicationContext context;
    private JdbcTemplate db;
    private String base;
    private long owner;
    private LocalDate today;
    @TempDir static Path inbox;

    @BeforeAll
    void start() {
        postgres.start();
        boot();
        db.execute("create extension pg_stat_statements");
        owner = db.queryForObject("""
                insert into ev_mvp.app_user(email,password_hash,display_name,verified_at)
                values ('inventory@example.test','fixture','Owner',now()) returning id
                """, Long.class);
        db.update("insert into ev_mvp.user_role values (?, 'STATION_OWNER')", owner);
    }

    private void boot() {
        // Exercise the repair listener on real restarts without a timer racing deliberate gaps.
        context = EvChargingApplicationTests.boot(postgres, inbox, "-");
        db = context.getBean(JdbcTemplate.class);
        base = "http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port")
                + "/api/stations";
    }

    @BeforeEach
    void date() {
        today = db.queryForObject("select (clock_timestamp() at time zone 'Asia/Kolkata')::date", LocalDate.class);
    }

    @AfterAll
    void stop() {
        if (context != null) context.close();
        postgres.close();
        TimeZone.setDefault(original);
    }

    private long station(String name) {
        return db.queryForObject("""
                insert into ev_mvp.station(owner_id,name,address,locality,city,pin_code,support_phone,state)
                values (?,?,'Road','Park','Pune','411001','1234567890','ACTIVE') returning id
                """, Long.class, owner, name);
    }

    private long charger(long site, int... ticks) {
        long id = db.queryForObject("""
                insert into ev_mvp.charger(station_id,physical_code,label,connector,supply,max_kw,fee_paise,
                                           tariff_paise_per_kwh,state,version)
                values (?,?,'First','CCS2','DC',60,5000,1800,'ACTIVE',4) returning id
                """, Long.class, site, UUID.randomUUID().toString());
        for (int tick : ticks) db.update("insert into ev_mvp.charger_hours values (?,?)", id, tick);
        return id;
    }

    private int fill(long id) {
        return context.getBean(CommandTransactions.class).execute(() -> context.getBean(CalendarStore.class).fill(id));
    }

    private String path(long site, long id) {
        return "/" + site + "/chargers/" + id + "/intervals";
    }

    private JsonNode get(String path, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path + " " + response.body().substring(0, Math.min(180, response.body().length())))
                .isEqualTo(expected);
        return json.readTree(response.body());
    }

    private long interval(long id, LocalDate date, int tick) {
        return db.queryForObject("""
                select id from ev_mvp.availability_interval where charger_id=? and local_day=? and tick=?
                """, Long.class, id, date, tick);
    }

    @Test
    void concurrentGeneratorsAndRollover() throws Exception {
        long site = station("Boundary");
        long id = charger(site, 0, 47);
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Integer> worker = () -> context.getBean(CommandTransactions.class).execute(() -> {
                db.queryForObject("select pg_backend_pid()", Integer.class);
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                return context.getBean(CalendarStore.class).fill(id);
            });
            var first = pool.submit(worker);
            var second = pool.submit(worker);
            assertThat(first.get(15, TimeUnit.SECONDS) + second.get(15, TimeUnit.SECONDS)).isEqualTo(384);
        }
        assertThat(fill(id)).isZero();
        assertThat(db.queryForObject("select count(*) from ev_mvp.availability_interval where charger_id=?",
                Integer.class, id)).isEqualTo(384);
        long hidden = interval(id, today.plusDays(7), 0);
        String grid = path(site, id);
        get(grid + "/" + hidden, 404);
        get(grid + "?date=" + today.plusDays(7), 400);
        get(grid + "?date=" + today.minusDays(1), 400);
        var week = get(grid + "?from=" + today + "T00:00&durationMinutes=10080", 200);
        assertThat(week.get("intervals").size()).isEqualTo(336);
        assertThat(week.get("intervals").get(335).get("date").asString()).isEqualTo(today.plusDays(6).toString());
        Instant midnight = today.plusDays(1).atStartOfDay(ZONE).toInstant();
        String visible = "select count(*) from ev_mvp.interval_options(?,?) where interval_id=?";
        assertThat(db.queryForObject(visible, Integer.class, id, Timestamp.from(midnight.minusSeconds(1)), hidden)).isZero();
        assertThat(db.queryForObject(visible, Integer.class, id, Timestamp.from(midnight), hidden)).isOne();
        long old = interval(id, today, 47);
        assertThat(db.queryForObject(visible, Integer.class, id, Timestamp.from(midnight), old)).isZero();
    }

    @Test
    void oneChargerMustCoverMidnight() throws Exception {
        long site = station("Split");
        fill(charger(site, 47));
        fill(charger(site, 0));
        String window = "?q=split&from=" + today.plusDays(1) + "T23:30&until=" + today.plusDays(2) + "T00:30";
        assertThat(get(window + "&mode=FULL", 200).get("matches").size()).isZero();
        assertThat(get(window + "&mode=PARTIAL", 200).get("matches").size()).isOne();
        long both = charger(site, 0, 47);
        fill(both);
        var match = get(window + "&mode=FULL", 200).get("matches").get(0);
        assertThat(match.get("charger").get("chargerId").asString()).isEqualTo(Long.toString(both));
        assertThat(match.get("eligibleTicks").asInt()).isEqualTo(2);
        db.update("delete from ev_mvp.availability_interval where id=?", interval(both, today.plusDays(2), 0));
        assertThat(get(window + "&mode=FULL", 200).get("matches").size()).isZero();
    }

    @Test
    void invalidRangesAndFilters() throws Exception {
        String start = "?from=" + today + "T10:00";
        for (String path : List.of(start, start + "&until=" + today + "T09:00",
                start + "&until=" + today + "T10:00", start + "&durationMinutes=45",
                start.replace("10:00", "10:01") + "&durationMinutes=30",
                start + "&until=" + today + "T11:15", start + "&durationMinutes=30&zone=UTC",
                start + "&durationMinutes=60&until=" + today + "T11:30",
                "?date=" + today.minusDays(1), "?date=" + today.plusDays(7), "?date=bad",
                "?from=" + today.plusDays(6) + "T23:30&durationMinutes=60",
                "?size=51", "?page=-1", "?mode=OTHER", "?maxFeePaise=-1", "?minKw=0")) {
            assertThat(get(path, 400).get("code").asString()).isEqualTo("INVALID_REQUEST");
        }
    }

    @Test
    void boundedSearchPageAndQuotes() throws Exception {
        long first = station("Meter");
        long second = station("Meter");
        long a = charger(first, 10);
        long b = charger(second, 10);
        fill(a);
        fill(b);
        db.update("update ev_mvp.charger set fee_paise=3000 where id=?", b);
        String search = "?q=meter&date=" + today.plusDays(1)
                + "&connector=ccs2&minKw=60&maxFeePaise=5000&maxTariffPaisePerKwh=1800&supply=DC";
        db.execute("select pg_stat_statements_reset()");
        var page = get(search, 200);
        var queries = db.queryForList("""
                select query, calls from pg_stat_statements
                where dbid=(select oid from pg_database where datname=current_database())
                  and query ~* '^(select|with) ' and query not like 'select pg_stat_statements_reset%'
                """);
        assertThat(queries).hasSize(2).allSatisfy(row -> assertThat(row.get("calls")).isEqualTo(1L));
        var matches = page.get("matches");
        assertThat(matches.size()).isEqualTo(2);
        assertThat(matches.get(0).get("station").get("stationId").asString()).isEqualTo(Long.toString(first));
        assertThat(page.get("range").get("serverTime").asString()).isNotBlank();
        assertThat(page.toString()).doesNotContain("ownerId", "driverId", "email", "physicalCode");
        var next = get(search + "&size=1&page=1", 200);
        assertThat(next.get("matches").get(0)).isEqualTo(matches.get(1));
        assertThat(get(search + "&sort=FEE", 200).get("matches").get(0)).isEqualTo(matches.get(1));
        for (String invalid : List.of(search.replace("ccs2", "type2"), search.replace("minKw=60", "minKw=61"),
                search.replace("5000", "2999"), search.replace("1800", "1799"), search.replace("DC", "AC"))) {
            assertThat(get(invalid, 200).get("matches").size()).isZero();
        }
        var detail = get("/" + first, 200);
        assertThat(detail.get("station").get("zone").asString()).isEqualTo("Asia/Kolkata");
        var quote = detail.get("chargers").get(0);
        assertThat(quote.get("chargerVersion").asLong()).isEqualTo(4);
        assertThat(quote.get("feePaise").asLong()).isEqualTo(5000);
        assertThat(quote.get("tariffPaisePerKwh").asLong()).isEqualTo(1800);
        get(path(first, b), 404);
        db.update("update ev_mvp.station set state='RETIRING' where id=?", first);
        get("/" + first, 404);
        get(path(first, a), 404);
        assertThat(get(search, 200).get("matches").size()).isOne();
    }

    @Test
    void boundedOptionsAgreeWithWeeklyOptionsAtLeadTimeBoundary() {
        long id = charger(station("Threshold"), 20);
        fill(id);
        Instant start = today.plusDays(1).atTime(10, 0).atZone(ZONE).toInstant();
        for (int seconds : List.of(300, 299)) {
            var now = Timestamp.from(start.minusSeconds(seconds));
            var from = Timestamp.from(start);
            var until = Timestamp.from(start.plusSeconds(1800));
            var weekly = db.queryForList("""
                    select * from ev_mvp.interval_options(?,?) where starts_at>=? and starts_at<?
                    """, id, now, from, until);
            var bounded = db.queryForList("select * from ev_mvp.interval_options(?,?,?,?)", id, now, from, until);
            assertThat(bounded).isEqualTo(weekly).singleElement()
                    .satisfies(row -> assertThat(row.get("can_hold")).isEqualTo(seconds == 300));
        }
    }

    @Test
    void restartRepairsDatesAndPreservesRestrictions() throws Exception {
        long site = station("Repair");
        long id = charger(site, 0, 1);
        long retired = charger(site, 0);
        fill(id);
        db.update("update ev_mvp.charger set state='RETIRED' where id=?", retired);
        LocalDate day = today.plusDays(2);
        long stable = interval(id, day, 0);
        db.update("delete from ev_mvp.availability_interval where charger_id=? and local_day=?", id, day.plusDays(1));
        db.update("""
                insert into ev_mvp.restriction(station_id,kind,from_at,until_at,reason,created_by)
                values (?,'PAUSE_SALES',?,?,'fixture',?)
                """, site, Timestamp.from(day.atStartOfDay(ZONE).toInstant()),
                Timestamp.from(day.atTime(0,30).atZone(ZONE).toInstant()), owner);
        String missing = path(site, id) + "?date=" + day.plusDays(1);
        assertThat(get(missing, 200).get("intervals").size()).isZero();
        context.close();
        boot();
        assertThat(get(missing, 200).get("intervals").size()).isEqualTo(48);
        assertThat(interval(id, day, 0)).isEqualTo(stable);
        assertThat(db.queryForObject("select count(*) from ev_mvp.availability_interval where charger_id=?",
                Integer.class, retired)).isZero();
        var slots = get(path(site, id) + "?date=" + day, 200).get("intervals");
        assertThat(slots.get(0).get("salesPaused").asBoolean()).isTrue();
        assertThat(slots.get(0).get("canHold").asBoolean()).isFalse();
        assertThat(slots.get(1).get("canHold").asBoolean()).isTrue();
        assertThat(slots.get(2).get("canHold").asBoolean()).isFalse();
        var direct = get(path(site, id) + "/" + stable, 200).get("intervals");
        assertThat(direct.size()).isOne();
        assertThat(direct.get(0)).isEqualTo(slots.get(0));
    }

    @Test
    void equalFeePaginationIsStable() throws Exception {
        var ids = List.of(station("Equal A"),station("Equal B"),station("Equal C"));
        for (long id : ids) fill(charger(id,24));
        for (int pass=0;pass<2;pass++) {
            for (int i=0;i<3;i++) {
                var result = get("?q=Equal&date="+today.plusDays(1)+"&sort=FEE&page="+i+"&size=1",200);
                assertThat(result.at("/matches/0/station/stationId").asString()).isEqualTo(ids.get(i).toString());
                assertThat(result.toString()).doesNotContain("driverId","ownerId","email");
            }
        }
    }
}
