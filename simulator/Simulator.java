import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Tomato load simulator (G2): 200 orders and 100 moving riders against a running backend.
 *
 * <p>Run (no installs beyond the JDK): {@code java simulator/Simulator.java}
 * The app must run with EVAL_ENABLED=true. Every setting is an environment variable; see simulator/README.md.
 *
 * <p>What it does:
 * <ol>
 *   <li>POST /api/eval/actors: riders, restaurants and customers, tagged with a run label (sim-yyyyMMdd-HHmmss).</li>
 *   <li>Each restaurant adds a small menu; each customer moves their address 1 to 3.5 km from the centre.</li>
 *   <li>Customers place orders over a 2-minute window (Idempotency-Key, some sent twice), a few cancel,
 *       the rest pay with a signed payment.succeeded webhook.</li>
 *   <li>Restaurants accept paid orders and mark them ready after a short prep.</li>
 *   <li>Riders ping every 5 s while moving (10x real speed), take offers, pick up and deliver.
 *       About 10% sometimes ignore an offer but keep pinging, so the 30 s offer timeout is exercised.</li>
 *   <li>A few customers follow their order over SSE; an admin (optional) samples surge.</li>
 * </ol>
 * At the end it checks every order and prints a summary. Exit code 1 if a double assignment or an
 * over-capacity rider was seen.
 */
public class Simulator {

    // ---------------------------------------------------------------- settings

    static final String BASE = env("SIM_BASE_URL", "http://localhost:8080").replaceAll("/+$", "");
    static final int ORDERS = envInt("SIM_ORDERS", 200);
    static final int RIDERS = envInt("SIM_RIDERS", 100);
    static final int RESTAURANTS = envInt("SIM_RESTAURANTS", 10);
    static final int CAPACITY = envInt("SIM_RIDER_CAPACITY", 2);
    static final int ORDER_WINDOW_S = envInt("SIM_ORDER_WINDOW_S", 120);
    static final double SPEEDUP = envDouble("SIM_SPEEDUP", 10);
    static final double IGNORE_SHARE = envDouble("SIM_IGNORE_SHARE", 0.10);
    static final double IGNORE_CHANCE = envDouble("SIM_IGNORE_CHANCE", 0.5);
    static final int PREP_MIN_S = envInt("SIM_PREP_MIN_S", 15);
    static final int PREP_MAX_S = envInt("SIM_PREP_MAX_S", 40);
    static final double DUPLICATE_SHARE = envDouble("SIM_DUPLICATE_SHARE", 0.05);
    static final double CANCEL_SHARE = envDouble("SIM_CANCEL_SHARE", 0.03);
    static final int TRACKERS = envInt("SIM_TRACKERS", 5);
    static final int MAX_MINUTES = envInt("SIM_MAX_MINUTES", 10);
    static final double CENTER_LAT = envDouble("SIM_LAT", 18.5204);
    static final double CENTER_LNG = envDouble("SIM_LNG", 73.8567);
    static final String WEBHOOK_SECRET = env("WEBHOOK_SECRET", "whsec_aiopen_r2_test");
    static final String ADMIN_EMAIL = env("SIM_ADMIN_EMAIL", "");
    static final String ADMIN_PASSWORD = env("SIM_ADMIN_PASSWORD", "");

    /** City speed from the ETA model (20 km/h), sped up. Metres per 1-second tick. */
    static final double METRES_PER_TICK = 20_000.0 / 3600.0 * SPEEDUP;
    static final double ARRIVED_METRES = 60;

    static final String LABEL = "sim-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));

    static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    static volatile boolean running = true;
    static final long STARTED = System.currentTimeMillis();

    // ---------------------------------------------------------------- stats

    static final AtomicInteger placed = new AtomicInteger();
    static final AtomicInteger placeFailed = new AtomicInteger();
    static final AtomicInteger duplicateOk = new AtomicInteger();
    static final AtomicInteger duplicateBad = new AtomicInteger();
    static final AtomicInteger paid = new AtomicInteger();
    static final AtomicInteger payFailed = new AtomicInteger();
    static final AtomicInteger cancelled = new AtomicInteger();
    static final AtomicInteger accepted = new AtomicInteger();
    static final AtomicInteger readied = new AtomicInteger();
    static final AtomicInteger offersSeen = new AtomicInteger();
    static final AtomicInteger offersIgnored = new AtomicInteger();
    static final AtomicInteger assigned = new AtomicInteger();
    static final AtomicInteger pickedUp = new AtomicInteger();
    static final AtomicInteger delivered = new AtomicInteger();
    static final AtomicInteger doubleAssignments = new AtomicInteger();
    static final AtomicInteger overCapacity = new AtomicInteger();
    static final AtomicInteger errors = new AtomicInteger();
    static final AtomicInteger trackersFinished = new AtomicInteger();
    static final AtomicInteger surgePeakBusyCells = new AtomicInteger();
    static volatile String surgePeakLevel = "NORMAL";
    static volatile boolean surgeSampled = false;
    static volatile boolean placementDone = false;
    static final Map<String, AtomicInteger> rateLimited = new ConcurrentHashMap<>();
    static final Map<String, AtomicInteger> acceptConflicts = new ConcurrentHashMap<>();
    static final Map<String, AtomicInteger> trackerEvents = new ConcurrentHashMap<>();
    static final List<String> errorSamples = Collections.synchronizedList(new ArrayList<>());

    /** Everything known about one order, from the simulator's side. */
    static final class OrderRec {
        final String id;
        final String customerToken;
        final long placedAt = System.currentTimeMillis();
        volatile long assignedAt;
        volatile long deliveredAt;
        final Set<String> acceptedBy = ConcurrentHashMap.newKeySet();

        OrderRec(String id, String customerToken) {
            this.id = id;
            this.customerToken = customerToken;
        }
    }

    static final Map<String, OrderRec> orders = new ConcurrentHashMap<>();

    // ---------------------------------------------------------------- actors

    record Actor(String id, String token) {
    }

    record Restaurant(Actor actor, List<String> menuItemIds) {
    }

    // ---------------------------------------------------------------- main

    public static void main(String[] args) throws Exception {
        System.out.printf("Tomato simulator  run=%s  base=%s%n", LABEL, BASE);
        System.out.printf("  %d orders over %d s, %d riders (capacity %d), %d restaurants, speed x%.0f%n%n",
                ORDERS, ORDER_WINDOW_S, RIDERS, CAPACITY, RESTAURANTS, SPEEDUP);

        // 1. Actors from the eval hook.
        System.out.println("Creating actors (this can take ~30 s: every account gets a BCrypt password)...");
        String seedBody = "{\"riders\":" + RIDERS + ",\"restaurants\":" + RESTAURANTS + ",\"customers\":" + ORDERS
                + ",\"near\":{\"lat\":" + CENTER_LAT + ",\"lng\":" + CENTER_LNG + "},\"rider_capacity\":" + CAPACITY
                + ",\"label\":" + q(LABEL) + "}";
        Res seed = send("POST", "/api/eval/actors", null, seedBody, Map.of(), "eval", Duration.ofMinutes(3));
        if (seed.status != 200) {
            System.err.println("Eval hook failed: HTTP " + seed.status + " " + seed.body);
            System.err.println("Start the app with EVAL_ENABLED=true and check SIM_BASE_URL.");
            System.exit(2);
        }
        Map<String, Object> actors = obj(Json.parse(seed.body));
        List<Actor> riderActors = actors(actors.get("riders"));
        List<Actor> restaurantActors = actors(actors.get("restaurants"));
        List<Actor> customerActors = actors(actors.get("customers"));
        System.out.printf("  %d riders, %d restaurants, %d customers%n",
                riderActors.size(), restaurantActors.size(), customerActors.size());

        // 2. Menus and customer addresses.
        List<Restaurant> restaurants = setUpMenus(restaurantActors);
        spreadCustomers(customerActors);
        if (restaurants.isEmpty()) {
            System.err.println("No restaurant has a menu; stopping.");
            System.exit(2);
        }

        // 3. Riders, restaurants, surge sampler.
        int ignorers = (int) Math.round(riderActors.size() * IGNORE_SHARE);
        for (int i = 0; i < riderActors.size(); i++) {
            Rider r = new Rider(riderActors.get(i), i < ignorers);
            Thread.ofVirtual().name("rider-" + i).start(r::run);
        }
        for (Restaurant r : restaurants) {
            Thread.ofVirtual().start(() -> restaurantLoop(r));
        }
        Thread.ofVirtual().start(Simulator::surgeLoop);

        // 4. Customers place orders across the window.
        System.out.printf("%nPlacing %d orders over %d s...%n", ORDERS, ORDER_WINDOW_S);
        List<Thread> customers = new ArrayList<>();
        AtomicInteger trackersStarted = new AtomicInteger();
        for (int i = 0; i < customerActors.size(); i++) {
            Actor c = customerActors.get(i);
            long delayMs = (long) (i * (ORDER_WINDOW_S * 1000.0 / Math.max(1, customerActors.size())));
            customers.add(Thread.ofVirtual().start(() -> {
                sleep(delayMs);
                customerOrder(c, restaurants, trackersStarted);
            }));
        }
        Thread.ofVirtual().start(() -> {
            for (Thread t : customers) {
                try {
                    t.join();
                } catch (InterruptedException ignored) {
                    return;
                }
            }
            placementDone = true;
        });

        // 5. Wait until every placed order is delivered or cancelled, or the deadline.
        long deadline = STARTED + MAX_MINUTES * 60_000L;
        long nextReport = 0;
        while (System.currentTimeMillis() < deadline) {
            if (System.currentTimeMillis() >= nextReport) {
                progress();
                nextReport = System.currentTimeMillis() + 10_000;
            }
            if (placementDone && delivered.get() + cancelled.get() >= placed.get()) {
                break;
            }
            sleep(1000);
        }
        running = false;
        progress();

        // 6. Check every order as its customer, then report.
        System.out.println("\nChecking every order...");
        Map<String, Integer> finalStatus = new LinkedHashMap<>();
        List<String> stuck = new ArrayList<>();
        for (OrderRec rec : orders.values()) {
            Res r = send("GET", "/api/orders/" + rec.id, rec.customerToken, null, Map.of(), "final_check", null);
            String status = r.status == 200 ? str(obj(Json.parse(r.body)), "status") : "UNKNOWN(" + r.status + ")";
            finalStatus.merge(status, 1, Integer::sum);
            if (!"DELIVERED".equals(status) && !"CANCELLED".equals(status)) {
                stuck.add(rec.id + " " + status);
            }
            if (r.status == 200 && rec.acceptedBy.size() == 1) {
                String riderId = str(obj(Json.parse(r.body)), "rider_id");
                if (riderId != null && !rec.acceptedBy.contains(riderId)) {
                    doubleAssignments.incrementAndGet(); // assigned to someone who never accepted
                }
            }
        }
        summary(finalStatus, stuck);
        System.exit(doubleAssignments.get() > 0 || overCapacity.get() > 0 ? 1 : 0);
    }

    // ---------------------------------------------------------------- setup

    static List<Restaurant> setUpMenus(List<Actor> restaurantActors) {
        String[][] menu = {{"Paneer Roll", "14900"}, {"Veg Biryani", "19900"}, {"Masala Dosa", "12900"}};
        List<Restaurant> out = new ArrayList<>();
        for (Actor a : restaurantActors) {
            List<String> ids = new ArrayList<>();
            for (String[] item : menu) {
                Res r = send("POST", "/api/restaurants/me/menu", a.token,
                        "{\"name\":" + q(item[0]) + ",\"price\":" + item[1] + ",\"available\":true}", Map.of(), "menu", null);
                if (r.status == 201) {
                    ids.add(str(obj(Json.parse(r.body)), "id"));
                } else {
                    error("menu", r);
                }
            }
            if (!ids.isEmpty()) {
                out.add(new Restaurant(a, ids));
            }
        }
        System.out.printf("  menus ready for %d restaurants%n", out.size());
        return out;
    }

    /** The eval hook puts everyone at the centre; move customers 1 to 3.5 km out so deliveries are real trips. */
    static void spreadCustomers(List<Actor> customers) {
        List<Thread> threads = new ArrayList<>();
        AtomicInteger moved = new AtomicInteger();
        for (int i = 0; i < customers.size(); i++) {
            Actor c = customers.get(i);
            int n = i + 1;
            threads.add(Thread.ofVirtual().start(() -> {
                double[] p = randomPoint(CENTER_LAT, CENTER_LNG, 1.0, 3.5);
                String body = "{\"name\":" + q("Sim Customer " + n) + ",\"phone\":\"+91 90000 00000\",\"address_text\":"
                        + q("Sim address " + n) + ",\"lat\":" + p[0] + ",\"lng\":" + p[1] + "}";
                Res r = send("PUT", "/api/customers/me", c.token, body, Map.of(), "customer_setup", null);
                if (r.status == 200) {
                    moved.incrementAndGet();
                } else {
                    error("customer_setup", r);
                }
            }));
        }
        joinAll(threads);
        System.out.printf("  %d customer addresses spread around the centre%n", moved.get());
    }

    // ---------------------------------------------------------------- customers

    static void customerOrder(Actor c, List<Restaurant> restaurants, AtomicInteger trackersStarted) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        Restaurant rest = restaurants.get(rnd.nextInt(restaurants.size()));
        String item = rest.menuItemIds.get(rnd.nextInt(rest.menuItemIds.size()));
        String body = "{\"restaurant_id\":" + q(rest.actor.id) + ",\"items\":[{\"menu_item_id\":" + q(item)
                + ",\"quantity\":" + (1 + rnd.nextInt(2)) + "}]}";
        String key = UUID.randomUUID().toString();

        Res r = send("POST", "/api/orders", c.token, body, Map.of("Idempotency-Key", key), "place_order", null);
        if (r.status != 201) {
            placeFailed.incrementAndGet();
            error("place_order", r);
            return;
        }
        Map<String, Object> order = obj(Json.parse(r.body));
        String orderId = str(order, "id");
        long total = num(order, "total");
        OrderRec rec = new OrderRec(orderId, c.token);
        orders.put(orderId, rec);
        placed.incrementAndGet();

        // A retry with the same key must return the same order, not a new one.
        if (rnd.nextDouble() < DUPLICATE_SHARE) {
            Res again = send("POST", "/api/orders", c.token, body, Map.of("Idempotency-Key", key), "place_order", null);
            if (again.status == 200 && orderId.equals(str(obj(Json.parse(again.body)), "id"))) {
                duplicateOk.incrementAndGet();
            } else {
                duplicateBad.incrementAndGet();
                error("duplicate_order", again);
            }
        }

        if (rnd.nextDouble() < CANCEL_SHARE) {
            Res cancel = send("POST", "/api/orders/" + orderId + "/cancel", c.token, null, Map.of(), "cancel", null);
            if (cancel.status == 200) {
                cancelled.incrementAndGet();
                return;
            }
            error("cancel", cancel);
        }

        // Pay with a webhook signed exactly like the graders' tests sign it.
        String event = "{\"id\":" + q("evt_" + LABEL + "_" + UUID.randomUUID()) + ",\"type\":\"payment.succeeded\","
                + "\"data\":{\"order_id\":" + q(orderId) + ",\"amount\":" + total + "}}";
        long t = System.currentTimeMillis() / 1000;
        Res pay = send("POST", "/api/payments/webhook", null, event,
                Map.of("X-Signature", "t=" + t + ",v1=" + hmac(t + "." + event)), "webhook", null);
        if (pay.status == 200) {
            paid.incrementAndGet();
        } else {
            payFailed.incrementAndGet();
            error("webhook", pay);
            return;
        }

        if (trackersStarted.getAndIncrement() < TRACKERS) {
            Thread.ofVirtual().start(() -> track(orderId, c.token));
        }
    }

    /** Follows one order's SSE stream and counts events until the server closes it. */
    static void track(String orderId, String token) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(BASE + "/api/orders/" + orderId + "/track"))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "text/event-stream")
                    .GET().build();
            HttpResponse<Stream<String>> res = HTTP.send(req, HttpResponse.BodyHandlers.ofLines());
            if (res.statusCode() == 429) {
                rateLimited.computeIfAbsent("track", k -> new AtomicInteger()).incrementAndGet();
                return;
            }
            if (res.statusCode() != 200) {
                error("track", new Res(res.statusCode(), "", Map.of()));
                return;
            }
            try (Stream<String> lines = res.body()) {
                lines.takeWhile(l -> running).forEach(line -> {
                    if (line.startsWith("event:")) {
                        trackerEvents.computeIfAbsent(line.substring(6).trim(), k -> new AtomicInteger()).incrementAndGet();
                    }
                });
            }
            trackersFinished.incrementAndGet();
        } catch (Exception e) {
            if (running) {
                error("track", new Res(-1, e.getClass().getSimpleName(), Map.of()));
            }
        }
    }

    // ---------------------------------------------------------------- restaurants

    static void restaurantLoop(Restaurant rest) {
        Map<String, Long> readyAt = new LinkedHashMap<>();
        Set<String> handled = ConcurrentHashMap.newKeySet();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        while (running) {
            Res r = send("GET", "/api/restaurants/me/orders?status=PLACED&limit=200", rest.actor.token,
                    null, Map.of(), "restaurant_poll", null);
            if (r.status == 200) {
                for (Object o : list(obj(Json.parse(r.body)).get("items"))) {
                    Map<String, Object> order = obj(o);
                    String id = str(order, "id");
                    if (!"PAID".equals(str(order, "payment_status")) || !handled.add(id)) {
                        continue;
                    }
                    Res acc = send("POST", "/api/orders/" + id + "/accept", rest.actor.token, null, Map.of(), "accept", null);
                    if (acc.status == 200) {
                        accepted.incrementAndGet();
                        readyAt.put(id, System.currentTimeMillis() + 1000L * rnd.nextInt(PREP_MIN_S, PREP_MAX_S + 1));
                    } else if (acc.status != 409) {
                        error("accept", acc);
                    }
                }
            }
            long now = System.currentTimeMillis();
            var due = readyAt.entrySet().stream().filter(e -> e.getValue() <= now).map(Map.Entry::getKey).toList();
            for (String id : due) {
                readyAt.remove(id);
                Res ready = send("POST", "/api/orders/" + id + "/ready", rest.actor.token, null, Map.of(), "ready", null);
                if (ready.status == 200) {
                    readied.incrementAndGet();
                } else if (ready.status != 409) {
                    error("ready", ready);
                }
            }
            sleep(1000);
        }
    }

    // ---------------------------------------------------------------- riders

    record Task(String orderId, String status, double pickupLat, double pickupLng, double dropLat, double dropLng) {
    }

    static final class Rider {
        final Actor actor;
        final boolean ignorer;
        double lat;
        double lng;
        double[] home;
        List<Task> tasks = new ArrayList<>();
        final Map<String, Boolean> offerDecisions = new LinkedHashMap<>();

        Rider(Actor actor, boolean ignorer) {
            this.actor = actor;
            this.ignorer = ignorer;
            double[] start = randomPoint(CENTER_LAT, CENTER_LNG, 0.3, 2.5);
            this.lat = start[0];
            this.lng = start[1];
            this.home = randomPoint(CENTER_LAT, CENTER_LNG, 0.3, 2.5);
        }

        void run() {
            long tick = ThreadLocalRandom.current().nextInt(5); // spread pings across the 5 s
            ping();
            while (running) {
                sleep(1000);
                tick++;
                move();
                if (tick % 5 == 0) {
                    ping(); // keeps going even while ignoring offers: timeouts, not the offline sweeper
                }
                if (tick % 2 == 0) {
                    refreshTasks();
                }
                if (tasks.size() < CAPACITY) {
                    checkOffers();
                }
            }
        }

        void ping() {
            Res r = send("POST", "/api/riders/" + actor.id + "/location", actor.token,
                    "{\"lat\":" + lat + ",\"lng\":" + lng + "}", Map.of(), "location", null);
            if (r.status != 202 && r.status != 429) {
                error("location", r);
            }
        }

        /** Towards the first pickup, else the first drop-off, else wander home at a slower pace. */
        void move() {
            Task pickup = tasks.stream().filter(t -> "READY".equals(t.status)).findFirst().orElse(null);
            Task drop = tasks.stream().filter(t -> "PICKED_UP".equals(t.status)).findFirst().orElse(null);
            if (pickup != null) {
                if (step(pickup.pickupLat, pickup.pickupLng, METRES_PER_TICK)) {
                    act(pickup, "pickup", "PICKED_UP");
                }
            } else if (drop != null) {
                if (step(drop.dropLat, drop.dropLng, METRES_PER_TICK)) {
                    act(drop, "deliver", "DELIVERED");
                }
            } else if (step(home[0], home[1], METRES_PER_TICK * 0.3)) {
                home = randomPoint(CENTER_LAT, CENTER_LNG, 0.3, 2.5);
            }
        }

        void act(Task task, String action, String newStatus) {
            Res r = send("POST", "/api/orders/" + task.orderId + "/" + action, actor.token, null, Map.of(), action, null);
            if (r.status == 200) {
                tasks = new ArrayList<>(tasks);
                tasks.remove(task);
                if ("DELIVERED".equals(newStatus)) {
                    delivered.incrementAndGet();
                    OrderRec rec = orders.get(task.orderId);
                    if (rec != null) {
                        rec.deliveredAt = System.currentTimeMillis();
                    }
                } else {
                    pickedUp.incrementAndGet();
                    tasks.add(new Task(task.orderId, newStatus, task.pickupLat, task.pickupLng, task.dropLat, task.dropLng));
                }
            } else {
                error(action, r);
                refreshTasks();
            }
        }

        /** Moves up to `metres` towards a point; true once within ARRIVED_METRES. */
        boolean step(double toLat, double toLng, double metres) {
            double dLat = (toLat - lat) * 111_320;
            double dLng = (toLng - lng) * 111_320 * Math.cos(Math.toRadians(lat));
            double dist = Math.hypot(dLat, dLng);
            if (dist <= ARRIVED_METRES) {
                return true;
            }
            double f = Math.min(1, metres / dist);
            lat += f * dLat / 111_320;
            lng += f * dLng / (111_320 * Math.cos(Math.toRadians(lat)));
            return dist - metres <= ARRIVED_METRES;
        }

        void refreshTasks() {
            Res r = send("GET", "/api/riders/me/orders", actor.token, null, Map.of(), "rider_orders", null);
            if (r.status != 200) {
                return;
            }
            List<Task> fresh = new ArrayList<>();
            for (Object o : list(Json.parse(r.body))) {
                Map<String, Object> m = obj(o);
                fresh.add(new Task(str(m, "order_id"), str(m, "status"), dbl(m, "pickup_lat"), dbl(m, "pickup_lng"),
                        dbl(m, "drop_lat"), dbl(m, "drop_lng")));
            }
            if (fresh.size() > CAPACITY) {
                overCapacity.incrementAndGet();
            }
            tasks = fresh;
        }

        void checkOffers() {
            Res r = send("GET", "/api/riders/" + actor.id + "/offers", actor.token, null, Map.of(), "offers", null);
            if (r.status != 200) {
                return;
            }
            for (Object o : list(obj(Json.parse(r.body)).get("offers"))) {
                Map<String, Object> offer = obj(o);
                String offerId = str(offer, "offer_id");
                String orderId = str(offer, "order_id");
                Boolean decided = offerDecisions.get(offerId);
                if (decided == null) {
                    offersSeen.incrementAndGet();
                    decided = !(ignorer && ThreadLocalRandom.current().nextDouble() < IGNORE_CHANCE);
                    offerDecisions.put(offerId, decided);
                    if (!decided) {
                        offersIgnored.incrementAndGet(); // left to time out after 30 s
                    }
                }
                if (!decided) {
                    continue;
                }
                Res acc = send("POST", "/api/riders/" + actor.id + "/offers/" + offerId + "/accept", actor.token,
                        null, Map.of(), "offer_accept", null);
                if (acc.status == 200) {
                    assigned.incrementAndGet();
                    OrderRec rec = orders.get(orderId);
                    if (rec != null) {
                        rec.acceptedBy.add(actor.id);
                        if (rec.acceptedBy.size() > 1) {
                            doubleAssignments.incrementAndGet();
                        }
                        rec.assignedAt = System.currentTimeMillis();
                    }
                    refreshTasks();
                } else if (acc.status == 409) {
                    acceptConflicts.computeIfAbsent(code(acc), k -> new AtomicInteger()).incrementAndGet();
                } else {
                    error("offer_accept", acc);
                }
                offerDecisions.put(offerId, false); // answered; never try again
            }
            if (offerDecisions.size() > 200) {
                offerDecisions.clear();
            }
        }
    }

    // ---------------------------------------------------------------- surge

    static void surgeLoop() {
        if (ADMIN_EMAIL.isBlank() || ADMIN_PASSWORD.isBlank()) {
            return;
        }
        Res login = send("POST", "/api/auth/login", null,
                "{\"email\":" + q(ADMIN_EMAIL) + ",\"password\":" + q(ADMIN_PASSWORD) + "}", Map.of(), "auth", null);
        if (login.status != 200) {
            error("admin_login", login);
            return;
        }
        String token = str(obj(Json.parse(login.body)), "access_token");
        List<String> order = List.of("NORMAL", "HIGH", "SEVERE");
        while (running) {
            Res r = send("GET", "/api/admin/surge", token, null, Map.of(), "surge", null);
            if (r.status == 200) {
                surgeSampled = true;
                int busy = 0;
                for (Object o : list(obj(Json.parse(r.body)).get("cells"))) {
                    String level = str(obj(o), "level");
                    if (!"NORMAL".equals(level)) {
                        busy++;
                    }
                    if (order.indexOf(level) > order.indexOf(surgePeakLevel)) {
                        surgePeakLevel = level;
                    }
                }
                surgePeakBusyCells.accumulateAndGet(busy, Math::max);
            }
            sleep(10_000);
        }
    }

    // ---------------------------------------------------------------- reporting

    static void progress() {
        System.out.printf("[%4ds] placed %d  paid %d  accepted %d  ready %d  assigned %d  picked %d  delivered %d  cancelled %d  429s %d  errors %d%n",
                (System.currentTimeMillis() - STARTED) / 1000, placed.get(), paid.get(), accepted.get(), readied.get(),
                assigned.get(), pickedUp.get(), delivered.get(), cancelled.get(), total(rateLimited), errors.get());
    }

    static void summary(Map<String, Integer> finalStatus, List<String> stuck) {
        List<Long> toRider = new ArrayList<>();
        List<Long> toDoor = new ArrayList<>();
        for (OrderRec r : orders.values()) {
            if (r.assignedAt > 0) {
                toRider.add(r.assignedAt - r.placedAt);
            }
            if (r.deliveredAt > 0) {
                toDoor.add(r.deliveredAt - r.placedAt);
            }
        }
        int completed = finalStatus.getOrDefault("DELIVERED", 0);
        int cancelledFinal = finalStatus.getOrDefault("CANCELLED", 0);

        System.out.println("\n================ SUMMARY " + LABEL + " ================");
        System.out.printf("Run time                %d s%n", (System.currentTimeMillis() - STARTED) / 1000);
        System.out.printf("Orders placed           %d  (failed to place: %d)%n", placed.get(), placeFailed.get());
        System.out.printf("Completed (delivered)   %d%n", completed);
        System.out.printf("Cancelled               %d%n", cancelledFinal);
        System.out.printf("Stuck (not finished)    %d%n", stuck.size());
        System.out.printf("Final statuses          %s%n", finalStatus);
        System.out.printf("Idempotent replays      %d same order, %d wrong%n", duplicateOk.get(), duplicateBad.get());
        System.out.printf("Payments                %d webhooks accepted, %d failed%n", paid.get(), payFailed.get());
        System.out.printf("Offers                  %d seen, %d ignored (left to time out after 30 s)%n",
                offersSeen.get(), offersIgnored.get());
        System.out.printf("Accept conflicts (409)  %s%n", counts(acceptConflicts));
        System.out.printf("Time to rider           avg %s, p95 %s%n", secs(avg(toRider)), secs(p95(toRider)));
        System.out.printf("Placed to delivered     avg %s, p95 %s (at x%.0f speed)%n", secs(avg(toDoor)), secs(p95(toDoor)), SPEEDUP);
        System.out.printf("Double assignments      %d%s%n", doubleAssignments.get(), doubleAssignments.get() == 0 ? "  OK" : "  PROBLEM");
        System.out.printf("Riders over capacity    %d%s%n", overCapacity.get(), overCapacity.get() == 0 ? "  OK" : "  PROBLEM");
        System.out.printf("429 responses           %d %s%n", total(rateLimited), counts(rateLimited));
        System.out.printf("Peak surge cells        %s%n", surgeSampled
                ? surgePeakBusyCells.get() + " busy (highest level " + surgePeakLevel + ")"
                : "not sampled (set SIM_ADMIN_EMAIL and SIM_ADMIN_PASSWORD)");
        System.out.printf("Tracking streams        %d of %d finished, events %s%n",
                trackersFinished.get(), Math.min(TRACKERS, paid.get()), counts(trackerEvents));
        System.out.printf("Errors                  %d%n", errors.get());
        synchronized (errorSamples) {
            errorSamples.forEach(e -> System.out.println("   - " + e));
        }
        if (!stuck.isEmpty()) {
            System.out.println("Stuck orders (first 10):");
            stuck.stream().limit(10).forEach(s -> System.out.println("   - " + s));
        }

        String like = "'eval-" + LABEL + "-rider-%'";
        System.out.println("\nConfirm in the database (docker compose exec postgres psql -U tomato -d tomato):");
        System.out.println("-- orders with two accepted offers (expect 0)");
        System.out.println("SELECT count(*) FROM (SELECT f.order_id FROM offers f JOIN users u ON u.id = f.rider_id"
                + " WHERE u.email LIKE " + like + " AND f.status = 'ACCEPTED' GROUP BY f.order_id HAVING count(*) > 1) t;");
        System.out.println("-- this run's riders over capacity or with leaked slots (expect 0 once everything is delivered)");
        System.out.println("SELECT count(*) FROM riders r JOIN users u ON u.id = r.id WHERE u.email LIKE " + like
                + " AND (r.active > r.capacity OR r.active <> (SELECT count(*) FROM orders o"
                + " WHERE o.rider_id = r.id AND o.status IN ('READY', 'PICKED_UP')));");
        System.out.println("-- offers that timed out in this run");
        System.out.println("SELECT count(*) FROM offers f JOIN users u ON u.id = f.rider_id WHERE u.email LIKE " + like
                + " AND f.status = 'EXPIRED';");
    }

    // ---------------------------------------------------------------- HTTP

    record Res(int status, String body, Map<String, List<String>> headers) {
    }

    /**
     * One request. On 429 it counts the hit under `kind`, waits for Retry-After (at most 5 s) and retries,
     * up to 3 times. Network failures come back as status -1.
     */
    static Res send(String method, String path, String token, String body, Map<String, String> headers,
                    String kind, Duration timeout) {
        for (int attempt = 0; ; attempt++) {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(BASE + path))
                        .timeout(timeout == null ? Duration.ofSeconds(20) : timeout)
                        .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
                if (body != null) {
                    b.header("Content-Type", "application/json");
                }
                if (token != null) {
                    b.header("Authorization", "Bearer " + token);
                }
                headers.forEach(b::header);
                HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                Res res = new Res(r.statusCode(), r.body(), r.headers().map());
                if (r.statusCode() != 429) {
                    return res;
                }
                rateLimited.computeIfAbsent(kind, k -> new AtomicInteger()).incrementAndGet();
                if (attempt >= 3 || !running) {
                    return res;
                }
                long wait = r.headers().firstValueAsLong("Retry-After").orElse(1);
                sleep(Math.min(5, Math.max(1, wait)) * 1000);
            } catch (Exception e) {
                return new Res(-1, e.getClass().getSimpleName() + ": " + e.getMessage(), Map.of());
            }
        }
    }

    static void error(String what, Res r) {
        errors.incrementAndGet();
        if (errorSamples.size() < 10) {
            String body = r.body == null ? "" : r.body.replaceAll("\\s+", " ");
            errorSamples.add(what + " -> HTTP " + r.status + " " + body.substring(0, Math.min(160, body.length())));
        }
    }

    static String code(Res r) {
        try {
            String c = str(obj(Json.parse(r.body)), "code");
            return c == null ? "HTTP_" + r.status : c;
        } catch (RuntimeException e) {
            return "HTTP_" + r.status;
        }
    }

    static String hmac(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- small helpers

    static double[] randomPoint(double lat, double lng, double minKm, double maxKm) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double angle = rnd.nextDouble(2 * Math.PI);
        double km = Math.sqrt(rnd.nextDouble(minKm * minKm, maxKm * maxKm));
        double dLat = km * Math.cos(angle) / 111.32;
        double dLng = km * Math.sin(angle) / (111.32 * Math.cos(Math.toRadians(lat)));
        return new double[]{lat + dLat, lng + dLng};
    }

    static List<Actor> actors(Object list) {
        List<Actor> out = new ArrayList<>();
        for (Object o : list(list)) {
            Map<String, Object> m = obj(o);
            out.add(new Actor(str(m, "id"), str(m, "token")));
        }
        return out;
    }

    static void joinAll(List<Thread> threads) {
        for (Thread t : threads) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static int total(Map<String, AtomicInteger> m) {
        return m.values().stream().mapToInt(AtomicInteger::get).sum();
    }

    static String counts(Map<String, AtomicInteger> m) {
        if (m.isEmpty()) {
            return "none";
        }
        Map<String, Integer> plain = new java.util.TreeMap<>();
        m.forEach((k, v) -> plain.put(k, v.get()));
        return plain.toString();
    }

    static Long avg(List<Long> xs) {
        return xs.isEmpty() ? null : (long) xs.stream().mapToLong(Long::longValue).average().orElse(0);
    }

    static Long p95(List<Long> xs) {
        if (xs.isEmpty()) {
            return null;
        }
        List<Long> s = new ArrayList<>(xs);
        Collections.sort(s);
        return s.get(Math.min(s.size() - 1, (int) Math.ceil(s.size() * 0.95) - 1));
    }

    static String secs(Long ms) {
        return ms == null ? "n/a" : String.format(Locale.ROOT, "%.1f s", ms / 1000.0);
    }

    static String q(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                default -> {
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        return b.append('"').toString();
    }

    static String env(String k, String d) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? d : v;
    }

    static int envInt(String k, int d) {
        return Integer.parseInt(env(k, String.valueOf(d)));
    }

    static double envDouble(String k, double d) {
        return Double.parseDouble(env(k, String.valueOf(d)));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> obj(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object o) {
        return o instanceof List<?> l ? (List<Object>) l : List.of();
    }

    static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? null : v.toString();
    }

    static long num(Map<String, Object> m, String k) {
        return m.get(k) instanceof Number n ? n.longValue() : 0;
    }

    static double dbl(Map<String, Object> m, String k) {
        return m.get(k) instanceof Number n ? n.doubleValue() : 0;
    }

    /** A small JSON parser, so the simulator needs nothing but the JDK. */
    static final class Json {
        private final String s;
        private int i;

        private Json(String s) {
            this.s = s;
        }

        static Object parse(String s) {
            if (s == null || s.isBlank()) {
                return null;
            }
            return new Json(s).value();
        }

        private Object value() {
            ws();
            char c = s.charAt(i);
            if (c == '{') {
                return object();
            }
            if (c == '[') {
                return array();
            }
            if (c == '"') {
                return string();
            }
            if (s.startsWith("true", i)) {
                i += 4;
                return Boolean.TRUE;
            }
            if (s.startsWith("false", i)) {
                i += 5;
                return Boolean.FALSE;
            }
            if (s.startsWith("null", i)) {
                i += 4;
                return null;
            }
            return number();
        }

        private Map<String, Object> object() {
            i++;
            Map<String, Object> m = new LinkedHashMap<>();
            ws();
            if (s.charAt(i) == '}') {
                i++;
                return m;
            }
            while (true) {
                ws();
                String key = string();
                ws();
                i++; // ':'
                m.put(key, value());
                ws();
                if (s.charAt(i++) == '}') {
                    return m;
                }
            }
        }

        private List<Object> array() {
            i++;
            List<Object> l = new ArrayList<>();
            ws();
            if (s.charAt(i) == ']') {
                i++;
                return l;
            }
            while (true) {
                l.add(value());
                ws();
                if (s.charAt(i++) == ']') {
                    return l;
                }
            }
        }

        private String string() {
            i++;
            StringBuilder b = new StringBuilder();
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') {
                    return b.toString();
                }
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n' -> b.append('\n');
                    case 't' -> b.append('\t');
                    case 'r' -> b.append('\r');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'u' -> {
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                    }
                    default -> b.append(e);
                }
            }
        }

        private Object number() {
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
            String t = s.substring(start, i);
            return t.contains(".") || t.contains("e") || t.contains("E") ? (Object) Double.parseDouble(t) : (Object) Long.parseLong(t);
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }
    }
}
