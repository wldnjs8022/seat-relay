package com.seatrelay.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.TestcontainersConfiguration;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.InMemoryRelayStore;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayEngine;
import com.seatrelay.relay.RelayException;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.relay.RelaySnapshot.Seat;
import com.seatrelay.relay.RelayStore;
import com.seatrelay.relay.Show;
import com.seatrelay.relay.Waiting;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.function.Function;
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
 * 걸음마다 답이 같은지, 끝에 모든 행이 같은지, 약속 P1~P5가 맞는지 본다.
 *
 * <p>시뮬레이션이 메모리 저장소로 낸 결론을 서버에 써도 되는 까닭이 이 테스트다.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TwoStoresTest {

    private static final int SEATS = 5;
    private static final int PEOPLE = 9;
    private static final int STEPS = 250;
    /** 처음 표는 DB의 진짜 시각에 팔린 것으로 적힌다. 가상 시각은 그보다 뒤여야 앞뒤가 맞는다. */
    private static final Instant START = Instant.parse("2100-01-01T10:00:00Z");
    private static final OfferWindow WINDOW = new OfferWindow(Duration.ofMinutes(1), Duration.ofMinutes(5), 4);

    @Autowired
    JdbcClient jdbc;
    @Autowired
    ShowStore shows;
    @Autowired
    JdbcRelayStore postgres;
    @Autowired
    PlatformTransactionManager transactionManager;

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12})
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
        Instant close = START.plus(Duration.ofHours(3));
        Side db = new Side(postgres, read(shows.createSoldOut("seed " + seed, close, 1, SEATS)));
        int[] extended = {0};
        InMemoryRelayStore memoryStore = new InMemoryRelayStore(new Show(1, "seed " + seed, close), SEATS, START) {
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
                // 그사이에 마감이 있으면 대개는 스위퍼가 먼저 온다. 가끔은 서버가 모두 멈췄다고 볼 만큼 늦게 온다.
                now = max(now, passed.get().plusMillis(random.nextInt(13_000)));
                Instant sweptAt = now;
                int limit = 1 + random.nextInt(3);
                request = side -> side.engine.expireOverdue(side.show(), sweptAt, limit);
            } else {
                now = later;
                request = randomRequest(random, memory.last, now);
            }
            Object expected = memory.answer(request);
            Object actual = db.answer(request);
            assertThat(actual).as("seed %d step %d", seed, step).isEqualTo(expected);

            memory.last = memoryStore.snapshot();
            db.last = read(db.last.show().id());
            assertThat(plain(db.last)).as("seed %d step %d", seed, step).isEqualTo(plain(memory.last));
            assertThat(RelayPromises.broken(db.last, WINDOW.min())).as("seed %d step %d", seed, step).isEmpty();
        }
        assertThat(memory.last.assignments()).as("the run was too quiet to prove anything").hasSizeGreaterThan(SEATS + 20);
        assertThat(extended[0]).as("nothing was found late enough to get its time back").isPositive();
    }

    private static Instant max(Instant one, Instant other) {
        return one.isAfter(other) ? one : other;
    }

    /** 있는 배정과 대기 가운데 아무것이나 골라 아무 일이나 시킨다. 끝난 것이나 남의 것도 고른다. 번호는 순서로 가리킨다. */
    private static Function<Side, Object> randomRequest(Random random, RelaySnapshot current, Instant now) {
        String user = "user-" + random.nextInt(PEOPLE);
        // 가끔은 전에 쓴 번호다. 다시 온 요청이라는 뜻이다.
        String requestId = "request-" + random.nextInt(20);
        int assignment = random.nextInt(current.assignments().size());
        // 최근 것일수록 자주 고른다. 옛것만 고르면 이미 끝난 것에 부딪히기만 한다.
        int recent = Math.max(assignment, random.nextInt(current.assignments().size()));
        boolean stranger = random.nextInt(20) == 0;
        return switch (random.nextInt(10)) {
            case 0, 1, 2 -> side -> {
                Waiting joined = side.engine.joinIfFull(side.show(), user, requestId, now)
                        .orElseGet(() -> side.engine.join(side.show(), user, requestId, now));
                long before = side.last.waitings().stream().filter(waiting -> waiting.id() < joined.id()).count();
                return before + 1 + "번째 대기 " + joined.status();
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
        List<Long> seats = snapshot.seats().stream().map(Seat::id).toList();
        List<Long> waitings = snapshot.waitings().stream().map(Waiting::id).toList();
        return List.of(
                snapshot.seats().stream().map(seat -> "" + seat.emptySince()).toList(),
                snapshot.waitings().stream().map(w -> w.userId() + " " + w.status() + " " + w.offers() + " "
                        + w.joinedAt() + " " + w.endedAt()).toList(),
                snapshot.assignments().stream().map(a -> seats.indexOf(a.seatId()) + " " + a.status() + " "
                        + (a.waitingId() == null
                                ? "first buyer"
                                : waitings.indexOf(a.waitingId()) + " " + a.userId() + " " + a.offeredAt() + " "
                                        + a.expiresAt() + " " + a.confirmedAt())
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
