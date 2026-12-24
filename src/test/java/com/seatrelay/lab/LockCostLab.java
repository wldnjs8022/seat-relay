package com.seatrelay.lab;

import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayEngine;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.Show;
import com.seatrelay.relay.Waiting;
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
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.CallbackPreferringPlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 실험 2. 공연 잠금 때문에 얼마나 느려지나. 등록이 몰릴 때와 만료가 밀렸을 때를 잰다.
 *
 * <p>등록이 몰릴 때는 서비스 둘로 서버 두 대를 흉내 내고, 한 공연에 쉬지 않고 등록한다. 서비스는 그대로 두고 공연 잠금만 바꾸거나, 잠금을 빼고
 * SERIALIZABLE에 맡긴다. 두 방법에서 서버 안의 문을 빼 보기도 한다. 취소를 하나씩 끼워 넣어(앞의 것이 끝나고 0.1초 뒤에 다음 것) 등록을
 * 1초에 몇 건 받는지, 취소 하나가 끝나기까지 얼마나 기다리는지 본다. 줄이 막 열렸을 때는 따로 잰다.
 *
 * <p>실제 서버와 달리 DB의 제한 시간은 걸지 않는다. 걸면 막힌 취소가 4초에 끊겨서 얼마나 더 기다렸을지 보이지 않는다.
 */
@Tag("lab")
@Tag("cost")
class LockCostLab {

    private static final Duration WARM_UP = Duration.ofSeconds(2);
    private static final Duration RUN = Duration.ofSeconds(10);
    private static final Duration BETWEEN_CANCELS = Duration.ofMillis(100);
    /** 서버마다 등록을 쉬지 않고 보내는 사람. 서버 안의 문이 이 가운데 다섯씩 DB로 들여보낸다. */
    private static final int JOINERS_PER_SERVER = 16;
    private static final int CONNECTIONS_PER_SERVER = 20;
    private static final Duration WINDOW = Duration.ofMinutes(10);
    private static final RelayProperties PROPERTIES =
            new RelayProperties(new OfferWindow(WINDOW, WINDOW, 1), 2, Duration.ZERO);

    /** 이 스레드가 방금 보낸 요청에서 DB가 되돌린 트랜잭션의 수. 보내기 전에 0으로 둔다. */
    private static final ThreadLocal<Integer> ROLLED_BACK = ThreadLocal.withInitial(() -> 0);
    /** 이 스레드가 SERIALIZABLE로 등록하는 중인지({@link Serializable}). */
    private static final ThreadLocal<Boolean> JOINING = ThreadLocal.withInitial(() -> false);

    /** 줄이 이만큼 길어질 때마다 끊어 잰다. */
    private static final int[] LENGTHS = {0, 100, 1_000, 3_000, 6_000};
    private static final int NEW_SHOWS = 10;
    private static final int NEW_SHOWS_WITH_A_CANCEL = 40;

    /**
     * @param cancelSlowest 등록이 멈춘 뒤에야 끝난 취소도 넣는다. 등록이 더 이어졌으면 더 기다렸을 것이다
     * @param cancelled 등록이 이어지는 동안 끝난 취소
     * @param refused 너무 오래 기다려서 503으로 답했을 등록과 취소
     * @param rollbacksPerJoin DB가 되돌려서 다시 한 트랜잭션. 등록 하나에 평균
     */
    private record Cost(String lock, long joinsPerSecond, long cancelMedian, long cancelSlowest, int cancelled, int refused,
            double rollbacksPerJoin, double rollbacksPerCancel) {
    }

    private int measured;

    @Test
    void whatEachLockCostsWhileRegistrationsPourIn() throws Exception {
        List<Cost> costs = new ArrayList<>();
        costs.add(measure("등록도 배타로 (권고 잠금)", db -> server(db, new ShowLock(db.jdbc) {
            @Override
            public void shared(long showId) {
                exclusive(showId);
            }
        })));
        costs.add(measure("공연 행에 FOR SHARE / FOR UPDATE", db -> server(db, new ShowLock(db.jdbc) {
            @Override
            public void shared(long showId) {
                db.jdbc.sql("SELECT id FROM shows WHERE id = :id FOR SHARE").param("id", showId).query(Long.class).single();
            }

            @Override
            public void exclusive(long showId) {
                db.jdbc.sql("SELECT id FROM shows WHERE id = :id FOR UPDATE").param("id", showId).query(Long.class).single();
            }
        })));
        costs.add(measure("잠금 없이 SERIALIZABLE", LockCostLab::serializable));
        Cost ours = measure("이 구현 (공유·배타 권고 잠금)", LockCostLab::ours);
        costs.add(ours);
        costs.add(measure("세마포어를 뺀 SERIALIZABLE", db -> new WithoutGate(db, noLock(db), untilItCommits(db))));
        costs.add(measure("세마포어를 뺀 이 구현", db -> new WithoutGate(db, new ShowLock(db.jdbc), db.serviceTransactions)));
        report(costs);

        assertThat(ours.joinsPerSecond()).isGreaterThan(costs.getFirst().joinsPerSecond());
        assertThat(ours.refused()).isZero();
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
                        server.join(showId, UUID.randomUUID().toString(), "1");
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

    private record Backlog(int offers, int handedOver, int extended, int turns, long longestTurn, long total, Long neighbour) {
    }

    /**
     * 한 공연의 제안 수천 개가 같은 때에 마감되면 스위퍼는 50개씩 나눠 넘긴다. 한 번에 공연 잠금을 얼마나 쥐는지, 다 넘기는 데 얼마나
     * 걸리는지 잰다. 10초를 넘기면 뒤쪽은 서버가 모두 멈췄던 것으로 보고 시간을 새로 주게 되므로 그 수도 센다. 바로 뒤에 제안 하나가 마감된 다른
     * 공연도 두고, 그 하나가 얼마나 기다리는지 본다.
     */
    @Test
    void howLongABacklogOfExpiredOffersTakes() throws Exception {
        List<Backlog> backlogs = new ArrayList<>();
        for (int offers : new int[] {100, 1_000, 5_000, 10_000}) {
            try (LabDatabase db = new LabDatabase("backlog_" + offers, 2)) {
                backlogs.add(clear(db, offers));
                System.out.println(backlogs.getLast());
            }
        }
        StringBuilder csv = new StringBuilder("한꺼번에 마감된 제안,다음 사람에게 넘긴 제안,시간을 새로 준 제안,나눠서 한 횟수,"
                + "공연 잠금을 가장 오래 쥔 시간(ms),다 넘기기까지(ms),그동안 다른 공연의 제안 하나를 넘기기까지(ms)\n");
        backlogs.forEach(backlog -> csv.append("%d,%d,%d,%d,%d,%d,%d%n".formatted(backlog.offers(), backlog.handedOver(),
                backlog.extended(), backlog.turns(), backlog.longestTurn(), backlog.total(), backlog.neighbour())));
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/backlog.csv"), csv);
        assertThat(backlogs.get(1).handedOver()).isEqualTo(1_000);
        assertThat(backlogs).allSatisfy(backlog -> {
            assertThat(backlog.longestTurn()).isLessThan(1_000);
            assertThat(backlog.neighbour()).isLessThan(2_000);
        });
    }

    /** 제안 {@code offers}개가 방금 마감됐고 그 뒤에 같은 수의 사람이 기다리는 공연 하나, 하나만 그런 공연 하나. 스위퍼 하나가 한 바퀴 돈다. */
    private static Backlog clear(LabDatabase db, int offers) {
        long crowded = everyOfferJustExpired(db, offers);
        long neighbour = everyOfferJustExpired(db, 1);
        db.jdbc.sql("ANALYZE").update();

        List<Long> turns = new ArrayList<>();
        long started = System.nanoTime();
        OfferSweeper sweeper = new OfferSweeper(new ShowStore(db.jdbc), new RelayService(new JdbcRelayStore(db.jdbc),
                new ShowStore(db.jdbc), new ShowLock(db.jdbc), PROPERTIES, db.serviceTransactions) {
            @Override
            public int expireOverdue(long show, int limit) {
                long from = System.nanoTime();
                int handled = super.expireOverdue(show, limit);
                turns.add((System.nanoTime() - from) / 1_000_000);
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
                .query((rs, row) -> new Backlog(offers, rs.getInt("handed_over"), rs.getInt("extended"), turns.size(),
                        turns.stream().max(Long::compare).orElseThrow(), total,
                        rs.getObject("neighbour") == null ? null : rs.getLong("neighbour"))).single();
    }

    private static long everyOfferJustExpired(LabDatabase db, int offers) {
        long showId = db.jdbc.sql("""
                        INSERT INTO shows (title, offers_close_at) VALUES ('backlog', now() + interval '1 day') RETURNING id
                        """).query(Long.class).single();
        db.jdbc.sql("INSERT INTO seats (show_id, label) SELECT :id, 'S' || n FROM generate_series(1, :offers) n ORDER BY n")
                .param("id", showId).param("offers", offers).update();
        db.jdbc.sql("""
                        INSERT INTO waitings (show_id, user_id, status, joined_at)
                        SELECT :id, CASE WHEN n <= :offers THEN 'late-' ELSE 'next-' END || n,
                               CASE WHEN n <= :offers THEN 'OFFERED' ELSE 'WAITING' END, now()
                        FROM generate_series(1, 2 * :offers) n ORDER BY n
                        """).param("id", showId).param("offers", offers).update();
        db.jdbc.sql("""
                        INSERT INTO assignments (show_id, seat_id, waiting_id, user_id, status, offered_at, expires_at)
                        SELECT :id, s.id, w.id, w.user_id, 'OFFERED', now() - interval '1 minute', clock_timestamp()
                        FROM (SELECT id, row_number() OVER (ORDER BY id) AS n FROM seats WHERE show_id = :id) s
                        JOIN (SELECT id, user_id, row_number() OVER (ORDER BY id) AS n FROM waitings WHERE show_id = :id) w USING (n)
                        """).param("id", showId).update();
        return showId;
    }

    private Cost measure(String lock, Function<LabDatabase, RelayService> server) throws Exception {
        try (LabDatabase db = new LabDatabase("cost_" + measured++, 2 * CONNECTIONS_PER_SERVER)) {
            List<RelayService> servers = List.of(server.apply(db), server.apply(db));
            anotherShow(db);
            Cost cost = measure(lock, db, servers);
            System.out.println(cost);
            return cost;
        }
    }

    /** 다른 공연 하나와 거기 줄을 선 2만 명. 테이블마다 통계도 만든다. 쓰던 DB라면 autovacuum이 이미 해 두었을 일이다. */
    private static void anotherShow(LabDatabase db) {
        long showId = new ShowStore(db.jdbc).createSoldOut("다른 공연", Instant.now().plus(Duration.ofDays(1)), 1, 100);
        db.jdbc.sql("""
                        INSERT INTO waitings (show_id, user_id, status, joined_at)
                        SELECT :id, gen_random_uuid(), 'WAITING', now() FROM generate_series(1, 20000)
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
                            server.join(showId, UUID.randomUUID().toString(), "1");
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
        assertThat(RelayPromises.broken(JdbcSnapshots.read(db.jdbc, showId), WINDOW)).isEmpty();
        waits.sort(null);
        return new Cost(lock, joined.get() / RUN.toSeconds(), waits.get(waits.size() / 2) / 1_000, waits.getLast() / 1_000,
                cancelled, refused.get(), (double) joinsRolledBack.get() / joined.get(),
                (double) cancelsRolledBack / waits.size());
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
     * 공연 잠금 없이 SERIALIZABLE에 맡긴 서버. 서버 안의 문도, 잠금 말고 오가는 SQL도 이 구현과 같다. DB가 되돌리면 될 때까지 다시 한다.
     *
     * <p>되돌려진 등록은 문 앞에 다시 서고, 되돌려진 취소는 자리를 쥔 채 다시 한다. 재 보니 이렇게 할 때 취소가 가장 빨리 끝났다. 등록도 쥔 채
     * 하면 그 뒤에 선 취소가 그만큼 더 기다리고, 취소도 다시 서면 그사이에 온 등록 뒤로 밀린다.
     */
    private static final class Serializable extends RelayService {

        Serializable(LabDatabase db, JdbcRelayStore store) {
            super(store, new ShowStore(db.jdbc), noLock(db), PROPERTIES, untilItCommits(db));
        }

        @Override
        public Waiting join(long showId, String userId, String requestId) {
            JOINING.set(true);
            try {
                while (true) {
                    try {
                        return super.join(showId, userId, requestId);
                    } catch (RolledBack e) {
                        // 문 앞에 다시 선다.
                    }
                }
            } finally {
                JOINING.set(false);
            }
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

    private static PlatformTransactionManager untilItCommits(LabDatabase db) {
        db.serializable();
        return new UntilItCommits(db.serviceTransactions);
    }

    /** DB가 등록을 되돌렸다. */
    private static final class RolledBack extends RuntimeException {

        RolledBack() {
            // 자주 던지므로 스택은 남기지 않는다. 남기느라 걸린 시간까지 SERIALIZABLE의 것으로 재게 된다.
            super(null, null, false, false);
        }
    }

    /** 서비스가 청한 READ COMMITTED 대신 SERIALIZABLE로 트랜잭션을 열고, DB가 되돌리면 될 때까지 다시 한다. 등록하는 중이면 다시 하지 않고 알린다. */
    private static final class UntilItCommits extends JdbcTransactionManager
            implements CallbackPreferringPlatformTransactionManager {

        private final TransactionTemplate once;

        UntilItCommits(JdbcTransactionManager transactions) {
            super(transactions.getDataSource());
            this.once = new TransactionTemplate(transactions);
            this.once.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        }

        @Override
        public <T> T execute(TransactionDefinition asked, TransactionCallback<T> work) {
            while (true) {
                try {
                    return once.execute(work);
                } catch (PessimisticLockingFailureException e) {
                    ROLLED_BACK.set(ROLLED_BACK.get() + 1);
                    if (JOINING.get()) {
                        throw new RolledBack();
                    }
                }
            }
        }
    }

    /** 서버 안의 문을 뺀 서비스. 등록과 취소만 바꿨으니 다른 일에는 쓰지 않는다. */
    private static final class WithoutGate extends RelayService {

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
        public Waiting join(long showId, String userId, String requestId) {
            return locked(showId, lock::shared, (show, now) -> engine.joinIfFull(show, userId, requestId, now))
                    .orElseGet(() -> locked(showId, lock::exclusive, (show, now) -> engine.join(show, userId, requestId, now)));
        }

        @Override
        public Assignment cancel(long assignmentId, String userId) {
            long showId = store.findAssignment(assignmentId).orElseThrow().showId();
            return locked(showId, lock::exclusive, (show, now) -> engine.cancel(show, assignmentId, userId, now));
        }

        private <T> T locked(long showId, LongConsumer lockMode, BiFunction<Show, Instant, T> work) {
            return transaction.execute(status -> {
                lockMode.accept(showId);
                ShowAt at = shows.findWithDbTime(showId).orElseThrow();
                return work.apply(at.show(), at.now());
            });
        }
    }

    private static void report(List<Cost> costs) throws IOException {
        StringBuilder csv = new StringBuilder("공연 잠금,1초에 받은 등록,취소 하나가 끝나기까지: 중앙값(ms),가장 오래(ms),"
                + "등록이 이어지는 동안 끝난 취소,거절한 요청,다시 한 트랜잭션: 등록 하나에(평균),취소 하나에(평균)\n");
        for (Cost cost : costs) {
            csv.append("%s,%d,%.1f,%.1f,%d,%d,%.2f,%.2f%n".formatted(cost.lock(), cost.joinsPerSecond(), cost.cancelMedian() / 1e3,
                    cost.cancelSlowest() / 1e3, cost.cancelled(), cost.refused(), cost.rollbacksPerJoin(),
                    cost.rollbacksPerCancel()));
        }
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/cost.csv"), csv);
    }
}
