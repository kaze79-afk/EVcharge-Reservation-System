package evcharging.EV_CHARGING.inventory;

import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static evcharging.EV_CHARGING.request.ApiError.*;

@Repository
public class CalendarStore {
    private final JdbcClient db;

    CalendarStore(JdbcClient db) {
        this.db = db;
    }

    // Use the caller's transaction so a failed publication cannot leave a partial calendar.
    @Transactional(propagation = Propagation.MANDATORY)
    public int fill(long charger) {
        return db.sql("select ev_mvp.fill_calendar(?)").param(charger).query(Integer.class).single();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void prepare(long charger) {
        fill(charger);
        int positions = db.sql("""
                select count(*) from ev_mvp.availability_interval
                where charger_id=? and local_day between
                  (statement_timestamp() at time zone 'Asia/Kolkata')::date and
                  (statement_timestamp() at time zone 'Asia/Kolkata')::date + 7
                """).param(charger).query(Integer.class).single();
        if (positions != 384) throw new Failure(UNAVAILABLE);
    }

    record Candidate(long id, boolean incomplete) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public int repair(long charger) {
        // An owner may be editing this charger. Let the next pass retry a busy row.
        db.sql("set local lock_timeout = '500ms'").update();
        db.sql("set local statement_timeout = '5s'").update();
        return fill(charger);
    }

    List<Candidate> batch(long after, int limit) {
        return db.sql("""
                with batch as materialized (
                    select c.id from ev_mvp.charger c join ev_mvp.station s on s.id=c.station_id
                    where c.id > ? and s.state='ACTIVE' and c.state='ACTIVE'
                    order by c.id limit ?
                )
                select b.id, (select count(*) from ev_mvp.availability_interval i
                    where i.charger_id=b.id and i.local_day between
                      (statement_timestamp() at time zone 'Asia/Kolkata')::date and
                      (statement_timestamp() at time zone 'Asia/Kolkata')::date + 7) < 384 as incomplete
                from batch b order by b.id
                """).params(after, limit).query(Candidate.class).list();
    }
}
