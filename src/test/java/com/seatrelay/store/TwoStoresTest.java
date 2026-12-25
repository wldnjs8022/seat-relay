package com.seatrelay.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.TestcontainersConfiguration;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.InMemoryRelayStore;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayEngine;
import com.seatrelay.relay.RelayException;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.relay.RelayStore;
import com.seatrelay.relay.Show;
import com.seatrelay.relay.Waiting;
import com.seatrelay.relay.Windows;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 같은 규칙을 메모리 저장소와 PostgreSQL 저장소 위에서 나란히 돌려 결과를 견준다. 무작위로 고른 같은 일을 같은 시각에 시키고, 한
 * 걸음마다 답이 같은지, 모든 행이 같은지, 약속을 지켰는지({@code RelayPromises.broken}) 본다. 모두 혼자 온 판도 있고, 둘, 셋, 넷까지 섞인 판도 있다.
 *
 * <p>시뮬레이션이 메모리 저장소로 낸 결론을 서버에 써도 되는 까닭이 이 테스트다.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TwoStoresTest {

    private static final int ROWS = 2;
    private static final int PEOPLE = 12;
    private static final int STEPS = 250;
    /** 처음 표는 DB의 진짜 시각에 팔린 것으로 적힌다. 가상 시각은 그보다 뒤여야 앞뒤가 맞는다. */
    private static final Instant START = Instant.parse("2100-01-01T10:00:00Z");
    private static final OfferWindow WINDOW = Windows.sharing(Duration.ofMinutes(1), Duration.ofMinutes(5), 4);

    @Autowired
    JdbcClient jdbc;
    @Autowired
    ShowStore shows;
    @Autowired
    JdbcRelayStore postgres;
    @Autowired
    PlatformTransactionManager transactionManager;

    /**
     * 일행의 크기와 한 줄의 좌석 수를 고루 골랐다. 그 공연장에 앉을 수 있는 가장 큰 일행이 한 번도 제안받지 못한 판은 보여 주는 것이 적어
     * 넣지 않았다.
     */
    @ParameterizedTest
    @ValueSource(longs = {1, 3, 4, 5, 7, 8, 11, 13, 18, 38, 39, 46})
    @Execution(ExecutionMode.CONCURRENT)
    void bothStoresGiveTheSameAnswersToTheSameRequests(long seed) {
        // 한 트랜잭션에서 돌리고 되돌린다. 여기서 보는 것은 규칙과 SQL이지 커밋이나 잠금이 아니다.
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            // 250걸음을 한 트랜잭션에서 돈다. 요청 하나에 맞춘 4초 제한은 느린 기계에서 넘을 수 있다.
            jdbc.sql("SET LOCAL transaction_timeout = 0").update();
            compare(seed);
            transaction.setRollbackOnly();
        });
    }

    private void compare(long seed) {
        Random random = new Random(seed);
        int largestParty = 1 + (int) (seed % 4);
        // 넷이 온 일행이 앉을 수 없는 공연장도 섞는다.
        int seatsPerRow = 3 + (int) (seed / 4 % 2);
        List<Integer> bookings = Stream.generate(() -> 1 + random.nextInt(largestParty)).limit(3).toList();
        Side db = new Side(postgres,
                read(shows.createSoldOut("seed " + seed, START.plus(Duration.ofHours(3)), ROWS, seatsPerRow, bookings)));
        int sold = db.last.assignments().size();
        int[] extended = {0};
        InMemoryRelayStore memoryStore = new InMemoryRelayStore(
                db.last.show(), db.last.assignments().stream().map(Assignment::seats).toList(), START) {
            @Override
            public Assignment extend(Assignment offer, Instant expiresAt) {
                extended[0]++;
                return super.extend(offer, expiresAt);
            }
        };
        Side memory = new Side(memoryStore, memoryStore.snapshot());

        Instant now = START;
        for (int step = 0; step < STEPS; step++) {
            Instant later = now.plusSeconds(random.nextInt(90)).plusNanos(1_000L * random.nextInt(1_000_000));
            Optional<Instant> passed = memoryStore.nextDeadline().filter(later::isAfter);
            Function<Side, Object> request;
            if (passed.isPresent() && random.nextInt(4) > 0) {
                // 그사이에 마감이 있으면 대개는 스위퍼가 먼저 온다. 가끔은 서버가 모두 멈췄다고 볼 만큼 늦게 온다. 걸음마다 시각이 달라야
                // 검사기가 따로 일어난 일로 본다.
                now = max(now.plusNanos(1_000), passed.get().plusMillis(random.nextInt(13_000)));
                Instant sweptAt = now;
                int limit = 1 + random.nextInt(3);
                request = side -> side.engine.expireOverdue(side.show(), sweptAt, limit);
            } else {
                now = later;
                request = randomRequest(random, largestParty, memory.last, now);
            }
            Object expected = memory.answer(request);
            Object actual = db.answer(request);
            assertThat(actual).as("seed %d step %d", seed, step).isEqualTo(expected);

            memory.last = memoryStore.snapshot();
            db.last = read(db.last.show().id());
            tellSome(random, memoryStore, memory, db, now);
            assertThat(plain(db.last)).as("seed %d step %d", seed, step).isEqualTo(plain(memory.last));
            assertThat(RelayPromises.broken(db.last, WINDOW.min(), 2)).as("seed %d step %d", seed, step).isEmpty();
        }
        assertThat(memory.last.assignments()).as("the run was too quiet to prove anything").hasSizeGreaterThan(sold + 20);
        assertThat(memory.last.assignments().stream().skip(sold).mapToInt(offer -> offer.seats().count()).max().orElseThrow())
                .as("the largest party that got an offer").isEqualTo(Math.min(largestParty, seatsPerRow));
        assertThat(extended[0]).as("nothing was found late enough to get its time back").isPositive();
    }

    /**
     * 아직 알리지 못한 제안의 셋 가운데 하나에 알렸다고 적는다. 그래서 곧바로 알린 제안도, 마감이 다 돼서야 알린 제안도, 끝내 알리지 못한 제안도 나온다.
     * 서버에서는 NoticeStore가 DB의 시계로 적지만 여기서는 가상 시각으로 적는다.
     */
    private void tellSome(Random random, InMemoryRelayStore memoryStore, Side memory, Side db, Instant now) {
        for (int i = 0; i < memory.last.assignments().size(); i++) {
            Assignment offer = memory.last.assignments().get(i);
            if (offer.status() == AssignmentStatus.OFFERED && offer.notifiedAt() == null && random.nextInt(3) == 0) {
                memoryStore.markTold(offer, now);
                jdbc.sql("UPDATE assignments SET notified_at = :now WHERE id = :id")
                        .param("now", JdbcRelayStore.utc(now)).param("id", db.last.assignments().get(i).id()).update();
            }
        }
        memory.last = memoryStore.snapshot();
        db.last = read(db.last.show().id());
    }

    private static Instant max(Instant one, Instant other) {
        return one.isAfter(other) ? one : other;
    }

    /** 있는 배정과 대기 가운데 아무것이나 골라 아무 일이나 시킨다. 끝난 것이나 남의 것도 고른다. 번호는 순서로 가리킨다. */
    private static Function<Side, Object> randomRequest(Random random, int largestParty, RelaySnapshot current, Instant now) {
        String user = "user-" + random.nextInt(PEOPLE);
        // 작은 일행이 더 많다. 큰 일행만 줄에 남으면 앉을 수 있는 사람이 없어 아무 일도 생기지 않는다.
        int partySize = 1 + Math.min(random.nextInt(largestParty), random.nextInt(largestParty));
        // 가끔은 전에 쓴 번호다. 다시 온 요청이라는 뜻이다.
        String requestId = "request-" + random.nextInt(20);
        int assignment = random.nextInt(current.assignments().size());
        // 최근 것일수록 자주 고른다. 옛것만 고르면 이미 끝난 것에 부딪히기만 한다.
        int recent = Math.max(assignment, random.nextInt(current.assignments().size()));
        boolean stranger = random.nextInt(20) == 0;
        return switch (random.nextInt(10)) {
            case 0, 1, 2 -> side -> {
                Waiting joined = side.engine.joinIfNothingFits(side.show(), user, partySize, requestId, now)
                        .orElseGet(() -> side.engine.join(side.show(), user, partySize, requestId, now));
                long before = side.last.waitings().stream().filter(waiting -> waiting.id() < joined.id()).count();
                return before + 1 + "번째 대기, " + joined.partySize() + "명, " + joined.status();
            };
            case 3 -> side -> {
                List<Waiting> all = side.last.waitings();
                if (all.isEmpty()) {
                    return "nobody to leave";
                }
                Waiting waiting = all.get(assignment % all.size());
                return side.engine.leave(side.show(), waiting.id(), stranger ? "stranger" : waiting.userId(), now).status();
            };
            case 4, 5 -> side -> side.on(assignment, stranger, (id, owner) ->
                    side.engine.cancel(side.show(), id, owner, now));
            case 6, 7 -> side -> side.on(recent, stranger, (id, owner) ->
                    side.engine.accept(side.show(), id, owner, now));
            case 8 -> side -> side.on(recent, stranger, (id, owner) ->
                    side.engine.decline(side.show(), id, owner, now));
            default -> side -> side.engine.expireOverdue(side.show(), now, 1 + assignment % 3);
        };
    }

    private RelaySnapshot read(long showId) {
        return JdbcSnapshots.read(jdbc, showId);
    }

    /** 번호와 처음 예매한 사람의 이름은 저장소마다 다르므로 순서로 바꾼다. 나머지는 시각까지 모두 같아야 한다. */
    private static List<Object> plain(RelaySnapshot snapshot) {
        List<Long> waitings = snapshot.waitings().stream().map(Waiting::id).toList();
        return List.of(
                snapshot.seats(),
                snapshot.waitings().stream().map(w -> w.userId() + " " + w.partySize() + " " + w.status() + " "
                        + w.offers() + " " + w.joinedAt() + " " + w.endedAt()).toList(),
                snapshot.assignments().stream().map(a -> a.seats() + " " + a.status() + " "
                        + (a.waitingId() == null
                                ? "first buyer"
                                : waitings.indexOf(a.waitingId()) + " " + a.userId() + " " + a.offeredAt() + " "
                                        + a.expiresAt() + " " + a.notifiedAt() + " " + a.confirmedAt())
                        + " " + a.endedAt()).toList());
    }

    private interface AssignmentRequest {
        Assignment send(long assignmentId, String userId);
    }

    private static final class Side {

        private final RelayEngine engine;
        private RelaySnapshot last;

        private Side(RelayStore store, RelaySnapshot start) {
            this.engine = new RelayEngine(store, WINDOW, 2);
            this.last = start;
        }

        private Show show() {
            return last.show();
        }

        private Object on(int index, boolean stranger, AssignmentRequest request) {
            Assignment assignment = last.assignments().get(index);
            return request.send(assignment.id(), stranger ? "stranger" : assignment.userId()).status();
        }

        private Object answer(Function<Side, Object> request) {
            try {
                return request.apply(this);
            } catch (RelayException e) {
                return e.code();
            }
        }
    }
}
