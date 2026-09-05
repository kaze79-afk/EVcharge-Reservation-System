package evcharging.EV_CHARGING.inventory;

import evcharging.EV_CHARGING.request.CommandTransactions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class InventoryMaintenance {
    private static final Logger log = LoggerFactory.getLogger(InventoryMaintenance.class);
    private final CommandTransactions transactions;
    private final JdbcClient db;
    private final int pruneBatch;

    InventoryMaintenance(CommandTransactions transactions, JdbcClient db,
                         @Value("${evcharge.prune.batch:1000}") int pruneBatch) {
        this.transactions = transactions;
        this.db = db;
        this.pruneBatch = Math.clamp(pruneBatch, 1, 5000);
    }

    @Scheduled(cron = "${evcharge.elapsed.cron:7 * * * * *}", zone = "Asia/Kolkata")
    public void finishElapsed() {
        // Only find candidates here. V1 locks each checkout and rechecks the actual end time.
        var due = db.sql("""
                select i.reservation_id from ev_mvp.reservation_item i
                join ev_mvp.availability_interval a on a.id=i.interval_id
                where i.state='BOOKED' and a.starts_at<=statement_timestamp()-interval '30 minutes'
                group by i.reservation_id order by min(a.starts_at),i.reservation_id limit 32
                """).query(Long.class).list();
        for (long id : due) {
            try {
                transactions.execute(() -> db.sql("select ev_mvp.finish_elapsed(?)")
                        .param(id).query(Integer.class).single());
            } catch (RuntimeException failure) {
                log.error("Elapsed update failed for checkout {}. Will retry if still due.", id, failure);
            }
        }
    }

    @Scheduled(cron = "${evcharge.prune.cron:37 */15 * * * *}", zone = "Asia/Kolkata")
    public void prune() {
        int deleted = transactions.execute(() -> db.sql("""
                select ev_mvp.prune_unused_intervals((statement_timestamp() at time zone 'Asia/Kolkata')::date,?)
                """).param(pruneBatch).query(Integer.class).single());
        if (deleted > 0) log.info("Pruned {} unused historical intervals", deleted);
    }
}
