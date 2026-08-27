package evcharging.EV_CHARGING.reservation;

import evcharging.EV_CHARGING.request.CommandTransactions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class CheckoutExpiry {
    private static final Logger log = LoggerFactory.getLogger(CheckoutExpiry.class);
    private final CommandTransactions transactions;
    private final CheckoutRepository repository;

    CheckoutExpiry(CommandTransactions transactions, CheckoutRepository repository) {
        this.transactions = transactions;
        this.repository = repository;
    }

    @Scheduled(cron = "${evcharge.expiry.cron:*/15 * * * * *}")
    public void sweep() {
        // Candidates are hints. Never take a header lock before the interval locks in expire_hold.
        for (long id : repository.due()) {
            try {
                transactions.execute(() -> repository.sweepOne(id));
            } catch (RuntimeException failure) {
                log.error("Could not expire checkout {}. A later pass will retry if due.", id, failure);
            }
        }
    }
}
