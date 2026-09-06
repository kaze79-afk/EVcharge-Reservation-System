package evcharging.EV_CHARGING;

import java.nio.file.Path;
import java.util.TimeZone;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.*;

class UpgradeTests {
    @Test
    void unavailableThenUpgradePopulatedV1(@TempDir Path inbox) {
        TimeZone original = TimeZone.getDefault();
        try (var pg = new PostgreSQLContainer(EvChargingApplicationTests.POSTGRES)
                .withDatabaseName("upgrade_test").withPassword(UUID.randomUUID().toString())) {
            pg.start();
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"));
            var source = new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
            var admin = new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl().replace("/upgrade_test","/postgres"),
                    pg.getUsername(),pg.getPassword()));
            admin.execute("alter database upgrade_test allow_connections false");
            try {
                assertThatThrownBy(() -> EvChargingApplicationTests.boot(pg,inbox,"-","-"))
                        .hasRootCauseInstanceOf(org.postgresql.util.PSQLException.class)
                        .hasStackTraceContaining("not currently accepting connections");
            } finally {
                admin.execute("alter database upgrade_test allow_connections true");
            }
            Flyway.configure().dataSource(source).defaultSchema("public").target("1").load().migrate();
            var db = new JdbcTemplate(source);
            db.execute("""
                    insert into ev_mvp.app_user(email,password_hash,display_name,verified_at)
                      values ('fixture@example.test','fixture','Test',now());
                    insert into ev_mvp.user_role values(1,'DRIVER'),(1,'STATION_OWNER');
                    insert into ev_mvp.station(owner_id,name,address,locality,city,pin_code,support_phone,state)
                      values (1,'Test','Road','Park','Pune','411001','1234567890','ACTIVE');
                    insert into ev_mvp.charger(station_id,physical_code,label,connector,supply,max_kw,fee_paise,
                      tariff_paise_per_kwh,state) values (1,'A','First','CCS2','DC',60,5000,1800,'ACTIVE');
                    insert into ev_mvp.charger_hours select 1,tick from ev_mvp.slot_template;
                    select ev_mvp.fill_calendar(1);
                    select ev_mvp.hold_slots(1,1,array(select id from ev_mvp.availability_interval
                      order by starts_at limit 3 offset 96),0);
                    select ev_mvp.start_payment(1,1);
                    select ev_mvp.apply_capture(merchant_ref,'fixture',total_paise,currency,now()) from ev_mvp.payment_order;
                    """);
            String snapshot = """
                    select i.id, i.interval_id, i.state, i.fee_paise, a.starts_at, o.id as order_id,
                           o.paid_paise,o.paid_at,o.gateway_payment_id
                    from ev_mvp.reservation_item i join ev_mvp.availability_interval a on a.id=i.interval_id
                    join ev_mvp.payment_order o on o.reservation_id=i.reservation_id order by i.id
                    """;
            var rows = db.queryForList(snapshot);
            assertThat(rows).hasSize(3).allSatisfy(row -> assertThat(row.get("paid_paise")).isEqualTo(15000L));
            try (var application = EvChargingApplicationTests.boot(pg,inbox,"-","-")) {
                assertThat(application.isActive()).isTrue();
                assertThat(db.queryForList("select version from public.flyway_schema_history order by installed_rank",
                        String.class)).containsExactly("1","2");
                assertThat(db.queryForList(snapshot)).isEqualTo(rows);
            }
            String key = java.util.Base64.getEncoder().encodeToString(new java.security.SecureRandom().generateSeed(32));
            try (var normal = EvChargingApplication.start("--server.port=0","--spring.profiles.active=default",
                    "--spring.config.location=classpath:/application.properties","--evcharge.jwt-key="+key,
                    "--spring.datasource.url="+pg.getJdbcUrl(),"--spring.datasource.username="+pg.getUsername(),
                    "--spring.datasource.password="+pg.getPassword(),"--evcharge.calendar.cron=-",
                    "--evcharge.expiry.cron=-","--evcharge.elapsed.cron=-","--evcharge.prune.cron=-")) {
                assertThat(normal.getBeansOfType(evcharging.EV_CHARGING.payment.Gateway.class)).isEmpty();
                var mapping = normal.getBean("requestMappingHandlerMapping",
                        org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping.class);
                var routes = mapping.getHandlerMethods().keySet().stream()
                        .flatMap(route -> route.getPatternValues().stream()).filter(path -> path.startsWith("/api/")).toList();
                assertThat(routes).hasSize(29).noneMatch(path ->
                        path.contains("mock") || path.contains("test") || path.contains("waitlist")
                                || path.contains("notification") || path.endsWith("/pay"));
            }
        } finally {
            TimeZone.setDefault(original);
        }
    }
}
