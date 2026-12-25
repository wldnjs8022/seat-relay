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
import com.seatrelay.relay.SeatBlock;
import com.seatrelay.relay.Waiting;
import com.seatrelay.relay.WaitingStatus;
import com.seatrelay.store.BoardReader;
import com.seatrelay.store.BoardReader.Board;
import com.seatrelay.store.BoardReader.Person;
import com.seatrelay.store.BoardReader.SeatState;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.NoticeStore;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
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
    BoardReader boards;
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
        tell(toKim);
        // kim은 답하지 않는다. 스위퍼가 알아서 lee에게 넘긴다.
        await().atMost(PATIENCE).until(() -> store.findOpenOffer(lee.id()).isPresent());
        relay.decline(store.findOpenOffer(lee.id()).orElseThrow().id(), "lee");
        Assignment ticket = relay.accept(store.findOpenOffer(park.id()).orElseThrow().id(), "park");

        assertThat(ticket.status()).isEqualTo(AssignmentStatus.CONFIRMED);
        assertThat(ticket.seats()).isEqualTo(toKim.seats());
        assertThat(store.findWaiting(kim.id()).orElseThrow().status()).isEqualTo(WaitingStatus.LAPSED);
        assertThat(store.findWaiting(lee.id()).orElseThrow().status()).isEqualTo(WaitingStatus.WAITING);
        assertPromisesKept();
    }

    @Test
    void allocationWaitsForAJoinThatHasItsNumberButHasNotCommitted() {
        // kim은 번호를 받았지만 아직 커밋하지 않았다. 이때 배정이 끼어들면 아무도 없는 줄 알거나 뒷사람에게 준다.
        CompletableFuture<Assignment> cancelling = inOneTransaction(() -> {
            lock.shared(showId);
            store.joinLine(showId, "kim", 1, "kim-1", Instant.now());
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

        CompletableFuture<Assignment> accepting = inOneTransaction(() -> {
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
        inOneTransaction(() -> {
            lock.shared(showId);
            Waiting kim = store.joinLine(showId, "kim", 1, "kim-1", Instant.now());

            Waiting lee = CompletableFuture.supplyAsync(() -> join(showId, "lee"))
                    .orTimeout(PATIENCE.toSeconds(), TimeUnit.SECONDS).join();

            assertThat(lee.id()).isGreaterThan(kim.id());
        });
        assertThat(snapshot().waitings()).hasSize(2);
    }

    /**
     * 둘이 앉을 묶음이 없으면 둘이 온 사람의 등록은 줄에 서는 것으로 끝난다. 빈 좌석이 하나라도 있다고 배타 잠금으로 보내면, 외톨이 좌석이 비어
     * 있는 내내 모든 일행의 등록이 한 줄로 선다.
     */
    @Test
    void aPartyThatCannotUseTheEmptySeatDoesNotWaitForTheOtherJoinsEither() {
        cancelFirstBuyer(0);
        inOneTransaction(() -> {
            lock.shared(showId);

            Waiting kim = CompletableFuture.supplyAsync(() -> relay.join(showId, "kim", 2, "kim-1"))
                    .orTimeout(PATIENCE.toSeconds(), TimeUnit.SECONDS).join();

            assertThat(kim.status()).isEqualTo(WaitingStatus.WAITING);
        });
        assertPromisesKept();
    }

    @Test
    void pressingJoinTwiceAtOnceGivesOnePlace() {
        CompletableFuture<Waiting> second = inOneTransaction(() -> {
            lock.shared(showId);
            store.joinLine(showId, "kim", 1, "kim-1", Instant.now());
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

    /** 막힌 공연은 저마다 연결을 다섯까지 쥔다. 셋이 막혀도 연결 풀(20개)에 자리가 남고, 넷이면 바닥난다(docs/design.md 11절). */
    @Test
    void stuckShowsDoNotSlowDownTheOthers() {
        List<Long> stuckShows = Stream.generate(() ->
                shows.createSoldOut("막힌 공연", Instant.now().plus(Duration.ofHours(1)), 1, 3)).limit(3).toList();
        long otherShow = shows.createSoldOut("다른 공연", Instant.now().plus(Duration.ofHours(1)), 1, 3);
        try (ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Waiting>> stuck = new ArrayList<>();
            inOneTransaction(() -> {
                for (long stuckShow : stuckShows) {
                    lock.exclusive(stuckShow);
                    // 문이 없으면 한 공연만으로도 연결 풀이 바닥난다.
                    for (int i = 0; i < 60; i++) {
                        String userId = "person-" + i;
                        stuck.add(requests.submit(() -> join(stuckShow, userId)));
                    }
                    awaitSomeoneWaitingForTheLock(stuckShow);
                }

                CompletableFuture.supplyAsync(() -> join(otherShow, "kim"), requests)
                        .orTimeout(1, TimeUnit.SECONDS).join();
            });
            assertThat(stuck).allSatisfy(join -> assertThat(join.get().status()).isEqualTo(WaitingStatus.WAITING));
        }
    }

    /** 남의 번호로 보낸 요청까지 줄을 서면, 아무나 그것을 쏟아부어 그 공연의 수락과 취소를 밀리게 할 수 있다. */
    @Test
    void askingForSomethingOfSomeoneElseIsRefusedWithoutWaiting() {
        Waiting kim = join(showId, "kim");
        Assignment ticket = snapshot().assignments().getFirst();
        List<Runnable> requests = List.of(() -> relay.accept(ticket.id(), "kim"), () -> relay.decline(ticket.id(), "kim"),
                () -> relay.cancel(ticket.id(), "kim"), () -> relay.leave(kim.id(), "lee"));

        inOneTransaction(() -> {
            lock.exclusive(showId);
            assertThat(requests).allSatisfy(request -> assertThatThrownBy(() ->
                    CompletableFuture.runAsync(request).orTimeout(1, TimeUnit.SECONDS).join())
                    .cause().isInstanceOfSatisfying(RelayException.class,
                            e -> assertThat(e.code()).isEqualTo(RelayException.Code.NOT_FOUND)));
        });
    }

    /** 제한 시간은 세 파일(RelayService, application.yml, proxy.conf)에 흩어져 있어도 서로 맞물려야 한다. 까닭은 docs/design.md 6절에 있다. */
    @Test
    void theTimeLimitsFitTogether() throws Exception {
        Duration frozenIsCutOff = dbLimit("idle_in_transaction_session_timeout");
        Duration lockWait = dbLimit("lock_timeout");
        HikariDataSource pool = dataSource.unwrap(HikariDataSource.class);
        Duration connectionWait = Duration.ofMillis(pool.getConnectionTimeout());
        Duration dbIsDead = Duration.ofSeconds(Long.parseLong(pool.getDataSourceProperties().getProperty("socketTimeout")));
        Duration longestTransaction = dbLimit("transaction_timeout");
        // 스위퍼의 간격은 테스트가 바꿔 쓰므로 파일에 적힌 대로 읽는다.
        Duration sweepInterval = written("src/main/resources/application.yml", "sweep-interval: (\\w+)");

        assertThat(frozenIsCutOff).isPositive().isLessThan(lockWait).isLessThan(RelayService.PATIENCE);
        assertThat(longestTransaction).isGreaterThan(lockWait).isLessThan(dbIsDead);
        // 약속 P6의 5초. 트랜잭션 하나가 가장 오래 쥔 잠금이 풀리고, 그것을 기다리다 포기했던 스위퍼가 다시 온다.
        assertThat(longestTransaction.plus(RelayService.SWEEPER_PATIENCE).plus(sweepInterval)).isLessThan(Duration.ofSeconds(5));
        assertThat(Duration.ofMillis(pool.getValidationTimeout())).isLessThan(connectionWait);
        // 연결은 많으면 세 번 빌린다. 나가기는 어느 공연인지 찾을 때, 고칠 때, 답에 적을 것을 읽을 때다.
        assertThat(RelayService.PATIENCE.plus(lockWait).plus(connectionWait.multipliedBy(3)))
                .isLessThan(written("proxy.conf", "proxy_read_timeout (\\w+);"));
        assertThat(RelayService.JOIN_PATIENCE).isEqualTo(RelayService.PATIENCE.plus(lockWait));

        Duration noticeInterval = written("src/main/resources/application.yml", "notice-interval: (\\w+)");
        // 마감을 미루는 일은 공연을 잠그지 않는다. 집을 때 마감이 이만큼은 남아 있었으므로, 연결을 기다려 미루는 것까지 마감 전에 끝난다.
        Duration min = written("src/main/resources/application.yml", "min: (\\w+)");
        assertThat(min.dividedBy(2)).isGreaterThan(connectionWait.plus(longestTransaction));
        // 보내고 적기 전에 죽은 서버의 알림은 이만큼 뒤에 다시 간다. 그만큼 늦은 것으로는 마감을 미루지 않아야(OfferWindow.whenTold) 번호가 같다.
        assertThat(min.dividedBy(4)).isGreaterThan(NoticeStore.LEASE.plus(noticeInterval).plus(connectionWait));
        // 보내는 동안에는 아무도 다시 집지 않는다. 주소를 찾는 것과, 답을 적으려고 연결을 기다리는 것까지 넣어도 그렇다.
        Duration longestSend = Carrier.CONNECTS_WITHIN.plus(Carrier.PATIENCE);
        assertThat(NoticeStore.LEASE).isGreaterThan(longestSend.plus(connectionWait.multipliedBy(2)));
        // DB 연결을 기다리지만 않으면, 집었던 서버가 양보하는 동안 다른 서버가 한 번은 찾으러 온다.
        assertThat(NoticeStore.YIELDS).isGreaterThan(noticeInterval);
        // 약속 P8의 10초. 알림을 집자마자 서버가 죽었다. 다른 서버가 다시 집어 보낸다.
        assertThat(NoticeStore.LEASE.plus(noticeInterval).plus(connectionWait).plus(longestSend))
                .isLessThan(Duration.ofSeconds(10));
        // docker는 끄라고 한 뒤 10초를 기다렸다가 죽인다. 그 안에 보내던 알림의 답을 적고, 하던 요청을 마저 한다.
        assertThat(NoticeSender.FAREWELL.plus(RelayService.PATIENCE).plus(lockWait).plus(connectionWait.multipliedBy(3)))
                .isLessThan(Duration.ofSeconds(10));
    }

    /** 공연이 막혀 있는 동안 온 요청은 문과 잠금을 차례로 기다린다. nginx가 기다리는 6초를 넘기면 멀쩡한 서버가 통째로 빠진다. */
    @Test
    void requestsToAStuckShowAreRefusedBeforeTheProxyGivesUp() {
        Assignment ticket = snapshot().assignments().getFirst();
        try (ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor()) {
            inOneTransaction(() -> {
                lock.exclusive(showId);
                Instant sent = Instant.now();
                // 문은 한 번에 하나만 들인다. 문 앞에서 오래 참으면 뒤에 선 요청일수록 늦게 거절된다.
                List<Future<Assignment>> stuck = Stream.generate(() ->
                        requests.submit(() -> relay.cancel(ticket.id(), ticket.userId()))).limit(5).toList();

                assertThat(stuck).allSatisfy(cancel -> assertThatThrownBy(() -> cancel.get(6, TimeUnit.SECONDS))
                        .cause().isInstanceOf(PessimisticLockingFailureException.class));
                assertThat(Duration.between(sent, Instant.now())).isLessThan(Duration.ofSeconds(6));
            });
        }
    }

    /** 앉을 묶음이 비어 있을 때의 등록은 문과 잠금을 두 번 지난다. 두 번 다 끝까지 기다리면 nginx가 기다리는 6초를 넘긴다. */
    @Test
    void aJoinThatWaitsTwiceWaitsNoLongerThanOneThatWaitsOnce() {
        // 처음에 3초를 썼으면 남은 1초의 반까지만 더 기다리고, 4초를 썼으면 더 기다리지 않는다. 문이 막혔을 때도 잠금이 막혔을 때도 그렇다.
        List<CompletableFuture<Duration>> refused = Stream.of(3, 4).map(Duration::ofSeconds)
                .flatMap(firstWait -> Stream.of(refusedAfter(firstWait, false), refusedAfter(firstWait, true))).toList();

        assertThat(refused).allSatisfy(waited -> assertThat(waited.join()).isLessThan(Duration.ofSeconds(5)));
    }

    /**
     * 빈 좌석이 있는 공연에 등록하고, 거절당할 때까지 걸린 시간을 돌려준다. 공유 잠금을 얻는 데 {@code firstWait}가 걸리고, 그것을 놓자마자
     * 다른 서버가 배타 잠금을 가져가서 놓지 않는다. {@code gateIsBusy}면 그 틈에 문도 같은 서버의 취소가 차지한다.
     */
    private CompletableFuture<Duration> refusedAfter(Duration firstWait, boolean gateIsBusy) {
        long show = shows.createSoldOut("빈 좌석이 있는 공연", Instant.now().plus(Duration.ofHours(1)), 1, 1);
        Assignment ticket = JdbcSnapshots.read(jdbc, show).assignments().getFirst();
        relay.cancel(ticket.id(), ticket.userId());
        CompletableFuture<Duration> refused = new CompletableFuture<Duration>().orTimeout(PATIENCE.toSeconds(), TimeUnit.SECONDS);
        RelayService server = new RelayService(store, shows, new ShowLock(jdbc) {
            @Override
            public void shared(long showId) {
                LockSupport.parkNanos(firstWait.toNanos());
                super.shared(showId);
                Thread.startVirtualThread(() -> inOneTransaction(() -> {
                    lock.exclusive(showId);
                    refused.join();
                }));
                awaitSomeoneWaitingForTheLock(showId);
            }
        }, properties, transactionManager);
        Instant sent = Instant.now();
        Thread.startVirtualThread(() -> {
            try {
                assertThatThrownBy(() -> server.join(show, "kim", 1, "kim-1"))
                        .isInstanceOf(PessimisticLockingFailureException.class);
                refused.complete(Duration.between(sent, Instant.now()));
            } catch (AssertionError e) {
                refused.completeExceptionally(e);
            }
        });
        if (gateIsBusy) {
            CompletableFuture.delayedExecutor(firstWait.toMillis() - 1_000, TimeUnit.MILLISECONDS, Thread::startVirtualThread)
                    .execute(() -> server.cancel(ticket.id(), ticket.userId()));
        }
        return refused;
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
        tell(store.findOpenOffer(stuck.id()).orElseThrow());
        tell(store.findOpenOffer(fine.id()).orElseThrow());

        inOneTransaction(() -> {
            lock.exclusive(showId);
            await().atMost(PATIENCE).until(() -> statusOf(fine) == WaitingStatus.LAPSED);
            assertThat(statusOf(stuck)).isEqualTo(WaitingStatus.OFFERED);
        });

        assertThat(store.findWaiting(fine.id()).orElseThrow().endedAt()).isBefore(deadline.plusMillis(900));
        await().atMost(PATIENCE).until(() -> statusOf(stuck) == WaitingStatus.LAPSED);
    }

    @Test
    void aShowWithManyOverdueOffersDoesNotKeepTheOthersWaiting() {
        long crowded = shows.createSoldOut("한꺼번에 밀린 공연", Instant.now().plus(Duration.ofHours(1)), 1, 150);
        // 두 공연의 모든 제안이 방금 마감됐다. 먼저 마감된 쪽이 밀린 공연이다.
        inOneTransaction(() -> {
            offerEverySeatUntil(crowded, "2 seconds");
            offerEverySeatUntil(showId, "1 second");
        });
        await().atMost(PATIENCE).until(() -> Stream.of(crowded, showId).allMatch(id -> jdbc.sql(
                "SELECT NOT EXISTS (SELECT 1 FROM assignments WHERE show_id = :id AND status = 'OFFERED')")
                .param("id", id).query(Boolean.class).single()));

        assertThat(lastExpired(showId)).isBefore(lastExpired(crowded));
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
    void soIsAServerThatKeepsStallingForLessThanThatEachTime() throws Exception {
        try (Connection stalling = dataSource.getConnection(); Statement statement = stalling.createStatement()) {
            stalling.setAutoCommit(false);
            statement.execute("SELECT pg_advisory_xact_lock(" + showId + ")");

            assertThatThrownBy(() -> {
                for (int second = 0; second < 10; second++) {
                    Thread.sleep(1_000);
                    statement.execute("SELECT 1");
                }
            }).isInstanceOf(SQLException.class);
        }
        assertThat(join(showId, "kim").status()).isEqualTo(WaitingStatus.WAITING);
    }

    @Test
    void waitingTooLongForTheLockIsAPessimisticLockingFailure() {
        inOneTransaction(() -> {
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
        inOneTransaction(() -> {
            lock.shared(showId);
            store.joinLine(showId, "kim", 1, "kim-1", Instant.now());
            assertThatThrownBy(() -> CompletableFuture.supplyAsync(() -> impatient.join(showId, "kim", 1, "kim-2")).get())
                    .cause().isInstanceOf(PessimisticLockingFailureException.class);
        });
    }

    /** 공연 잠금을 잊은 코드가 옛 상태를 읽고 그 위에 쓰려 한다. UPDATE마다 달린 조건이 남의 결과를 덮어쓰지 않고 실패하게 한다. */
    @Test
    void writingOnTopOfAStaleReadFailsInsteadOfOverwriting() {
        Assignment ticket = snapshot().assignments().getFirst();
        Waiting waiting = join(showId, "kim");
        cancelFirstBuyer(0);
        Assignment offer = store.findOpenOffer(waiting.id()).orElseThrow();
        Waiting pair = relay.join(showId, "lee", 2, "lee-1");
        SeatBlock otherSeat = new SeatBlock(snapshot().seats().getLast().position(), 1);
        Instant later = Instant.now().plusSeconds(60);

        assertRefused(now -> store.release(ticket, AssignmentStatus.CANCELLED, now));
        assertRefused(now -> store.leaveLine(waiting.id(), waiting.status(), WaitingStatus.LEFT, now));

        relay.decline(offer.id(), "kim");
        assertRefused(now -> store.confirm(offer, now));
        assertRefused(now -> store.release(offer, AssignmentStatus.EXPIRED, now));
        assertRefused(now -> store.extend(offer, later));
        assertRefused(now -> store.returnToLine(waiting.id()));
        assertRefused(now -> store.offer(waiting, otherSeat, now, later));
        // kim이 거절한 좌석은 비었지만 그 옆자리에는 주인이 있다.
        assertRefused(now -> store.offer(pair, new SeatBlock(offer.seats().first(), 2), now, later));

        relay.leave(waiting.id(), "kim");
        assertRefused(now -> store.offer(waiting, offer.seats(), now, later));
        assertPromisesKept();
    }

    private void assertRefused(Consumer<Instant> write) {
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager)
                .executeWithoutResult(transaction -> write.accept(Instant.now())))
                .isInstanceOfAny(IllegalStateException.class, EmptyResultDataAccessException.class);
    }

    /** 현황은 여러 문장으로 읽는다. 그 사이에 배정이 일어나도, 줄에도 좌석에도 없는 사람이 보이면 안 된다. */
    @Test
    void theBoardShowsOneMomentEvenIfASeatMovesWhileItIsBeingRead() {
        join(showId, "kim");
        CompletableFuture<Board> reading = inOneTransaction(() -> {
            // 좌석까지 읽고 줄을 읽기 전에 멈추게 한다.
            jdbc.sql("LOCK TABLE waitings IN ACCESS EXCLUSIVE MODE").update();
            CompletableFuture<Board> started = CompletableFuture.supplyAsync(() -> boards.board(showId).orElseThrow());
            await().atMost(PATIENCE).until(() -> jdbc.sql("""
                            SELECT count(*) FROM pg_stat_activity
                            WHERE wait_event_type = 'Lock' AND query LIKE '%FROM waitings%ORDER BY id LIMIT%'
                            """).query(Integer.class).single() > 0);
            cancelFirstBuyer(0);
            return started;
        });

        Board board = reading.orTimeout(PATIENCE.toSeconds(), TimeUnit.SECONDS).join();

        assertThat(board.seats()).allSatisfy(seat -> assertThat(seat.state()).isEqualTo(SeatState.TAKEN));
        assertThat(board.line()).extracting(Person::userId).containsExactly("kim");
    }

    @Test
    void aShowLockOutsideATransactionIsRefused() {
        assertThatIllegalStateException().isThrownBy(() -> lock.exclusive(showId));
    }

    /** 모든 좌석이 취소돼 한 사람씩 제안받았고, {@code ago} 전에 마감이 지났다. 뒤에 기다리는 사람은 없다. */
    private void offerEverySeatUntil(long showId, String ago) {
        jdbc.sql("UPDATE assignments SET status = 'CANCELLED', ended_at = now() WHERE show_id = :id")
                .param("id", showId).update();
        jdbc.sql("""
                        INSERT INTO waitings (show_id, user_id, party_size, status, offers, joined_at)
                        SELECT show_id, 'late-' || label, 1, 'OFFERED', 1, now() - interval '1 minute'
                        FROM seats WHERE show_id = :id
                        """).param("id", showId).update();
        jdbc.sql("""
                        INSERT INTO assignments (show_id, first_position, seat_count, waiting_id, user_id, status, offered_at,
                                                 expires_at, notified_at)
                        SELECT s.show_id, s.position, 1, w.id, w.user_id, 'OFFERED', w.joined_at,
                               now() - :ago::interval, w.joined_at
                        FROM seats s JOIN waitings w ON w.show_id = s.show_id AND w.user_id = 'late-' || s.label
                        WHERE s.show_id = :id
                        """).param("id", showId).param("ago", ago).update();
    }

    /** 통신사가 받아 두었다. 진짜 알림도 곧 나가지만, 이 컴퓨터가 바쁘면 1초 안에 못 갈 수도 있다. 그러면 답하지 않은 사람이 줄에 남는다. */
    private void tell(Assignment offer) {
        jdbc.sql("UPDATE assignments SET notified_at = offered_at WHERE id = :id").param("id", offer.id()).update();
    }

    private Instant lastExpired(long showId) {
        return JdbcSnapshots.read(jdbc, showId).assignments().stream()
                .filter(assignment -> assignment.status() == AssignmentStatus.EXPIRED).map(Assignment::endedAt)
                .max(Comparator.naturalOrder()).orElseThrow();
    }

    private void inOneTransaction(Runnable work) {
        inOneTransaction(() -> {
            work.run();
            return null;
        });
    }

    /** 공연 잠금을 오래 쥐고 있어도 DB가 멈춘 서버로 보고 끊지 않게 제한 시간을 끈다. */
    private <T> T inOneTransaction(Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(transaction -> {
            jdbc.sql("SET LOCAL idle_in_transaction_session_timeout = 0").update();
            jdbc.sql("SET LOCAL transaction_timeout = 0").update();
            return work.get();
        });
    }

    private Waiting join(long showId, String userId) {
        return relay.join(showId, userId, 1, UUID.randomUUID().toString());
    }

    private Assignment cancelFirstBuyer(int seat) {
        Assignment ticket = snapshot().assignments().get(seat);
        return relay.cancel(ticket.id(), ticket.userId());
    }

    private WaitingStatus statusOf(Waiting waiting) {
        // 바깥 트랜잭션의 연결이 아니라 새 연결로 읽는다.
        return CompletableFuture.supplyAsync(() -> store.findWaiting(waiting.id()).orElseThrow().status()).join();
    }

    /** DB가 실제로 쓰고 있는 제한 시간. */
    private Duration dbLimit(String name) {
        return Duration.ofMillis(jdbc.sql("SELECT setting::bigint FROM pg_settings WHERE name = :name")
                .param("name", name).query(Long.class).single());
    }

    private static Duration written(String file, String setting) throws IOException {
        Matcher written = Pattern.compile(setting).matcher(Files.readString(Path.of(file)));
        assertThat(written.find()).as(setting).isTrue();
        return DurationStyle.SIMPLE.parse(written.group(1));
    }

    private Instant dbTime() {
        return shows.findWithDbTime(showId).orElseThrow().now();
    }

    private void awaitSomeoneWaitingForTheLock() {
        awaitSomeoneWaitingForTheLock(showId);
    }

    private void awaitSomeoneWaitingForTheLock(long showId) {
        await().atMost(PATIENCE).until(() -> jdbc.sql("""
                        SELECT count(*) FROM pg_locks
                        WHERE locktype = 'advisory' AND NOT granted AND ((classid::bigint << 32) | objid::bigint) = :showId
                        """).param("showId", showId).query(Integer.class).single() > 0);
    }

    /** 스위퍼가 돌고 있으므로 한 순간의 모습으로 읽는다. 테이블마다 따로 읽으면 만료가 반만 보일 수 있다. */
    private RelaySnapshot snapshot() {
        TransactionTemplate oneMoment = new TransactionTemplate(transactionManager);
        oneMoment.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return oneMoment.execute(transaction -> JdbcSnapshots.read(jdbc, showId));
    }

    private void assertPromisesKept() {
        assertThat(RelayPromises.broken(snapshot(), Duration.ofSeconds(1), 2)).isEmpty();
    }
}
