package evcharging.EV_CHARGING.payment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static evcharging.EV_CHARGING.request.ApiError.*;

@Repository
class DriverOrderRepository {
    private static final int PAGE = 10;
    private final JdbcClient db;

    DriverOrderRepository(JdbcClient db) {
        this.db = db;
    }

    long cancel(long driver, long order) {
        int changed = db.sql("""
                select ev_mvp.cancel_remaining(r.driver_id,r.id) from ev_mvp.payment_order o
                join ev_mvp.reservation r on r.id=o.reservation_id where o.id=? and r.driver_id=?
                """).params(order, driver).query(Integer.class).optional().orElseThrow(() -> new Failure(NOT_FOUND));
        if (changed == 0) throw new Failure(NO_REMAINING_BOOKINGS);
        return order;
    }

    DriverOrder detail(long driver, long id) {
        return read(driver, id, 0).stream().findFirst().orElseThrow(() -> new Failure(NOT_FOUND));
    }

    DriverOrder.History history(long driver, long before) {
        var rows = read(driver, 0, before);
        boolean more = rows.size() > PAGE;
        return new DriverOrder.History(more ? List.copyOf(rows.subList(0, PAGE)) : rows,
                more ? rows.get(PAGE - 1).orderId() : null);
    }

    // Page owned headers first. One statement keeps every fee, item and refund on the same snapshot.
    private List<DriverOrder> read(long driver, long id, long before) {
        return db.sql("""
                with owned as (
                    select o.* from ev_mvp.payment_order o join ev_mvp.reservation r on r.id=o.reservation_id
                    where r.driver_id=? and (?=0 or o.id=?) and (?=0 or o.id<?)
                    order by o.id desc limit ?
                )
                select o.id as order_id, r.id as reservation_id, c.station_id, s.name, c.id as charger_id,
                       c.label, r.connector,r.supply,r.max_kw,r.tariff_paise_per_kwh,
                       statement_timestamp() as server_time,o.created_at,r.expires_at,r.state,r.end_reason,
                       v.payment_state,v.display_state,o.currency,v.total_paise,o.paid_paise,o.paid_at,
                       v.refunded_paise,v.outstanding_paise,i.id as item_id,i.interval_id,a.starts_at,
                       i.fee_paise,i.state as item_state,i.end_reason as item_reason,i.interrupted_at,
                       f.state as refund_state,f.amount_paise,f.reason,f.succeeded_at
                from owned o join ev_mvp.order_status v on v.order_id=o.id
                join ev_mvp.reservation r on r.id=o.reservation_id
                join ev_mvp.charger c on c.id=r.charger_id join ev_mvp.station s on s.id=c.station_id
                join ev_mvp.reservation_item i on i.reservation_id=r.id
                join ev_mvp.availability_interval a on a.id=i.interval_id
                left join ev_mvp.refund f on f.order_id=o.id and f.item_id=i.id
                order by o.id desc,a.starts_at
                """).params(driver, id, id, before, before, PAGE + 1).query(rs -> {
            var orders = new ArrayList<DriverOrder>();
            boolean next = rs.next();
            while (next) {
                long order = rs.getLong("order_id");
                var items = new ArrayList<DriverOrder.Item>();
                var header = header(rs, items);
                do {
                    var start = time(rs, "starts_at");
                    items.add(new DriverOrder.Item(rs.getString("item_id"), rs.getString("interval_id"),
                            start, start.plusSeconds(1800), rs.getLong("fee_paise"), rs.getString("item_state"),
                            rs.getString("item_reason"), time(rs, "interrupted_at"), rs.getString("refund_state"),
                            rs.getObject("amount_paise", Long.class), rs.getString("reason"), time(rs, "succeeded_at")));
                    next = rs.next();
                } while (next && rs.getLong("order_id") == order);
                orders.add(header);
            }
            return List.copyOf(orders);
        });
    }

    private DriverOrder header(ResultSet rs, List<DriverOrder.Item> items) throws SQLException {
        return new DriverOrder(rs.getString("order_id"), rs.getString("reservation_id"), rs.getString("station_id"),
                rs.getString("name"), rs.getString("charger_id"), rs.getString("label"), rs.getString("connector"),
                rs.getString("supply"), rs.getBigDecimal("max_kw"), rs.getLong("tariff_paise_per_kwh"),
                time(rs, "server_time"), time(rs, "created_at"), time(rs, "expires_at"), rs.getString("state"),
                rs.getString("end_reason"), rs.getString("payment_state"), rs.getString("display_state"),
                rs.getString("currency"), rs.getLong("total_paise"), rs.getObject("paid_paise", Long.class),
                time(rs, "paid_at"), rs.getLong("refunded_paise"), rs.getLong("outstanding_paise"),
                java.util.Collections.unmodifiableList(items));
    }

    private Instant time(ResultSet rs, String field) throws SQLException {
        var value = rs.getTimestamp(field);
        return value == null ? null : value.toInstant();
    }
}
