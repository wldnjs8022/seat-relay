package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.awaitility.Awaitility.await;

import com.seatrelay.FreshDatabase;
import com.seatrelay.IntegrationTest;
import com.seatrelay.carrier.FakeCarrier;
import com.seatrelay.carrier.FakeCarrier.Mode;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.Night;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayException;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.relay.Waiting;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.Notice;
import com.seatrelay.store.NoticeStore;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Queue;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;

/**
 * 서버 두 대에 온갖 요청을 한꺼번에 쏟아붓고, 끝난 뒤 테이블만 읽어 약속이 한 번도 깨지지 않았는지 본다.
 *
 * <p>답할 시간이 아주 짧아서 수락, 거절, 만료, 나가기가 끊임없이 겹친다. 혼자 온 사람과 둘, 셋이 온 일행이 섞여 있어서 묶음도 쉬지 않고 모이고
 * 나뉜다. 두 서버는 알림도 함께 보내고, 통신사는 죽었다 살아나기를 되풀이한다.
 */
@IntegrationTest
class StormTest {

    /** 한 사람에게 80ms를 준다. 알림이 늦으면 40ms까지 미뤄 준다. */
    private static final OfferWindow WINDOW =
            new OfferWindow(Duration.ofMillis(40), Duration.ofMillis(80), 1, Night.NONE, Duration.ofMillis(40));
    /** 적어도 이만큼은 몰아친다. 컴퓨터가 바빠서 그사이 충분히 섞이지 않았으면 섞일 때까지 더 몰아친다. */
    private static final Duration STORM = Duration.ofSeconds(3);
    private static final int SHOWS = 3;
    private static final int THREADS = 12;
    private static final int PEOPLE = 30;

    /** 서버 한 대. 연결 풀과 스위퍼와 알림을 보내는 스레드를 저마다 가진다. */
    private static final class Server implements AutoCloseable {

        private final HikariDataSource pool = new HikariDataSource();
        /** 스위퍼와 알림은 오류를 로그에만 남기고 넘어간다. 잠금이 빠져서 난 오류도 그렇게 묻히므로 따로 모은다. */
        private final Queue<RuntimeException> errors = new ConcurrentLinkedQueue<>();
        private final RelayService relay;
        private final OfferSweeper sweeper;
        private final NoticeSender sender;

        private Server(DataSource database, FakeCarrier carrier) {
            pool.setDataSource(database);
            pool.setMaximumPoolSize(THREADS);
            JdbcClient jdbc = JdbcClient.create(pool);
            ShowStore shows = new ShowStore(jdbc);
            RelayProperties properties = new RelayProperties(WINDOW, 2, Duration.ZERO);
            relay = new RelayService(new JdbcRelayStore(jdbc), shows, new ShowLock(jdbc), properties,
                    new JdbcTransactionManager(pool)) {
                @Override
                public int expireOverdue(long showId, int limit) {
                    return collecting(() -> super.expireOverdue(showId, limit));
                }
            };
            sweeper = new OfferSweeper(shows, relay);
            NoticeStore sluggish = new NoticeStore(jdbc) {
                @Override
                public List<Notice> claim(int limit, OfferWindow window) {
                    // 쉬지 않고 집으면 늦는 알림이 거의 없다.
                    LockSupport.parkNanos(ThreadLocalRandom.current().nextLong(Duration.ofMillis(40).toNanos()));
                    return collecting(() -> super.claim(limit, window));
                }

                @Override
                public List<Notice> markTold(List<Notice> told) {
                    return collecting(() -> super.markTold(told));
                }
            };
            sender = new NoticeSender(sluggish, new Carrier("http://127.0.0.1:" + carrier.port()), properties,
                    Duration.ofMillis(5));
            sender.start();
        }

        private <T> T collecting(Supplier<T> work) {
            try {
                return work.get();
            } catch (RuntimeException e) {
                boolean waitedTooLong = e instanceof PessimisticLockingFailureException && !isDeadlock(e);
                if (!waitedTooLong && !wasJustPostponed(e)) {
                    errors.add(e);
                }
                throw e;
            }
        }

        @Override
        public void close() {
            if (sender.isRunning()) {
                sender.stop();
            }
            pool.close();
        }
    }

    @Test
    void everyPromiseHoldsWhenEverythingHappensAtOnce(@Autowired JdbcConnectionDetails database) throws Exception {
        DataSource fresh =
                FreshDatabase.create(database.getJdbcUrl(), database.getUsername(), database.getPassword(), "storm");
        try (FakeCarrier carrier = new FakeCarrier("127.0.0.1", 0);
                Server one = new Server(fresh, carrier); Server two = new Server(fresh, carrier);
                ExecutorService threads = Executors.newFixedThreadPool(THREADS + 3)) {
            JdbcClient jdbc = JdbcClient.create(one.pool);
            List<Long> shows = IntStream.range(0, SHOWS).mapToObj(i -> new ShowStore(jdbc)
                    .createSoldOut("storm " + i, Instant.now().plus(Duration.ofHours(1)), 2, 4, List.of(1, 2, 1))).toList();

            Duration clock = dbClock(jdbc);
            AtomicBoolean over = new AtomicBoolean();
            List<Future<?>> running = new ArrayList<>();
            for (Server server : List.of(one, two)) {
                running.add(threads.submit(() -> {
                    while (!over.get()) {
                        server.sweeper.sweep();
                    }
                }));
            }
            running.add(threads.submit(() -> {
                for (boolean down = false; !over.get(); down = !down) {
                    carrier.become(down ? Mode.DOWN : Mode.OK);
                    LockSupport.parkNanos(Duration.ofMillis(down ? 50 : 100).toNanos());
                }
            }));
            for (int thread = 0; thread < THREADS; thread++) {
                SplittableRandom random = new SplittableRandom(thread);
                running.add(threads.submit(() -> {
                    while (!over.get()) {
                        long showId = shows.get(random.nextInt(SHOWS));
                        doSomething(random.nextBoolean() ? one.relay : two.relay, jdbc, showId, random);
                    }
                }));
            }
            try {
                await().pollDelay(STORM).atMost(Duration.ofSeconds(30)).until(() -> running.stream().anyMatch(Future::isDone)
                        || shows.stream().allMatch(showId -> isMixed(JdbcSnapshots.read(jdbc, showId))));
            } finally {
                over.set(true);
            }
            for (Future<?> done : running) {
                // 규칙이 거절한 것 말고 다른 예외가 났으면 여기서 다시 던져진다.
                done.get();
            }
            // 열린 제안이 모두 끝날 때까지 스위퍼만 돈다.
            await().atMost(Duration.ofSeconds(20)).until(() -> {
                one.sweeper.sweep();
                return jdbc.sql("SELECT NOT EXISTS (SELECT 1 FROM assignments WHERE status = 'OFFERED')")
                        .query(Boolean.class).single();
            });
            one.sender.stop();
            two.sender.stop();

            assertThat(one.errors).isEmpty();
            assertThat(two.errors).isEmpty();
            // 맥의 Docker는 컨테이너의 시계를 30초마다 맥의 시계에 맞춘다. 폭풍 도중에 시계가 뒤로 갔으면 지킨 약속도 어긴 것으로 보일 수
            // 있어서 따지지 않고 건너뛴다. 평소에는 맞춰도 1ms쯤 움직인다.
            assumeThat(dbClock(jdbc)).as("the clock of the DB").isGreaterThan(clock.minusMillis(2));
            for (long showId : shows) {
                RelaySnapshot after = JdbcSnapshots.read(jdbc, showId);
                assertThat(RelayPromises.broken(after, WINDOW.min(), 2)).isEmpty();
                assertThat(RelayPromises.late(after, Instant.now(), Duration.ofSeconds(5))).isEmpty();
                assertThat(RelayPromises.prolonged(after, WINDOW.max().plus(WINDOW.noticeGrace()))).isEmpty();
                assertThat(RelayPromises.misdelivered(after, JdbcSnapshots.delivered(jdbc, showId, carrier))).isEmpty();
            }
        }
    }

    /**
     * DB의 시각에서 {@link System#nanoTime()}을 뺀 값. nanoTime은 뒤로 가지 않으므로, 이 값이 줄었으면 DB의 시계가 뒤로 간 것이다. 답이
     * 늦게 온 만큼 작게 나와서, 여러 번 물어 가장 큰 것을 쓴다.
     */
    private static Duration dbClock(JdbcClient jdbc) {
        return Stream.generate(() -> jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant())
                .map(now -> Duration.between(Instant.EPOCH, now).minusNanos(System.nanoTime()))
                .limit(200).max(Comparator.naturalOrder()).orElseThrow();
    }

    /** 수락, 거절, 만료, 취소가 고루 나왔고 일행도 제안을 받았는가. 늦은 알림과 나가지 못한 알림도 있었는가. 그러지 않았다면 겹치게 하지 못한 것이다. */
    private static boolean isMixed(RelaySnapshot snapshot) {
        return Stream.<Predicate<Assignment>>of(
                        offer -> offer.waitingId() != null && offer.confirmedAt() != null,
                        offer -> offer.status() == AssignmentStatus.DECLINED,
                        offer -> offer.status() == AssignmentStatus.EXPIRED && offer.notifiedAt() != null,
                        offer -> offer.status() == AssignmentStatus.EXPIRED && offer.notifiedAt() == null,
                        offer -> offer.waitingId() != null && offer.expiresAt().isAfter(offer.offeredAt().plus(WINDOW.max())),
                        assignment -> assignment.status() == AssignmentStatus.CANCELLED,
                        offer -> offer.waitingId() != null && offer.seats().count() == 2,
                        offer -> offer.waitingId() != null && offer.seats().count() == 3)
                .allMatch(what -> snapshot.assignments().stream().filter(what).count() > 10);
    }

    /** 아무나 골라 지금 할 수 있는 일을 하나 시킨다. 고른 뒤에 상태가 바뀌어 거절당하는 일도 흔하다. */
    private static void doSomething(RelayService relay, JdbcClient jdbc, long showId, SplittableRandom random) {
        String userId = "person-" + random.nextInt(PEOPLE);
        RelaySnapshot now = JdbcSnapshots.read(jdbc, showId);
        try {
            if (random.nextInt(3) == 0) {
                List<Assignment> tickets = now.assignments().stream()
                        .filter(assignment -> assignment.status() == AssignmentStatus.CONFIRMED).toList();
                if (!tickets.isEmpty()) {
                    Assignment ticket = tickets.get(random.nextInt(tickets.size()));
                    relay.cancel(ticket.id(), ticket.userId());
                }
                return;
            }
            Waiting mine = now.waitings().stream()
                    .filter(waiting -> waiting.userId().equals(userId) && waiting.endedAt() == null).findFirst()
                    .orElse(null);
            if (mine == null) {
                relay.join(showId, userId, 1 + random.nextInt(3), UUID.randomUUID().toString());
            } else if (random.nextInt(8) == 0) {
                relay.leave(mine.id(), userId);
            }
            List<Assignment> offers = now.assignments().stream()
                    .filter(assignment -> assignment.status() == AssignmentStatus.OFFERED).toList();
            // 곧바로 답하기만 하면 만료되는 제안이 거의 없다.
            if (!offers.isEmpty() && random.nextInt(4) == 0) {
                Assignment offer = offers.get(random.nextInt(offers.size()));
                if (random.nextInt(3) == 0) {
                    relay.decline(offer.id(), offer.userId());
                } else {
                    relay.accept(offer.id(), offer.userId());
                }
            }
        } catch (RelayException e) {
            // 그사이 만료됐거나 남이 먼저 답했다. 폭풍 속에서는 흔한 일이다.
        } catch (DataIntegrityViolationException e) {
            if (!wasJustPostponed(e)) {
                throw e;
            }
        }
    }

    /**
     * 마감이 지난 줄 알고 만료하려는데, 그 직전에 다른 서버가 알림이 늦었다고 마감을 미뤘다. DB의 제약이 만료를 되돌린다. 진짜 서버는 마감이 1분은
     * 남은 제안만 집으므로, 집어 놓고 1분을 멈춘 서버만 이렇게 부딪힌다. 여기서는 20ms다.
     */
    private static boolean wasJustPostponed(RuntimeException e) {
        return e instanceof DataIntegrityViolationException && e.getMessage().contains("expired_after_deadline");
    }

    private static boolean isDeadlock(RuntimeException e) {
        return NestedExceptionUtils.getMostSpecificCause(e) instanceof SQLException sql && "40P01".equals(sql.getSQLState());
    }
}
