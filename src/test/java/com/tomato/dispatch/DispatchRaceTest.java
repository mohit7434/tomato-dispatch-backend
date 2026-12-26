package com.tomato.dispatch;

import com.tomato.auth.Role;
import com.tomato.common.error.ApiException;
import com.tomato.order.OrderAction;
import com.tomato.order.OrderService;
import com.tomato.rider.RedisKeys;
import com.tomato.rider.RiderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * G1 / M8: proves the dispatch guarantees under parallel load against real Postgres and Redis.
 * Many threads start at the same instant (CountDownLatch) and race. After each race we check:
 * one rider per order, never over capacity, no leaked slots.
 *
 * Needs Docker running. Skip with: mvn test -DexcludedGroups=race
 */
@Tag("race")
// MOCK (the default) loads Spring MVC, which SecurityConfig needs for its error handling.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
class DispatchRaceTest {

    // Same UTC fix as TomatoApplication.main, which tests never run. Without it the JVM's default
    // zone (e.g. Asia/Calcutta) is sent to Postgres, which rejects that old name.
    // Also set for every test run by -Duser.timezone=UTC in pom.xml (maven-surefire-plugin).
    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    private static final double LAT = 18.5204;
    private static final double LNG = 73.8567;

    static final GenericContainer<?> POSTGRES = new GenericContainer<>(DockerImageName.parse("postgres:17"))
            .withEnv("POSTGRES_DB", "tomato")
            .withEnv("POSTGRES_USER", "tomato")
            .withEnv("POSTGRES_PASSWORD", "tomato")
            .withExposedPorts(5432)
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2));

    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:8"))
            .withExposedPorts(6379)
            .waitingFor(Wait.forListeningPort());

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> "jdbc:postgresql://" + POSTGRES.getHost() + ":"
                + POSTGRES.getMappedPort(5432) + "/tomato");
        r.add("spring.datasource.username", () -> "tomato");
        r.add("spring.datasource.password", () -> "tomato");
        r.add("spring.datasource.hikari.maximum-pool-size", () -> 40);
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        // The test drives dispatch itself: no background consumers, sweepers effectively paused.
        r.add("tomato.dispatch.workers", () -> 0);
        r.add("tomato.dispatch.timeout-sweep-ms", () -> 3_600_000);
        r.add("tomato.dispatch.retry-sweep-ms", () -> 3_600_000);
        r.add("tomato.dispatch.reconcile-ms", () -> 3_600_000);
        r.add("tomato.riders.sweep-interval-ms", () -> 3_600_000);
        // Keep dispatch radii deterministic: no surge widening during race tests.
        r.add("tomato.surge.enabled", () -> false);
        // Tests drive services directly; keep the HTTP rate limiter out of the way.
        r.add("tomato.rate-limit.enabled", () -> false);
    }

    @Autowired JdbcClient jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired DispatchService dispatch;
    @Autowired OfferService offers;
    @Autowired OrderService orders;
    @Autowired RiderService riders;

    @BeforeEach
    void clean() {
        jdbc.sql("""
                TRUNCATE offers, order_audit, order_items, payment_events, payments, idempotency_keys,
                         orders, menu_items, customers, restaurants, riders, users CASCADE""").update();
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
            c.serverCommands().flushAll();
            return null;
        });
    }

    // ------------------------------------------------------------------ tests

    @Test
    @Timeout(60)
    void manyWorkersDispatchingOneOrderCreateExactlyOneOffer() throws Exception {
        UUID restaurant = restaurant();
        UUID customer = customer();
        for (int i = 0; i < 20; i++) {
            rider(2, LAT + i * 0.0005, LNG);
        }
        UUID order = readyOrder(customer, restaurant);

        race(20, i -> () -> dispatch.dispatch(order));

        assertThat(count("SELECT count(*) FROM offers WHERE order_id = ? AND status = 'PENDING'", order)).isEqualTo(1);
    }

    @Test
    @Timeout(60)
    void manyAcceptsOfOneOfferAssignExactlyOnce() throws Exception {
        UUID restaurant = restaurant();
        UUID customer = customer();
        UUID rider = rider(2, LAT, LNG);
        UUID order = readyOrder(customer, restaurant);
        dispatch.dispatch(order);
        UUID offer = pendingOffer(order);

        List<Object> results = race(20, i -> () -> offers.accept(rider, offer));

        assertThat(results.stream().filter(r -> !(r instanceof Throwable)).count()).isEqualTo(1);
        assertThat(active(rider)).isEqualTo(1);
        assertThat(riderOf(order)).isEqualTo(rider);
        assertThat(count("SELECT count(*) FROM offers WHERE order_id = ? AND status = 'ACCEPTED'", order)).isEqualTo(1);
    }

    @Test
    @Timeout(60)
    void slotsCanNeverExceedCapacity() throws Exception {
        UUID rider = rider(2, LAT, LNG);

        List<Object> results = race(20, i -> () -> riders.takeSlot(rider));

        assertThat(results.stream().filter(Boolean.TRUE::equals).count()).isEqualTo(2);
        assertThat(active(rider)).isEqualTo(2);
    }

    @Test
    @Timeout(60)
    void lateAcceptIsRejectedByTheDatabaseClock() {
        UUID restaurant = restaurant();
        UUID customer = customer();
        UUID rider = rider(2, LAT, LNG);
        UUID order = readyOrder(customer, restaurant);
        dispatch.dispatch(order);
        UUID offer = pendingOffer(order);
        // The 30 seconds are over, but no sweeper has run.
        jdbc.sql("UPDATE offers SET expires_at = now() - interval '1 second' WHERE id = :id").param("id", offer).update();

        ApiException e = catchApi(() -> offers.accept(rider, offer));

        assertThat(e.code()).isEqualTo("OFFER_EXPIRED");
        assertThat(active(rider)).isZero();
        assertThat(riderOf(order)).isNull();
        assertThat(offerStatus(offer)).isEqualTo("EXPIRED");
    }

    @Test
    @Timeout(120)
    void cancelRacingAcceptNeverLeaksASlot() throws Exception {
        UUID restaurant = restaurant();
        UUID rider = rider(10, LAT, LNG);
        for (int round = 0; round < 10; round++) {
            UUID customer = customer();
            UUID order = readyOrder(customer, restaurant);
            dispatch.dispatch(order);
            UUID offer = pendingOffer(order);

            race(2, i -> i == 0
                    ? () -> offers.accept(rider, offer)
                    : () -> orders.act(order, customer, Role.CUSTOMER, OrderAction.CANCEL, "race"));

            // Whoever won, the order ends cancelled and the rider's slot is back.
            assertThat(status(order)).isEqualTo("CANCELLED");
            assertThat(active(rider)).as("round %d", round).isZero();
        }
    }

    /**
     * The simulator-style run: 30 riders (capacity 2) and 50 READY orders, with dispatch and
     * accepts racing in parallel, round after round, until every order has a rider.
     */
    @Test
    @Timeout(180)
    void parallelDispatchOfManyOrdersKeepsAllGuarantees() throws Exception {
        UUID restaurant = restaurant();
        List<UUID> riderIds = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            riderIds.add(rider(2, LAT + (i % 6) * 0.001, LNG + (i / 6) * 0.001));
        }
        Map<UUID, UUID> customerOf = new java.util.HashMap<>();
        List<UUID> orderIds = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            UUID customer = customer();
            UUID order = readyOrder(customer, restaurant);
            orderIds.add(order);
            customerOf.put(order, customer);
        }

        for (int round = 0; round < 60 && unassigned() > 0; round++) {
            List<UUID> waiting = jdbc.sql("SELECT id FROM orders WHERE status = 'READY' AND rider_id IS NULL")
                    .query(UUID.class).list();
            race(waiting.size(), i -> () -> dispatch.dispatch(waiting.get(i)));

            List<Map<String, Object>> pending = jdbc.sql("SELECT id, rider_id FROM offers WHERE status = 'PENDING'")
                    .query().listOfRows();
            race(pending.size(), i -> () -> offers.accept(
                    (UUID) pending.get(i).get("rider_id"), (UUID) pending.get(i).get("id")));
        }

        assertThat(unassigned()).as("every order got a rider").isZero();
        assertInvariants();

        // Deliver everything in parallel: every slot must come back.
        race(orderIds.size(), i -> () -> {
            UUID order = orderIds.get(i);
            UUID rider = riderOf(order);
            orders.act(order, rider, Role.RIDER, OrderAction.PICKUP, null);
            orders.act(order, rider, Role.RIDER, OrderAction.DELIVER, null);
            return null;
        });

        assertThat(count("SELECT count(*) FROM orders WHERE status <> 'DELIVERED'")).isZero();
        assertThat(count("SELECT coalesce(sum(active), 0) FROM riders")).as("no leaked slots").isZero();
    }

    // ------------------------------------------------------------------ invariants

    private void assertInvariants() {
        // Never two riders for one order.
        assertThat(count("""
                SELECT count(*) FROM (SELECT order_id FROM offers WHERE status = 'ACCEPTED'
                                      GROUP BY order_id HAVING count(*) > 1) t""")).isZero();
        // The assigned rider is the one whose offer was accepted.
        assertThat(count("""
                SELECT count(*) FROM orders o JOIN offers f ON f.order_id = o.id AND f.status = 'ACCEPTED'
                WHERE o.rider_id IS DISTINCT FROM f.rider_id""")).isZero();
        // Never more than capacity.
        assertThat(count("SELECT count(*) FROM riders WHERE active > capacity OR active < 0")).isZero();
        // No leaked slots: active equals the rider's orders in progress.
        assertThat(count("""
                SELECT count(*) FROM riders r
                WHERE r.active <> (SELECT count(*) FROM orders o
                                   WHERE o.rider_id = r.id AND o.status IN ('READY', 'PICKED_UP'))""")).isZero();
        // At most one open offer per rider.
        assertThat(count("""
                SELECT count(*) FROM (SELECT rider_id FROM offers WHERE status = 'PENDING'
                                      GROUP BY rider_id HAVING count(*) > 1) t""")).isZero();
    }

    // ------------------------------------------------------------------ race helper

    /** Runs n tasks that all start at the same instant. Returns each result, or the Throwable it threw. */
    private static List<Object> race(int n, java.util.function.IntFunction<Callable<?>> task) throws Exception {
        if (n == 0) {
            return List.of();
        }
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch ready = new CountDownLatch(n);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                Callable<?> c = task.apply(i);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        return (Object) c.call();
                    } catch (Throwable t) {
                        return t;
                    }
                }));
            }
            ready.await();
            go.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> f : futures) {
                results.add(f.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static ApiException catchApi(Runnable r) {
        try {
            r.run();
        } catch (ApiException e) {
            return e;
        }
        throw new AssertionError("Expected an ApiException");
    }

    // ------------------------------------------------------------------ data helpers

    private UUID user(String role) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO users (id, email, password_hash, role) VALUES (:id, :email, 'x', :role)")
                .param("id", id).param("email", role.toLowerCase() + "-" + id + "@race.test").param("role", role)
                .update();
        return id;
    }

    private UUID restaurant() {
        UUID id = user("RESTAURANT");
        jdbc.sql("INSERT INTO restaurants (id, name, is_open, lat, lng) VALUES (:id, 'Race Kitchen', true, :lat, :lng)")
                .param("id", id).param("lat", LAT).param("lng", LNG).update();
        return id;
    }

    private UUID customer() {
        UUID id = user("CUSTOMER");
        jdbc.sql("INSERT INTO customers (id, address_text, lat, lng) VALUES (:id, 'Race address', :lat, :lng)")
                .param("id", id).param("lat", LAT + 0.01).param("lng", LNG + 0.01).update();
        return id;
    }

    /** An online rider: AVAILABLE in Postgres and present in Redis GEO. */
    private UUID rider(int capacity, double lat, double lng) {
        UUID id = user("RIDER");
        jdbc.sql("INSERT INTO riders (id, status, capacity, active) VALUES (:id, 'AVAILABLE', :cap, 0)")
                .param("id", id).param("cap", capacity).update();
        redis.opsForGeo().add(RedisKeys.RIDERS_GEO, new Point(lng, lat), id.toString());
        redis.opsForZSet().add(RedisKeys.RIDERS_HEARTBEAT, id.toString(), System.currentTimeMillis());
        return id;
    }

    /** A paid order whose food is ready and which has no rider yet. */
    private UUID readyOrder(UUID customer, UUID restaurant) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total_cents, drop_lat, drop_lng)
                VALUES (:id, :c, :r, 'READY', 'PAID', 1000, :lat, :lng)""")
                .param("id", id).param("c", customer).param("r", restaurant)
                .param("lat", LAT + 0.01).param("lng", LNG + 0.01).update();
        return id;
    }

    private UUID pendingOffer(UUID order) {
        return jdbc.sql("SELECT id FROM offers WHERE order_id = :o AND status = 'PENDING'")
                .param("o", order).query(UUID.class).single();
    }

    private long count(String sql, Object... args) {
        var spec = jdbc.sql(sql);
        for (Object a : args) {
            spec = spec.param(a);
        }
        return spec.query(Long.class).single();
    }

    private long unassigned() {
        return count("SELECT count(*) FROM orders WHERE status = 'READY' AND rider_id IS NULL");
    }

    private int active(UUID rider) {
        return jdbc.sql("SELECT active FROM riders WHERE id = :id").param("id", rider).query(Integer.class).single();
    }

    private UUID riderOf(UUID order) {
        return jdbc.sql("SELECT rider_id FROM orders WHERE id = :id").param("id", order).query(UUID.class)
                .optional().orElse(null);
    }

    private String status(UUID order) {
        return jdbc.sql("SELECT status FROM orders WHERE id = :id").param("id", order).query(String.class).single();
    }

    private String offerStatus(UUID offer) {
        return jdbc.sql("SELECT status FROM offers WHERE id = :id").param("id", offer).query(String.class).single();
    }
}
