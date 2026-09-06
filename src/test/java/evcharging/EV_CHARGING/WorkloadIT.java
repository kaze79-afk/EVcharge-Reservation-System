package evcharging.EV_CHARGING;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;

import static org.assertj.core.api.Assertions.assertThat;

// Explicit -Dtest=WorkloadIT only. One disposable database, no production targets.
class WorkloadIT extends FlowFixture {
    WorkloadIT() {
        postgres.withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements");
    }

    private final List<String> results = new ArrayList<>();
    private final AtomicInteger starts = new AtomicInteger();
    private final AtomicInteger maxActive = new AtomicInteger();
    private final AtomicInteger maxWaiting = new AtomicInteger();
    private final AtomicInteger locked = new AtomicInteger();
    private volatile boolean measuring;

    private void sample() throws Exception {
        var pool = context.getBean(HikariDataSource.class).getHikariPoolMXBean();
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.prepareStatement("""
                     select count(*) from pg_stat_activity where datname=current_database() and wait_event_type='Lock'
                     """)) {
            while (measuring) {
                maxActive.accumulateAndGet(pool.getActiveConnections(), Math::max);
                maxWaiting.accumulateAndGet(pool.getThreadsAwaitingConnection(), Math::max);
                try (var rows = statement.executeQuery()) {
                    rows.next();
                    locked.accumulateAndGet(rows.getInt(1), Math::max);
                }
                Thread.sleep(10);
            }
        }
    }

    private void record(String label, List<Long> times, long start) {
        var sorted = times.stream().sorted().toList();
        results.add(String.format(Locale.ROOT, "%s n=%d p95=%.2fms rate=%.2f/s", label, times.size(),
                sorted.get((int) Math.ceil(.95 * sorted.size()) - 1) / 1e6,
                times.size() * 1e9 / (System.nanoTime() - start)));
    }

    @Test
    void measure() throws Exception {
        db.execute("create extension pg_stat_statements");
        results.add(db.queryForObject("select version()", String.class));
        var manager = context.getBean(ConfigurableTransactionManager.class);
        manager.addListener(new TransactionExecutionListener() {
            public void beforeBegin(TransactionExecution tx) {
                starts.incrementAndGet();
            }
        });
        var ids = db.queryForList("""
                insert into ev_mvp.charger(station_id,physical_code,label,connector,supply,max_kw,fee_paise,
                    tariff_paise_per_kwh,state) select ?,'W'||n,'Bay','CCS2','DC',60,5000,1800,'ACTIVE'
                    from generate_series(1,1000) n returning id
                """, Long.class, station);
        db.update("""
                insert into ev_mvp.charger_hours select c.id,t.tick from ev_mvp.charger c
                cross join ev_mvp.slot_template t where c.station_id=? and c.id<>?
                """, station, charger);
        try (var executor = Executors.newFixedThreadPool(29)) {
            measuring = true;
            var sampler = executor.submit(() -> { sample(); return true; });
            try {
                var calendar = new ArrayList<Long>();
                long start = System.nanoTime();
                for (long id : ids) {
                    long before = System.nanoTime();
                    int rows = db.queryForObject("select ev_mvp.fill_calendar(?)", Integer.class, id);
                    calendar.add(System.nanoTime()-before);
                    assertThat(rows).isEqualTo(384);
                }
                record("calendar", calendar, start);
                db.execute("analyze ev_mvp.availability_interval");
                var plan = db.queryForList("""
                        explain (analyze,buffers) select id from ev_mvp.availability_interval
                        where charger_id=? and local_day=? order by tick
                        """, String.class, ids.getFirst(), day);
                results.addAll(plan);
                String path = "/stations?date=" + day;
                db.execute("select pg_stat_statements_reset()");
                var searches = new ArrayList<Long>();
                start = System.nanoTime();
                for (int i=0; i<5; i++) {
                    long before = System.nanoTime();
                    var response = api(null, path, null, 200);
                    searches.add(System.nanoTime()-before);
                    assertThat(response.get("matches").size()).isOne();
                }
                record("day", searches, start);
                results.add("ranked searches=" + db.queryForObject("""
                        select sum(calls) from pg_stat_statements where query ilike 'with candidates as materialized%'
                        """, Long.class));
                starts.set(0);
                var gate = new CyclicBarrier(28);
                var calls = new ArrayList<Future<Integer>>();
                List<Long> popular = Collections.synchronizedList(new ArrayList<>());
                start = System.nanoTime();
                for (int i=0; i<28; i++) {
                    int index = i;
                    calls.add(executor.submit(() -> {
                        gate.await(15, TimeUnit.SECONDS);
                        if (index>=24) return send(null, path, "GET", null, null).statusCode();
                        long before = System.nanoTime();
                        var result = send(index%2==0 ? driver : other, "/checkouts", "POST", UUID.randomUUID(),
                                selection(slots.subList(0,1)));
                        popular.add(System.nanoTime()-before);
                        return result.statusCode();
                    }));
                }
                var codes = new ArrayList<Integer>();
                for (var call : calls) codes.add(call.get(45, TimeUnit.SECONDS));
                record("popular mixed batch", popular, start);
                assertThat(Collections.frequency(codes,201)).isOne();
                assertThat(Collections.frequency(codes,409)).isEqualTo(23);
                assertThat(Collections.frequency(codes,200)).isEqualTo(4);
                int holdAttempts = starts.getAndSet(0);
                // Add 100 independent commitments, then close the whole station.
                db.queryForList("""
                        select ev_mvp.hold_slots((select driver_id from ev_mvp.reservation limit 1),c.id,array[a.id],c.version)
                        from ev_mvp.charger c
                        join ev_mvp.availability_interval a on a.charger_id=c.id
                        where c.station_id=? and c.id<>? and a.local_day=? and a.tick=24 limit 100
                        """, Long.class, station, charger, day);
                start = System.nanoTime();
                change(Map.of("action","OUTAGE","version",1,"fromAt",day+"T00:00:00+05:30","reason","Closure"));
                record("preview and closure", List.of(System.nanoTime()-start), start);
                results.add("hold attempts=" + holdAttempts + " closure attempts=" + starts.get());
                assertThat(db.queryForObject("select count(*) from ev_mvp.reservation where state='CANCELLED'",
                        Integer.class)).isEqualTo(101);
            } finally {
                measuring = false;
                sampler.get(10, TimeUnit.SECONDS);
            }
        }
        results.add("sampled max active=" + maxActive + " waiting=" + maxWaiting + " lock waits=" + locked
                + " pool=" + context.getBean(HikariDataSource.class).getMaximumPoolSize());
        Files.write(Path.of("target","workload.txt"), results);
        results.forEach(line -> System.out.println("MEASURE " + line));
    }
}
