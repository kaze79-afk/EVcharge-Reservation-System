package evcharging.EV_CHARGING.payment;

import java.sql.SQLException;
import java.util.UUID;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static evcharging.EV_CHARGING.request.ApiError.*;

@Repository
class PaymentOrders {
    private final JdbcClient db;

    PaymentOrders(JdbcClient db) {
        this.db = db;
    }

    void lockOwned(long driver, long reservation) {
        boolean owned = db.sql("select exists(select from ev_mvp.reservation where id=? and driver_id=?)")
                .params(reservation, driver).query(Boolean.class).single();
        if (!owned) throw new Failure(NOT_FOUND);
        db.sql("select ev_mvp.lock_checkout(?)").param(reservation).query((rs, n) -> true).single();
    }

    boolean hasOrder(long reservation) {
        return db.sql("select exists(select from ev_mvp.payment_order where reservation_id=?)")
                .param(reservation).query(Boolean.class).single();
    }

    long start(long driver, long reservation) {
        try {
            return db.sql("select ev_mvp.start_payment(?,?)").params(driver, reservation).query(Long.class).single();
        } catch (DataAccessException failure) {
            if (failure.getMostSpecificCause() instanceof SQLException sql
                    && "P0001".equals(sql.getSQLState())
                    && sql.getMessage().lines().findFirst().orElse("").endsWith("Checkout no longer eligible")) {
                throw new Failure(CONFLICT);
            }
            throw failure;
        }
    }

    PaymentService.Order read(long driver, long id) {
        return db.sql("""
                select o.*, r.expires_at from ev_mvp.payment_order o
                join ev_mvp.reservation r on r.id=o.reservation_id where o.id=? and r.driver_id=?
                """).params(id, driver).query((rs, n) -> new PaymentService.Order(id,
                rs.getLong("reservation_id"), rs.getString("payment_state"),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("expires_at").toInstant(),
                new Gateway.Charge(rs.getObject("merchant_ref", UUID.class), id,
                        rs.getLong("total_paise"), rs.getString("currency"))))
                .optional().orElseThrow(() -> new Failure(NOT_FOUND));
    }

    boolean eligible(long reservation) {
        // One decision instant for the full group, sampled after lock_checkout returns.
        return db.sql("""
                with decision as (select clock_timestamp() as t)
                select count(*) > 0 and count(*) = (select count(*) from decision,
                    lateral ev_mvp.eligible_items(?, decision.t))
                from ev_mvp.reservation_item where reservation_id=?
                """).params(reservation, reservation).query(Boolean.class).single();
    }
}
