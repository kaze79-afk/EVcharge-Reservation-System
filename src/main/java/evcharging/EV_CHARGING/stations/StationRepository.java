package evcharging.EV_CHARGING.stations;

import java.util.Arrays;
import java.util.List;

import evcharging.EV_CHARGING.stations.StationInputs.Site;
import evcharging.EV_CHARGING.stations.StationInputs.Unit;
import evcharging.EV_CHARGING.stations.StationService.Charger;
import evcharging.EV_CHARGING.stations.StationService.Station;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static evcharging.EV_CHARGING.request.ApiError.*;

@Repository
class StationRepository {
    private final JdbcClient db;

    StationRepository(JdbcClient db) {
        this.db = db;
    }

    void activateStation(long id) {
        db.sql("update ev_mvp.station set state='ACTIVE', version=version+1 where id=?").param(id).update();
    }

    void activateCharger(long id) {
        db.sql("update ev_mvp.charger set state='ACTIVE', version=version+1 where id=?").param(id).update();
    }

    Station station(long owner, long id) {
        return db.sql("""
                select id::text, name, address, locality, city, pin_code, support_phone, zone, state, version
                from ev_mvp.station where owner_id=? and id=?
                """).params(owner, id).query(Station.class).optional().orElseThrow(() -> new Failure(FORBIDDEN));
    }

    Charger charger(long owner, long station, long id) {
        return db.sql("""
                select c.*, array(select tick::bigint from ev_mvp.charger_hours
                                  where charger_id=c.id order by tick) as ticks
                from ev_mvp.charger c join ev_mvp.station s on s.id=c.station_id
                where s.owner_id=? and s.id=? and c.id=?
                """).params(owner, station, id).query((rs, n) -> new Charger(
                rs.getString("id"), rs.getString("station_id"), rs.getString("physical_code"),
                rs.getString("label"), rs.getString("connector"), rs.getString("supply"),
                rs.getBigDecimal("max_kw"), rs.getLong("fee_paise"), rs.getLong("tariff_paise_per_kwh"),
                Arrays.asList((Long[]) rs.getArray("ticks").getArray()), rs.getString("state"),
                rs.getLong("version"))).optional().orElseThrow(() -> new Failure(FORBIDDEN));
    }

    String lockStation(long owner, long id, boolean exclusive) {
        return db.sql("select state from ev_mvp.station where owner_id=? and id=? "
                + (exclusive ? "for update" : "for share")).params(owner, id)
                .query(String.class).optional().orElseThrow(() -> new Failure(FORBIDDEN));
    }

    void lockCharger(long station, long id) {
        db.sql("select id from ev_mvp.charger where station_id=? and id=? for update")
                .params(station, id).query(Long.class).optional().orElseThrow(() -> new Failure(FORBIDDEN));
    }

    long insertStation(long owner, Site site) {
        return db.sql("""
                insert into ev_mvp.station(owner_id,name,address,locality,city,pin_code,support_phone)
                values (:owner,:name,:address,:locality,:city,:pinCode,:supportPhone) returning id
                """).params(site.fields()).param("owner", owner).query(Long.class).single();
    }

    void updateStation(long id, Site site) {
        db.sql("""
                update ev_mvp.station set name=:name,address=:address,locality=:locality,city=:city,
                  pin_code=:pinCode,support_phone=:supportPhone,version=version+1 where id=:id
                """).params(site.fields()).param("id", id).update();
    }

    long insertCharger(long station, Unit unit) {
        return db.sql("""
                insert into ev_mvp.charger(station_id,physical_code,label,connector,supply,max_kw,
                                           fee_paise,tariff_paise_per_kwh)
                values (?,?,?,?,?,?,?,?) on conflict (station_id,physical_code) do nothing returning id
                """).params(station, unit.physicalCode(), unit.label(), unit.connector(), unit.supply(),
                unit.maxKw(), unit.feePaise(), unit.tariffPaisePerKwh()).query(Long.class)
                .optional().orElseThrow(() -> new Failure(DUPLICATE_CODE));
    }

    void updateCharger(long id, Unit unit) {
        db.sql("""
                update ev_mvp.charger set label=?,connector=?,supply=?,max_kw=?,fee_paise=?,
                  tariff_paise_per_kwh=?,version=version+1 where id=?
                """).params(unit.label(), unit.connector(), unit.supply(), unit.maxKw(),
                unit.feePaise(), unit.tariffPaisePerKwh(), id).update();
    }

    void replaceHours(long id, List<Long> ticks) {
        db.sql("delete from ev_mvp.charger_hours where charger_id=?").param(id).update();
        if (!ticks.isEmpty()) {
            int inserted = db.sql("""
                    insert into ev_mvp.charger_hours(charger_id,tick)
                    select :id,tick from ev_mvp.slot_template where tick in (:ticks) order by tick
                    """).param("id", id).param("ticks", ticks).update();
            if (inserted != ticks.size()) throw new Failure(INTERNAL_ERROR);
        }
    }
}
