package evcharging.EV_CHARGING;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;

import static org.assertj.core.api.Assertions.*;

class ClockAuditTests extends PaymentFixture {
    private void at(String value) {
        db.update("update public.payment_clock set decision=?::timestamptz",value+"+05:30");
    }

    private long holdAt(int tick) {
        at("2024-12-31T10:00:00");
        db.queryForObject("select ev_mvp.fill_calendar(?)",Integer.class,charger);
        return db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                where charger_id=? and local_day='2024-12-31' and tick=?),4)
                """,Long.class,driver.id(),charger,charger,tick);
    }

    private long start(long id) {
        return db.queryForObject("select ev_mvp.start_payment(?,?)",Long.class,driver.id(),id);
    }

    @ParameterizedTest
    @CsvSource({"10:01:00,10:05:00","10:04:50,10:06:50"})
    void exactPayAllowance(String pay, String end) {
        long id = holdAt(24);
        at("2024-12-31T"+pay);
        long order = start(id);
        assertThat(db.queryForObject("""
                select expires_at=?::timestamptz from ev_mvp.reservation where id=?
                """,Boolean.class,"2024-12-31T"+end+"+05:30",id)).isTrue();
        if (end.equals("10:06:50")) {
            at("2024-12-31T10:05:30");
            assertThat(db.queryForObject("select ev_mvp.expire_hold(?)",Boolean.class,id)).isFalse();
            assertThat(start(id)).isEqualTo(order);
            assertThat(db.queryForObject("select expires_at='2024-12-31T10:06:50+05:30' from ev_mvp.reservation where id=?",
                    Boolean.class,id)).isTrue();
        }
    }

    @Test
    void sixMinuteStartClampsAndExpires() {
        holdAt(24);
        at("2024-12-31T10:24:00");
        long id = db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                where charger_id=? and local_day='2024-12-31' and tick=21),4)
                """,Long.class,driver.id(),charger,charger);
        at("2024-12-31T10:28:50");
        start(id);
        at("2024-12-31T10:30:00");
        assertThat(db.queryForObject("select ev_mvp.expire_hold(?)",Boolean.class,id)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings={"10:05:00","10:05:00.000001"})
    void deadlineRejection(String time) {
        long id = holdAt(24);
        at("2024-12-31T"+time);
        assertThatThrownBy(() -> start(id)).isInstanceOf(DataAccessException.class).hasMessageContaining("eligible");
        assertThat(db.queryForObject("select count(*) from ev_mvp.payment_order where reservation_id=?",Integer.class,id)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings={"2024-02-28","2024-02-29","2024-12-31"})
    void historicalRollover(String date) {
        at(date+"T23:59:59");
        assertThat(db.queryForObject("select ev_mvp.fill_calendar(?)",Integer.class,charger)).isEqualTo(384);
        LocalDate next = LocalDate.parse(date).plusDays(1);
        at(next+"T00:00:00");
        assertThat(db.queryForObject("select ev_mvp.fill_calendar(?)",Integer.class,charger)).isEqualTo(48);
        assertThat(db.queryForObject("""
                select count(*)=336 and min(starts_at)=ev_mvp.clock_timestamp()
                  and max(starts_at)=ev_mvp.clock_timestamp()+interval '167 hours 30 minutes'
                from ev_mvp.interval_options(?,ev_mvp.clock_timestamp())
                """,Boolean.class,charger)).isTrue();
    }

    @Test
    void leadTimeAndHiddenEdge() {
        holdAt(24);
        String group = """
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                where charger_id=? and starts_at>=?::timestamptz order by starts_at limit 2),4)
                """;
        at("2024-12-31T10:25:00.000001");
        assertThatThrownBy(() -> db.queryForObject(group,Long.class,driver.id(),charger,charger,"2024-12-31T10:30+05:30"))
                .hasMessageContaining("Unavailable");
        at("2024-12-31T10:25:00");
        db.queryForObject(group,Long.class,driver.id(),charger,charger,"2024-12-31T10:30+05:30");
        db.queryForObject(group,Long.class,driver.id(),charger,charger,"2024-12-31T23:30+05:30");
        assertThatThrownBy(() -> db.queryForObject(group,Long.class,driver.id(),charger,charger,"2025-01-06T23:30+05:30"))
                .hasMessageContaining("Unavailable");
    }
}
