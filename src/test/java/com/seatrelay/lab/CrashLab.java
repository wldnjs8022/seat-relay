package com.seatrelay.lab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.seatrelay.SeatRelayApplication;
import com.seatrelay.carrier.FakeCarrier;
import com.seatrelay.lab.LabDatabase.Cut;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.store.BoardReader.Answer;
import com.seatrelay.store.BoardReader.Board;
import com.seatrelay.store.BoardReader.BoardSeat;
import com.seatrelay.store.BoardReader.Place;
import com.seatrelay.store.BoardReader.SeatState;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.ShowStore;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실험 4. 서버를 죽이고 멈추면 무엇을 잃나.
 *
 * <p>PostgreSQL 하나에 서버(JVM) 두 대를 붙이고 {@code kill -9}와 {@code kill -STOP}을 보낸다. 마감을 서버 메모리의 타이머가
 * 기억하는 구현({@link MemoryTimerServer})에 같은 일을 시켜 견준다.
 */
@Tag("lab")
@Tag("crash")
class CrashLab {

    private static final Duration WINDOW = Duration.ofSeconds(1);
    /** 알림이 늦으면 마감을 이만큼까지 미룬다. 견주는 두 구현이 똑같이 그런다. */
    private static final Duration NOTICE_GRACE = Duration.ofSeconds(2);
    private static final int SHOWS = 2;
    private static final int SEATS = 12;
    /** 처음에 1장, 2장, 3장, 1장, ... 씩 팔렸다. */
    private static final List<Integer> BOOKINGS = List.of(1, 2, 3);
    /** 줄을 서는 사람. 열에 넷은 둘이, 하나는 셋이 왔다. */
    private static final int PEOPLE = 14;
    private static final int CANCELLERS = 2;
    /** 한 바퀴에 kill -9가 네 번, kill -STOP이 두 번이다. */
    private static final int CYCLES = 3;

    private static final String CALM = "calm";
    private static final String KILL_ONE = "kill one";
    private static final String FREEZE_ONE = "freeze one";
    private static final String KILL_BOTH = "kill both";

    /** 살아 있는 서버가 하나라도 있으면, 마감이 지난 제안은 이 안에 다음 사람에게 넘어가야 한다(P6). */
    private static final long HAND_OVER_MILLIS = 5000;

    private static final int QUIET_SHOWS = 20;
    private static final Duration QUIET_WINDOW = Duration.ofSeconds(4);

    private static final String THIS = "이 구현 (마감을 DB에서 찾음)";
    private static final String TIMER = "메모리 타이머";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * @param cutByKills 죽는 순간 열려 있던 트랜잭션. SQL 사이의 모든 틈은 CrashAtEverySqlTest가 본다
     * @param cutByFreezes 멈춘 동안 DB가 끊은 트랜잭션
     * @param forgotten "됐다"고 답했는데 DB에 없는 일
     * @param twice 한 번 신청했는데 줄에 두 번 선 사람
     * @param stuck 마감이 지난 채 아무도 넘기지 않는 좌석
     * @param prolonged 10초 넘게 늦게 발견되어 답할 시간을 새로 받은 제안. 넘기기까지 걸린 시간으로는 드러나지 않는다
     * @param errors 503이 아닌 5xx. 다시 보내라는 답이 아니라 서버의 결함이다
     * @param offersToParties {@code offers} 가운데 둘이나 셋이 온 일행에게 간 것. 0이면 일행을 시험하지 않은 것이다
     * @param notices 통신사가 받은 알림. 사람들이 대개 곧바로 답해서, 알리기 전에 끝나는 제안이 더 많다
     */
    private record Tally(String name, int kills, Cut cutByKills, int freezes, Cut cutByFreezes, int answered, int retried,
            int broken, int forgotten, int twice, int stuck, int prolonged, int errors, Map<String, Long> longestHandOver,
            int offers, int offersToParties, int notices) {
    }

    /** 고장 하나를 낸 때부터 두 서버가 모두 돌아온 때까지. */
    private record Phase(String what, Instant from, Instant until) {
    }

    /** @param handedOver 답하지 않은 첫 사람에게서 다음 사람에게 넘어간 좌석 */
    private record Quiet(String name, String fault, int handedOver, Long slowestMillis) {
    }

    /**
     * 멈춘 서버에 등록을 보낸다. 답은 오지 않는다. 사람들은 다른 서버로 다시 보내 줄을 섰다가 마음을 바꿔 나간다. 그 뒤에 멈췄던 서버가
     * 깨어나 쌓여 있던 등록을 처리한다. 다시 보낼 때 같은 요청 번호를 썼을 때와 그러지 않았을 때를 견준다.
     */
    @Test
    void aFrozenServerWakesUpAfterEveryoneHasLeft() throws Exception {
        int people = 10;
        Map<String, Integer> backInLine = new LinkedHashMap<>();
        for (boolean sameKey : new boolean[] {false, true}) {
            try (LabDatabase db = new LabDatabase("resend_" + sameKey, 2);
                    FakeCarrier carrier = new FakeCarrier("127.0.0.1", 0);
                    ServerProcess one = server(SeatRelayApplication.class, 18111, db, carrier, WINDOW);
                    ServerProcess two = server(SeatRelayApplication.class, 18112, db, carrier, WINDOW);
                    HttpClient http = HttpClient.newHttpClient()) {
                long showId = new ShowStore(db.jdbc).createSoldOut("resend", Instant.now().plus(Duration.ofHours(1)), 1, 1);
                one.start();
                two.start();
                one.awaitHealthy(http);
                two.awaitHealthy(http);

                one.freeze();
                List<CompletableFuture<?>> unanswered = new ArrayList<>();
                for (int i = 0; i < people; i++) {
                    unanswered.add(http.sendAsync(join(one, showId, "person-" + i, "first").timeout(Duration.ofSeconds(1)).build(),
                            BodyHandlers.ofString()));
                }
                assertThat(unanswered).allSatisfy(join -> assertThatThrownBy(join::get).hasCauseInstanceOf(HttpTimeoutException.class));
                for (int i = 0; i < people; i++) {
                    Place place = JSON.readValue(ok(http, join(two, showId, "person-" + i, sameKey ? "first" : "second")), Place.class);
                    ok(http, HttpRequest.newBuilder(URI.create(two.url + "/api/waitings/" + place.waitingId()))
                            .header("X-User-Id", "person-" + i).DELETE());
                }
                one.thaw();
                Thread.sleep(2000);
                backInLine.put(sameKey ? "같은 요청 번호로 다시 보냄" : "요청 번호를 새로 지어 다시 보냄",
                        db.jdbc.sql("SELECT count(*) FROM waitings WHERE status = 'WAITING'").query(Integer.class).single());
            }
        }

        StringBuilder csv = new StringBuilder("다른 서버로 다시 보낼 때,줄을 섰다가 나간 사람,서버가 깨어난 뒤 다시 줄에 서 있는 사람\n");
        backInLine.forEach((how, count) -> csv.append(how + "," + people + "," + count + "\n"));
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/crash-resend.csv"), csv);
        assertThat(backInLine.values()).containsExactly(people, 0);
    }

    private static HttpRequest.Builder join(ServerProcess server, long showId, String user, String key) {
        return HttpRequest.newBuilder(URI.create(server.url + "/api/shows/" + showId + "/waitings")).header("X-User-Id", user)
                .header("Idempotency-Key", key).POST(BodyPublishers.noBody());
    }

    private static String ok(HttpClient http, HttpRequest.Builder request) throws Exception {
        HttpResponse<String> response = http.send(request.build(), BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.uri() + " " + response.body()).isLessThan(300);
        return response.body();
    }

    /**
     * 서버가 모두 꺼진 채 마감이 지난다. 다시 켰을 때 아무도 줄에서 쫓겨나지 않고, 제안받았던 사람은 답할 수 있어야 한다.
     */
    @Test
    void everyServerIsDownUntilLongAfterTheDeadline() throws Exception {
        try (LabDatabase db = new LabDatabase("outage", 2);
                FakeCarrier carrier = new FakeCarrier("127.0.0.1", 0);
                ServerProcess one = server(SeatRelayApplication.class, 18113, db, carrier, QUIET_WINDOW);
                HttpClient http = HttpClient.newHttpClient()) {
            one.start();
            one.awaitHealthy(http);
            List<Long> offers = offerOneSeatPerShow(db, http, one, one);
            one.kill();
            Thread.sleep(QUIET_WINDOW.plusSeconds(10));
            one.start();
            one.awaitHealthy(http);

            for (long offer : offers) {
                ok(http, HttpRequest.newBuilder(URI.create(one.url + "/api/assignments/" + offer + "/accept"))
                        .header("X-User-Id", "first").POST(BodyPublishers.noBody()));
            }

            assertThat(db.jdbc.sql("SELECT DISTINCT status FROM waitings WHERE user_id = 'first'").query(String.class).list())
                    .containsExactly("SEATED");
        }
    }

    /**
     * 공연마다 제안이 하나씩 열려 있을 때 그 제안을 만든 서버가 사라지고 돌아오지 않는다. 그 뒤로는 아무도 아무것도 요청하지 않는다. 남은
     * 서버가 스스로 알아채야 한다.
     */
    @Test
    void theServerThatMadeTheOffersNeverComesBack() throws Exception {
        List<Quiet> rows = new ArrayList<>();
        try (ExecutorService sideBySide = Executors.newFixedThreadPool(4)) {
            List<Future<Quiet>> running = List.of(
                    sideBySide.submit(() -> quiet(THIS, "kill -9", "quiet_relay_kill", SeatRelayApplication.class, 18101)),
                    sideBySide.submit(() -> quiet(TIMER, "kill -9", "quiet_timer_kill", MemoryTimerServer.class, 18103)),
                    sideBySide.submit(() -> quiet(THIS, "kill -STOP", "quiet_relay_stop", SeatRelayApplication.class, 18105)),
                    sideBySide.submit(() -> quiet(TIMER, "kill -STOP", "quiet_timer_stop", MemoryTimerServer.class, 18107)));
            for (Future<Quiet> one : running) {
                rows.add(one.get());
            }
        }

        StringBuilder csv = new StringBuilder("방법,제안을 만든 서버에 한 일,제안,다음 사람에게 넘어간 제안,마감 뒤 넘기기까지 가장 오래(ms)\n");
        rows.forEach(row -> csv.append(String.join(",", row.name(), row.fault(), "" + QUIET_SHOWS, "" + row.handedOver(),
                row.slowestMillis() == null ? "" : "" + row.slowestMillis())).append('\n'));
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/crash-quiet.csv"), csv);
        assertThat(rows).filteredOn(row -> row.name().equals(THIS)).allSatisfy(row -> {
            assertThat(row.handedOver()).isEqualTo(QUIET_SHOWS);
            assertThat(row.slowestMillis()).isLessThan(HAND_OVER_MILLIS);
        });
        assertThat(rows).filteredOn(row -> row.name().equals(TIMER))
                .allSatisfy(row -> assertThat(row.handedOver()).isLessThan(QUIET_SHOWS));
    }

    private static Quiet quiet(String name, String fault, String database, Class<?> main, int port) throws Exception {
        try (LabDatabase db = new LabDatabase(database, 2);
                FakeCarrier carrier = new FakeCarrier("127.0.0.1", 0);
                ServerProcess one = server(main, port, db, carrier, QUIET_WINDOW);
                ServerProcess two = server(main, port + 1, db, carrier, QUIET_WINDOW);
                HttpClient http = HttpClient.newHttpClient()) {
            one.start();
            two.start();
            one.awaitHealthy(http);
            two.awaitHealthy(http);
            offerOneSeatPerShow(db, http, one, two);
            if (fault.equals("kill -9")) {
                one.kill();
            } else {
                one.freeze();
            }
            Thread.sleep(QUIET_WINDOW.plusMillis(HAND_OVER_MILLIS));
            return db.jdbc.sql("""
                            SELECT count(*) FILTER (WHERE user_id = 'second') AS handed_over,
                                   max(extract(epoch FROM ended_at - expires_at) * 1000) FILTER (WHERE status = 'EXPIRED') AS slowest
                            FROM assignments
                            """)
                    .query((rs, row) -> new Quiet(name, fault, rs.getInt("handed_over"),
                            rs.getObject("slowest") == null ? null : rs.getLong("slowest"))).single();
        }
    }

    /** 공연마다 좌석 하나를 취소해 first에게 제안이 가게 한다. 그 뒤에 second가 기다린다. 제안의 번호를 돌려준다. */
    private static List<Long> offerOneSeatPerShow(LabDatabase db, HttpClient http, ServerProcess offers, ServerProcess joins)
            throws Exception {
        for (int i = 0; i < QUIET_SHOWS; i++) {
            long showId = new ShowStore(db.jdbc).createSoldOut("quiet " + i, Instant.now().plus(Duration.ofHours(1)), 1, 1);
            long ticket = db.jdbc.sql("SELECT id FROM assignments WHERE show_id = :id").param("id", showId)
                    .query(Long.class).single();
            ok(http, join(joins, showId, "first", "1"));
            ok(http, join(joins, showId, "second", "1"));
            ok(http, HttpRequest.newBuilder(URI.create(offers.url + "/api/assignments/" + ticket + "/cancel"))
                    .header("X-User-Id", "buyer-A1").POST(BodyPublishers.noBody()));
        }
        return db.jdbc.sql("SELECT id FROM assignments WHERE status = 'OFFERED' ORDER BY id").query(Long.class).list();
    }

    private static ServerProcess server(Class<?> main, int port, LabDatabase db, FakeCarrier carrier, Duration window)
            throws IOException {
        Path logs = Files.createDirectories(Path.of("build/crash-lab"));
        // 어느 서버의 연결인지 DB에서 알아볼 수 있게 이름을 붙인다.
        String url = db.url + (db.url.contains("?") ? "&" : "?") + "ApplicationName=" + port;
        return new ServerProcess(main, port, logs.resolve(main.getSimpleName() + "-" + port + ".log"),
                List.of("--spring.datasource.url=" + url, "--spring.datasource.username=" + db.user,
                        "--spring.datasource.password=" + db.password, "--relay.offer-window.min=" + window.toMillis() + "ms",
                        "--relay.offer-window.max=" + window.toMillis() + "ms", "--relay.offer-window.rounds=1",
                        "--relay.offer-window.night.until=00:00",
                        "--relay.offer-window.notice-grace=" + NOTICE_GRACE.toMillis() + "ms",
                        "--relay.carrier-url=http://127.0.0.1:" + carrier.port(), "--spring.main.banner-mode=off",
                        "--logging.level.root=warn"));
    }

    /**
     * 사람들이 HTTP로 줄을 서고 답하고 취소하는 동안 서버를 죽이고 멈추기를 되풀이한다. 답을 못 받은 사람은 다른 서버에 같은 요청을 다시
     * 보낸다. 끝난 뒤 셋을 본다. 약속을 어겼나, "됐다"고 답한 것이 DB에 남아 있나, 마감이 지난 채 묶인 좌석이 있나.
     */
    @Test
    void killAndFreezeServersUnderLoad() throws Exception {
        List<Tally> tallies = new ArrayList<>();
        try (ExecutorService sideBySide = Executors.newFixedThreadPool(2)) {
            Future<Tally> relay = sideBySide.submit(() -> run(THIS, "crash_relay", SeatRelayApplication.class, 18091));
            Future<Tally> timer = sideBySide.submit(() -> run(TIMER, "crash_timer", MemoryTimerServer.class, 18093));
            tallies.add(relay.get());
            tallies.add(timer.get());
        }

        report(tallies);
        Tally relay = tallies.getFirst();
        assertThat(relay.broken()).isZero();
        assertThat(relay.forgotten()).isZero();
        assertThat(relay.twice()).isZero();
        assertThat(relay.stuck()).isZero();
        assertThat(relay.prolonged()).isZero();
        assertThat(relay.errors()).isZero();
        assertThat(relay.offersToParties()).isGreaterThan(100);
        assertThat(relay.notices()).isGreaterThan(100);
        // 둘을 함께 죽일 때 나중에 죽는 서버만 때를 고르지 않는다.
        assertThat(relay.cutByKills().open()).isGreaterThanOrEqualTo(relay.kills() - CYCLES);
        assertThat(relay.cutByFreezes().open()).isGreaterThanOrEqualTo(relay.freezes());
        // 둘 다 죽였을 때는 살아 있는 서버가 없으므로 약속한 시간을 묻지 않는다.
        assertThat(relay.longestHandOver()).hasEntrySatisfying(KILL_ONE, slowest -> assertThat(slowest).isLessThan(HAND_OVER_MILLIS))
                .hasEntrySatisfying(FREEZE_ONE, slowest -> assertThat(slowest).isLessThan(HAND_OVER_MILLIS));
    }

    private static Tally run(String name, String database, Class<?> main, int port) throws Exception {
        try (LabDatabase db = new LabDatabase(database, 4);
                FakeCarrier carrier = new FakeCarrier("127.0.0.1", 0);
                ServerProcess one = server(main, port, db, carrier, WINDOW);
                ServerProcess two = server(main, port + 1, db, carrier, WINDOW);
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build()) {
            List<Long> shows = IntStream.range(0, SHOWS).mapToObj(i -> new ShowStore(db.jdbc)
                    .createSoldOut("crash " + i, Instant.now().plus(Duration.ofHours(1)), 1, SEATS, BOOKINGS)).toList();
            one.start();
            two.start();
            one.awaitHealthy(http);
            two.awaitHealthy(http);

            Crowd crowd = new Crowd(http, List.of(one.url, two.url), shows);
            Chaos chaos = new Chaos(db, http, one, two);
            crowd.start();
            chaos.run();
            crowd.stop();
            // 두 서버가 모두 살아 있다. 남은 제안이 끝날 시간을 넉넉히 준다.
            Thread.sleep(WINDOW.plusSeconds(2));

            return tally(name, db, carrier, shows, crowd, chaos);
        }
    }

    private static Tally tally(String name, LabDatabase db, FakeCarrier carrier, List<Long> shows, Crowd crowd, Chaos chaos) {
        List<String> broken = new ArrayList<>();
        Map<String, Long> longestHandOver = new HashMap<>();
        Map<Long, AssignmentStatus> statuses = new ConcurrentHashMap<>();
        Set<Long> waitings = new HashSet<>();
        int stuck = 0;
        int prolonged = 0;
        int offers = 0;
        int offersToParties = 0;
        for (long showId : shows) {
            RelaySnapshot after = JdbcSnapshots.read(db.jdbc, showId);
            broken.addAll(RelayPromises.broken(after, WINDOW, 2));
            broken.addAll(RelayPromises.misdelivered(after, JdbcSnapshots.delivered(db.jdbc, showId, carrier)));
            prolonged += RelayPromises.prolonged(after, WINDOW.plus(NOTICE_GRACE)).size();
            after.waitings().forEach(waiting -> waitings.add(waiting.id()));
            for (Assignment assignment : after.assignments()) {
                statuses.put(assignment.id(), assignment.status());
                if (assignment.waitingId() != null) {
                    offers++;
                    offersToParties += assignment.seats().count() > 1 ? 1 : 0;
                }
                if (assignment.status() == AssignmentStatus.EXPIRED) {
                    longestHandOver.merge(chaos.during(assignment.expiresAt(), assignment.endedAt()),
                            Duration.between(assignment.expiresAt(), assignment.endedAt()).toMillis(), Math::max);
                }
                if (assignment.status() == AssignmentStatus.OFFERED
                        && assignment.expiresAt().isBefore(Instant.now().minusSeconds(1))) {
                    stuck += assignment.seats().count();
                }
            }
        }
        broken.forEach(line -> System.out.println(name + ": " + line));
        long forgotten = crowd.promises.stream().filter(promise -> !promise.keptBy(statuses, waitings)).count();
        // 한 사람은 한 번만 신청한다. 다시 보낸 것은 같은 신청이다.
        int twice = db.jdbc.sql("SELECT count(*) FROM (SELECT 1 FROM waitings GROUP BY user_id HAVING count(*) > 1) t")
                .query(Integer.class).single();
        return new Tally(name, chaos.kills, db.cutByKills(), chaos.freezes, db.cutByFreezes(),
                crowd.promises.size(), crowd.retries.get(), broken.size(), (int) forgotten, twice, stuck, prolonged,
                crowd.errors.get(), longestHandOver, offers, offersToParties, carrier.received().size());
    }

    private static void report(List<Tally> tallies) throws IOException {
        StringBuilder csv = new StringBuilder("방법,kill -9,그때 끊긴 트랜잭션,그 가운데 이미 쓴 것,kill -STOP,"
                + "그때 끊긴 트랜잭션,그 가운데 이미 쓴 것,성공했다고 답한 요청,다시 보낸 요청,어긴 약속,답과 다른 결과,줄에 두 번 선 사람,"
                + "묶인 좌석(24석 가운데),시간을 새로 받은 제안,503이 아닌 오류,넘기기까지 가장 오래(ms): 평소,하나를 죽였을 때,"
                + "하나를 멈췄을 때,둘 다 죽였을 때,제안,그 가운데 둘이나 셋에게 간 것,통신사가 받은 알림\n");
        for (Tally tally : tallies) {
            csv.append(String.join(",", tally.name(), "" + tally.kills(), "" + tally.cutByKills().open(),
                    "" + tally.cutByKills().written(), "" + tally.freezes(), "" + tally.cutByFreezes().open(),
                    "" + tally.cutByFreezes().written(), "" + tally.answered(), "" + tally.retried(), "" + tally.broken(),
                    "" + tally.forgotten(), "" + tally.twice(), "" + tally.stuck(), "" + tally.prolonged(), "" + tally.errors(),
                    "" + tally.longestHandOver().get(CALM),
                    "" + tally.longestHandOver().get(KILL_ONE), "" + tally.longestHandOver().get(FREEZE_ONE),
                    "" + tally.longestHandOver().get(KILL_BOTH), "" + tally.offers(), "" + tally.offersToParties(),
                    "" + tally.notices())).append('\n');
        }
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/crash.csv"), csv);
    }

    /** 서버를 죽이고 멈추는 차례. 다음 일을 하기 전에 두 서버가 모두 돌아온 것을 확인한다. */
    private static final class Chaos {

        private final LabDatabase db;
        private final HttpClient http;
        private final ServerProcess one;
        private final ServerProcess two;
        private final List<Phase> phases = new ArrayList<>();
        private int kills;
        private int freezes;

        private Chaos(LabDatabase db, HttpClient http, ServerProcess one, ServerProcess two) {
            this.db = db;
            this.http = http;
            this.one = one;
            this.two = two;
        }

        private void run() throws Exception {
            Thread.sleep(1500);
            for (int cycle = 0; cycle < CYCLES; cycle++) {
                for (ServerProcess victim : List.of(one, two)) {
                    during(KILL_ONE, () -> {
                        freezeWithAShowLocked(victim);
                        victim.kill();
                        kills++;
                        victim.start();
                    });
                    during(FREEZE_ONE, () -> {
                        freezeWithAShowLocked(victim);
                        freezes++;
                        Thread.sleep(3500);
                        victim.thaw();
                    });
                }
                during(KILL_BOTH, () -> {
                    freezeWithAShowLocked(one);
                    one.kill();
                    two.kill();
                    kills += 2;
                    one.start();
                    two.start();
                });
            }
        }

        /**
         * 공연 잠금을 쥔 채로 멈춘다. 쥐지 않은 순간이었으면 곧바로 깨우고 다시 멈춘다. 아무 때나 죽이고 멈추면 하던 트랜잭션이 없을 때가
         * 많다. 그때는 잃을 것도, 남을 막을 것도 없다.
         */
        private void freezeWithAShowLocked(ServerProcess victim) throws Exception {
            for (int attempt = 0; attempt < 2_000; attempt++) {
                victim.freeze();
                boolean holdsTheLock = db.jdbc.sql("""
                                SELECT EXISTS (SELECT 1 FROM pg_stat_activity server JOIN pg_locks lock ON lock.pid = server.pid
                                               WHERE server.datname = current_database() AND server.application_name = :server
                                                 AND server.state = 'idle in transaction'
                                                 AND lock.locktype = 'advisory' AND lock.granted)
                                """).param("server", victim.name).query(Boolean.class).single();
                if (holdsTheLock) {
                    return;
                }
                victim.thaw();
                Thread.sleep(5);
            }
            throw new IllegalStateException("server " + victim.url + " never held a show lock while it was stopped");
        }

        private void during(String what, Step step) throws Exception {
            Instant from = Instant.now();
            step.run();
            one.awaitHealthy(http);
            two.awaitHealthy(http);
            phases.add(new Phase(what, from, Instant.now()));
            Thread.sleep(1500);
        }

        /** 그사이에 겹친 고장. 멈추기 직전에 마감된 제안도 고장 때문에 늦으므로 그 고장의 몫이다. */
        private String during(Instant from, Instant until) {
            return phases.stream().filter(phase -> from.isBefore(phase.until()) && until.isAfter(phase.from()))
                    .map(Phase::what).findFirst().orElse(CALM);
        }

        private interface Step {
            void run() throws Exception;
        }
    }

    /** 서버가 "됐다"고 답한 일 하나. */
    private record Promise(String kind, long id) {

        private boolean keptBy(Map<Long, AssignmentStatus> assignments, Set<Long> waitings) {
            return switch (kind) {
                case "join" -> waitings.contains(id);
                // 받은 표는 나중에 취소될 수 있다.
                case "accept" -> assignments.get(id) == AssignmentStatus.CONFIRMED
                        || assignments.get(id) == AssignmentStatus.CANCELLED;
                case "decline" -> assignments.get(id) == AssignmentStatus.DECLINED;
                case "cancel" -> assignments.get(id) == AssignmentStatus.CANCELLED;
                default -> throw new IllegalStateException(kind);
            };
        }
    }

    /** 줄을 서고, 제안에 답하고, 표를 취소하는 사람들. 서버가 답하지 않으면 다른 서버에 같은 요청을 다시 보낸다. */
    private static final class Crowd {

        private final HttpClient http;
        private final List<String> servers;
        private final List<Long> shows;
        private final Queue<Promise> promises = new ConcurrentLinkedQueue<>();
        private final AtomicInteger retries = new AtomicInteger();
        private final AtomicInteger errors = new AtomicInteger();
        private final ExecutorService threads = Executors.newFixedThreadPool(PEOPLE + CANCELLERS);
        private final List<Future<?>> running = new ArrayList<>();
        private volatile boolean done;

        private Crowd(HttpClient http, List<String> servers, List<Long> shows) {
            this.http = http;
            this.servers = servers;
            this.shows = shows;
        }

        private void start() {
            for (int i = 0; i < PEOPLE; i++) {
                int thread = i;
                running.add(threads.submit(() -> {
                    SplittableRandom random = new SplittableRandom(thread);
                    for (int n = 0; !done; n++) {
                        liveThroughOneWaiting("p" + thread + "-" + n, shows.get(random.nextInt(SHOWS)), random);
                    }
                    return null;
                }));
            }
            for (int i = 0; i < CANCELLERS; i++) {
                SplittableRandom random = new SplittableRandom(1000 + i);
                running.add(threads.submit(() -> {
                    while (!done) {
                        cancelSomeone(shows.get(random.nextInt(SHOWS)), random);
                        Thread.sleep(40);
                    }
                    return null;
                }));
            }
        }

        private void stop() throws Exception {
            done = true;
            for (Future<?> one : running) {
                one.get();
            }
            threads.shutdown();
        }

        private void liveThroughOneWaiting(String user, long showId, SplittableRandom random) throws Exception {
            int dice = random.nextInt(10);
            String party = "{\"partySize\": " + (dice < 5 ? 1 : dice < 9 ? 2 : 3) + "}";
            Place place = call("POST", "/api/shows/" + showId + "/waitings", user, party, Place.class).orElseThrow();
            promised("join", place.waitingId());
            long giveUp = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (place.offer() == null && place.status().equals("WAITING") && System.nanoTime() < giveUp && !done) {
                Thread.sleep(50);
                place = call("GET", "/api/waitings/" + place.waitingId(), user, Place.class).orElseThrow();
            }
            int mood = random.nextInt(10);
            if (place.offer() != null && mood < 5) {
                answer("accept", place.offer().assignmentId(), user);
            } else if (place.offer() != null && mood < 7) {
                answer("decline", place.offer().assignmentId(), user);
                call("DELETE", "/api/waitings/" + place.waitingId(), user, Place.class);
            } else if (place.offer() == null) {
                call("DELETE", "/api/waitings/" + place.waitingId(), user, Place.class);
            }
            // 나머지는 제안을 보고도 답하지 않는다. 만료되어 다음 사람에게 넘어간다.
        }

        private void cancelSomeone(long showId, SplittableRandom random) throws Exception {
            List<BoardSeat> taken = call("GET", "/api/shows/" + showId, "someone", Board.class).orElseThrow().seats()
                    .stream().filter(seat -> seat.state() == SeatState.TAKEN).toList();
            if (!taken.isEmpty()) {
                BoardSeat seat = taken.get(random.nextInt(taken.size()));
                answer("cancel", seat.assignmentId(), seat.userId());
            }
        }

        private void answer(String kind, long assignmentId, String user) throws Exception {
            if (call("POST", "/api/assignments/" + assignmentId + "/" + kind, user, Answer.class).isPresent()) {
                promised(kind, assignmentId);
            }
        }

        private void promised(String kind, long id) {
            promises.add(new Promise(kind, id));
        }

        private <T> Optional<T> call(String method, String path, String user, Class<T> type) throws Exception {
            return call(method, path, user, null, type);
        }

        /**
         * 규칙이 거절하면(4xx) 빈 값. 서버가 답하지 않거나 5xx면 답을 들을 때까지 서버를 바꿔 가며 다시 보낸다.
         *
         * @param body 보낼 JSON. 없으면 null
         */
        private <T> Optional<T> call(String method, String path, String user, String body, Class<T> type) throws Exception {
            BodyPublisher content = body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body);
            int first = Math.floorMod(user.hashCode(), servers.size());
            for (int attempt = 0; attempt < 600; attempt++) {
                HttpRequest request = HttpRequest.newBuilder(URI.create(servers.get((first + attempt) % servers.size()) + path))
                        .method(method, content).header("Content-Type", "application/json").header("X-User-Id", user)
                        .header("Idempotency-Key", "1")
                        .timeout(Duration.ofSeconds(3)).build();
                try {
                    HttpResponse<String> response = http.send(request, BodyHandlers.ofString());
                    if (response.statusCode() < 300) {
                        return Optional.of(JSON.readValue(response.body(), type));
                    }
                    if (response.statusCode() < 500) {
                        return Optional.empty();
                    }
                    if (response.statusCode() != 503) {
                        errors.incrementAndGet();
                    }
                } catch (IOException e) {
                    // 죽었거나 멈췄다.
                }
                retries.incrementAndGet();
                Thread.sleep(attempt < 2 ? 20 : 100);
            }
            throw new IllegalStateException("no server answered " + method + " " + path);
        }
    }
}
