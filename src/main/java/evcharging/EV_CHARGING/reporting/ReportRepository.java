package evcharging.EV_CHARGING.reporting;

import java.util.Arrays;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static evcharging.EV_CHARGING.request.ApiError.*;

@Repository
class ReportRepository {
    private final JdbcClient db;

    ReportRepository(JdbcClient db) {
        this.db = db;
    }

    // READ COMMITTED gives one snapshot per statement. Join only the aggregated results.
    ReportService.Report snapshot(long owner, long station, ReportService.Period period) {
        return db.sql("""
                with site as (
                    select id, zone, :start::date::timestamp at time zone zone as lo,
                           :end::date::timestamp at time zone zone as hi
                    from ev_mvp.station where id=:station and owner_id=:owner
                ), scope as not materialized (
                    select r.id, s.lo, s.hi from site s join ev_mvp.charger c on c.station_id=s.id
                    join ev_mvp.reservation r on r.charger_id=c.id
                ), receipts as (
                    select count(*) as orders, coalesce(sum(o.paid_paise),0) as gross
                    from scope s join ev_mvp.payment_order o on o.reservation_id=s.id
                    where o.payment_state='PAID' and o.paid_at>=s.lo and o.paid_at<s.hi
                ), returned as (
                    select coalesce(sum(f.amount_paise),0) as paid_back
                    from scope s join ev_mvp.refund f on f.reservation_id=s.id
                    where f.state='SUCCEEDED' and f.succeeded_at>=s.lo and f.succeeded_at<s.hi
                ), liability as (
                    select coalesce(sum(f.amount_paise),0) as outstanding
                    from scope s join ev_mvp.refund f on f.reservation_id=s.id where f.state<>'SUCCEEDED'
                ), demand as (
                    select a.tick, count(*) as items
                    from scope s join ev_mvp.reservation_item i on i.reservation_id=s.id
                    join ev_mvp.availability_interval a on a.id=i.interval_id
                    where i.state in ('BOOKED','ELAPSED') and a.starts_at>=s.lo and a.starts_at<s.hi
                    group by a.tick
                )
                select zone, statement_timestamp() as as_of, orders, gross, paid_back, outstanding,
                       coalesce((select sum(items) from demand),0) as scheduled,
                       coalesce((select max(items) from demand),0) as peak,
                       array(select tick::integer from demand where items=(select max(items) from demand)
                             order by tick) as peaks
                from site cross join receipts cross join returned cross join liability
                """).param("station", station).param("owner", owner)
                .param("start", period.from()).param("end", period.until())
                .query((row, n) -> {
                    var gross = row.getBigDecimal("gross").toBigIntegerExact();
                    var returned = row.getBigDecimal("paid_back").toBigIntegerExact();
                    return new ReportService.Report(Long.toString(station), period, row.getString("zone"),
                            row.getTimestamp("as_of").toInstant(), "INR", row.getLong("orders"), gross, returned,
                            gross.subtract(returned), row.getBigDecimal("outstanding").toBigIntegerExact(),
                            row.getLong("scheduled"), row.getLong("peak"),
                            Arrays.asList((Integer[]) row.getArray("peaks").getArray()));
                }).optional().orElseThrow(() -> new Failure(FORBIDDEN));
    }
}
