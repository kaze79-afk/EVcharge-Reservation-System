package evcharging.EV_CHARGING;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import evcharging.EV_CHARGING.payment.Gateway;
import evcharging.EV_CHARGING.payment.PaymentReconciliation;
import evcharging.EV_CHARGING.payment.mock.MockCallbacks.SignedCallback;
import evcharging.EV_CHARGING.refund.RefundWorker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.*;
import org.springframework.context.event.ApplicationEventMulticaster;
import org.springframework.core.Ordered;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

class JourneyTests extends FlowFixture {
    // Stop the response *after* the independent mock commit, before Spring handles the signed receipt.
    private static class Drop implements ApplicationListener<ApplicationEvent>, Ordered {
        SignedCallback saved;

        public int getOrder() {
            return HIGHEST_PRECEDENCE;
        }

        public void onApplicationEvent(ApplicationEvent event) {
            if (event instanceof PayloadApplicationEvent<?> payload && payload.getPayload() instanceof SignedCallback receipt) {
                saved = receipt;
                throw new Gateway.Uncertain();
            }
        }
    }

    private ApplicationEventMulticaster bus() {
        return context.getBean("applicationEventMulticaster", ApplicationEventMulticaster.class);
    }

    private JsonNode order(String actor, String id) throws Exception {
        return api(actor, "/orders/" + id, null, 200);
    }

    private void drain() {
        context.getBean(RefundWorker.class).sweep();
    }

    private void reconcile() {
        assertThat(db.queryForObject("""
                select count(*) from (
                    select interval_id from ev_mvp.reservation_item where state in ('ON_HOLD','BOOKED')
                    group by interval_id having count(*)>1
                ) duplicate_claims
                """, Integer.class)).isZero();
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.payment_order o full join ev_mock.payment p using(merchant_ref)
                where o.payment_state is distinct from 'PAID' or p.status is distinct from 'CAPTURED'
                  or (o.id,o.total_paise,o.currency,o.gateway_payment_id) is distinct from
                     (p.order_id,p.amount_paise,p.currency,p.payment_id::text)
                  or o.total_paise<>(select sum(fee_paise) from ev_mvp.reservation_item where reservation_id=o.reservation_id)
                """, Integer.class)).isZero();
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.reservation_item i join ev_mvp.payment_order o using(reservation_id)
                left join ev_mvp.refund r on r.order_id=o.id and r.item_id=i.id
                left join ev_mvp.outbox w on w.refund_id=r.id
                where (i.state in ('CANCELLED','EXPIRED'))<>(r.id is not null)
                   or (r.id is not null and (w.done_at is null or r.state<>'SUCCEEDED'))
                """, Integer.class)).isZero();
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.refund r full join ev_mock.refund m using(merchant_ref)
                left join ev_mvp.payment_order o on o.id=r.order_id
                where (r.amount_paise,r.gateway_refund_id,o.gateway_payment_id) is distinct from
                      (m.amount_paise,m.refund_id::text,m.payment_id::text)
                """, Integer.class)).isZero();
    }

    @Test
    void normalPurchaseAndHistory() throws Exception {
        var checkout = hold(driver, slots);
        var paid = api(driver, checkout + "/pay", "", 200);
        assertThat(paid.get("paidPaise").asLong()).isEqualTo(15000);
        api(other, "/checkouts", selection(slots.subList(1,2)), 409);
        db.update("insert into public.flow_clock values (?::timestamptz)", day + "T13:30:00+05:30");
        assertThat(db.queryForObject("select ev_mvp.finish_elapsed(?)", Integer.class,
                paid.get("reservationId").asLong())).isEqualTo(3);
        var items = order(driver, paid.get("orderId").asString()).get("items");
        for (var item : items) assertThat(item.get("state").asString()).isEqualTo("ELAPSED");
        change(Map.of("action","OUTAGE","version",1,"fromAt",day+"T12:00:00+05:30","reason","Closed"));
        assertThat(report().get("currentOutstandingPaise").asLong()).isZero();
        assertThat(report().get("grossPaise").asLong()).isEqualTo(15000);
        reconcile();
    }

    @Test
    void partialOutageLostAcknowledgementAndTwoRestarts() throws Exception {
        var paid = api(driver, hold(driver, slots) + "/pay", "", 200);
        String id = paid.get("orderId").asString();
        change(Map.of("action","OUTAGE","version",1,"chargerId",Long.toString(charger),"reason","Repair",
                "fromAt",day + "T12:30:00+05:30","untilAt",day + "T13:00:00+05:30"));
        var gap = order(driver, id);
        assertThat(gap.at("/items/1/state").asString()).isEqualTo("CANCELLED");
        assertThat(gap.get("outstandingPaise").asLong()).isEqualTo(5000);
        var drop = new Drop();
        bus().addApplicationListener(drop);
        drain();
        assertThat(drop.saved).isNotNull();
        assertThat(order(driver,id).at("/items/1/refundState").asString()).isEqualTo("UNKNOWN");
        boot();
        boot();
        var recovered = order(driver, id);
        for (int i : List.of(0,2)) assertThat(recovered.get("items").get(i).get("state").asString()).isEqualTo("BOOKED");
        db.update("update ev_mvp.outbox set next_run_at=now() where done_at is null");
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var gate = new java.util.concurrent.CyclicBarrier(2);
            var delayed = pool.submit(() -> {
                gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                context.publishEvent(drop.saved);
                return true;
            });
            gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
            drain();
            delayed.get(15,java.util.concurrent.TimeUnit.SECONDS);
        }
        assertThat(db.queryForObject("select count(*) from ev_mvp.gateway_event where event_id=?",
                Integer.class,json.readTree(drop.saved.body()).get("eventId").asString())).isOne();
        assertThat(order(driver, id).get("refundedPaise").asLong()).isEqualTo(5000);
        api(driver, "/orders/" + id + "/cancel-remaining", "", 200);
        drain();
        assertThat(order(driver, id).get("refundedPaise").asLong()).isEqualTo(15000);
        assertThat(report().get("netPaise").asLong()).isZero();
        assertThat(report().get("currentOutstandingPaise").asLong()).isZero();
        assertThat(grid().get(25).get("serviceBlocked").asBoolean()).isTrue();
        reconcile();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,true","false,true","true,false","false,false"})
    void lateSuccessAfterPaidReallocation(boolean lookupFirst, boolean alreadyPaid) throws Exception {
        var path = hold(driver, slots);
        var drop = new Drop();
        bus().addApplicationListener(drop);
        var pending = api(driver, path + "/pay", "", 200);
        bus().removeApplicationListener(drop);
        assertThat(pending.get("paymentState").asString()).isEqualTo("UNKNOWN");
        long id = pending.get("orderId").asLong();
        var ref = db.queryForObject("select merchant_ref from ev_mvp.payment_order where id=?", UUID.class, id);
        db.update("insert into public.flow_clock select expires_at from ev_mvp.reservation where id=?",
                pending.get("reservationId").asLong());
        // Only V1 observes the test clock. Fire the same protected function as the expiry sweep.
        assertThat(db.queryForObject("select ev_mvp.expire_hold(?)", Boolean.class,
                pending.get("reservationId").asLong())).isTrue();
        assertThat(api(driver, path, null, 200).get("state").asString()).isEqualTo("EXPIRED");
        db.update("delete from public.flow_clock");
        String newPath = hold(other, slots.subList(1,2));
        var replacement = alreadyPaid ? api(other, newPath + "/pay", "", 200) : null;
        var lookup = context.getBean(PaymentReconciliation.class);
        if (lookupFirst) lookup.check(ref);
        context.publishEvent(drop.saved);
        context.publishEvent(drop.saved);
        lookup.check(ref);
        assertThat(order(driver, Long.toString(id)).get("outstandingPaise").asLong()).isEqualTo(15000);
        drain();
        var returned = order(driver, Long.toString(id));
        assertThat(returned.get("refundedPaise").asLong()).isEqualTo(15000);
        for (var item : returned.get("items")) assertThat(item.get("state").asString()).isEqualTo("EXPIRED");
        if (!alreadyPaid) {
            assertThat(api(other,newPath,null,200).get("state").asString()).isEqualTo("ON_HOLD");
            replacement = api(other,newPath+"/pay","",200);
        }
        assertThat(order(other, replacement.get("orderId").asString()).at("/items/0/state").asString()).isEqualTo("BOOKED");
        assertThat(report().get("netPaise").asLong()).isEqualTo(5000);
        reconcile();
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void reopenBeforePendingSuccess(boolean expired) throws Exception {
        var path = hold(driver,slots);
        var drop = new Drop();
        bus().addApplicationListener(drop);
        var pending = api(driver,path+"/pay","",200);
        bus().removeApplicationListener(drop);
        change(Map.of("action","OUTAGE","version",1,"chargerId",Long.toString(charger),"reason","Repair",
                "fromAt",day+"T12:30:00+05:30","untilAt",day+"T13:00:00+05:30"));
        String rule = api(owner,site()+"/service",null,200).at("/restrictions/0/id").asString();
        api(owner,site()+"/restrictions/"+rule+"/lift",Map.of("version",0),200);
        assertThat(grid().get(25).get("canHold").asBoolean()).isTrue();
        if (expired) {
            db.update("insert into public.flow_clock select expires_at from ev_mvp.reservation where id=?",
                    pending.get("reservationId").asLong());
        }
        context.publishEvent(drop.saved);
        db.update("delete from public.flow_clock");
        var current = order(driver,pending.get("orderId").asString());
        assertThat(current.get("outstandingPaise").asLong()).isEqualTo(expired ? 15000 : 5000);
        assertThat(current.at("/items/1/state").asString()).isEqualTo("CANCELLED");
        for (int index : List.of(0,2)) {
            assertThat(current.get("items").get(index).get("state").asString()).isEqualTo(expired ? "EXPIRED" : "BOOKED");
        }
        drain();
        reconcile();
    }

    @Test
    void expireWholeGroupThenIgnoreStaleRelease() throws Exception {
        db.update("insert into public.flow_clock values (now()-interval '6 minutes')");
        var path = hold(driver,slots);
        long id = Long.parseLong(path.substring(path.lastIndexOf('/')+1));
        db.update("delete from public.flow_clock");
        String second = hold(other,slots.subList(1,2));
        assertThat(db.queryForObject("select ev_mvp.expire_hold(?)",Boolean.class,id)).isFalse();
        assertThat(api(driver,path,null,200).get("state").asString()).isEqualTo("EXPIRED");
        assertThat(grid().get(24).get("canHold").asBoolean()).isTrue();
        assertThat(grid().get(26).get("canHold").asBoolean()).isTrue();
        var paid = api(other,second+"/pay","",200);
        assertThat(db.queryForObject("select ev_mvp.expire_hold(?)",Boolean.class,id)).isFalse();
        assertThat(order(other,paid.get("orderId").asString()).at("/items/0/state").asString()).isEqualTo("BOOKED");
        reconcile();
    }

    @Test
    void releasedWhileAwaitingCapture() throws Exception {
        var path = hold(driver,slots);
        var drop = new Drop();
        bus().addApplicationListener(drop);
        var pending = api(driver,path+"/pay","",200);
        bus().removeApplicationListener(drop);
        api(driver,path+"/withdraw","",200);
        var view = order(driver,pending.get("orderId").asString());
        assertThat(view.get("reservationState").asString()).isEqualTo("CANCELLED");
        assertThat(view.get("paymentState").asString()).isEqualTo("UNKNOWN");
        context.publishEvent(drop.saved);
        drain();
        assertThat(report().get("netPaise").asLong()).isZero();
        reconcile();
    }
}
