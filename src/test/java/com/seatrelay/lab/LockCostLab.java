package com.seatrelay.lab;

import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.service.OfferSweeper;
import com.seatrelay.service.RelayProperties;
import com.seatrelay.service.RelayService;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 실험 2. 공연 잠금 때문에 얼마나 느려지나. 등록이 몰릴 때와 만료가 밀렸을 때를 잰다.
 *
 * <p>앞의 것은 서비스 둘로 서버 두 대를 흉내 낸다. 한 공연의 등록을 쉬지 않고 받는 동안 취소를 하나씩 끼워 넣는다. 앞의 취소가 끝나고
 * 0.1초 뒤에 다음 것을 보낸다. 서비스는 그대로 두고 공연 잠금만 바꾼다. 등록을 1초에 몇 건 받는지, 취소 하나가 끝나기까지 얼마나
 * 기다리는지를 본다. 실제 서버와 달리 DB의 제한 시간은 걸지 않는다. 걸면 막힌 취소가 4초에 끊겨서 얼마나 더 기다렸을지 보이지 않는다.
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

    /**
     * @param cancelSlowest 등록이 멈춘 뒤에야 끝난 취소도 넣는다. 등록이 더 이어졌으면 더 기다렸을 것이다
     * @param cancelled 등록이 이어지는 동안 끝난 취소
     * @param refused 너무 오래 기다려서 503으로 답했을 등록과 취소
     */
    private record Cost(String lock, long joinsPerSecond, long cancelMedian, long cancelSlowest, int cancelled, int refused) {
    }

    @Test
    void whatEachLockCostsWhileRegistrationsPourIn() throws Exception {
        Map<String, Function<JdbcClient, ShowLock>> locks = new LinkedHashMap<>();
        locks.put("등록도 배타로 (권고 잠금)", jdbc -> new ShowLock(jdbc) {
            @Override
            public void shared(long showId) {
                exclusive(showId);
            }
        });
        locks.put("공연 행에 FOR SHARE / FOR UPDATE", jdbc -> new ShowLock(jdbc) {
            @Override
            public void shared(long showId) {
                jdbc.sql("SELECT id FROM shows WHERE id = :id FOR SHARE").param("id", showId).query(Long.class).single();
            }

            @Override
            public void exclusive(long showId) {
                jdbc.sql("SELECT id FROM shows WHERE id = :id FOR UPDATE").param("id", showId).query(Long.class).single();
            }
        });
        locks.put("이 구현 (공유·배타 권고 잠금)", ShowLock::new);

        List<Cost> costs = new ArrayList<>();
        for (Map.Entry<String, Function<JdbcClient, ShowLock>> lock : locks.entrySet()) {
            try (LabDatabase db = new LabDatabase("cost_" + costs.size(), 2 * CONNECTIONS_PER_SERVER)) {
                costs.add(measure(lock.getKey(), db, lock.getValue().apply(db.jdbc)));
                System.out.println(costs.getLast());
            }
        }
        report(costs);

        assertThat(costs.getLast().joinsPerSecond()).isGreaterThan(costs.getFirst().joinsPerSecond());
        assertThat(costs.getLast().refused()).isZero();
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
                new ShowStore(db.jdbc), new ShowLock(db.jdbc),
                new RelayProperties(new OfferWindow(WINDOW, WINDOW, 1), 2, Duration.ZERO), db.serviceTransactions) {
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

    private static Cost measure(String name, LabDatabase db, ShowLock lock) throws Exception {
        List<RelayService> servers = List.of(server(db, lock), server(db, lock));
        int cancels = (int) (WARM_UP.plus(RUN).dividedBy(BETWEEN_CANCELS)) + 1;
        long showId = new ShowStore(db.jdbc).createSoldOut(name, Instant.now().plus(Duration.ofDays(1)), 1, cancels);
        AtomicInteger people = new AtomicInteger();
        List<Long> tickets = db.jdbc.sql("SELECT id FROM assignments WHERE show_id = :id ORDER BY id").param("id", showId)
                .query(Long.class).list();
        List<Long> waits = new ArrayList<>();
        long start = System.nanoTime();
        long measureFrom = start + WARM_UP.toNanos();
        long end = measureFrom + RUN.toNanos();
        AtomicInteger joined = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        int cancelled = 0;
        try (ExecutorService threads = Executors.newFixedThreadPool(2 * JOINERS_PER_SERVER)) {
            List<Future<?>> joining = new ArrayList<>();
            for (int i = 0; i < 2 * JOINERS_PER_SERVER; i++) {
                RelayService server = servers.get(i % 2);
                joining.add(threads.submit(() -> {
                    while (System.nanoTime() < end) {
                        try {
                            server.join(showId, "person-" + people.incrementAndGet(), "1");
                        } catch (PessimisticLockingFailureException e) {
                            refused.incrementAndGet();
                            continue;
                        }
                        if (System.nanoTime() > measureFrom && System.nanoTime() < end) {
                            joined.incrementAndGet();
                        }
                    }
                }));
            }
            for (int i = 0; i < cancels && System.nanoTime() < end - BETWEEN_CANCELS.toNanos(); i++) {
                Thread.sleep(BETWEEN_CANCELS);
                String buyer = db.jdbc.sql("SELECT user_id FROM assignments WHERE id = :id").param("id", tickets.get(i))
                        .query(String.class).single();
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
        return new Cost(name, joined.get() / RUN.toSeconds(), waits.get(waits.size() / 2) / 1_000, waits.getLast() / 1_000,
                cancelled, refused.get());
    }

    private static RelayService server(LabDatabase db, ShowLock lock) {
        return new RelayService(new JdbcRelayStore(db.jdbc), new ShowStore(db.jdbc), lock,
                new RelayProperties(new OfferWindow(WINDOW, WINDOW, 1), 2, Duration.ZERO), db.serviceTransactions);
    }

    private static void report(List<Cost> costs) throws IOException {
        StringBuilder csv = new StringBuilder("공연 잠금,1초에 받은 등록,취소 하나가 끝나기까지: 중앙값(ms),가장 오래(ms),"
                + "등록이 이어지는 동안 끝난 취소,거절한 요청\n");
        for (Cost cost : costs) {
            csv.append("%s,%d,%.1f,%.1f,%d,%d%n".formatted(cost.lock(), cost.joinsPerSecond(), cost.cancelMedian() / 1e3,
                    cost.cancelSlowest() / 1e3, cost.cancelled(), cost.refused()));
        }
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/cost.csv"), csv);
    }
}
