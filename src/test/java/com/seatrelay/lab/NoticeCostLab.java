package com.seatrelay.lab;

import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.carrier.FakeCarrier;
import com.seatrelay.carrier.FakeCarrier.Mode;
import com.seatrelay.lab.NoticeLabServer.Way;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.service.RelayService;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.ShowStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.NestedRuntimeException;

/**
 * 실험 8. 통신사가 느리거나 멎어도 등록과 취소와 만료는 그대로인가.
 *
 * <p>PostgreSQL 하나에 서버 두 대를 붙인다. 실험 2처럼 서버마다 16명이 한 공연에 쉬지 않고 줄을 서고, 0.1초마다 그 공연의 표 하나가 취소된다. 다른
 * 공연 10개에서는 0.2초마다 제안 하나가 답 없이 마감된다. 취소와 만료는 저마다 새 제안을 낳으므로 1초에 15명에게 알려야 한다.
 *
 * <p>통신사가 답하지 않을 때는 그런 지 이미 5분이 된 것처럼 알리지 못한 제안을 쌓아 두고 잰다. 다시 보내는 알림이 쌓여야 새 제안의 알림이 그
 * 사이에서 밀리는지 볼 수 있다. 쌓아 둔 것은 DB에서 찾아 보내는 이 구현만 만난다.
 */
@Tag("lab")
@Tag("noticeCost")
class NoticeCostLab {

    private static final Duration WARM_UP = Duration.ofSeconds(1);
    private static final Duration RUN = Duration.ofSeconds(5);
    /** 방법의 차례를 번갈아 뒤집으므로 짝수라야 한다. */
    private static final int PASSES = 4;
    private static final int JOINERS_PER_SERVER = 16;
    private static final Duration BETWEEN_CANCELS = Duration.ofMillis(100);
    private static final Duration BETWEEN_EXPIRIES = Duration.ofMillis(200);
    private static final int QUIET_SHOWS = 10;
    /** 1초에 15건씩 5분 동안 쌓인 알림. */
    private static final int LEFT_UNTOLD = 4_500;
    private static final int BURSTS = 3;
    private static final Duration WINDOW = Duration.ofMinutes(10);
    /** 살아 있는 서버가 하나라도 있으면, 마감이 지난 제안은 이 안에 다음 사람에게 넘어가야 한다(P6). */
    private static final long HAND_OVER_MILLIS = 5000;
    /** 통신사가 답해 주는 서버가 하나라도 있으면, 제안은 이 안에 통신사에 닿아야 한다(P8). 답하지 않을 때도 처음 보낸 것은 닿아야 한다. */
    private static final long TELL_MILLIS = 10_000;

    /** 먼저 적고 보내는 것은 이 구현과 속도가 다를 까닭이 없다. */
    private static final Set<Way> WAYS = EnumSet.complementOf(EnumSet.of(Way.MARK_FIRST));
    private static final Map<Mode, String> CARRIERS = new EnumMap<>(Map.of(
            Mode.OK, "곧바로 답한다", Mode.SLOW, "1초 뒤에 답한다", Mode.SILENT, "답하지 않는다"));

    private static int databases;

    private record Kind(Way way, Mode mode) {
    }

    /**
     * @param cancels 취소에 걸린 시간(ns)
     * @param refused 503으로 거절된 취소
     * @param late 재는 동안 마감된 제안을 넘기기까지 걸린 시간(ms)
     * @param stuck 그 가운데 다 재고 3초가 지나도록 넘기지 못한 제안
     * @param told 재는 동안 한 제안이 통신사에 닿기까지 걸린 시간(ms)
     * @param untold 그 가운데 다 재고 3초가 지나도록 통신사에 닿지 못한 제안
     */
    private record Cost(long joinsPerSecond, List<Long> cancels, int refused, List<Long> late, int stuck, List<Long> told,
            int untold) {
    }

    private record Ticket(long id, String userId) {
    }

    @Test
    void doesASlowCarrierSlowAnythingElse() throws Exception {
        for (Way way : WAYS) {
            // 갓 켠 JVM은 느리다. 한 번씩 돌려 데운다.
            measure(way, List.of());
        }
        Map<Kind, List<Cost>> costs = new LinkedHashMap<>();
        for (int pass = 0; pass < PASSES; pass++) {
            List<Way> order = new ArrayList<>(WAYS);
            List<Mode> modes = new ArrayList<>(CARRIERS.keySet());
            for (Way way : pass % 2 == 0 ? order : order.reversed()) {
                measure(way, way == Way.NOBODY_IS_TOLD ? List.of(Mode.OK) : pass % 2 == 0 ? modes : modes.reversed())
                        .forEach((mode, cost) -> costs.computeIfAbsent(new Kind(way, mode), kind -> new ArrayList<>()).add(cost));
            }
        }

        StringBuilder csv = new StringBuilder("방법,통신사,잰 횟수,1초에 받은 등록: 중앙값,가장 적게,가장 많이,보낸 취소,503으로 거절된 취소,"
                + "취소에 걸린 시간: 중앙값(ms),가장 오래(ms),마감된 제안,넘기지 못한 제안,마감 뒤 넘기기까지 가장 오래(ms),"
                + "새로 한 제안,통신사에 닿지 못한 제안,제안하고 통신사에 닿기까지: 중앙값(ms),가장 오래(ms)\n");
        costs.forEach((kind, runs) -> {
            List<Long> joins = joins(runs);
            List<Long> cancels = sorted(runs, Cost::cancels);
            List<Long> late = sorted(runs, Cost::late);
            List<Long> told = sorted(runs, Cost::told);
            int refused = runs.stream().mapToInt(Cost::refused).sum();
            int stuck = runs.stream().mapToInt(Cost::stuck).sum();
            int untold = runs.stream().mapToInt(Cost::untold).sum();
            boolean nobody = kind.way() == Way.NOBODY_IS_TOLD;
            csv.append(String.join(",", kind.way().label, nobody ? "" : CARRIERS.get(kind.mode()), "" + runs.size(),
                    "" + median(joins), "" + joins.getFirst(), "" + joins.getLast(),
                    "" + (cancels.size() + refused), "" + refused,
                    cancels.isEmpty() ? "" : "%.1f".formatted(median(cancels) / 1e6),
                    cancels.isEmpty() ? "" : "%.1f".formatted(cancels.getLast() / 1e6),
                    "" + (late.size() + stuck), "" + stuck, late.isEmpty() ? "" : "" + late.getLast(),
                    nobody ? "" : "" + (told.size() + untold), nobody ? "" : "" + untold,
                    told.isEmpty() ? "" : "" + median(told), told.isEmpty() ? "" : "" + told.getLast())).append('\n');
        });
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/notice-cost.csv"), csv);

        for (Mode mode : CARRIERS.keySet()) {
            List<Cost> ours = costs.get(new Kind(Way.THIS, mode));
            assertThat(ours).allSatisfy(cost -> {
                assertThat(cost.refused() + cost.stuck() + cost.untold()).isZero();
                assertThat(cost.late()).allSatisfy(late -> assertThat(late).isLessThan(HAND_OVER_MILLIS));
                assertThat(cost.told()).allSatisfy(told -> assertThat(told).isLessThan(TELL_MILLIS));
            });
            // 통신사가 느리다고 등록이 반으로 줄거나 취소가 사람이 느낄 만큼 늦어지면 안 된다.
            assertThat(median(joins(ours))).isGreaterThan(median(joins(costs.get(new Kind(Way.THIS, Mode.OK)))) / 2);
            assertThat(median(sorted(ours, Cost::cancels))).isLessThan(Duration.ofMillis(200).toNanos());
        }
    }

    private static List<Long> joins(List<Cost> runs) {
        return runs.stream().map(Cost::joinsPerSecond).sorted().toList();
    }

    private static List<Long> sorted(List<Cost> runs, Function<Cost, List<Long>> what) {
        return runs.stream().map(what).flatMap(List::stream).sorted().toList();
    }

    private static long median(List<Long> sorted) {
        return (sorted.get((sorted.size() - 1) / 2) + sorted.get(sorted.size() / 2)) / 2;
    }

    /** 한꺼번에 생긴 제안을 모두 알리는 데 얼마나 걸리나. 서버 하나가 함께 보내는 수가 정해져 있어서 통신사가 느리면 밀린다. */
    @Test
    void howLongUntilEveryoneIsToldWhenManyOffersAppearAtOnce() throws Exception {
        record Burst(int offers, Mode mode) {
        }
        StringBuilder csv = new StringBuilder("한꺼번에 생긴 제안,통신사,잰 횟수,모두 알리기까지: 중앙값(ms),가장 빨리(ms),가장 오래(ms)\n");
        try (LabDatabase db = new LabDatabase("notice_burst", 4);
                FakeCarrier carrier = new FakeCarrier("127.0.0.1", 0);
                ConfigurableApplicationContext one = server(Way.THIS, db, carrier);
                ConfigurableApplicationContext two = server(Way.THIS, db, carrier)) {
            tellAtOnce(db, 1_000);
            for (Burst burst : List.of(new Burst(1_000, Mode.OK), new Burst(10_000, Mode.OK), new Burst(1_000, Mode.SLOW))) {
                carrier.become(burst.mode());
                List<Long> millis = new ArrayList<>();
                for (int pass = 0; pass < BURSTS; pass++) {
                    millis.add(tellAtOnce(db, burst.offers()));
                }
                millis.sort(null);
                csv.append("%d,%s,%d,%d,%d,%d%n".formatted(burst.offers(), CARRIERS.get(burst.mode()), BURSTS,
                        millis.get(BURSTS / 2), millis.getFirst(), millis.getLast()));
            }
            assertThat(carrier.received()).allSatisfy(notice -> assertThat(notice.repeats()).isZero());
        }
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/notice-burst.csv"), csv);
    }

    private static long tellAtOnce(LabDatabase db, int offers) throws InterruptedException {
        List<Long> shows = openOffers(db, offers, Instant.now().plus(Duration.ofHours(1)));
        db.jdbc.sql("ANALYZE").update();
        db.jdbc.sql("""
                        UPDATE assignments SET offered_at = clock_timestamp(), notified_at = NULL, notice_due_at = clock_timestamp()
                        WHERE show_id IN (:shows)
                        """).param("shows", shows).update();
        long start = System.nanoTime();
        while (db.jdbc.sql("SELECT EXISTS (SELECT 1 FROM assignments WHERE status = 'OFFERED' AND notified_at IS NULL)")
                .query(Boolean.class).single()) {
            Thread.sleep(10);
        }
        return (System.nanoTime() - start) / 1_000_000;
    }

    private static Map<Mode, Cost> measure(Way way, List<Mode> modes) throws Exception {
        Map<Mode, Cost> costs = new EnumMap<>(Mode.class);
        try (LabDatabase db = new LabDatabase("notice_cost_" + databases++, 4);
                FakeCarrier carrier = new FakeCarrier("127.0.0.1", 0);
                ConfigurableApplicationContext one = server(way, db, carrier);
                ConfigurableApplicationContext two = server(way, db, carrier)) {
            List<RelayService> servers = List.of(one.getBean(RelayService.class), two.getBean(RelayService.class));
            LockCostLab.anotherShow(db);
            // 갓 뜬 서버의 첫 판은 버린다.
            run(db, carrier, servers);
            for (Mode mode : modes) {
                carrier.become(mode);
                if (mode == Mode.SILENT) {
                    leaveUntold(db);
                }
                costs.put(mode, run(db, carrier, servers));
                System.out.println(way + " " + mode + ": joins/s " + costs.get(mode).joinsPerSecond()
                        + ", refused " + costs.get(mode).refused());
                // 보내던 알림과 밀린 알림이 다음 판에 끼어들지 않게 한다.
                carrier.become(Mode.OK);
                Thread.sleep(2500);
                db.jdbc.sql("UPDATE assignments SET notified_at = now() WHERE status = 'OFFERED' AND notified_at IS NULL").update();
            }
        }
        return costs;
    }

    /** 통신사가 5분째 답하지 않은 것처럼, 여러 번 보냈지만 알리지 못한 제안을 쌓아 둔다. */
    private static void leaveUntold(LabDatabase db) {
        List<Long> shows = openOffers(db, LEFT_UNTOLD, Instant.now().plus(Duration.ofHours(1)));
        db.jdbc.sql("UPDATE assignments SET notified_at = NULL, notice_due_at = now() WHERE show_id IN (:shows)")
                .param("shows", shows).update();
        db.jdbc.sql("ANALYZE").update();
    }

    private static ConfigurableApplicationContext server(Way way, LabDatabase db, FakeCarrier carrier) {
        return new SpringApplicationBuilder(NoticeLabServer.class).run("--spring.main.web-application-type=none",
                "--spring.datasource.url=" + db.url, "--spring.datasource.username=" + db.user,
                "--spring.datasource.password=" + db.password, "--relay.offer-window.min=" + WINDOW.toMinutes() + "m",
                "--relay.offer-window.max=" + WINDOW.toMinutes() + "m", "--relay.offer-window.night.until=00:00",
                "--relay.carrier-url=http://127.0.0.1:" + carrier.port(), "--lab.way=" + way, "--lab.doors=build/no-doors",
                "--spring.main.banner-mode=off", "--logging.level.root=off");
    }

    private static Cost run(LabDatabase db, FakeCarrier carrier, List<RelayService> servers) throws Exception {
        int cancels = (int) WARM_UP.plus(RUN).dividedBy(BETWEEN_CANCELS);
        long hot = new ShowStore(db.jdbc).createSoldOut("hot", Instant.now().plus(Duration.ofDays(1)), 1, cancels);
        // 첫 취소부터 받을 사람이 있어야 한다.
        servers.getFirst().join(hot, "first", 1, "1");
        List<Ticket> tickets = db.jdbc.sql("SELECT id, user_id FROM assignments WHERE show_id = :id ORDER BY id").param("id", hot)
                .query(Ticket.class).list();
        Instant dbStart = db.jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant().plusMillis(500);
        long start = System.nanoTime() + Duration.ofMillis(500).toNanos();
        List<Long> quiet = openOffers(db, (int) WARM_UP.plus(RUN).dividedBy(BETWEEN_EXPIRIES), dbStart);
        long measureFrom = start + WARM_UP.toNanos();
        long end = measureFrom + RUN.toNanos();

        AtomicInteger joined = new AtomicInteger();
        List<Long> cancelled = new ArrayList<>();
        int refused = 0;
        try (ExecutorService joiners = Executors.newFixedThreadPool(2 * JOINERS_PER_SERVER);
                ExecutorService buyers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> joining = new ArrayList<>();
            for (int i = 0; i < 2 * JOINERS_PER_SERVER; i++) {
                RelayService server = servers.get(i % 2);
                joining.add(joiners.submit(() -> {
                    waitUntil(start);
                    while (System.nanoTime() < end) {
                        try {
                            server.join(hot, UUID.randomUUID().toString(), 1, "1");
                        } catch (NestedRuntimeException e) {
                            // 503이다. 다시 신청한다.
                            continue;
                        }
                        if (System.nanoTime() > measureFrom && System.nanoTime() < end) {
                            joined.incrementAndGet();
                        }
                    }
                }));
            }
            // 앞의 취소가 끝나지 않았어도 제때 보낸다. 오래 걸리는 방법만 덜 보내면 견줄 수 없다.
            List<Future<Long>> cancelling = new ArrayList<>();
            for (int i = 0; i < cancels; i++) {
                long at = start + i * BETWEEN_CANCELS.toNanos();
                Ticket ticket = tickets.get(i);
                RelayService server = servers.get(i % 2);
                waitUntil(at);
                Future<Long> cancel = buyers.submit(() -> {
                    try {
                        server.cancel(ticket.id(), ticket.userId());
                        return System.nanoTime() - at;
                    } catch (NestedRuntimeException e) {
                        // 잠금이나 연결을 얻지 못했거나 DB가 끊었다. 서버는 503으로 답한다.
                        return null;
                    }
                });
                if (at >= measureFrom) {
                    cancelling.add(cancel);
                }
            }
            for (Future<?> one : joining) {
                one.get();
            }
            for (Future<Long> one : cancelling) {
                if (one.get() == null) {
                    refused++;
                } else {
                    cancelled.add(one.get());
                }
            }
        }
        // 마지막에 마감된 제안을 넘기고, 마지막에 한 제안을 알릴 틈을 준다.
        Thread.sleep(3000);
        List<Long> late = db.jdbc.sql("""
                        SELECT (extract(epoch FROM ended_at - expires_at) * 1000)::bigint
                        FROM assignments
                        WHERE show_id IN (:shows) AND expires_at >= :from AND expires_at < :until AND ended_at IS NOT NULL
                        """)
                .param("shows", quiet).param("from", utc(dbStart.plus(WARM_UP)))
                .param("until", utc(dbStart.plus(WARM_UP).plus(RUN))).query(Long.class).list();
        // 알림을 어떻게 보내든 약속은 똑같이 지켜야 속도만 견줄 수 있다.
        assertThat(RelayPromises.broken(JdbcSnapshots.read(db.jdbc, hot), WINDOW, 2)).isEmpty();
        List<Long> shows = new ArrayList<>(quiet);
        shows.add(hot);
        List<Optional<Long>> told = untilTold(db, carrier, shows, dbStart.plus(WARM_UP));
        return new Cost(joined.get() / RUN.toSeconds(), cancelled, refused,
                late, (int) RUN.dividedBy(BETWEEN_EXPIRIES) - late.size(),
                told.stream().flatMap(Optional::stream).toList(), (int) told.stream().filter(Optional::isEmpty).count());
    }

    /** {@code from}부터 재는 동안 한 제안이 저마다 통신사에 닿기까지 걸린 시간(ms). 아직 닿지 못했으면 비어 있다. */
    private static List<Optional<Long>> untilTold(LabDatabase db, FakeCarrier carrier, List<Long> shows, Instant from) {
        Map<Long, Instant> arrivals = carrier.received().stream().collect(Collectors.toMap(
                notice -> Long.parseLong(notice.key().replaceFirst("-.*", "")), FakeCarrier.Notice::receivedAt,
                (one, other) -> one.isBefore(other) ? one : other));
        record Offer(long id, OffsetDateTime offeredAt) {
        }
        return db.jdbc.sql("""
                        SELECT id, offered_at FROM assignments
                        WHERE show_id IN (:shows) AND offered_at >= :from AND offered_at < :until
                        """)
                .param("shows", shows).param("from", utc(from)).param("until", utc(from.plus(RUN))).query(Offer.class).list()
                .stream()
                .map(offer -> Optional.ofNullable(arrivals.get(offer.id()))
                        .map(arrival -> Duration.between(offer.offeredAt().toInstant(), arrival).toMillis()))
                .toList();
    }

    private static OffsetDateTime utc(Instant at) {
        return at.atOffset(ZoneOffset.UTC);
    }

    /** 공연 10개에 10분 전에 알린 제안이 열려 있고 {@code from}부터 하나씩 마감된다. 공연마다 그 뒤에서 같은 수의 사람이 기다린다. */
    private static List<Long> openOffers(LabDatabase db, int offers, Instant from) {
        List<Long> shows = LongStream.range(0, QUIET_SHOWS).map(i -> new ShowStore(db.jdbc)
                .createSoldOut("quiet", Instant.now().plus(Duration.ofDays(1)), 1, offers / QUIET_SHOWS)).boxed().toList();
        db.jdbc.sql("DELETE FROM assignments WHERE show_id IN (:shows)").param("shows", shows).update();
        db.jdbc.sql("""
                        INSERT INTO waitings (show_id, user_id, party_size, status, offers, joined_at)
                        SELECT show_id, 'late-' || position, 1, 'OFFERED', 1, now() FROM seats WHERE show_id IN (:shows)
                        UNION ALL
                        SELECT show_id, 'next-' || position, 1, 'WAITING', 0, now() FROM seats WHERE show_id IN (:shows)
                        """).param("shows", shows).update();
        db.jdbc.sql("""
                        INSERT INTO assignments (show_id, first_position, seat_count, waiting_id, user_id, status, offered_at,
                                                 expires_at, notified_at)
                        SELECT s.show_id, position, 1, w.id, user_id, 'OFFERED', now() - interval '10 minutes',
                               :from::timestamptz + (row_number() OVER (ORDER BY position, s.show_id) - 1) * :gap * interval '1 ms',
                               now() - interval '10 minutes'
                        FROM seats s JOIN waitings w ON w.show_id = s.show_id AND w.user_id = 'late-' || position
                        WHERE s.show_id IN (:shows)
                        """).param("shows", shows).param("from", utc(from)).param("gap", BETWEEN_EXPIRIES.toMillis()).update();
        return shows;
    }

    private static void waitUntil(long nanoTime) {
        for (long left = nanoTime - System.nanoTime(); left > 0; left = nanoTime - System.nanoTime()) {
            LockSupport.parkNanos(left);
        }
    }
}
