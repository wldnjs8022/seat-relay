package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.seatrelay.IntegrationTest;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.RelayException;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.relay.Waiting;
import com.seatrelay.relay.WaitingStatus;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 규칙 위에 얹은 것(트랜잭션, 공연 잠금, DB 시각, 스위퍼)을 진짜 PostgreSQL로 확인한다. 좌석이 셋인 매진 공연이다. */
@IntegrationTest
class RelayServiceTest {

    private static final Duration PATIENCE = Duration.ofSeconds(10);

    @Autowired
    RelayService relay;
    @Autowired
    ShowStore shows;
    @Autowired
    ShowLock lock;
    @Autowired
    JdbcRelayStore store;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    PlatformTransactionManager transactionManager;
    @Autowired
    RelayProperties properties;
    @Autowired
    DataSource dataSource;

    long showId;

    @BeforeEach
    void aSoldOutShow() {
        showId = shows.createSoldOut("겨울 공연", Instant.now().plus(Duration.ofHours(1)), 1, 3);
    }

    @Test
    void aCancelledSeatPassesDownTheLineUntilSomeoneTakesIt() {
        Waiting kim = join(showId, "kim");
        Waiting lee = join(showId, "lee");
        Waiting park = join(showId, "park");

        cancelFirstBuyer(0);
        Assignment toKim = store.findOpenOffer(kim.id()).orElseThrow();
        // kim은 답하지 않는다. 스위퍼가 알아서 lee에게 넘긴다.
        await().atMost(PATIENCE).until(() -> store.findOpenOffer(lee.id()).isPresent());
        relay.decline(store.findOpenOffer(lee.id()).orElseThrow().id(), "lee");
        Assignment ticket = relay.accept(store.findOpenOffer(park.id()).orElseThrow().id(), "park");

        assertThat(ticket.status()).isEqualTo(AssignmentStatus.CONFIRMED);
        assertThat(ticket.seatId()).isEqualTo(toKim.seatId());
        assertThat(store.findWaiting(kim.id()).orElseThrow().status()).isEqualTo(WaitingStatus.LAPSED);
        assertThat(store.findWaiting(lee.id()).orElseThrow().status()).isEqualTo(WaitingStatus.WAITING);
        assertPromisesKept();
    }

    @Test
    void allocationWaitsForAJoinThatHasItsNumberButHasNotCommitted() {
        // kim은 번호를 받았지만 아직 커밋하지 않았다. 이때 배정이 끼어들면 아무도 없는 줄 알거나 뒷사람에게 준다.
        CompletableFuture<Assignment> cancelling = new TransactionTemplate(transactionManager).execute(transaction -> {
            lock.shared(showId);
            store.joinLine(showId, "kim", "kim-1", Instant.now());
            CompletableFuture<Assignment> started = CompletableFuture.supplyAsync(() -> cancelFirstBuyer(0));
            awaitSomeoneWaitingForTheLock();
            return started;
        });
        cancelling.orTimeout(PATIENCE.toSeconds(), TimeUnit.SECONDS).join();

        RelaySnapshot after = snapshot();
        assertThat(after.waitings()).singleElement().satisfies(kim -> {
            assertThat(kim.status()).isEqualTo(WaitingStatus.OFFERED);
            assertThat(store.findOpenOffer(kim.id())).isPresent();
        });
        assertPromisesKept();
    }

    @Test
    void anAnswerThatWaitedForTheLockPastItsDeadlineIsTooLate() {
        Waiting kim = join(showId, "kim");
        cancelFirstBuyer(0);
        Assignment offer = store.findOpenOffer(kim.id()).orElseThrow();

        CompletableFuture<Assignment> accepting = new TransactionTemplate(transactionManager).execute(transaction -> {
            lock.exclusive(showId);
            CompletableFuture<Assignment> started = CompletableFuture.supplyAsync(() -> relay.accept(offer.id(), "kim"));
            awaitSomeoneWaitingForTheLock();
            assertThat(dbTime()).as("kim answered in time").isBefore(offer.expiresAt());
            await().atMost(PATIENCE).until(() -> dbTime().isAfter(offer.expiresAt()));
            return started;
        });

        assertThatThrownBy(accepting::get).cause().isInstanceOfSatisfying(RelayException.class,
                e -> assertThat(e.code()).isEqualTo(RelayException.Code.OFFER_EXPIRED));
        assertPromisesKept();
    }

    @Test
    void joinsDoNotWaitForEachOther() {
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            lock.shared(showId);
            Waiting kim = store.joinLine(showId, "kim", "kim-1", Instant.now());

            Waiting lee = CompletableFuture.supplyAsync(() -> join(showId, "lee"))
                    .orTimeout(PATIENCE.toSeconds(), TimeUnit.SECONDS).join();

            assertThat(lee.id()).isGreaterThan(kim.id());
        });
        assertThat(snapshot().waitings()).hasSize(2);
    }

    @Test
    void pressingJoinTwiceAtOnceGivesOnePlace() {
        CompletableFuture<Waiting> second = new TransactionTemplate(transactionManager).execute(transaction -> {
            lock.shared(showId);
            store.joinLine(showId, "kim", "kim-1", Instant.now());
            // 두 번째 요청은 첫 번째가 커밋할 때까지 유니크 인덱스에서 기다린다.
            CompletableFuture<Waiting> started = CompletableFuture.supplyAsync(() -> join(showId, "kim"));
            await().atMost(PATIENCE).until(() -> jdbc.sql("""
                            SELECT count(*) FROM pg_stat_activity
                            WHERE wait_event_type = 'Lock' AND query LIKE 'INSERT INTO waitings%'
                            """).query(Integer.class).single() > 0);
            return started;
        });

        Waiting kim = second.orTimeout(PATIENCE.toSeconds(), TimeUnit.SECONDS).join();

        assertThat(snapshot().waitings()).containsExactly(kim);
    }

    @Test
    void aStuckShowDoesNotSlowDownTheOthers() {
        long otherShow = shows.createSoldOut("다른 공연", Instant.now().plus(Duration.ofHours(1)), 1, 3);
        try (ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Waiting>> stuck = new ArrayList<>();
            new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
                lock.exclusive(showId);
                // 연결 풀(20개)보다 많은 사람이 막힌 공연에 몰린다.
                for (int i = 0; i < 60; i++) {
                    String userId = "person-" + i;
                    stuck.add(requests.submit(() -> join(showId, userId)));
                }
                awaitSomeoneWaitingForTheLock();

                CompletableFuture.supplyAsync(() -> join(otherShow, "kim"), requests)
                        .orTimeout(1, TimeUnit.SECONDS).join();
            });
            assertThat(stuck).allSatisfy(join -> assertThat(join.get().status()).isEqualTo(WaitingStatus.WAITING));
        }
    }

    @Test
    void theSweeperDoesNotWaitForAStuckShow() {
        long otherShow = shows.createSoldOut("다른 공연", Instant.now().plus(Duration.ofHours(1)), 1, 3);
        Waiting stuck = join(showId, "kim");
        Waiting fine = join(otherShow, "lee");
        cancelFirstBuyer(0);
        Assignment ticket = JdbcSnapshots.read(jdbc, otherShow).assignments().getFirst();
        relay.cancel(ticket.id(), ticket.userId());
        Instant deadline = store.findOpenOffer(fine.id()).orElseThrow().expiresAt();

        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            lock.exclusive(showId);
            await().atMost(PATIENCE).until(() -> statusOf(fine) == WaitingStatus.LAPSED);
            assertThat(statusOf(stuck)).isEqualTo(WaitingStatus.OFFERED);
        });

        assertThat(store.findWaiting(fine.id()).orElseThrow().endedAt()).isBefore(deadline.plusMillis(900));
        await().atMost(PATIENCE).until(() -> statusOf(stuck) == WaitingStatus.LAPSED);
    }

    @Test
    void aServerThatFreezesWithTheLockIsCutOffAndTheOthersCarryOn() throws Exception {
        try (Connection frozen = dataSource.getConnection()) {
            frozen.setAutoCommit(false);
            try (Statement statement = frozen.createStatement()) {
                statement.execute("SELECT pg_advisory_xact_lock(" + showId + ")");
                statement.execute("UPDATE shows SET title = '멈춘 서버가 쓰던 것' WHERE id = " + showId);
            }
            // 여기서 멈춘다. 커밋도 하지 않고 연결도 끊지 않는다.

            join(showId, "kim");

            assertThatThrownBy(frozen::commit).isInstanceOf(SQLException.class);
        }
        assertThat(shows.findWithDbTime(showId).orElseThrow().show().title()).isEqualTo("겨울 공연");
    }

    @Test
    void waitingTooLongForTheLockIsAPessimisticLockingFailure() {
        new TransactionTemplate(transactionManager).executeWithoutResult(holder -> {
            lock.exclusive(showId);
            assertThatThrownBy(() -> CompletableFuture.supplyAsync(() -> relay.expireOverdue(showId, 1)).get())
                    .cause().isInstanceOf(PessimisticLockingFailureException.class);
        });
    }

    @Test
    void soIsWaitingTooLongForOnesOwnEarlierJoin() {
        RelayService impatient = new RelayService(store, shows, new ShowLock(jdbc) {
            @Override
            public void shared(long showId) {
                jdbc.sql("SET LOCAL lock_timeout = '300ms'").update();
                super.shared(showId);
            }
        }, properties, transactionManager);
        new TransactionTemplate(transactionManager).executeWithoutResult(firstPress -> {
            lock.shared(showId);
            store.joinLine(showId, "kim", "kim-1", Instant.now());
            assertThatThrownBy(() -> CompletableFuture.supplyAsync(() -> impatient.join(showId, "kim", "kim-2")).get())
                    .cause().isInstanceOf(PessimisticLockingFailureException.class);
        });
    }

    @Test
    void anUpdateBasedOnAStaleReadFailsInsteadOfOverwriting() {
        Waiting kim = join(showId, "kim");
        cancelFirstBuyer(0);

        // 공연 잠금을 잊은 코드가 kim을 읽은 뒤에 제안이 온 셈이다.
        assertThatIllegalStateException().isThrownBy(
                () -> store.leaveLine(kim.id(), kim.status(), WaitingStatus.LEFT, Instant.now()));
        assertPromisesKept();
    }

    @Test
    void aShowLockOutsideATransactionIsRefused() {
        assertThatIllegalStateException().isThrownBy(() -> lock.exclusive(showId));
    }

    private Waiting join(long showId, String userId) {
        return relay.join(showId, userId, UUID.randomUUID().toString());
    }

    private Assignment cancelFirstBuyer(int seat) {
        Assignment ticket = snapshot().assignments().get(seat);
        return relay.cancel(ticket.id(), ticket.userId());
    }

    private WaitingStatus statusOf(Waiting waiting) {
        // 바깥 트랜잭션의 연결이 아니라 새 연결로 읽는다.
        return CompletableFuture.supplyAsync(() -> store.findWaiting(waiting.id()).orElseThrow().status()).join();
    }

    private Instant dbTime() {
        return shows.findWithDbTime(showId).orElseThrow().now();
    }

    private void awaitSomeoneWaitingForTheLock() {
        await().atMost(PATIENCE).until(() -> jdbc.sql("""
                        SELECT count(*) FROM pg_locks
                        WHERE locktype = 'advisory' AND NOT granted AND ((classid::bigint << 32) | objid::bigint) = :showId
                        """).param("showId", showId).query(Integer.class).single() > 0);
    }

    private RelaySnapshot snapshot() {
        return JdbcSnapshots.read(jdbc, showId);
    }

    private void assertPromisesKept() {
        assertThat(RelayPromises.broken(snapshot(), Duration.ofSeconds(1))).isEmpty();
    }
}
