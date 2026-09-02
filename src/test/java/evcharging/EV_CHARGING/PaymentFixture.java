package evcharging.EV_CHARGING;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.payment.Gateway;
import evcharging.EV_CHARGING.payment.PaymentService;
import evcharging.EV_CHARGING.request.RequestIds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class PaymentFixture {
    final byte[] secret = new SecureRandom().generateSeed(32);

    boolean receiveCallbacks() {
        return true;
    }

    private final TimeZone original = TimeZone.getDefault();
    private final PostgreSQLContainer postgres = new PostgreSQLContainer(EvChargingApplicationTests.POSTGRES)
            .withDatabaseName("payment_test").withPassword(UUID.randomUUID().toString());
    ConfigurableApplicationContext context;
    JdbcTemplate db;
    PaymentService payments;
    Gateway gateway;
    Actor driver;
    long charger;
    long reservation;

    @BeforeAll
    void start(@TempDir Path inbox) {
        postgres.start();
        boot(inbox);
        // V1 functions explicitly search ev_mvp before pg_catalog. Only in this disposable database,
        // supply a controllable wall clock so equality and the service tick need no sleeps.
        db.execute("create table public.payment_clock(decision timestamptz)");
        db.update("insert into public.payment_clock values(null)");
        db.execute("""
                create function ev_mvp.clock_timestamp() returns timestamptz language sql volatile as
                $$ select coalesce((select decision from public.payment_clock), pg_catalog.clock_timestamp()) $$
                """);
    }

    @AfterEach
    void restoreTime() {
        db.update("update public.payment_clock set decision=null");
    }

    void boot(Path inbox) {
        context = EvChargingApplicationTests.boot(postgres, inbox, "-", "-",
                "--evcharge.mock.key=" + java.util.Base64.getEncoder().encodeToString(secret),
                "--evcharge.payment.callbacks=" + receiveCallbacks());
        db = context.getBean(JdbcTemplate.class);
        payments = context.getBean(PaymentService.class);
        gateway = context.getBean(Gateway.class);
    }

    @AfterAll
    void stop() {
        if (context != null) context.close();
        postgres.close();
        TimeZone.setDefault(original);
    }

    Actor user(String role) {
        long id = db.queryForObject("""
                insert into ev_mvp.app_user(email,password_hash,display_name,verified_at)
                values (?, 'fixture', 'Test', now()) returning id
                """, Long.class, UUID.randomUUID() + "@example.test");
        db.update("insert into ev_mvp.user_role values (?,?)", id, role);
        return new Actor(id, Set.of(role));
    }

    @BeforeEach
    void hold() {
        driver = user("DRIVER");
        long station = db.queryForObject("""
                insert into ev_mvp.station(owner_id,name,address,locality,city,pin_code,support_phone,state)
                values (?,'Test','Road','Park','Pune','411001','1234567890','ACTIVE') returning id
                """, Long.class, user("STATION_OWNER").id());
        charger = db.queryForObject("""
                insert into ev_mvp.charger(station_id,physical_code,label,connector,supply,max_kw,fee_paise,
                                           tariff_paise_per_kwh,state,version)
                values (?,'A','First','CCS2','DC',60,5001,1800,'ACTIVE',4) returning id
                """, Long.class, station);
        db.update("insert into ev_mvp.charger_hours select ?,tick from ev_mvp.slot_template", charger);
        db.queryForObject("select ev_mvp.fill_calendar(?)", Integer.class, charger);
        reservation = db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                    where charger_id=? order by starts_at limit 2 offset 96),4)
                """, Long.class, driver.id(), charger, charger);
    }

    RequestIds key() {
        return new RequestIds(UUID.randomUUID(), UUID.randomUUID());
    }

    <T> List<T> race(Callable<T> operation) throws Exception {
        var barrier = new CyclicBarrier(2);
        Callable<T> contender = () -> {
            barrier.await(5, TimeUnit.SECONDS);
            return operation.call();
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = pool.invokeAll(List.of(contender, contender), 15, TimeUnit.SECONDS);
            return List.of(results.getFirst().get(), results.getLast().get());
        }
    }
}
