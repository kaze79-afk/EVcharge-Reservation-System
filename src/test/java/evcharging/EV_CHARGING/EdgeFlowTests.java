package evcharging.EV_CHARGING;

import java.util.*;
import evcharging.EV_CHARGING.payment.Gateway;
import evcharging.EV_CHARGING.refund.RefundWorker;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EdgeFlowTests extends FlowFixture {
    @Test
    void unsupportedContentTypeReturnsCorrelatedTransportError() throws Exception {
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/checkouts"))
                .timeout(java.time.Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + driver)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "text/plain")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json.writeValueAsString(selection(slots))))
                .build();
        var response = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(415);
        var error = json.readTree(response.body());
        assertThat(error.get("code").asString()).isEqualTo("UNSUPPORTED_MEDIA_TYPE");
        assertThat(response.headers().firstValue("X-Correlation-ID"))
                .contains(error.get("correlationId").asString());
        assertThat(db.queryForObject("select count(*) from ev_mvp.reservation where charger_id=?",
                Integer.class, charger)).isZero();
        assertThat(api(driver, "/me", null, 200).get("id").asString()).isNotBlank();
    }

    @Test
    void signedDuplicateAfterSettlementAndForeignKeyReplay() throws Exception {
        String path = hold(driver,slots);
        UUID pay = UUID.randomUUID();
        var response = send(driver,path+"/pay","POST",pay,"");
        assertThat(response.statusCode()).isEqualTo(200);
        long id = json.readTree(response.body()).get("orderId").asLong();
        assertThat(send(other,path+"/pay","POST",pay,"").statusCode()).isEqualTo(404);
        UUID cancel = UUID.randomUUID();
        String endpoint = "/orders/"+id+"/cancel-remaining";
        assertThat(send(driver,endpoint,"POST",cancel,"").statusCode()).isEqualTo(200);
        assertThat(send(other,endpoint,"POST",cancel,"").statusCode()).isEqualTo(404);
        context.getBean(RefundWorker.class).sweep();
        var reference = db.queryForObject("select merchant_ref from ev_mvp.payment_order where id=?",UUID.class,id);
        var provider = context.getBean(Gateway.class);
        var original = provider.lookup(reference).orElseThrow();
        assertThat(provider.pay(original.charge())).isEqualTo(original);
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.gateway_event where object_ref=? and outcome='DUPLICATE'
                """,Integer.class,reference.toString())).isOne();
        assertThat(report().get("netPaise").asLong()).isZero();
        assertThat(report().get("returnedPaise").asLong()).isEqualTo(15000);
    }

    @Test
    void exactlyOneReceiptAcrossYearEnd() throws Exception {
        long actor = api(driver,"/me",null,200).get("id").asLong();
        db.update("insert into public.flow_clock values ('2024-12-31T23:59:59+05:30')");
        db.queryForObject("select ev_mvp.fill_calendar(?)",Integer.class,charger);
        long reservation = db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                  where charger_id=? and local_day='2025-01-01' and tick between 24 and 26),1)
                """,Long.class,actor,charger,charger);
        long order = db.queryForObject("select ev_mvp.start_payment(?,?)",Long.class,actor,reservation);
        db.queryForObject("""
                select ev_mvp.apply_capture(merchant_ref,gen_random_uuid()::text,total_paise,currency,ev_mvp.clock_timestamp())
                from ev_mvp.payment_order where id=?
                """,String.class,order);
        db.queryForObject("""
                select ev_mvp.cancel_items(id,'LOSS',first_start,first_start+interval '30 minutes')
                from ev_mvp.reservation where id=?
                """,Integer.class,reservation);
        db.update("update public.flow_clock set t='2025-01-01T00:00:00+05:30'");
        var claim = db.queryForMap("select id,lease_token from ev_mvp.claim_returns(1)");
        assertThat(db.queryForObject("select ev_mvp.finish_return(?,?,?)",Boolean.class,
                claim.get("id"),claim.get("lease_token"),UUID.randomUUID().toString())).isTrue();
        for (String q : List.of("month=2024-12","year=2024","from=2024-12-31&until=2025-01-01")) {
            assertThat(api(owner,site()+"/report?"+q,null,200).get("netPaise").asLong()).isEqualTo(15000);
        }
        for (String q : List.of("month=2025-01","year=2025","from=2025-01-01&until=2025-01-02")) {
            assertThat(api(owner,site()+"/report?"+q,null,200).get("netPaise").asLong()).isEqualTo(-5000);
        }
    }

    @Test
    void repairPreservesHoldBookingAndSplitHours() throws Exception {
        change(Map.of("action","HOURS","version",1,"chargerId",Long.toString(charger),
                "reason","Split shift","ticks",List.of(0,24,25,26,47)));
        for (int i=0;i<2;i++) {
            var positions = grid();
            for (int tick : List.of(0,24,25,26,47)) assertThat(positions.get(tick).get("canHold").asBoolean()).isTrue();
            assertThat(positions.get(1).get("canHold").asBoolean()).isFalse();
            day = day.plusDays(1);
        }
        day = day.minusDays(2);
        var input = new HashMap<>(selection(slots.subList(0,1)));
        input.put("acceptedChargerVersion",2);
        String path = "/checkouts/"+api(driver,"/checkouts",input,201).get("reservationId").asString();
        input.put("intervalIds",slots.subList(1,2));
        var pay = api(other,"/checkouts",input,201);
        String order = api(other,"/checkouts/"+pay.get("reservationId").asString()+"/pay","",200).get("orderId").asString();
        db.update("delete from ev_mvp.availability_interval where id=?",Long.valueOf(slots.get(2)));
        assertThat(grid().size()).isEqualTo(47);
        boot();
        assertThat(grid().size()).isEqualTo(48);
        assertThat(api(driver,path,null,200).get("state").asString()).isEqualTo("ON_HOLD");
        assertThat(api(other,"/orders/"+order,null,200).at("/items/0/state").asString()).isEqualTo("BOOKED");
    }
}
