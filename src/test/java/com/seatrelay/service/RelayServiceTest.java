package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.awaitility.Awaitility.await;

import com.seatrelay.IntegrationTest;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.relay.Waiting;
import com.seatrelay.relay.WaitingStatus;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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

    long showId;

    @BeforeEach
    void aSoldOutShow() {
        showId = shows.createSoldOut("겨울 공연", Instant.now().plus(Duration.ofHours(1)), 1, 3);
    }

    @Test
    void aCancelledSeatPassesDownTheLineUntilSomeoneTakesIt() {
        Waiting kim = relay.join(showId, "kim");
        Waiting lee = relay.join(showId, "lee");
        Waiting park = relay.join(showId, "park");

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
            store.joinLine(showId, "kim", Instant.now());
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
    void joinsDoNotWaitForEachOther() {
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            lock.shared(showId);
            Waiting kim = store.joinLine(showId, "kim", Instant.now());

            Waiting lee = CompletableFuture.supplyAsync(() -> relay.join(showId, "lee"))
                    .orTimeout(PATIENCE.toSeconds(), TimeUnit.SECONDS).join();

            assertThat(lee.id()).isGreaterThan(kim.id());
        });
        assertThat(snapshot().waitings()).hasSize(2);
    }

    @Test
    void pressingJoinTwiceAtOnceGivesOnePlace() {
        CompletableFuture<Waiting> second = new TransactionTemplate(transactionManager).execute(transaction -> {
            lock.shared(showId);
            store.joinLine(showId, "kim", Instant.now());
            // 두 번째 요청은 첫 번째가 커밋할 때까지 유니크 인덱스에서 기다린다.
            CompletableFuture<Waiting> started = CompletableFuture.supplyAsync(() -> relay.join(showId, "kim"));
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
    void aShowLockOutsideATransactionIsRefused() {
        assertThatIllegalStateException().isThrownBy(() -> lock.exclusive(showId));
    }

    private Assignment cancelFirstBuyer(int seat) {
        Assignment ticket = snapshot().assignments().get(seat);
        return relay.cancel(ticket.id(), ticket.userId());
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
