package evcharging.EV_CHARGING;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EvChargingApplicationTests {

    private static final Path REFERENCE = Path.of("docs/db/reference");
    static final String POSTGRES = "postgres@sha256:4ea94de574c17f0372722806c949757050fbb1cd7648410fe45d6bba275cc00e";
    private static final String HISTORY = "select * from public.flyway_schema_history order by installed_rank";

    @Test
    void contextLoadsAndMigratesOnlyOnce() throws Exception {
        TimeZone original = TimeZone.getDefault();
        try (var postgres = new PostgreSQLContainer(POSTGRES)
                .withDatabaseName("migration_test")
                .withPassword(UUID.randomUUID().toString())) {
            postgres.start();
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Calcutta"));
            List<Map<String, Object>> history;
            try (var first = boot(postgres)) {
                assertThat(TimeZone.getDefault().getID()).isEqualTo("Asia/Kolkata");
                var db = new JdbcTemplate(first.getBean(DataSource.class));
                history = db.queryForList(HISTORY);
                assertThat(history).extracting(row -> row.get("version")).containsExactly("1", "2");
                assertThat(history).allSatisfy(row -> assertThat(row.get("success")).isEqualTo(true));
            }
            try (var second = boot(postgres)) {
                second.getBean(Flyway.class).validate();
                var db = new JdbcTemplate(second.getBean(DataSource.class));
                assertThat(db.queryForList(HISTORY)).isEqualTo(history);
                assertThat(db.queryForObject("show transaction_isolation", String.class)).isEqualTo("read committed");
                assertThat(db.queryForObject("select count(*) from ev_mvp.slot_template", Integer.class)).isEqualTo(48);
                compareReference(postgres, db);
                try (var connection = second.getBean(DataSource.class).getConnection();
                     var statement = connection.createStatement()) {
                    statement.execute(Files.readString(REFERENCE.resolve("checks.sql")));
                    assertThat(statement.getWarnings().getMessage()).contains("MVP checks passed");
                    rejectIncompleteGroupAtCommit(connection);
                }
                assertThat(db.queryForObject("select count(*) from ev_mvp.app_user", Integer.class)).isZero();
            }
        } finally {
            TimeZone.setDefault(original);
        }
    }

    private ConfigurableApplicationContext boot(PostgreSQLContainer postgres) {
        return boot(postgres, Path.of("target", "test-mail"));
    }

    static ConfigurableApplicationContext boot(PostgreSQLContainer postgres, Path inbox) {
        return boot(postgres, inbox, "0 * * * * *");
    }

    static ConfigurableApplicationContext boot(PostgreSQLContainer postgres, Path inbox, String cron) {
        return boot(postgres, inbox, cron, "*/15 * * * * *");
    }

    static ConfigurableApplicationContext boot(PostgreSQLContainer postgres, Path inbox, String cron, String expiryCron,
                                               String... options) {
        var args = new java.util.ArrayList<>(List.of("--spring.profiles.active=test", "--server.port=0",
                "--evcharge.payment.cron=-",
                "--evcharge.refund.cron=-",
                "--evcharge.elapsed.cron=-",
                "--evcharge.prune.cron=-",
                "--evcharge.prune.batch=5",
                "--evcharge.expiry.cron=" + expiryCron,
                "--evcharge.calendar.cron=" + cron,
                "--evcharge.mail-directory=" + inbox,
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.flyway.url=" + postgres.getJdbcUrl(),
                "--spring.flyway.user=" + postgres.getUsername(),
                "--spring.flyway.password=" + postgres.getPassword()));
        args.addAll(List.of(options));
        return EvChargingApplication.start(args.toArray(String[]::new));
    }

    private void compareReference(PostgreSQLContainer postgres, JdbcTemplate migrated) throws Exception {
        // Install the untouched reference in the container's separate maintenance database.
        String url = postgres.getJdbcUrl().replace("/migration_test", "/postgres");
        var source = new DriverManagerDataSource(url, postgres.getUsername(), postgres.getPassword());
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute(Files.readString(REFERENCE.resolve("EVCharge-Final.sql")));
        }
        var expected = inventory(new JdbcTemplate(source));
        assertThat(expected).containsEntry("table", 18L).containsEntry("view", 1L);
        var upgraded = new java.util.HashMap<>(expected);
        upgraded.put("functions", (Long) expected.get("functions") + 1);
        assertThat(inventory(migrated)).isEqualTo(upgraded);
        assertThat(migrated.queryForObject("""
                select to_regprocedure('ev_mvp.interval_options(bigint,timestamptz,timestamptz,timestamptz)')
                       is not null
                """, Boolean.class)).isTrue();
        System.out.println("Verified ev_mvp inventory " + upgraded);
    }

    private Map<String, Object> inventory(JdbcTemplate db) {
        return db.queryForMap("""
                select count(*) filter (where relkind='r') as "table",
                       count(*) filter (where relkind='v') as "view",
                       count(*) filter (where relkind='i') as indexes,
                       count(*) filter (where relkind='S') as sequences,
                       (select count(*) from pg_proc where pronamespace='ev_mvp'::regnamespace) as functions,
                       (select count(*) from pg_constraint where connamespace='ev_mvp'::regnamespace) as constraints,
                       (select count(*) from pg_trigger t join pg_class c on c.oid=t.tgrelid
                        where c.relnamespace='ev_mvp'::regnamespace and not t.tgisinternal) as triggers
                from pg_class where relnamespace='ev_mvp'::regnamespace
                """);
    }

    private void rejectIncompleteGroupAtCommit(Connection connection) throws SQLException {
        connection.setAutoCommit(false);
        try (var statement = connection.createStatement()) {
            statement.execute("set local search_path to ev_mvp, pg_catalog");
            statement.executeUpdate("""
                    with actor as (
                        insert into app_user(email,password_hash,display_name)
                        values ('group@example.test','fixture','Owner') returning id
                    ), site as (
                        insert into station(owner_id,name,address,locality,city,pin_code,support_phone)
                        select id,'Site','Street','Area','City','000000','fixture' from actor returning id,owner_id
                    ), bay as (
                        insert into charger(station_id,physical_code,label,connector,supply,max_kw,fee_paise,tariff_paise_per_kwh)
                        select id,'1','Bay','CCS2','DC',60,5000,1800 from site returning id
                    )
                    insert into reservation(driver_id,charger_id,held_at,first_start,expires_at,state,
                                            connector,supply,max_kw,tariff_paise_per_kwh,accepted_version)
                    select owner_id,bay.id,now(),now()+interval '1 hour',now()+interval '5 minutes',
                           'ON_HOLD','CCS2','DC',60,1800,0 from site cross join bay
                    """);
            SQLException error = assertThrows(SQLException.class, connection::commit);
            assertThat(error.getSQLState()).isEqualTo("P0001");
            assertThat(error.getMessage()).contains("Inconsistent reservation group");
        } finally {
            connection.rollback();
        }
    }
}
