package evcharging.EV_CHARGING;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import evcharging.EV_CHARGING.payment.PaymentReconciliation;
import evcharging.EV_CHARGING.refund.RefundWorker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class RecoveryFlowTests extends FlowFixture {
    @ParameterizedTest
    @ValueSource(strings={"DECLINE","UNAVAILABLE","LOSE_REPLY"})
    void payFaultAndRecovery(String mode) throws Exception {
        String path = hold(driver,slots)+"/pay";
        boot(mode);
        var first = api(driver,path,"",200);
        String id = first.get("orderId").asString();
        boolean decline = mode.equals("DECLINE");
        assertThat(first.get("paymentState").asString()).isEqualTo(decline ? "FAILED" : "UNKNOWN");
        if (decline) assertThat(first.get("reservationState").asString()).isEqualTo("CANCELLED");
        if (mode.equals("UNAVAILABLE")) {
            db.update("insert into public.flow_clock select expires_at from ev_mvp.reservation where id=?",
                    first.get("reservationId").asLong());
            assertThat(db.queryForObject("select ev_mvp.expire_hold(?)",Boolean.class,first.get("reservationId").asLong()))
                    .isTrue();
            db.update("delete from public.flow_clock");
        }
        boot();
        for (int i=0; i<2; i++) {
            db.update("update ev_mvp.payment_order set next_check_at=now() where id=? and payment_state in ('PENDING','UNKNOWN')",Long.valueOf(id));
            context.getBean(PaymentReconciliation.class).sweep();
        }
        var retry = api(driver,path,"",200);
        assertThat(retry.get("orderId").asString()).isEqualTo(id);
        assertThat(retry.get("paymentState").asString()).isEqualTo(mode.equals("LOSE_REPLY") ? "PAID" :
                first.get("paymentState").asString());
        if (mode.equals("UNAVAILABLE")) {
            assertThat(retry.get("reservationState").asString()).isEqualTo("EXPIRED");
            assertThat(db.queryForObject("select next_check_at>now() from ev_mvp.payment_order where id=?",
                    Boolean.class,Long.valueOf(id))).isTrue();
        }
        assertThat(db.queryForObject("select count(*) from ev_mock.payment where order_id=?",Integer.class,
                Long.valueOf(id))).isEqualTo(mode.equals("UNAVAILABLE") ? 0 : 1);
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void restartBetweenOrderAndDispatch(boolean expired) throws Exception {
        String path = hold(driver,slots);
        long id = Long.parseLong(path.substring(path.lastIndexOf('/')+1));
        long order = db.queryForObject("select ev_mvp.start_payment(driver_id,id) from ev_mvp.reservation where id=?",
                Long.class,id);
        if (expired) {
            db.update("insert into public.flow_clock select expires_at from ev_mvp.reservation where id=?",id);
            db.queryForObject("select ev_mvp.expire_hold(?)",Boolean.class,id);
            db.update("delete from public.flow_clock");
        }
        boot();
        context.getBean(PaymentReconciliation.class).check(db.queryForObject(
                "select merchant_ref from ev_mvp.payment_order where id=?",UUID.class,order));
        var retry = api(driver,path+"/pay","",200);
        assertThat(retry.get("paymentState").asString()).isEqualTo("UNKNOWN");
        assertThat(db.queryForObject("select count(*) from ev_mock.payment where order_id=?",Integer.class,order)).isZero();
    }

    @Test
    void refundBacklogAndRecovery() throws Exception {
        var paid = api(driver,hold(driver,slots)+"/pay","",200);
        String path = "/orders/"+paid.get("orderId").asString();
        api(driver,path+"/cancel-remaining","",200);
        boot("UNAVAILABLE");
        for (int i=1; i<=3; i++) {
            db.update("update ev_mvp.outbox set next_run_at=now() where done_at is null");
            context.getBean(RefundWorker.class).sweep();
            assertThat(db.queryForObject("""
                    select count(*) from ev_mvp.outbox where done_at is null and next_run_at>now()
                    and lease_token is null and last_error='GATEWAY_UNCERTAIN' and tries=?
                    """,Integer.class,i)).isEqualTo(3);
            assertThat(report().get("currentOutstandingPaise").asLong()).isEqualTo(15000);
        }
        boot();
        db.update("update ev_mvp.outbox set next_run_at=now() where done_at is null");
        context.getBean(RefundWorker.class).sweep();
        assertThat(api(driver,path,null,200).get("refundedPaise").asLong()).isEqualTo(15000);
    }

    @Test
    void ownerAndSixCancellations() throws Exception {
        var paid = api(driver,hold(driver,slots)+"/pay","",200);
        String path = "/orders/"+paid.get("orderId").asString();
        var change = Map.of("action","OUTAGE","fromAt",day+"T12:30:00+05:30",
                "untilAt",day+"T13:00:00+05:30","version",1,"reason","Repair");
        var preview = api(owner,site()+"/changes/preview",change,200);
        var gate = new CyclicBarrier(7);
        try (var pool = Executors.newFixedThreadPool(7)) {
            var outage = pool.submit(() -> {
                gate.await(5,TimeUnit.SECONDS);
                return api(owner,site()+"/changes",Map.of("emergency",true,"change",change,
                        "previewToken",preview.get("previewToken").asString()),200);
            });
            var replies = new java.util.ArrayList<Future<Integer>>();
            for (int i=0; i<6; i++) replies.add(pool.submit(() -> {
                gate.await(5,TimeUnit.SECONDS);
                return send(driver,path+"/cancel-remaining","POST",UUID.randomUUID(),"").statusCode();
            }));
            outage.get(25,TimeUnit.SECONDS);
            int winners = 0;
            for (var reply : replies) {
                int status = reply.get(25,TimeUnit.SECONDS);
                assertThat(status).isIn(200,409);
                if (status==200) winners++;
            }
            assertThat(winners).isOne();
        }
        assertThat(report().get("currentOutstandingPaise").asLong()).isEqualTo(15000);
        context.getBean(RefundWorker.class).sweep();
        assertThat(report().get("netPaise").asLong()).isZero();
    }

    private int blockedBy(int pid) {
        long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
        do {
            var ids = db.queryForList("""
                    select pid from pg_stat_activity where datname=current_database() and ?=any(pg_blocking_pids(pid))
                    """,Integer.class,pid);
            if (!ids.isEmpty()) return ids.getFirst();
            java.util.concurrent.locks.LockSupport.parkNanos(10000000);
        } while (System.nanoTime()<end);
        throw new AssertionError("Missing lock wait");
    }

    @Test
    void dispatchWaitAllowsWithdrawalWithoutInventoryLocks() throws Exception {
        String path = hold(driver,slots);
        try (var pool = Executors.newSingleThreadExecutor();
             var connection = db.getDataSource().getConnection();
             var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("lock table ev_mock.payment in access exclusive mode");
            var pid = statement.executeQuery("select pg_backend_pid()");
            pid.next();
            var waiting = pool.submit(() -> api(driver,path+"/pay","",200));
            try {
                int gateway = blockedBy(pid.getInt(1));
                assertThat(db.queryForObject("""
                        select count(*) from pg_locks l join pg_class c on c.oid=l.relation
                        where l.pid=? and c.relnamespace='ev_mvp'::regnamespace
                        """, Integer.class,gateway)).isZero();
                assertThat(context.getBean(com.zaxxer.hikari.HikariDataSource.class).getHikariPoolMXBean()
                        .getActiveConnections()).isEqualTo(2);
                api(driver,path+"/withdraw","",200);
            } finally {
                connection.rollback();
            }
            assertThat(waiting.get(15,TimeUnit.SECONDS).get("outstandingPaise").asLong()).isEqualTo(15000);
        }
        context.getBean(RefundWorker.class).sweep();
        assertThat(report().get("netPaise").asLong()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void forceBothGroupWinners(boolean reverse) throws Exception {
        var ab = selection(slots.subList(0,2));
        var cb = selection(slots.subList(1,3).reversed());
        try (var pool = Executors.newFixedThreadPool(2);
             var connection = db.getDataSource().getConnection();
             var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("lock table ev_mvp.audit_event in share mode");
            var pid = statement.executeQuery("select pg_backend_pid()");
            pid.next();
            var first = pool.submit(() -> api(driver,"/checkouts",reverse ? cb : ab,201));
            Future<?> second;
            try {
                int winner = blockedBy(pid.getInt(1));
                second = pool.submit(() -> api(other,"/checkouts",reverse ? ab : cb,409));
                blockedBy(winner);
            } finally {
                connection.rollback();
            }
            assertThat(first.get(15,TimeUnit.SECONDS).get("items").size()).isEqualTo(2);
            second.get(15,TimeUnit.SECONDS);
            assertThat(grid().get(reverse ? 24 : 26).get("canHold").asBoolean()).isTrue();
        }
    }

    @Test
    void multipleChargersRetireAndPaymentsStayTraceable() throws Exception {
        String id = api(owner,site()+"/chargers",Map.of("physicalCode","B2","label","Two","connector","Type2",
                "supply","AC","maxKw",7,"feePaise",5000,"tariffPaisePerKwh",0,"ticks",java.util.List.of(24)),201)
                .get("id").asString();
        api(owner,site()+"/chargers/"+id+"/activate",Map.of("version",0),200);
        api(driver,hold(driver,slots)+"/pay","",200);
        String slot = api(null,"/stations/"+station+"/chargers/"+id+"/intervals?date="+day,null,200)
                .at("/intervals/24/intervalId").asString();
        var second = api(other,"/checkouts",Map.of("chargerId",id,"intervalIds",java.util.List.of(slot),
                "acceptedChargerVersion",1),201);
        boot("LOSE_REPLY");
        var pending = api(other,"/checkouts/"+second.get("reservationId").asString()+"/pay","",200);
        boot();
        change(Map.of("action","RETIRE_CLOSE","version",1,"reason","Closed"));
        assertThat(report().get("currentOutstandingPaise").asLong()).isEqualTo(15000);
        var ref = db.queryForObject("select merchant_ref from ev_mvp.payment_order where id=?",UUID.class,
                pending.get("orderId").asLong());
        context.getBean(PaymentReconciliation.class).check(ref);
        assertThat(report().get("currentOutstandingPaise").asLong()).isEqualTo(20000);
        context.getBean(RefundWorker.class).sweep();
        assertThat(report().get("netPaise").asLong()).isZero();
    }
}
