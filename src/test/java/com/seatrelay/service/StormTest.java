package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.seatrelay.FreshDatabase;
import com.seatrelay.IntegrationTest;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayException;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.relay.Waiting;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;

/**
 * 서버 두 대에 온갖 요청을 한꺼번에 쏟아붓고, 끝난 뒤 표만 읽어 약속이 한 번도 깨지지 않았는지 본다.
 *
 * <p>제안 시간이 아주 짧아서 수락, 거절, 만료, 나가기가 끊임없이 겹친다.
 */
@IntegrationTest
class StormTest {

    private static final Duration WINDOW = Duration.ofMillis(80);
    private static final Duration STORM = Duration.ofSeconds(3);
    private static final int SHOWS = 3;
    private static final int THREADS = 12;
    private static final int PEOPLE = 30;

    /** 서버 한 대. 연결 풀과 스위퍼를 저마다 가진다. */
    private static final class Server implements AutoCloseable {

        private final HikariDataSource pool = new HikariDataSource();
        private final RelayService relay;
        private final OfferSweeper sweeper;

        private Server(DataSource database) {
            pool.setDataSource(database);
            pool.setMaximumPoolSize(THREADS);
            JdbcClient jdbc = JdbcClient.create(pool);
            ShowStore shows = new ShowStore(jdbc);
            relay = new RelayService(new JdbcRelayStore(jdbc), shows, new ShowLock(jdbc),
                    new RelayProperties(new OfferWindow(WINDOW, WINDOW, 1), Duration.ZERO), new JdbcTransactionManager(pool));
            sweeper = new OfferSweeper(shows, relay);
        }

        @Override
        public void close() {
            pool.close();
        }
    }

    @Test
    void everyPromiseHoldsWhenEverythingHappensAtOnce(@Autowired JdbcConnectionDetails database) throws Exception {
        DataSource fresh =
                FreshDatabase.create(database.getJdbcUrl(), database.getUsername(), database.getPassword(), "storm");
        try (Server one = new Server(fresh); Server two = new Server(fresh);
                ExecutorService threads = Executors.newFixedThreadPool(THREADS + 2)) {
            JdbcClient jdbc = JdbcClient.create(one.pool);
            List<Long> shows = IntStream.range(0, SHOWS).mapToObj(i -> new ShowStore(jdbc)
                    .createSoldOut("storm " + i, Instant.now().plus(Duration.ofHours(1)), 1, 5)).toList();

            Instant end = Instant.now().plus(STORM);
            List<Future<?>> running = new ArrayList<>();
            for (Server server : List.of(one, two)) {
                running.add(threads.submit(() -> {
                    while (Instant.now().isBefore(end)) {
                        server.sweeper.sweep();
                    }
                }));
            }
            for (int thread = 0; thread < THREADS; thread++) {
                SplittableRandom random = new SplittableRandom(thread);
                running.add(threads.submit(() -> {
                    while (Instant.now().isBefore(end)) {
                        long showId = shows.get(random.nextInt(SHOWS));
                        doSomething(random.nextBoolean() ? one.relay : two.relay, jdbc, showId, random);
                    }
                }));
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

            for (long showId : shows) {
                RelaySnapshot after = JdbcSnapshots.read(jdbc, showId);
                assertThat(RelayPromises.broken(after, WINDOW)).isEmpty();
                assertThat(RelayPromises.late(after, Instant.now(), Duration.ofSeconds(2))).isEmpty();
                // 끝난 까닭이 고루 섞이지 않았다면 겹치게 하지 못한 것이다.
                assertThat(Map.of(
                        "accepted", count(after, offer -> offer.waitingId() != null && offer.confirmedAt() != null),
                        "declined", count(after, offer -> offer.status() == AssignmentStatus.DECLINED),
                        "expired", count(after, offer -> offer.status() == AssignmentStatus.EXPIRED),
                        "cancelled", count(after, offer -> offer.status() == AssignmentStatus.CANCELLED)))
                        .allSatisfy((what, times) -> assertThat(times).as(what).isGreaterThan(5));
            }
        }
    }

    private static long count(RelaySnapshot snapshot, Predicate<Assignment> what) {
        return snapshot.assignments().stream().filter(what).count();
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
                    .filter(waiting -> waiting.userId().equals(userId) && waiting.status().isLive()).findFirst()
                    .orElse(null);
            if (mine == null) {
                relay.join(showId, userId, UUID.randomUUID().toString());
            } else if (random.nextInt(8) == 0) {
                relay.leave(mine.id(), userId);
            }
            List<Assignment> offers = now.assignments().stream()
                    .filter(assignment -> assignment.status() == AssignmentStatus.OFFERED).toList();
            if (!offers.isEmpty()) {
                Assignment offer = offers.get(random.nextInt(offers.size()));
                if (random.nextInt(3) == 0) {
                    relay.decline(offer.id(), offer.userId());
                } else {
                    relay.accept(offer.id(), offer.userId());
                }
            }
        } catch (RelayException e) {
            // 그사이 만료됐거나 남이 먼저 답했다. 폭풍 속에서는 흔한 일이다.
        }
    }
}
