package evcharging.EV_CHARGING.inventory;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static evcharging.EV_CHARGING.inventory.DiscoveryService.*;
import static evcharging.EV_CHARGING.request.ApiError.*;

@Repository
class DiscoveryRepository {
    private static final String PUBLIC_FIELDS = """
            s.id as station_id,s.name,s.address,s.locality,s.city,s.pin_code,s.support_phone,s.zone,
            c.id as charger_id,c.label,c.connector,c.supply,c.max_kw,c.fee_paise,c.tariff_paise_per_kwh,c.version
            """;
    private final JdbcClient db;

    DiscoveryRepository(JdbcClient db) {
        this.db = db;
    }

    Instant now() {
        return db.sql("select clock_timestamp()").query(Timestamp.class).single().toInstant();
    }

    List<Match> search(Range range, Filters filters, int required, Sort sort, Page page) {
        String order = switch (sort) {
            case NAME -> "lower(name)";
            case FEE -> "fee_paise";
            case TARIFF -> "tariff_paise_per_kwh";
            case POWER -> "max_kw desc";
        };
        // Each eligible start is unique on a charger. For FULL, the count must cover
        // the whole requested window, including any positions missing from storage.
        String sql = """
                with candidates as materialized (
                    select %s
                    from ev_mvp.station s join ev_mvp.charger c on c.station_id=s.id
                    where s.state='ACTIVE' and c.state='ACTIVE'
                      and strpos(lower(concat_ws(' ',s.name,s.address,s.locality,s.city,s.pin_code)),lower(:q))>0
                      and (:connector='' or lower(c.connector)=lower(:connector))
                      and (:supply='' or c.supply=:supply)
                      and c.max_kw>=:power and c.fee_paise<=:fee and c.tariff_paise_per_kwh<=:tariff
                ), ranked as (
                    select candidates.*, a.eligible,
                           row_number() over (partition by station_id order by %s,charger_id) as choice
                    from candidates
                    cross join lateral (
                        select count(*) as eligible
                        from ev_mvp.interval_options(charger_id,:now,:start,:end) where can_hold
                    ) a
                    where a.eligible>=:required
                )
                select * from ranked where choice=1 order by %s,station_id limit :size offset :offset
                """.formatted(PUBLIC_FIELDS, order, order);
        return window(sql, range)
                .param("q", filters.q() == null ? "" : filters.q().strip())
                .param("connector", filters.connector() == null ? "" : filters.connector().strip())
                .param("supply", filters.supply() == null ? "" : filters.supply())
                .param("power", filters.minKw() == null ? java.math.BigDecimal.ZERO : filters.minKw())
                .param("fee", filters.maxFeePaise() == null ? Long.MAX_VALUE : filters.maxFeePaise())
                .param("tariff", filters.maxTariffPaisePerKwh() == null ? Long.MAX_VALUE : filters.maxTariffPaisePerKwh())
                .param("required", required).param("size", page.size()).param("offset", page.offset())
                .query((rs, row) -> new Match(station(rs), quote(rs), rs.getInt("eligible"))).list();
    }

    Detail detail(Instant now, long station, Page page) {
        return db.sql("""
                select %s from ev_mvp.station s
                left join lateral (
                    select * from ev_mvp.charger where station_id=s.id and state='ACTIVE'
                    order by id limit ? offset ?
                ) c on true
                where s.id=? and s.state='ACTIVE' order by c.id
                """.formatted(PUBLIC_FIELDS)).params(page.size(), page.offset(), station).query(rs -> {
            if (!rs.next()) throw new Failure(NOT_FOUND);
            Station site = station(rs);
            List<Quote> chargers = new ArrayList<>();
            do {
                if (rs.getString("charger_id") != null) chargers.add(quote(rs));
            } while (rs.next());
            return new Detail(now, site, page, chargers);
        });
    }

    Grid grid(Range range, long station, long charger, Long interval) {
        String sql = """
                select %s, o.*
                from ev_mvp.station s join ev_mvp.charger c on c.station_id=s.id
                left join lateral ev_mvp.interval_options(c.id,:now,:start,:end) o on true
                where s.id=:station and c.id=:charger and s.state='ACTIVE' and c.state='ACTIVE'
                """.formatted(PUBLIC_FIELDS);
        if (interval != null) sql += " and o.interval_id=:interval";
        var query = window(sql + " order by o.starts_at", range).param("station", station).param("charger", charger);
        if (interval != null) query.param("interval", interval);
        return query.query(rs -> {
            if (!rs.next()) throw new Failure(NOT_FOUND);
            Station site = station(rs);
            Quote unit = quote(rs);
            List<Slot> slots = new ArrayList<>();
            do {
                String id = rs.getString("interval_id");
                if (id == null) continue;
                Instant start = rs.getTimestamp("starts_at").toInstant();
                var local = start.atZone(ZONE);
                slots.add(new Slot(id, local.toLocalDate(), local.getHour() * 2 + local.getMinute() / 30,
                        start, rs.getString("occupancy"), rs.getBoolean("sales_paused"),
                        rs.getBoolean("service_blocked"), rs.getBoolean("can_hold")));
            } while (rs.next());
            return new Grid(range, site, unit, slots);
        });
    }

    private JdbcClient.StatementSpec window(String sql, Range range) {
        return db.sql(sql).param("now", Timestamp.from(range.serverTime()))
                .param("start", Timestamp.from(range.from())).param("end", Timestamp.from(range.until()));
    }

    private Station station(ResultSet rs) throws SQLException {
        return new Station(rs.getString("station_id"), rs.getString("name"), rs.getString("address"),
                rs.getString("locality"), rs.getString("city"), rs.getString("pin_code"),
                rs.getString("support_phone"), rs.getString("zone"));
    }

    private Quote quote(ResultSet rs) throws SQLException {
        return new Quote(rs.getString("charger_id"), rs.getString("label"), rs.getString("connector"),
                rs.getString("supply"), rs.getBigDecimal("max_kw"), rs.getLong("fee_paise"),
                rs.getLong("tariff_paise_per_kwh"), rs.getLong("version"));
    }
}
