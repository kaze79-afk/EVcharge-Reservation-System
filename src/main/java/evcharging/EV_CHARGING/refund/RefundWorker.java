package evcharging.EV_CHARGING.refund;

import evcharging.EV_CHARGING.payment.Gateway;
import evcharging.EV_CHARGING.request.CommandTransactions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile({"local", "test"})
public class RefundWorker {
    private static final Logger log = LoggerFactory.getLogger(RefundWorker.class);
    private final CommandTransactions transactions;
    private final RefundWork work;
    private final Gateway gateway;
    private final int batch;

    RefundWorker(CommandTransactions transactions, RefundWork work, Gateway gateway,
                 @Value("${evcharge.refund.batch:16}") int batch) {
        this.transactions = transactions;
        this.work = work;
        this.gateway = gateway;
        this.batch = Math.clamp(batch, 1, 100);
    }

    @Scheduled(cron = "${evcharge.refund.cron:*/5 * * * * *}")
    public void sweep() {
        var leases = transactions.execute(() -> work.claim(batch));
        for (var lease : leases) {
            try {
                deliver(lease);
            } catch (RuntimeException failure) {
                log.error("Refund task {} remains recoverable on lease expiry", lease.task(), failure);
            }
        }
    }

    private void deliver(RefundWork.Lease lease) {
        var line = transactions.execute(() -> work.current(lease));
        if (line == null) return;
        try {
            var known = gateway.lookupRefund(line.request().merchantRef());
            if (known.isEmpty() && !transactions.execute(() -> work.dispatchable(lease))) return;
            var result = known.orElseGet(() -> gateway.refund(line.request()));
            transactions.execute(() -> {
                work.complete(lease, result);
                return null;
            });
        } catch (Gateway.Uncertain timeout) {
            reschedule(lease, "UNKNOWN", "GATEWAY_UNCERTAIN");
        } catch (Gateway.Rejected rejected) {
            reschedule(lease, "REVIEW", "GATEWAY_REJECTED");
        }
    }

    private void reschedule(RefundWork.Lease lease, String state, String reason) {
        transactions.execute(() -> {
            work.retry(lease, state, reason);
            return null;
        });
    }
}
