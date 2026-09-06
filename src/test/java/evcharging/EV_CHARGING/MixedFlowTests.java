package evcharging.EV_CHARGING;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import evcharging.EV_CHARGING.inventory.InventoryMaintenance;
import evcharging.EV_CHARGING.payment.PaymentReconciliation;
import evcharging.EV_CHARGING.refund.RefundWorker;
import evcharging.EV_CHARGING.reservation.CheckoutExpiry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MixedFlowTests extends FlowFixture {
    private Map<String,Object> outage(String from, String until) {
        return Map.of("action","OUTAGE","version",1,"reason","Test",
                "fromAt",day+"T"+from+":00+05:30","untilAt",day+"T"+until+":00+05:30");
    }

    @Test
    void twoScopesAndFutureSupply() throws Exception {
        change(Map.of("action","PAUSE_SALES","version",1,"chargerId",Long.toString(charger),"reason","Local",
                "fromAt",day+"T00:00:00+05:30","untilAt",day.plusDays(1)+"T00:00:00+05:30"));
        assertThat(grid().get(24).get("salesPaused").asBoolean()).isTrue();
        change(Map.of("action","PAUSE_SALES","version",1,"reason","Whole",
                "fromAt",day.plusDays(1)+"T00:00:00+05:30"));
        long first = charger;
        charger = Long.parseLong(api(owner,site()+"/chargers",Map.of("physicalCode","B2","label","Two",
                "connector","Type2","supply","AC","maxKw",7,"feePaise",5000,"tariffPaisePerKwh",0,
                "ticks",List.of(24)),201).get("id").asString());
        api(owner,site()+"/chargers/"+charger+"/activate",Map.of("version",0),200);
        assertThat(grid().get(24).get("canHold").asBoolean()).isTrue();
        day = day.plusDays(1);
        assertThat(grid().get(24).get("salesPaused").asBoolean()).isTrue();
        charger = first;
        assertThat(grid().get(24).get("salesPaused").asBoolean()).isTrue();
    }

    @Test
    void repeatOutageAndSeparateOutstandingCash() throws Exception {
        String id = api(driver,hold(driver,slots)+"/pay","",200).get("orderId").asString();
        change(outage("12:30","13:00"));
        change(outage("12:30","13:00"));
        context.getBean(RefundWorker.class).sweep();
        change(outage("13:00","13:30"));
        var current = report();
        assertThat(current.get("grossPaise").asLong()).isEqualTo(15000);
        assertThat(current.get("returnedPaise").asLong()).isEqualTo(5000);
        assertThat(current.get("netPaise").asLong()).isEqualTo(10000);
        assertThat(current.get("currentOutstandingPaise").asLong()).isEqualTo(5000);
        api(driver,"/orders/"+id+"/cancel-remaining","",200);
        context.getBean(RefundWorker.class).sweep();
        assertThat(report().get("netPaise").asLong()).isZero();
    }

    @Test
    void restartWithFourBacklogsAndPreserveDisputedHistory() throws Exception {
        // V1 creates historical fixtures in the disposable DB. All recovery uses application workers.
        long driverId = api(driver,"/me",null,200).get("id").asLong();
        db.update("insert into public.flow_clock values ('2024-02-28T10:00:00+05:30')");
        db.queryForObject("select ev_mvp.fill_calendar(?)",Integer.class,charger);
        for (int i=0; i<4; i++) {
            long reservation = db.queryForObject("""
                    select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                    where charger_id=? and local_day=date '2024-02-28'+? and tick=24),1)
                    """,Long.class,driverId,charger,charger,i);
            if (i==0) continue;
            long order = db.queryForObject("select ev_mvp.start_payment(?,?)",Long.class,driverId,reservation);
            if (i==1) continue;
            db.queryForObject("""
                    select ev_mvp.apply_capture(merchant_ref,gen_random_uuid()::text,total_paise,currency,ev_mvp.clock_timestamp())
                    from ev_mvp.payment_order where id=?
                    """,String.class,order);
            if (i==3) {
                db.queryForObject("select ev_mvp.cancel_remaining(?,?)",Integer.class,driverId,reservation);
                db.update("update ev_mvp.refund set state='REVIEW' where order_id=?",order);
            }
        }
        db.update("delete from public.flow_clock");
        var paid = api(driver,hold(driver,slots)+"/pay","",200);
        api(driver,"/orders/"+paid.get("orderId").asString()+"/cancel-remaining","",200);
        boot();
        context.getBean(CheckoutExpiry.class).sweep();
        context.getBean(InventoryMaintenance.class).finishElapsed();
        context.getBean(PaymentReconciliation.class).sweep();
        context.getBean(RefundWorker.class).sweep();
        var cleanup = context.getBean(InventoryMaintenance.class);
        cleanup.prune();
        cleanup.prune();
        db.queryForObject("select ev_mvp.prune_unused_intervals(date '2024-04-01',5000)",Integer.class);
        assertThat(db.queryForList("""
                select i.state from ev_mvp.reservation_item i join ev_mvp.availability_interval a on a.id=i.interval_id
                where i.charger_id=? and a.local_day<date '2024-04-01' order by a.starts_at
                """,String.class,charger)).containsExactly("EXPIRED","EXPIRED","ELAPSED","CANCELLED");
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.payment_order o join ev_mvp.reservation r on r.id=o.reservation_id
                where r.charger_id=? and o.payment_state='UNKNOWN'
                """,Integer.class,charger)).isOne();
        assertThat(report().get("currentOutstandingPaise").asLong()).isEqualTo(5000);
        assertThat(report().get("returnedPaise").asLong()).isEqualTo(15000);
    }

    @Test
    void competingGroupsOwnerAndSweeps() throws Exception {
        var change = outage("12:30","13:00");
        var plan = api(owner,site()+"/changes/preview",change,200);
        var gate = new CyclicBarrier(4);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var first = pool.submit(() -> {
                gate.await(5,TimeUnit.SECONDS);
                return send(driver,"/checkouts","POST",UUID.randomUUID(),selection(slots.subList(0,2))).statusCode();
            });
            var second = pool.submit(() -> {
                gate.await(5,TimeUnit.SECONDS);
                return send(other,"/checkouts","POST",UUID.randomUUID(),selection(slots.subList(1,3).reversed())).statusCode();
            });
            var closure = pool.submit(() -> {
                gate.await(5,TimeUnit.SECONDS);
                return api(owner,site()+"/changes",Map.of("change",change,"emergency",true,
                        "previewToken",plan.get("previewToken").asString()),200);
            });
            gate.await(5,TimeUnit.SECONDS);
            context.getBean(CheckoutExpiry.class).sweep();
            context.getBean(InventoryMaintenance.class).finishElapsed();
            var replies = List.of(first.get(30,TimeUnit.SECONDS),second.get(30,TimeUnit.SECONDS));
            closure.get(30,TimeUnit.SECONDS);
            assertThat(replies).allMatch(status -> status==409 || status==201).contains(409);
            var states = db.queryForList("select state from ev_mvp.reservation_item where charger_id=?",String.class,charger);
            assertThat(states).hasSize(replies.contains(201) ? 2 : 0).allMatch("CANCELLED"::equals);
        }
    }

    @Test
    void dualRoleAndForeignScope() throws Exception {
        long actor = api(driver,"/me",null,200).get("id").asLong();
        db.update("insert into ev_mvp.user_role values (?,'STATION_OWNER')",actor);
        api(driver,site(),null,403);
        api(driver,site()+"/changes/preview",Map.of("action","RETIRE_CLOSE","version",1,"reason","Test"),403);
        api(driver,site()+"/report?year=2025",null,403);
        var own = api(driver,"/owner/stations",Map.of("name","Dual","address","Road","locality","Park","city","Pune",
                "pinCode","411001","supportPhone","+918888888888"),201);
        api(driver,"/owner/stations/"+own.get("id").asString(),null,200);
        var injected = new java.util.HashMap<>(selection(slots));
        injected.put("driverId",actor);
        api(driver,"/checkouts",injected,400);
        hold(driver,slots);
    }

    @Test
    void serverDeadlineIgnoresClientDateAndRecoversAfterRestart() throws Exception {
        var key = UUID.randomUUID();
        var skewed = java.net.http.HttpRequest.newBuilder(java.net.URI.create(base+"/checkouts"))
                .timeout(java.time.Duration.ofSeconds(20)).header("Date","Mon, 01 Jan 2024 00:00:00 GMT")
                .header("Authorization","Bearer "+driver).header("Content-Type","application/json")
                .header("Idempotency-Key",key.toString())
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json.writeValueAsString(selection(slots)))).build();
        var response = client.send(skewed,java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(201);
        var first = json.readTree(response.body());
        assertThat(java.time.Instant.parse(first.get("heldAt").asString()).plusSeconds(300))
                .isEqualTo(java.time.Instant.parse(first.get("expiresAt").asString()));
        boot();
        var replay = send(driver,"/checkouts","POST",key,selection(slots));
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json.readTree(replay.body()).get("expiresAt")).isEqualTo(first.get("expiresAt"));
    }
}
