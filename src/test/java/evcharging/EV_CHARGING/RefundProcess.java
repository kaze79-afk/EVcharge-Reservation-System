package evcharging.EV_CHARGING;

import java.util.Objects;

import evcharging.EV_CHARGING.payment.mock.MockCallbacks;
import evcharging.EV_CHARGING.refund.RefundWorker;
import org.springframework.context.PayloadApplicationEvent;

/** Separate worker JVMs see only the parent test's disposable database. */
public class RefundProcess {
    private static class StopAfterCommit extends Error {}

    public static void main(String[] args) {
        String url = Objects.requireNonNull(System.getenv("REFUND_TEST_URL"));
        String user = Objects.requireNonNull(System.getenv("REFUND_TEST_USER"));
        String password = Objects.requireNonNull(System.getenv("REFUND_TEST_PASSWORD"));
        try (var app = EvChargingApplication.start("--spring.profiles.active=test", "--server.port=0",
                "--evcharge.expiry.cron=-", "--evcharge.calendar.cron=-", "--evcharge.payment.cron=-",
                "--evcharge.elapsed.cron=-", "--evcharge.prune.cron=-",
                "--evcharge.refund.cron=-", "--evcharge.mail-directory=target/test-mail",
                "--spring.datasource.url=" + url, "--spring.datasource.username=" + user,
                "--spring.datasource.password=" + password, "--spring.flyway.url=" + url,
                "--spring.flyway.user=" + user, "--spring.flyway.password=" + password)) {
            if ("claim".equals(args[0])) {
                app.getBean(org.springframework.jdbc.core.JdbcTemplate.class)
                        .queryForList("select id from ev_mvp.claim_returns(100)");
                return;
            }
            if ("interrupt".equals(args[0])) {
                app.addApplicationListener(event -> {
                    if (event instanceof PayloadApplicationEvent<?> payload
                            && payload.getPayload() instanceof MockCallbacks.SignedCallback) throw new StopAfterCommit();
                });
            }
            app.getBean(RefundWorker.class).sweep();
            if ("interrupt".equals(args[0])) throw new AssertionError("Worker did not reach provider commit");
        } catch (StopAfterCommit expected) {
            // Leave the committed lease behind and terminate this JVM without finishing.
        }
    }
}
