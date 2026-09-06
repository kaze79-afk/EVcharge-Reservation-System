package evcharging.EV_CHARGING;

import java.util.*;
import java.util.concurrent.*;

import evcharging.EV_CHARGING.refund.RefundWorker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class FlowMatrixTests extends FlowFixture {
    private <T> List<T> together(int size, Callable<T> operation) throws Exception {
        var gate = new CyclicBarrier(size);
        try (var pool = Executors.newFixedThreadPool(size)) {
            var work = new ArrayList<Future<T>>();
            for (int i=0; i<size; i++) work.add(pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return operation.call();
            }));
            var answers = new ArrayList<T>();
            for (var job : work) answers.add(job.get(40, TimeUnit.SECONDS));
            return answers;
        }
    }

    private int count(String table) {
        return db.queryForObject("select count(*) from ev_mvp." + table + " where charger_id=?", Integer.class, charger);
    }

    @Test
    void roleMatrix() throws Exception {
        for (String method : List.of("GET","POST","PUT")) {
            var routes = switch (method) {
                case "GET" -> List.of("/checkouts/1","/orders","/orders/1",site(),site()+"/chargers/"+charger,
                        site()+"/service",site()+"/report?year=2025");
                case "POST" -> List.of("/checkouts","/checkouts/1/withdraw","/checkouts/1/pay","/orders/1/cancel-remaining",
                        "/owner/stations",site()+"/activate",site()+"/chargers",site()+"/chargers/"+charger+"/activate",
                        site()+"/changes/preview",site()+"/changes",site()+"/restrictions/1/lift");
                default -> List.of(site(),site()+"/chargers/"+charger);
            };
            for (String path : routes) {
                String wrong = path.startsWith("/owner") ? driver : owner;
                for (String actor : Arrays.asList(null, wrong)) {
                    var result = send(actor,path,method,UUID.randomUUID(),method.equals("GET") ? null : "{}");
                    assertThat(result.statusCode()).as(method+" "+path).isEqualTo(actor == null ? 401 : 403);
                }
            }
        }
        assertThat(count("reservation")).isZero();
        assertThat(count("restriction")).isZero();
    }

    @Test
    void invalidInputsAndLargeIdentifiers() throws Exception {
        var input = new HashMap<>(selection(slots));
        for (Object invalid : Arrays.asList(null, Arrays.asList(slots.getFirst(),null), List.of(),
                Collections.nCopies(337,slots.getFirst()), List.of("9223372036854775808"), List.of("1.0"))) {
            input.put("intervalIds", invalid);
            api(driver, "/checkouts", input, 400);
        }
        input.remove("intervalIds");
        api(driver,"/checkouts",input,400);
        assertThat(count("reservation")).isZero();
        db.execute("alter table ev_mvp.reservation alter column id restart with 9007199254740993");
        String path = hold(driver, slots);
        assertThat(path).endsWith("/9007199254740993");
        assertThat(api(driver,path,null,200).get("reservationId").isString()).isTrue();
        api(driver,path+"/pay",Map.of("totalPaise",1),400);
        api(driver,path+"/withdraw","",200);
        api(driver,path+"/withdraw","",409);
        api(driver,path+"/pay","",409);
        assertThat(db.queryForObject("select count(*) from ev_mvp.payment_order where reservation_id=9007199254740993",
                Integer.class)).isZero();
    }

    @Test
    void holdReplayAcrossActorsAndOperations() throws Exception {
        UUID key = UUID.randomUUID();
        var replies = together(2, () -> send(driver,"/checkouts","POST",key,selection(slots)));
        assertThat(replies).extracting(r -> r.statusCode()).containsExactlyInAnyOrder(201,200);
        var id = json.readTree(replies.getFirst().body()).get("reservationId").asString();
        var reversed = new LinkedHashMap<String,Object>();
        reversed.put("intervalIds",slots.reversed());
        reversed.put("chargerId",Long.toString(charger));
        reversed.put("acceptedChargerVersion",1);
        var again = send(driver,"/checkouts","POST",key,reversed);
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(json.readTree(again.body()).get("reservationId").asString()).isEqualTo(id);
        reversed.put("acceptedChargerVersion",2);
        assertThat(send(driver,"/checkouts","POST",key,reversed).statusCode()).isEqualTo(409);
        reversed.put("intervalIds",List.of(slots.getFirst(),slots.getFirst()));
        assertThat(send(driver,"/checkouts","POST",key,reversed).statusCode()).isEqualTo(400);
        assertThat(send(driver,"/checkouts/"+id+"/withdraw","POST",key,"").statusCode()).isEqualTo(200);
        assertThat(send(other,"/checkouts","POST",key,selection(slots)).statusCode()).isEqualTo(201);
        assertThat(count("reservation")).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void sixPayAttemptsAndSixCancellations(boolean sameKey) throws Exception {
        String path = hold(driver,slots)+"/pay";
        UUID key = UUID.randomUUID();
        var replies = together(6, () -> send(driver,path,"POST",sameKey ? key : UUID.randomUUID(),""));
        var id = json.readTree(replies.getFirst().body()).get("orderId").asString();
        for (var reply : replies) {
            assertThat(reply.statusCode()).isEqualTo(200);
            assertThat(json.readTree(reply.body()).get("orderId").asString()).isEqualTo(id);
        }
        assertThat(db.queryForObject("""
                select count(*) from ev_mock.payment p join ev_mvp.payment_order o on o.id=p.order_id
                join ev_mvp.reservation r on r.id=o.reservation_id
                where r.charger_id=? and r.pay_started_at=o.created_at and p.amount_paise=15000
                """,Integer.class,charger)).isOne();
        var cancels = together(6, () -> send(driver,"/orders/"+id+"/cancel-remaining","POST",UUID.randomUUID(),"").statusCode());
        assertThat(Collections.frequency(cancels,200)).isOne();
        assertThat(Collections.frequency(cancels,409)).isEqualTo(5);
        together(6, () -> { context.getBean(RefundWorker.class).sweep(); return true; });
        assertThat(api(driver,"/orders/"+id,null,200).get("refundedPaise").asLong()).isEqualTo(15000);
        assertThat(db.queryForObject("""
                select count(*) from ev_mock.refund r join ev_mock.payment p using(payment_id) where p.order_id=?
                """,Integer.class,Long.valueOf(id))).isEqualTo(3);
    }

    @ParameterizedTest
    @CsvSource({"11:59,15000","12:00,10000","12:15,10000","13:30,0"})
    void cancellationBoundary(String at, int amount) throws Exception {
        var paid = api(driver,hold(driver, slots)+"/pay","",200);
        db.update("insert into public.flow_clock values (?::timestamptz)",day+"T"+at+":00+05:30");
        api(driver,"/orders/"+paid.get("orderId").asString()+"/cancel-remaining","",amount>0 ? 200 : 409);
        assertThat(report().get("currentOutstandingPaise").asLong()).isEqualTo(amount);
    }

    @ParameterizedTest
    @CsvSource({"40001,1","40P01,1","40001,3","23514,1"})
    void deferredFailuresAreAtomic(String code, int failures) throws Exception {
        // A nontransactional sequence counts attempts across genuine commit-time rollbacks.
        db.execute("create sequence public.attempts");
        db.execute("""
                create function public.inject() returns trigger language plpgsql as $$
                begin
                    if nextval('public.attempts')<=%d then raise exception 'fixture' using errcode='%s'; end if;
                    return new;
                end $$;
                create constraint trigger injected after insert on ev_mvp.reservation
                deferrable initially deferred for each row execute function public.inject()
                """.formatted(failures,code));
        UUID key = UUID.randomUUID();
        try {
            var response = send(driver,"/checkouts","POST",key,selection(slots));
            int expected = code.equals("23514") ? 500 : failures==3 ? 503 : 201;
            assertThat(response.statusCode()).isEqualTo(expected);
            assertThat(response.body()).doesNotContain("fixture","org.postgresql");
            assertThat(db.queryForObject("select last_value from public.attempts",Integer.class))
                    .isEqualTo(expected==201 ? 2 : failures);
            if (expected!=201) {
                assertThat(count("reservation")).isZero();
                assertThat(db.queryForObject("select count(*) from ev_mvp.api_request where request_key=?",Integer.class,key)).isZero();
                assertThat(send(driver,"/checkouts","POST",key,selection(slots)).statusCode()).isEqualTo(201);
            }
            assertThat(count("reservation")).isOne();
            assertThat(count("reservation_item")).isEqualTo(3);
        } finally {
            db.execute("drop trigger injected on ev_mvp.reservation; drop function public.inject(); drop sequence public.attempts");
        }
    }

    private Map<String,Object> rule(String kind,String from,String until) {
        return Map.of("action",kind,"chargerId",Long.toString(charger),"version",1,"reason","Test",
                "fromAt",day+"T"+from+":00+05:30","untilAt",day+"T"+until+":00+05:30");
    }

    private String applyRule(Map<String,Object> input) throws Exception {
        var preview = api(owner,site()+"/changes/preview",input,200);
        var result = api(owner,site()+"/changes",Map.of("change",input,"previewToken",
                preview.get("previewToken").asString(),"emergency",false),200);
        return site()+"/restrictions/"+result.at("/restriction/id").asString()+"/lift";
    }

    @Test
    void scopeEdgesAndUnpaidGroupLoss() throws Exception {
        api(owner,site()+"/changes/preview",rule("OUTAGE","13:00","12:00"),400);
        var noReason = new HashMap<>(rule("OUTAGE","12:00","13:00"));
        noReason.remove("reason");
        api(owner,site()+"/changes/preview",noReason,400);
        change(rule("MAINTENANCE","11:00","12:00"));
        String path = hold(driver,slots);
        var lift = applyRule(rule("OUTAGE","12:30","13:00"));
        assertThat(api(driver,path,null,200).get("state").asString()).isEqualTo("CANCELLED");
        api(driver,path+"/pay","",409);
        var grid = grid();
        assertThat(grid.get(24).get("canHold").asBoolean()).isTrue();
        assertThat(grid.get(25).get("canHold").asBoolean()).isFalse();
        assertThat(grid.get(26).get("canHold").asBoolean()).isTrue();
        api(owner,lift,Map.of("version",0),200);
        change(rule("OUTAGE","11:59","12:01"));
        assertThat(grid().get(24).get("canHold").asBoolean()).isFalse();
        assertThat(report().get("currentOutstandingPaise").asLong()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void liftBothOrdersAndReleaseDuringPause(boolean pauseFirst) throws Exception {
        String path = hold(driver,slots);
        String pause = applyRule(rule("PAUSE_SALES","12:00","13:30"));
        api(driver,path+"/withdraw","",200);
        api(other,"/checkouts",selection(slots),409);
        String hard = applyRule(rule("MAINTENANCE","12:00","13:30"));
        String first = pauseFirst ? pause : hard;
        api(owner,first,Map.of("version",0),200);
        api(owner,first,Map.of("version",0),409);
        api(other,"/checkouts",selection(slots),409);
        api(owner,pauseFirst ? hard : pause,Map.of("version",0),200);
        hold(other,slots);
    }

    @Test
    void partialOnlyAndTextFilters() throws Exception {
        String query = "/stations?from="+day+"T12:00&durationMinutes=90";
        for (String text : List.of("Pune","Park","Road","411001")) {
            assertThat(api(null,query+"&q="+text,null,200).get("matches").size()).isPositive();
        }
        for (String filter : List.of("q=Absent","minKw=61","maxFeePaise=4999","maxTariffPaisePerKwh=1799",
                "connector=Type1","supply=AC")) {
            assertThat(api(null,query+"&"+filter,null,200).get("matches").size()).isZero();
        }
        var name = api(owner,site(),null,200).get("name").asString();
        change(rule("OUTAGE","12:00","12:30"));
        change(rule("OUTAGE","13:00","13:30"));
        var partial = api(null,query+"&q="+name+"&mode=PARTIAL",null,200);
        assertThat(partial.at("/matches/0/eligibleTicks").asInt()).isOne();
        assertThat(api(null,query+"&q="+name+"&mode=FULL",null,200).get("matches").size()).isZero();
    }

    @Test
    void frozenTariffPriceAndLiveLabel() throws Exception {
        var path = hold(driver,slots);
        String unit = site()+"/chargers/"+charger;
        for (int version : List.of(1,2)) {
            var edit = Map.of("physicalCode","B1","label","Rename"+version,"connector","CCS2","supply","DC",
                    "maxKw",60,"feePaise",6000,"tariffPaisePerKwh",2400,"ticks",List.of(24,25,26),"version",version);
            assertThat(send(owner,unit,"PUT",UUID.randomUUID(),edit).statusCode()).isEqualTo(200);
            if (version==1) api(driver,path+"/pay","",200);
        }
        var id = api(driver,path+"/pay","",200).get("orderId").asString();
        var result = api(driver,"/orders/"+id+"/cancel-remaining","",200);
        assertThat(result.get("outstandingPaise").asLong()).isEqualTo(15000);
        assertThat(result.get("tariffPaisePerKwh").asLong()).isEqualTo(1800);
        var current = api(owner,unit,null,200);
        assertThat(current.get("feePaise").asLong()).isEqualTo(6000);
        assertThat(current.get("label").asString()).isEqualTo("Rename2");
    }

    @Test
    void draftStaysPrivateAndTerminal() throws Exception {
        String id = api(owner,site()+"/chargers",Map.of("physicalCode","X","label","Draft","connector","CCS2",
                "supply","DC","maxKw",60,"feePaise",5000,"tariffPaisePerKwh",0,"ticks",List.of(0,47)),201)
                .get("id").asString();
        db.queryForObject("select ev_mvp.fill_calendar(?)",Integer.class,Long.valueOf(id));
        String hidden = db.queryForObject("""
                select id::text from ev_mvp.availability_interval where charger_id=? and local_day=? and tick=47
                """,String.class,Long.valueOf(id),day);
        api(null,"/stations/"+station+"/chargers/"+id+"/intervals?date="+day,null,404);
        api(driver,"/checkouts",Map.of("chargerId",id,"intervalIds",List.of(hidden),"acceptedChargerVersion",0),409);
        change(Map.of("action","RETIRE_HONOR","chargerId",id,"version",0,"reason","Unused"));
        api(owner,site()+"/chargers/"+id+"/activate",Map.of("version",1),409);
        assertThat(db.queryForObject("select ev_mvp.fill_calendar(?)",Integer.class,Long.valueOf(id))).isZero();
    }

    @Test
    void refundFailureRollsBackThenReplayAfterRestart() throws Exception {
        var order = api(driver,hold(driver,slots)+"/pay","",200);
        String path = "/orders/"+order.get("orderId").asString();
        UUID key = UUID.randomUUID();
        db.execute("""
                create function public.reject_refund() returns trigger language plpgsql as $$
                begin raise exception 'test rollback'; end $$;
                create constraint trigger injected after insert on ev_mvp.refund
                deferrable initially deferred for each row execute function public.reject_refund()
                """);
        try {
            assertThat(send(driver,path+"/cancel-remaining","POST",key,"").statusCode()).isEqualTo(500);
            assertThat(api(driver,path,null,200).get("displayState").asString()).isEqualTo("PAID");
            assertThat(report().get("currentOutstandingPaise").asLong()).isZero();
        } finally {
            db.execute("drop trigger injected on ev_mvp.refund; drop function public.reject_refund()");
        }
        assertThat(send(driver,path+"/cancel-remaining","POST",key,"").statusCode()).isEqualTo(200);
        boot();
        assertThat(send(driver,path+"/cancel-remaining","POST",key,"").statusCode()).isEqualTo(200);
        context.getBean(RefundWorker.class).sweep();
        assertThat(api(driver,path,null,200).get("refundedPaise").asLong()).isEqualTo(15000);
    }
}
