package evcharging.EV_CHARGING.inventory;

import evcharging.EV_CHARGING.request.CommandTransactions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
class CalendarRepair {
    private static final Logger log = LoggerFactory.getLogger(CalendarRepair.class);
    private static final int BATCH = 32;
    private final CalendarStore calendar;
    private final CommandTransactions transactions;
    private long cursor;

    CalendarRepair(CalendarStore calendar, CommandTransactions transactions) {
        this.calendar = calendar;
        this.transactions = transactions;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(cron = "${evcharge.calendar.cron:0 * * * * *}", zone = "Asia/Kolkata")
    synchronized void repair() {
        var batch = calendar.batch(cursor, BATCH);
        for (var candidate : batch) {
            if (candidate.incomplete()) {
                try {
                    int added = transactions.execute(() -> calendar.repair(candidate.id()));
                    log.info("Calendar repair for charger {} added {} intervals", candidate.id(), added);
                } catch (RuntimeException failure) {
                    log.error("Calendar repair failed for charger {}. Will retry next pass.", candidate.id(), failure);
                }
            }
            cursor = candidate.id();
        }
        if (batch.size() < BATCH) cursor = 0;
    }
}
