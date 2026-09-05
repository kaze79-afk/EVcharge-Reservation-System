package evcharging.EV_CHARGING.stations;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static evcharging.EV_CHARGING.request.ApiError.*;

@Repository
class ServiceChangeRepository {
    record Unit(String id, String state, long version) {}
    record Line(long id, long reservation, boolean paid, boolean initiated, boolean started, long fee) {}
    record Restriction(String id, String chargerId, String kind, OffsetDateTime fromAt, OffsetDateTime untilAt,
                       String reason, String createdBy, OffsetDateTime liftedAt, long version) {}
    record Facts(long heldItems, long bookedItems, long interruptedItems, BigDecimal outstandingPaise) {}
    record Dashboard(StationService.Station station, List<Unit> chargers, List<Restriction> restrictions, Facts facts) {}

    private final JdbcClient db;

    ServiceChangeRepository(JdbcClient db) {
        this.db = db;
    }

    List<Unit> lockUnits(long station, Long charger) {
        return db.sql("""
                select id::text as id, state, version from ev_mvp.charger c
                where station_id=? and (?::bigint is null or id=?) order by c.id for update
                """).params(station, charger, charger).query(Unit.class).list();
    }

    Timestamp now() {
        return db.sql("select clock_timestamp()").query(Timestamp.class).single();
    }

    // Before Pay, hitting any item loses the whole group. After Pay, only overlapping items count.
    List<Line> affected(long station, ServiceChange change, Timestamp now) {
        return db.sql("""
                with live as (
                    select i.id, r.id as reservation, i.state='BOOKED' as paid,
                           r.pay_started_at is not null as initiated, a.starts_at<=:now as started,
                           i.fee_paise as fee, (a.starts_at+interval '30 minutes' > coalesce(:fromAt::timestamptz,:now)
                              and (:untilAt::timestamptz is null or a.starts_at < :untilAt::timestamptz)) as hit
                    from ev_mvp.charger c join ev_mvp.reservation_item i on i.charger_id=c.id
                    join ev_mvp.reservation r on r.id=i.reservation_id
                    join ev_mvp.availability_interval a on a.id=i.interval_id
                    where c.station_id=:station and (:charger::bigint is null or c.id=:charger)
                      and (i.state='BOOKED' or (i.state='ON_HOLD' and r.expires_at>:now))
                      and a.starts_at+interval '30 minutes'>:now
                )
                select id,reservation,paid,initiated,started,fee from
                    (select live.*, bool_or(hit) over (partition by reservation) as group_hit from live) x
                where hit or (not initiated and group_hit) order by reservation,id
                """).param("now", now).param("station", station).param("charger", change.unit())
                .param("fromAt", change.fromAt()).param("untilAt", change.untilAt()).query(Line.class).list();
    }

    record Settlement(long id, int interruptions) {}

    Settlement restrict(long owner, long station, ServiceChange change, Timestamp now) {
        boolean temporary = change.fromAt() == null;
        long id = db.sql("""
                select ev_mvp.restrict_service(?,?,?::bigint,?,coalesce(?::timestamptz,?),?::timestamptz,?)
                """).params(owner, station, change.unit(), temporary ? "OUTAGE" : change.action().name(),
                change.fromAt(), now, change.untilAt(), change.reason()).query(Long.class).single();
        // A material replacement or closure needs the same settlement, but no lasting sales rule.
        if (temporary) lift(station, id, 0);
        if (!change.action().hard()) return new Settlement(id, 0);
        int reviews = db.sql("""
                insert into ev_mvp.audit_event(actor_id,event_type,resource_type,resource_id,detail)
                select ?, 'INTERRUPTION_REVIEW','RESERVATION_ITEM',i.id::text,
                       jsonb_build_object('restrictionId',?::text)
                from ev_mvp.reservation_item i join ev_mvp.charger c on c.id=i.charger_id
                where c.station_id=? and (?::bigint is null or c.id=?) and i.interrupted_at>=?
                """).params(owner, id, station, change.unit(), change.unit(), now).update();
        return new Settlement(id, reviews);
    }

    private static final String RESTRICTIONS = """
            select id::text,charger_id::text,kind,from_at,until_at,reason,created_by::text,lifted_at,version
            from ev_mvp.restriction where station_id=?
            """;

    Restriction restriction(long station, long id) {
        return db.sql(RESTRICTIONS + " and id=?").params(station, id).query(Restriction.class)
                .optional().orElseThrow(() -> new Failure(FORBIDDEN));
    }

    void lift(long station, long id, long version) {
        int changed = db.sql("""
                update ev_mvp.restriction set lifted_at=clock_timestamp(),version=version+1
                where station_id=? and id=? and version=? and lifted_at is null
                """).params(station, id, version).update();
        if (changed != 1) throw new Failure(STALE_VERSION);
    }

    void editEquipment(ServiceChange change) {
        db.sql("""
                update ev_mvp.charger set connector=?,supply=?,max_kw=?,version=version+1 where id=?
                """).params(change.connector(), change.supply(), change.maxKw(), change.unit()).update();
    }

    void advanceHoursVersion(long charger) {
        db.sql("update ev_mvp.charger set version=version+1 where id=?").param(charger).update();
    }

    void retire(long station, Long charger, String state) {
        db.sql("""
                update ev_mvp.charger set state=case when state='DRAFT' then 'RETIRED' else ? end,
                       version=version+1 where station_id=? and (?::bigint is null or id=?) and state<>'RETIRED'
                """).params(state, station, charger, charger).update();
        if (charger == null) {
            db.sql("update ev_mvp.station set state=?,version=version+1 where id=?").params(state, station).update();
        }
    }

    void audit(long owner, long station, String detail) {
        db.sql("""
                insert into ev_mvp.audit_event(actor_id,event_type,resource_type,resource_id,detail)
                values (?,'SERVICE_CHANGE','STATION',?::text,?::jsonb)
                """).params(owner, station, detail).update();
    }

    Dashboard dashboard(StationService.Station station) {
        long id = Long.parseLong(station.id());
        var units = db.sql("select id::text,state,version from ev_mvp.charger c where station_id=? order by c.id")
                .param(id).query(Unit.class).list();
        var rules = db.sql(RESTRICTIONS + " and lifted_at is null and (until_at is null or until_at>now()) order by from_at,id")
                .param(id).query(Restriction.class).list();
        var facts = db.sql("""
                select count(*) filter (where i.state='ON_HOLD' and r.expires_at>now()) as held_items,
                       count(*) filter (where i.state='BOOKED' and a.starts_at+interval '30 minutes'>now()) as booked_items,
                       count(i.interrupted_at) as interrupted_items,
                       coalesce(sum(f.amount_paise) filter (where f.state<>'SUCCEEDED'),0) as outstanding_paise
                from ev_mvp.charger c join ev_mvp.reservation_item i on i.charger_id=c.id
                join ev_mvp.reservation r on r.id=i.reservation_id
                join ev_mvp.availability_interval a on a.id=i.interval_id
                left join ev_mvp.refund f on f.item_id=i.id
                where c.station_id=?
                """).param(id).query(Facts.class).single();
        return new Dashboard(station, units, rules, facts);
    }
}
