package com.seatrelay.lab;

import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.RelayEngine;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.Show;
import com.seatrelay.relay.Waiting;
import com.seatrelay.relay.Windows;
import com.seatrelay.service.OfferSweeper;
import com.seatrelay.service.RelayProperties;
import com.seatrelay.service.RelayService;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import com.seatrelay.store.ShowStore.ShowAt;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.LongSummaryStatistics;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.CallbackPreferringPlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 실험 2. 공연 잠금 때문에 얼마나 느려지나. 등록이 쉬지 않고 들어올 때, 줄이 막 열렸을 때, 등록이 한꺼번에 몰릴 때, 만료가 밀렸을 때를 잰다.
 *
 * <p>등록을 보내는 셋은 서비스 둘로 서버 두 대를 흉내 낸다. 쉬지 않고 들어올 때는 서비스를 그대로 두고 공연 잠금만 바꾸거나, 잠금을 빼고
 * SERIALIZABLE에 맡긴다. 두 방법에서 서버 안의 문을 빼 보기도 한다. 취소를 하나씩 끼워 넣어(앞의 것이 끝나고 0.1초 뒤에 다음 것) 등록을
 * 1초에 몇 건 받는지, 취소 하나가 끝나기까지 얼마나 기다리는지 본다.
 *
 * <p>실제 서버와 달리 DB의 제한 시간은 걸지 않는다. 걸면 막힌 취소가 4초에 끊겨서 얼마나 더 기다렸을지 보이지 않는다.
 */
@Tag("lab")
@Tag("cost")
class LockCostLab {

    private static final Duration WARM_UP = Duration.ofSeconds(2);
    private static final Duration RUN = Duration.ofSeconds(10);
    private static final Duration BETWEEN_CANCELS = Duration.ofMillis(100);
    /** 방법마다 이만큼 되풀이해 잰다. 한 번만 쟀더니 같은 방법도 1초에 천 건이 넘게 다를 때가 있었다. */
    private static final int PASSES = 5;
    /** 서버마다 등록을 쉬지 않고 보내는 사람. 서버 안의 문이 이 가운데 다섯씩 DB로 들여보낸다. */
    private static final int JOINERS_PER_SERVER = 16;
    private static final int CONNECTIONS_PER_SERVER = 20;
    private static final Duration WINDOW = Duration.ofMinutes(10);
    private static final RelayProperties PROPERTIES =
            new RelayProperties(Windows.fixed(WINDOW), 2, Duration.ZERO);

    /** 이 스레드가 방금 보낸 요청에서 DB가 되돌린 트랜잭션의 수. 보내기 전에 0으로 둔다. */
    private static final ThreadLocal<Integer> ROLLED_BACK = ThreadLocal.withInitial(() -> 0);

    /** 줄이 이만큼 길어질 때마다 끊어 잰다. */
    private static final int[] LENGTHS = {0, 100, 1_000, 3_000, 6_000};
    private static final int NEW_SHOWS = 10;
    private static final int NEW_SHOWS_WITH_A_CANCEL = 40;

    /** 한꺼번에 등록하는 사람. */
    private static final int[] RUSHES = {1_000, 3_000, 10_000};
    private static final int SHOWS_PER_RUSH = 5;

    private record Method(String lock, Function<LabDatabase, RelayService> server) {
    }

    private static final Method ALL_EXCLUSIVE = new Method("등록도 배타로 (권고 잠금)", db -> server(db, new ShowLock(db.jdbc) {
        @Override
        public void shared(long showId) {
            exclusive(showId);
        }
    }));
    private static final Method ROW_LOCK = new Method("공연 행에 FOR SHARE / FOR UPDATE", db -> server(db, new ShowLock(db.jdbc) {
        @Override
        public void shared(long showId) {
            db.jdbc.sql("SELECT id FROM shows WHERE id = :id FOR SHARE").param("id", showId).query(Long.class).single();
        }

        @Override
        public void exclusive(long showId) {
            db.jdbc.sql("SELECT id FROM shows WHERE id = :id FOR UPDATE").param("id", showId).query(Long.class).single();
        }
    }));
    private static final Method OURS = new Method("이 구현 (공유·배타 권고 잠금)", LockCostLab::ours);
    private static final List<Method> METHODS = List.of(ALL_EXCLUSIVE, ROW_LOCK,
            new Method("잠금 없이 SERIALIZABLE", LockCostLab::serializable), OURS,
            new Method("세마포어를 뺀 SERIALIZABLE", db -> new WithoutGate(db, noLock(db), serializableTransactions(db))),
            new Method("세마포어를 뺀 이 구현", db -> new WithoutGate(db, new ShowLock(db.jdbc), db.serviceTransactions)));

    /**
     * 한 방법을 한 번 잰 것.
     *
     * @param waits 취소가 끝나기까지(ns). 등록이 멈춘 뒤에야 끝난 취소도 넣는다. 등록이 더 이어졌으면 더 기다렸을 것이다
     * @param cancelled 등록이 이어지는 동안 끝난 취소
     * @param refused 너무 오래 기다려서 503으로 답했을 등록과 취소
     * @param joinsRolledBack DB가 되돌려서 다시 한 등록 트랜잭션
     */
    private record Cost(int joins, List<Long> waits, int cancelled, int refused, int joinsRolledBack, int cancelsRolledBack) {

        private long joinsPerSecond() {
            return joins / RUN.toSeconds();
        }
    }

    private int measured;

    /** 여섯 방법을 한 번씩 재는 바퀴를 되풀이한다. 먼저 잰 것과 나중에 잰 것이 갈리지 않게, 바퀴마다 다른 방법부터 시작한다. */
    @Test
    void whatEachLockCostsWhileRegistrationsPourIn() throws Exception {
        Map<Method, List<Cost>> costs = METHODS.stream().collect(Collectors.toMap(Function.identity(), one -> new ArrayList<>()));
        for (int pass = 0; pass < PASSES; pass++) {
            for (int i = 0; i < METHODS.size(); i++) {
                Method method = METHODS.get((pass + i) % METHODS.size());
                costs.get(method).add(measure(method));
            }
        }
        report(costs);

        assertThat(median(costs.get(OURS), Cost::joinsPerSecond))
                .isGreaterThan(median(costs.get(ALL_EXCLUSIVE), Cost::joinsPerSecond));
        assertThat(costs.get(OURS)).allSatisfy(cost -> assertThat(cost.refused()).isZero());
    }

    /**
     * 줄이 막 열렸을 때. 위의 시험은 처음 2초를 재지 않으므로 이때가 빠진다. 새 공연을 거듭 열어 등록만 보내고, 또 거듭 열어 이번에는 열 명이
     * 섰을 때 취소도 하나 보낸다. 등록이 INSERT부터 하면 SERIALIZABLE에서 등록끼리 부딪치지 않으므로, 두 방법을 그렇게 고쳐서도 본다.
     */
    @Test
    void howALineOpens() throws Exception {
        Opening ours = open("이 구현 (공유·배타 권고 잠금)", LockCostLab::ours);
        List<Opening> openings = List.of(open("잠금 없이 SERIALIZABLE", LockCostLab::serializable), ours,
                open("INSERT부터 하는 SERIALIZABLE", db -> new Serializable(db, new InsertFirst(db.jdbc))),
                open("INSERT부터 하는 이 구현", db -> server(db, new InsertFirst(db.jdbc), new ShowLock(db.jdbc))));

        StringBuilder csv = new StringBuilder("공연 잠금,줄을 선 순서: 부터,까지,1초에 받은 등록,다시 한 트랜잭션: 등록 하나에(평균)\n");
        StringBuilder cancels = new StringBuilder("공연 잠금,보낸 취소,끝나기까지: 중앙값(ms),가장 오래(ms),다시 한 트랜잭션: 취소 하나에(평균),가장 많이\n");
        for (Opening opening : openings) {
            for (Stretch stretch : opening.stretches()) {
                csv.append("%s,%d,%d,%d,%.2f%n".formatted(opening.lock(), stretch.from() + 1, stretch.to(),
                        stretch.joinsPerSecond(), stretch.rollbacksPerJoin()));
            }
            List<Cancel> sent = opening.cancels();
            cancels.append("%s,%d,%.1f,%.1f,%.1f,%d%n".formatted(opening.lock(), sent.size(),
                    sent.get(sent.size() / 2).nanos() / 1e6, sent.getLast().nanos() / 1e6,
                    sent.stream().mapToInt(Cancel::rolledBack).average().orElseThrow(),
                    sent.stream().mapToInt(Cancel::rolledBack).max().orElseThrow()));
        }
        System.out.println(csv);
        System.out.println(cancels);
        Files.writeString(Path.of("docs/results/opening.csv"), csv);
        Files.writeString(Path.of("docs/results/opening-cancel.csv"), cancels);

        // 이 구현은 줄이 짧든 길든 고르다.
        long fastest = ours.stretches().stream().mapToLong(Stretch::joinsPerSecond).max().orElseThrow();
        assertThat(ours.stretches()).allSatisfy(stretch -> assertThat(stretch.joinsPerSecond()).isGreaterThan(fastest / 2));
    }

    /** @param cancels 빨리 끝난 것부터 */
    private record Opening(String lock, List<Stretch> stretches, List<Cancel> cancels) {
    }

    /** 줄에 {@code from}명이 섰을 때부터 {@code to}명이 설 때까지. */
    private record Stretch(int from, int to, long joinsPerSecond, double rollbacksPerJoin) {
    }

    /** @param rolledBack 끝나기까지 DB가 되돌린 횟수 */
    private record Cancel(long nanos, int rolledBack) {
    }

    private Opening open(String lock, Function<LabDatabase, RelayService> server) throws Exception {
        try (LabDatabase db = new LabDatabase("opening_" + measured++, 2 * CONNECTIONS_PER_SERVER)) {
            List<RelayService> servers = List.of(server.apply(db), server.apply(db));
            int longest = LENGTHS[LENGTHS.length - 1];
            // 갓 연 연결은 느리다. 재지 않을 공연으로 먼저 데운다.
            fill(db, servers, 2 * longest, ticket -> { });
            anotherShow(db);
            List<Line> lines = new ArrayList<>();
            for (int i = 0; i < NEW_SHOWS; i++) {
                lines.add(fill(db, servers, longest, ticket -> { }));
            }
            List<Stretch> stretches = new ArrayList<>();
            for (int i = 1; i < LENGTHS.length; i++) {
                int from = LENGTHS[i - 1];
                int to = LENGTHS[i];
                long nanos = lines.stream().mapToLong(line -> line.nanos(from, to)).sum();
                int rolledBack = lines.stream().mapToInt(line -> line.rolledBack(from, to)).sum();
                int joined = NEW_SHOWS * (to - from);
                stretches.add(new Stretch(from, to, joined * 1_000_000_000L / nanos, (double) rolledBack / joined));
            }
            List<Cancel> cancels = new ArrayList<>();
            for (int i = 0; i < NEW_SHOWS_WITH_A_CANCEL; i++) {
                fill(db, servers, 600, ticket -> {
                    ROLLED_BACK.set(0);
                    long sent = System.nanoTime();
                    servers.getFirst().cancel(ticket, "buyer-A1");
                    cancels.add(new Cancel(System.nanoTime() - sent, ROLLED_BACK.get()));
                });
            }
            cancels.sort(Comparator.comparingLong(Cancel::nanos));
            return new Opening(lock, stretches, cancels);
        }
    }

    /**
     * 한 공연에 차례로 선 사람들.
     *
     * @param joinedAt 줄이 열리고 그 사람의 등록이 끝나기까지(ns)
     * @param rolledBack 그 등록에서 DB가 되돌린 트랜잭션
     */
    private record Line(AtomicLongArray joinedAt, AtomicIntegerArray rolledBack) {

        private long nanos(int from, int to) {
            return joinedAt.get(to - 1) - (from == 0 ? 0 : joinedAt.get(from - 1));
        }

        private int rolledBack(int from, int to) {
            return IntStream.range(from, to).map(rolledBack::get).sum();
        }
    }

    /**
     * 새 공연을 열고 {@code people}명을 줄에 세운다.
     *
     * @param onceTenJoined 열 명이 섰을 때 할 일. 하나뿐인 팔린 좌석의 예매 번호를 받는다
     */
    private static Line fill(LabDatabase db, List<RelayService> servers, int people, LongConsumer onceTenJoined)
            throws Exception {
        long showId = new ShowStore(db.jdbc).createSoldOut("새 공연", Instant.now().plus(Duration.ofDays(1)), 1, 1);
        long ticket = db.jdbc.sql("SELECT id FROM assignments WHERE show_id = :id").param("id", showId)
                .query(Long.class).single();
        Line line = new Line(new AtomicLongArray(people), new AtomicIntegerArray(people));
        AtomicInteger sent = new AtomicInteger();
        AtomicInteger joined = new AtomicInteger();
        CountDownLatch tenJoined = new CountDownLatch(10);
        try (ExecutorService threads = Executors.newFixedThreadPool(2 * JOINERS_PER_SERVER)) {
            List<Future<?>> joining = new ArrayList<>();
            long opened = System.nanoTime();
            for (int i = 0; i < 2 * JOINERS_PER_SERVER; i++) {
                RelayService server = servers.get(i % 2);
                joining.add(threads.submit(() -> {
                    while (sent.getAndIncrement() < people) {
                        ROLLED_BACK.set(0);
                        server.join(showId, UUID.randomUUID().toString(), 1, "1");
                        int order = joined.getAndIncrement();
                        line.joinedAt().set(order, System.nanoTime() - opened);
                        line.rolledBack().set(order, ROLLED_BACK.get());
                        tenJoined.countDown();
                    }
                }));
            }
            assertThat(tenJoined.await(1, TimeUnit.MINUTES)).isTrue();
            onceTenJoined.accept(ticket);
            for (Future<?> one : joining) {
                one.get();
            }
        }
        return line;
    }

    /**
     * @param everyoneJoined 새 공연마다, 모두 줄에 서기까지(ns). 짧은 것부터
     * @param toldBusy 503을 받은 적이 있는 사람
     * @param cancels 그동안 보낸 취소가 끝나기까지(ns). 짧은 것부터
     * @param refused 503을 받은 취소
     */
    private record Rush(String joinsWait, int people, List<Long> everyoneJoined, int toldBusy, List<Long> cancels, int refused) {
    }

    /**
     * 등록이 한꺼번에 몰릴 때. 모두 같은 때에 등록하고, 503을 받으면 바로 다시 보낸다. 그동안 취소를 0.1초마다 하나씩 보낸다. 수락과 거절도 취소와
     * 같은 곳에서 기다린다. 등록을 문 바깥에 따로 세우지 않았을 때와 견준다.
     */
    @Test
    void howLongACancelWaitsWhileEveryoneRegistersAtOnce() throws Exception {
        List<Rush> ours = rushes("따로 (이 구현)", LockCostLab::ours);
        List<Rush> rushes = new ArrayList<>(ours);
        rushes.addAll(rushes("취소와 함께", OneLine::new));

        StringBuilder csv = new StringBuilder("등록이 기다리는 곳,한꺼번에 등록한 사람,모두 줄에 서기까지: 중앙값(ms),503을 받은 적이 있는 사람(평균),"
                + "그동안 보낸 취소,끝나기까지: 중앙값(ms),가장 오래(ms),503을 받은 취소\n");
        for (Rush rush : rushes) {
            csv.append("%s,%d,%d,%d,%d,%.1f,%.1f,%d%n".formatted(rush.joinsWait(), rush.people(),
                    rush.everyoneJoined().get(SHOWS_PER_RUSH / 2) / 1_000_000, rush.toldBusy() / SHOWS_PER_RUSH,
                    rush.cancels().size() + rush.refused(), rush.cancels().get(rush.cancels().size() / 2) / 1e6,
                    rush.cancels().getLast() / 1e6, rush.refused()));
        }
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/rush.csv"), csv);
        assertThat(ours).allSatisfy(rush -> assertThat(rush.refused()).isZero());
    }

    private List<Rush> rushes(String joinsWait, Function<LabDatabase, RelayService> server) throws Exception {
        try (LabDatabase db = new LabDatabase("rush_" + measured++, 2 * CONNECTIONS_PER_SERVER)) {
            List<RelayService> servers = List.of(server.apply(db), server.apply(db));
            // 갓 연 연결은 느리다. 재지 않을 공연으로 먼저 데운다.
            fill(db, servers, 10_000, ticket -> { });
            anotherShow(db);
            List<Rush> rushes = new ArrayList<>();
            for (int people : RUSHES) {
                List<Long> everyoneJoined = new ArrayList<>();
                List<Long> cancels = Collections.synchronizedList(new ArrayList<>());
                AtomicInteger toldBusy = new AtomicInteger();
                AtomicInteger refused = new AtomicInteger();
                for (int i = 0; i < SHOWS_PER_RUSH; i++) {
                    everyoneJoined.add(rush(db, servers, people, cancels, toldBusy, refused));
                }
                everyoneJoined.sort(null);
                cancels.sort(null);
                rushes.add(new Rush(joinsWait, people, everyoneJoined, toldBusy.get(), cancels, refused.get()));
            }
            return rushes;
        }
    }

    /** 새 공연을 열고 {@code people}명이 같은 때에 등록한다. 모두 줄에 서기까지 걸린 시간을 돌려준다. */
    private static long rush(LabDatabase db, List<RelayService> servers, int people, List<Long> cancels, AtomicInteger toldBusy,
            AtomicInteger refused) throws Exception {
        long showId = new ShowStore(db.jdbc).createSoldOut("몰린 공연", Instant.now().plus(Duration.ofDays(1)), 1, 1_000);
        List<Assignment> tickets = JdbcSnapshots.read(db.jdbc, showId).assignments();
        CountDownLatch ready = new CountDownLatch(people);
        CountDownLatch open = new CountDownLatch(1);
        CountDownLatch joining = new CountDownLatch(people);
        List<Future<?>> requests = new ArrayList<>();
        long everyoneJoined;
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < people; i++) {
                RelayService server = servers.get(i % 2);
                requests.add(threads.submit(() -> {
                    String userId = UUID.randomUUID().toString();
                    ready.countDown();
                    open.await();
                    boolean busy = false;
                    for (boolean joined = false; !joined; ) {
                        try {
                            server.join(showId, userId, 1, "1");
                            joined = true;
                        } catch (PessimisticLockingFailureException e) {
                            busy = true;
                        }
                    }
                    joining.countDown();
                    return busy ? toldBusy.incrementAndGet() : 0;
                }));
            }
            ready.await();
            long opened = System.nanoTime();
            open.countDown();
            // 앞의 취소가 끝나지 않았어도 보낸다. 오래 걸리는 쪽만 덜 보내면 견줄 수 없다.
            for (int i = 0; !joining.await(BETWEEN_CANCELS.toMillis(), TimeUnit.MILLISECONDS); i++) {
                RelayService server = servers.get(i % 2);
                Assignment ticket = tickets.get(i);
                requests.add(threads.submit(() -> {
                    long sent = System.nanoTime();
                    try {
                        server.cancel(ticket.id(), ticket.userId());
                        return cancels.add(System.nanoTime() - sent);
                    } catch (PessimisticLockingFailureException e) {
                        return refused.incrementAndGet();
                    }
                }));
            }
            everyoneJoined = System.nanoTime() - opened;
            for (Future<?> request : requests) {
                request.get();
            }
        }
        assertThat(RelayPromises.broken(JdbcSnapshots.read(db.jdbc, showId), WINDOW, 2)).isEmpty();
        return everyoneJoined;
    }

    /** @param seats 제안 하나의 좌석 */
    private record Backlog(int offers, int seats, int handedOver, int extended, int turns, long longestTurn, long total,
            Long neighbour) {
    }

    /**
     * 한 공연의 제안 수천 개가 같은 때에 마감되면 스위퍼는 50개씩 나눠 넘긴다. 한 번에 공연 잠금을 얼마나 쥐는지, 다 넘기는 데 얼마나
     * 걸리는지 잰다. 10초를 넘기면 뒤쪽은 서버가 모두 멈췄던 것으로 보고 시간을 새로 주게 되므로 그 수도 센다. 바로 뒤에 제안 하나가 마감된 다른
     * 공연도 두고, 그 하나가 얼마나 기다리는지 본다.
     *
     * <p>50개는 제안의 수라서, 넷이 온 일행의 제안이 마감되고 혼자 온 사람들이 기다리면 한 번에 200개를 새로 제안한다. 그런 줄도 하나 잰다.
     */
    @Test
    void howLongABacklogOfExpiredOffersTakes() throws Exception {
        List<Backlog> backlogs = new ArrayList<>();
        for (int[] scene : new int[][] {{100, 1}, {1_000, 1}, {5_000, 1}, {10_000, 1}, {1_000, 4}}) {
            try (LabDatabase db = new LabDatabase("backlog_" + scene[0] + "_" + scene[1], 2)) {
                backlogs.add(clear(db, scene[0], scene[1]));
                System.out.println(backlogs.getLast());
            }
        }
        StringBuilder csv = new StringBuilder("한꺼번에 마감된 제안,제안 하나의 좌석,혼자 기다리던 다음 사람에게 간 제안,"
                + "시간을 새로 준 제안,나눠서 한 횟수,공연 잠금을 가장 오래 쥔 시간(ms),다 넘기기까지(ms),"
                + "그동안 다른 공연의 제안 하나를 넘기기까지(ms)\n");
        backlogs.forEach(backlog -> csv.append("%d,%d,%d,%d,%d,%d,%d,%d%n".formatted(backlog.offers(), backlog.seats(),
                backlog.handedOver(), backlog.extended(), backlog.turns(), backlog.longestTurn(), backlog.total(),
                backlog.neighbour())));
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/backlog.csv"), csv);
        assertThat(backlogs.get(1).handedOver()).isEqualTo(1_000);
        assertThat(backlogs.getLast().handedOver()).isEqualTo(4_000);
        assertThat(backlogs).allSatisfy(backlog -> {
            assertThat(backlog.longestTurn()).isLessThan(1_000);
            assertThat(backlog.neighbour()).isLessThan(2_000);
        });
    }

    /** 제안 {@code offers}개가 방금 마감됐고 그 좌석만큼의 사람이 혼자 와서 기다리는 공연 하나, 하나만 그런 공연 하나. 스위퍼 하나가 한 바퀴 돈다. */
    private static Backlog clear(LabDatabase db, int offers, int seatsPerOffer) {
        long crowded = everyOfferJustExpired(db, offers, seatsPerOffer);
        db.jdbc.sql("ANALYZE").update(); // 다음 공연의 마감보다 먼저 한다. 통계를 만드는 동안 기다린 것으로 세면 안 된다
        long neighbour = everyOfferJustExpired(db, 1, 1);

        List<Long> turns = new ArrayList<>();
        long started = System.nanoTime();
        OfferSweeper sweeper = new OfferSweeper(new ShowStore(db.jdbc), new RelayService(new JdbcRelayStore(db.jdbc),
                new ShowStore(db.jdbc), new ShowLock(db.jdbc), PROPERTIES, db.serviceTransactions) {
            @Override
            public int expireOverdue(long show, int limit) {
                long from = System.nanoTime();
                int handled = super.expireOverdue(show, limit);
                if (show == crowded) {
                    turns.add((System.nanoTime() - from) / 1_000_000);
                }
                return handled;
            }
        });
        sweeper.sweep();
        long total = (System.nanoTime() - started) / 1_000_000;
        return db.jdbc.sql("""
                        SELECT count(*) FILTER (WHERE show_id = :crowded AND user_id LIKE 'next-%') AS handed_over,
                               count(*) FILTER (WHERE show_id = :crowded AND user_id LIKE 'late-%' AND status = 'OFFERED') AS extended,
                               max(extract(epoch FROM ended_at - expires_at) * 1000) FILTER (WHERE show_id = :neighbour) AS neighbour
                        FROM assignments
                        """).param("crowded", crowded).param("neighbour", neighbour)
                .query((rs, row) -> new Backlog(offers, seatsPerOffer, rs.getInt("handed_over"), rs.getInt("extended"),
                        turns.size(), turns.stream().max(Long::compare).orElseThrow(), total,
                        rs.getObject("neighbour") == null ? null : rs.getLong("neighbour"))).single();
    }

    /** 10분 전에 알린 제안들이다. 알리지 못했거나 방금 알린 사람은 시간이 지나도 줄을 떠나지 않아서, 좌석이 다음 사람에게 가지 않는다. */
    private static long everyOfferJustExpired(LabDatabase db, int offers, int seatsPerOffer) {
        long showId = db.jdbc.sql("""
                        INSERT INTO shows (title, offers_close_at, max_party) VALUES ('backlog', now() + interval '1 day', 4)
                        RETURNING id
                        """).query(Long.class).single();
        int seats = offers * seatsPerOffer;
        db.jdbc.sql("INSERT INTO seats (show_id, label, position) SELECT :id, 'S' || n, n FROM generate_series(1, :seats) n")
                .param("id", showId).param("seats", seats).update();
        db.jdbc.sql("""
                        INSERT INTO waitings (show_id, user_id, party_size, status, offers, joined_at)
                        SELECT :id, CASE WHEN n <= :offers THEN 'late-' ELSE 'next-' END || n,
                               CASE WHEN n <= :offers THEN :seatsPerOffer ELSE 1 END,
                               CASE WHEN n <= :offers THEN 'OFFERED' ELSE 'WAITING' END,
                               CASE WHEN n <= :offers THEN 1 ELSE 0 END, now()
                        FROM generate_series(1, :offers + :seats) n ORDER BY n
                        """)
                .param("id", showId).param("offers", offers).param("seats", seats).param("seatsPerOffer", seatsPerOffer)
                .update();
        db.jdbc.sql("""
                        INSERT INTO assignments (show_id, first_position, seat_count, waiting_id, user_id, status, offered_at,
                                                 notified_at, expires_at)
                        SELECT :id, (n - 1) * party_size + 1, party_size, id, user_id, 'OFFERED',
                               now() - interval '10 minutes', now() - interval '10 minutes', clock_timestamp()
                        FROM (SELECT *, row_number() OVER (ORDER BY id) AS n FROM waitings
                              WHERE show_id = :id AND status = 'OFFERED') late
                        """).param("id", showId).update();
        return showId;
    }

    private Cost measure(Method method) throws Exception {
        try (LabDatabase db = new LabDatabase("cost_" + measured++, 2 * CONNECTIONS_PER_SERVER)) {
            List<RelayService> servers = List.of(method.server().apply(db), method.server().apply(db));
            anotherShow(db);
            Cost cost = measure(method.lock(), db, servers);
            System.out.println(method.lock() + ": 등록 " + cost.joinsPerSecond() + ", 끝난 취소 " + cost.cancelled());
            return cost;
        }
    }

    /** 다른 공연 하나와 거기 줄을 선 2만 명. 테이블마다 통계도 만든다. 쓰던 DB라면 autovacuum이 이미 해 두었을 일이다. */
    static void anotherShow(LabDatabase db) {
        long showId = new ShowStore(db.jdbc).createSoldOut("다른 공연", Instant.now().plus(Duration.ofDays(1)), 1, 100);
        db.jdbc.sql("""
                        INSERT INTO waitings (show_id, user_id, party_size, status, joined_at)
                        SELECT :id, gen_random_uuid(), 1, 'WAITING', now() FROM generate_series(1, 20000)
                        """).param("id", showId).update();
        db.jdbc.sql("INSERT INTO join_requests SELECT show_id, user_id, '1', id FROM waitings WHERE show_id = :id")
                .param("id", showId).update();
        db.jdbc.sql("VACUUM ANALYZE").update();
    }

    private static Cost measure(String lock, LabDatabase db, List<RelayService> servers) throws Exception {
        int cancels = (int) (WARM_UP.plus(RUN).dividedBy(BETWEEN_CANCELS)) + 1;
        long showId = new ShowStore(db.jdbc).createSoldOut(lock, Instant.now().plus(Duration.ofDays(1)), 1, cancels);
        List<Long> tickets = db.jdbc.sql("SELECT id FROM assignments WHERE show_id = :id ORDER BY id").param("id", showId)
                .query(Long.class).list();
        List<Long> waits = new ArrayList<>();
        long start = System.nanoTime();
        long measureFrom = start + WARM_UP.toNanos();
        long end = measureFrom + RUN.toNanos();
        AtomicInteger joined = new AtomicInteger();
        AtomicInteger joinsRolledBack = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        int cancelled = 0;
        int cancelsRolledBack = 0;
        try (ExecutorService threads = Executors.newFixedThreadPool(2 * JOINERS_PER_SERVER)) {
            List<Future<?>> joining = new ArrayList<>();
            for (int i = 0; i < 2 * JOINERS_PER_SERVER; i++) {
                RelayService server = servers.get(i % 2);
                joining.add(threads.submit(() -> {
                    while (System.nanoTime() < end) {
                        ROLLED_BACK.set(0);
                        try {
                            server.join(showId, UUID.randomUUID().toString(), 1, "1");
                        } catch (PessimisticLockingFailureException e) {
                            refused.incrementAndGet();
                            continue;
                        }
                        if (System.nanoTime() > measureFrom && System.nanoTime() < end) {
                            joined.incrementAndGet();
                            joinsRolledBack.addAndGet(ROLLED_BACK.get());
                        }
                    }
                }));
            }
            for (int i = 0; i < cancels && System.nanoTime() < end - BETWEEN_CANCELS.toNanos(); i++) {
                Thread.sleep(BETWEEN_CANCELS);
                String buyer = db.jdbc.sql("SELECT user_id FROM assignments WHERE id = :id").param("id", tickets.get(i))
                        .query(String.class).single();
                ROLLED_BACK.set(0);
                long sent = System.nanoTime();
                try {
                    servers.get(i % 2).cancel(tickets.get(i), buyer);
                } catch (PessimisticLockingFailureException e) {
                    refused.incrementAndGet();
                    continue;
                }
                long done = System.nanoTime();
                // 보낸 때로 가르면, 재기 전에 보내서 내내 막혀 있던 취소가 결과에 나오지 않는다.
                if (done > measureFrom) {
                    waits.add(done - sent);
                    cancelsRolledBack += ROLLED_BACK.get();
                    cancelled += done < end ? 1 : 0;
                }
            }
            for (Future<?> one : joining) {
                one.get();
            }
        }
        // 잠금을 바꿔도 약속은 똑같이 지켜야 속도만 견줄 수 있다.
        assertThat(RelayPromises.broken(JdbcSnapshots.read(db.jdbc, showId), WINDOW, 2)).isEmpty();
        return new Cost(joined.get(), waits, cancelled, refused.get(), joinsRolledBack.get(), cancelsRolledBack);
    }

    private static RelayService server(LabDatabase db, ShowLock lock) {
        return server(db, new JdbcRelayStore(db.jdbc), lock);
    }

    private static RelayService server(LabDatabase db, JdbcRelayStore store, ShowLock lock) {
        return new RelayService(store, new ShowStore(db.jdbc), lock, PROPERTIES, db.serviceTransactions);
    }

    private static RelayService ours(LabDatabase db) {
        return server(db, new ShowLock(db.jdbc));
    }

    private static RelayService serializable(LabDatabase db) {
        return new Serializable(db, new JdbcRelayStore(db.jdbc));
    }

    /**
     * 공연 잠금 없이 SERIALIZABLE에 맡긴 서버. 서버 안의 문도, 잠금 말고 오가는 SQL도 이 구현과 같다. DB가 되돌린 요청은 처음 왔을 때처럼 다시
     * 기다린다. 등록은 바깥에서, 취소는 문 앞에서다. 재 보니 문 안에서 다시 하는 것보다 나았다. 등록이 안에서 되풀이하면 문 앞의 취소가 그만큼 더 기다린다.
     */
    private static final class Serializable extends RelayService {

        Serializable(LabDatabase db, JdbcRelayStore store) {
            super(store, new ShowStore(db.jdbc), noLock(db), PROPERTIES, serializableTransactions(db));
        }

        @Override
        public Waiting join(long showId, String userId, int partySize, String requestId) {
            return untilItCommits(() -> super.join(showId, userId, partySize, requestId));
        }

        @Override
        public Assignment cancel(long assignmentId, String userId) {
            return untilItCommits(() -> super.cancel(assignmentId, userId));
        }
    }

    /**
     * 등록이 먼저 읽지 않고 INSERT부터 하는 저장소. 실제로 쓰려면 이미 줄에 선 사람이면 읽고, 이미 답한 요청이면 되돌린 뒤 읽는 코드도 있어야
     * 한다. 이 실험에서는 모두 처음 온 사람이라, 먼저 읽는 둘을 건너뛰기만 해도 오가는 SQL이 그때와 같다.
     */
    private static final class InsertFirst extends JdbcRelayStore {

        InsertFirst(JdbcClient jdbc) {
            super(jdbc);
        }

        @Override
        public Optional<Waiting> findByRequest(long showId, String userId, String requestId) {
            return Optional.empty();
        }

        @Override
        public Optional<Waiting> findLive(long showId, String userId) {
            return Optional.empty();
        }
    }

    private static ShowLock noLock(LabDatabase db) {
        return new ShowLock(db.jdbc) {
            @Override
            public void shared(long showId) {
            }

            @Override
            public void exclusive(long showId) {
            }

            @Override
            public void exclusive(long showId, Duration patience) {
            }
        };
    }

    private static <T> T untilItCommits(Supplier<T> work) {
        while (true) {
            try {
                return work.get();
            } catch (RolledBack e) {
                ROLLED_BACK.set(ROLLED_BACK.get() + 1);
            }
        }
    }

    private static PlatformTransactionManager serializableTransactions(LabDatabase db) {
        db.serializable();
        return new SerializableTransactions(db.serviceTransactions);
    }

    /** DB가 트랜잭션을 되돌렸다. 문 앞에서 너무 오래 기다렸을 때의 예외와 가려야 해서 따로 둔다. */
    private static final class RolledBack extends RuntimeException {

        RolledBack() {
            // 자주 던지므로 스택은 남기지 않는다. 남기느라 걸린 시간까지 SERIALIZABLE의 것으로 재게 된다.
            super(null, null, false, false);
        }
    }

    /** 서비스가 청한 READ COMMITTED 대신 SERIALIZABLE로 트랜잭션을 연다. */
    private static final class SerializableTransactions extends JdbcTransactionManager
            implements CallbackPreferringPlatformTransactionManager {

        private final TransactionTemplate serializable;

        SerializableTransactions(JdbcTransactionManager transactions) {
            super(transactions.getDataSource());
            this.serializable = new TransactionTemplate(transactions);
            this.serializable.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        }

        @Override
        public <T> T execute(TransactionDefinition asked, TransactionCallback<T> work) {
            try {
                return serializable.execute(work);
            } catch (PessimisticLockingFailureException e) {
                throw new RolledBack();
            }
        }
    }

    /** 서버 안의 문을 뺀 서비스. SERIALIZABLE로 열었으면 DB가 되돌린 것을 다시 한다. 등록과 취소만 바꿨으니 다른 일에는 쓰지 않는다. */
    private static class WithoutGate extends RelayService {

        private final JdbcRelayStore store;
        private final ShowStore shows;
        private final RelayEngine engine;
        private final ShowLock lock;
        private final TransactionTemplate transaction;

        WithoutGate(LabDatabase db, ShowLock lock, PlatformTransactionManager transactions) {
            super(new JdbcRelayStore(db.jdbc), new ShowStore(db.jdbc), lock, PROPERTIES, transactions);
            this.store = new JdbcRelayStore(db.jdbc);
            this.shows = new ShowStore(db.jdbc);
            this.engine = new RelayEngine(store, PROPERTIES.offerWindow(), PROPERTIES.maxOffers());
            this.lock = lock;
            this.transaction = new TransactionTemplate(transactions);
            this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        }

        @Override
        public Waiting join(long showId, String userId, int partySize, String requestId) {
            return locked(showId, lock::shared, (show, now) ->
                    engine.joinIfNothingFits(show, userId, partySize, requestId, now))
                    .orElseGet(() -> locked(showId, lock::exclusive, (show, now) ->
                            engine.join(show, userId, partySize, requestId, now)));
        }

        @Override
        public Assignment cancel(long assignmentId, String userId) {
            long showId = store.findAssignment(assignmentId).orElseThrow().showId();
            return locked(showId, lock::exclusive, (show, now) -> engine.cancel(show, assignmentId, userId, now));
        }

        private <T> T locked(long showId, LongConsumer lockMode, BiFunction<Show, Instant, T> work) {
            return untilItCommits(() -> transaction.execute(status -> {
                lockMode.accept(showId);
                ShowAt at = shows.findWithDbTime(showId).orElseThrow();
                return work.apply(at.show(), at.now());
            }));
        }
    }

    /** 등록을 바깥에 따로 세우지 않고 취소와 같은 문 앞에 세우는 서비스. {@code ShowGate}가 처음에는 이랬다. */
    private static final class OneLine extends WithoutGate {

        private final Semaphore gate = new Semaphore(5, true);

        OneLine(LabDatabase db) {
            super(db, new ShowLock(db.jdbc), db.serviceTransactions);
        }

        @Override
        public Waiting join(long showId, String userId, int partySize, String requestId) {
            return enter(1, () -> super.join(showId, userId, partySize, requestId));
        }

        @Override
        public Assignment cancel(long assignmentId, String userId) {
            return enter(5, () -> super.cancel(assignmentId, userId));
        }

        private <T> T enter(int width, Supplier<T> work) {
            try {
                if (!gate.tryAcquire(width, 2, TimeUnit.SECONDS)) {
                    throw new CannotAcquireLockException("Gave up waiting at the gate");
                }
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            try {
                return work.get();
            } finally {
                gate.release(width);
            }
        }
    }

    private static long median(Collection<Cost> costs, ToLongFunction<Cost> what) {
        return costs.stream().mapToLong(what).sorted().skip(costs.size() / 2).findFirst().orElseThrow();
    }

    private static void report(Map<Method, List<Cost>> costs) throws IOException {
        StringBuilder csv = new StringBuilder("공연 잠금,잰 횟수,1초에 받은 등록: 중앙값,가장 적게,가장 많이,"
                + "등록이 이어지는 10초 동안 끝난 취소: 중앙값,가장 적게,가장 많이,취소 하나가 끝나기까지: 중앙값(ms),가장 오래(ms),"
                + "거절한 요청(모두),시간을 잰 취소(모두),되돌려져 다시 한 취소(모두),되돌려져 다시 한 등록(등록 하나에 평균)\n");
        for (Method method : METHODS) {
            List<Cost> runs = costs.get(method);
            LongSummaryStatistics joins = runs.stream().mapToLong(Cost::joinsPerSecond).summaryStatistics();
            LongSummaryStatistics cancelled = runs.stream().mapToLong(Cost::cancelled).summaryStatistics();
            List<Long> waits = runs.stream().flatMap(run -> run.waits().stream()).sorted().toList();
            csv.append("%s,%d,%d,%d,%d,%d,%d,%d,%.1f,%.1f,%d,%d,%d,%.2f%n".formatted(method.lock(), runs.size(),
                    median(runs, Cost::joinsPerSecond), joins.getMin(), joins.getMax(),
                    median(runs, Cost::cancelled), cancelled.getMin(), cancelled.getMax(),
                    waits.get(waits.size() / 2) / 1e6, waits.getLast() / 1e6, runs.stream().mapToInt(Cost::refused).sum(),
                    waits.size(), runs.stream().mapToInt(Cost::cancelsRolledBack).sum(),
                    (double) runs.stream().mapToInt(Cost::joinsRolledBack).sum() / runs.stream().mapToInt(Cost::joins).sum()));
        }
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/cost.csv"), csv);
    }
}
