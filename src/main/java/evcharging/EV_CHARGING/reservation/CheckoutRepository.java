package evcharging.EV_CHARGING.reservation;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import static evcharging.EV_CHARGING.request.ApiError.*;

@Repository
class CheckoutRepository {
    private final JdbcClient db;

    CheckoutRepository(JdbcClient db) {
        this.db = db;
    }

    static class QuoteChanged extends RuntimeException {}

    long hold(long driver, long charger, List<Long> intervals, long version) {
        // Reject foreign IDs before hold_slots expands its lock set to siblings of old holds.
        // SqlArrayValue creates and frees bigint[] on the transaction-bound JDBC connection.
        try {
            return db.sql("""
                    with selection as (select cast(? as bigint[]) as ids)
                    select ev_mvp.hold_slots(?, ?, ids, ?) from selection
                    where cardinality(ids) = (select count(*) from ev_mvp.availability_interval
                                               where charger_id=? and id=any(selection.ids)
                                                 and local_day between
                                                     (statement_timestamp() at time zone 'Asia/Kolkata')::date
                                                     and (statement_timestamp() at time zone 'Asia/Kolkata')::date + 6)
                    """).params(new SqlArrayValue("bigint", intervals.toArray()), driver, charger, version, charger)
                    .query(Long.class).optional().orElseThrow(() -> new Failure(GROUP_UNAVAILABLE));
        } catch (DataAccessException failure) {
            // V1 uses P0001 for several declared business errors. Do not turn unrelated
            // trigger errors or transient SQL states into permanent checkout conflicts.
            if (failure.getMostSpecificCause() instanceof SQLException sql) {
                if ("P0002".equals(sql.getSQLState())) throw new Failure(GROUP_UNAVAILABLE);
                if ("P0001".equals(sql.getSQLState())) {
                    String reason = sql.getMessage().lines().findFirst().orElse("");
                    if (reason.endsWith("Quote changed")) throw new QuoteChanged();
                    if (reason.endsWith("Station closed") || reason.endsWith("Unavailable or nonconsecutive group")) {
                        throw new Failure(GROUP_UNAVAILABLE);
                    }
                }
            }
            throw failure;
        }
    }

    Checkout.ReplacementQuote replacement(long charger) {
        return db.sql("""
                select c.id::text as charger_id, c.version as charger_version, c.connector, c.supply,
                       c.max_kw, c.fee_paise, c.tariff_paise_per_kwh
                from ev_mvp.charger c join ev_mvp.station s on s.id=c.station_id
                where c.id=? and c.state='ACTIVE' and s.state='ACTIVE'
                """).param(charger).query(Checkout.ReplacementQuote.class).optional()
                .orElseThrow(() -> new Failure(GROUP_UNAVAILABLE));
    }

    int withdraw(long driver, long reservation) {
        return db.sql("""
                select ev_mvp.withdraw_checkout(driver_id,id) from ev_mvp.reservation
                where driver_id=? and id=?
                """).params(driver, reservation).query(Integer.class).optional().orElseThrow(() -> new Failure(NOT_FOUND));
    }

    Checkout read(long driver, long reservation) {
        return db.sql("""
                select statement_timestamp() as server_time, r.*, i.id as item_id, i.interval_id, i.fee_paise,
                       i.state as item_state, i.end_reason as item_reason, a.starts_at
                from ev_mvp.reservation r join ev_mvp.reservation_item i on i.reservation_id=r.id
                join ev_mvp.availability_interval a on a.id=i.interval_id
                where r.driver_id=? and r.id=? order by a.starts_at
                """).params(driver, reservation).query(rs -> {
            if (!rs.next()) throw new Failure(NOT_FOUND);
            var items = new ArrayList<Checkout.Item>();
            long total = 0;
            String id = rs.getString("id");
            String charger = rs.getString("charger_id");
            String state = rs.getString("state");
            String reason = rs.getString("end_reason");
            Instant now = rs.getTimestamp("server_time").toInstant();
            Instant heldAt = rs.getTimestamp("held_at").toInstant();
            Instant expires = rs.getTimestamp("expires_at").toInstant();
            var ended = rs.getTimestamp("ended_at");
            long version = rs.getLong("accepted_version");
            String connector = rs.getString("connector");
            String supply = rs.getString("supply");
            var power = rs.getBigDecimal("max_kw");
            long tariff = rs.getLong("tariff_paise_per_kwh");
            do {
                Instant start = rs.getTimestamp("starts_at").toInstant();
                long fee = rs.getLong("fee_paise");
                if (fee > Long.MAX_VALUE - total) throw new Failure(TOTAL_OVERFLOW);
                total += fee;
                items.add(new Checkout.Item(rs.getString("item_id"), rs.getString("interval_id"), start,
                        start.plusSeconds(1800), fee, rs.getString("item_state"), rs.getString("item_reason")));
            } while (rs.next());
            return new Checkout(id, charger, state, reason, now, heldAt, expires,
                    ended == null ? null : ended.toInstant(), version, connector, supply, power, tariff,
                    List.copyOf(items), total);
        });
    }

    boolean expire(long id) {
        return db.sql("select ev_mvp.expire_hold(?)").param(id).query(Boolean.class).single();
    }

    List<Long> due() {
        return db.sql("""
                select id from ev_mvp.reservation where state='ON_HOLD' and expires_at<=statement_timestamp()
                order by expires_at,id limit 32
                """).query(Long.class).list();
    }

    boolean sweepOne(long id) {
        db.sql("set local lock_timeout = '500ms'").update();
        db.sql("set local statement_timeout = '5s'").update();
        return expire(id);
    }
}
