package com.seatrelay.relay;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * 검사기({@link RelayPromises})가 정말로 어긴 것을 잡는지 확인한다. 늘 "이상 없음"이라고만 하는 검사기로는 아무것도 증명할 수 없다.
 *
 * <p>앞의 테스트들은 저장소나 요청을 일부러 망가뜨리고 규칙을 돌린다. 뒤의 테스트들은 맞는 기록의 행 하나를 손으로 고친다.
 */
class RelayPromisesTest {

    private static final Instant START = Instant.parse("2026-12-23T10:00:00Z");
    private static final Duration MIN = Duration.ofMinutes(1);
    private static final OfferWindow WINDOW = new OfferWindow(MIN, Duration.ofMinutes(5), 1);
    private static final Show SHOW = new Show(1, "겨울 공연", START.plus(Duration.ofHours(10)));

    @Test
    void aNormalHistoryIsClean() {
        assertThat(RelayPromises.broken(play(sound()), MIN)).isEmpty();
    }

    @Test
    void aStoreThatSkipsTheHeadOfTheLineBreaksP4() {
        InMemoryRelayStore store = new InMemoryRelayStore(SHOW, 3, START) {
            @Override
            public Optional<Match> nextMatch(long showId) {
                // SKIP LOCKED처럼 맨 앞 사람을 건너뛰고 다음 사람을 고른다.
                Optional<Match> match = super.nextMatch(showId);
                return match.flatMap(found -> findWaiting(found.waiting().id() + 1)
                        .filter(next -> next.status() == WaitingStatus.WAITING)
                        .map(next -> new Match(found.seatId(), next))).or(() -> match);
            }
        };

        assertThat(RelayPromises.broken(play(store), MIN)).anyMatch(line -> line.startsWith("P4"));
    }

    @Test
    void aStoreThatForgetsAnEmptySeatBreaksP5() {
        InMemoryRelayStore store = new InMemoryRelayStore(SHOW, 3, START) {
            @Override
            public Optional<Match> nextMatch(long showId) {
                return super.nextMatch(showId).filter(match -> match.seatId() != 2);
            }
        };

        assertThat(RelayPromises.broken(play(store), MIN)).anyMatch(line -> line.startsWith("P5"));
    }

    @Test
    void expiringTooEarlyBreaksP3() {
        assertBreaks("P3", changing(6, offer -> new Assignment(offer.id(), offer.showId(), offer.seatId(),
                offer.waitingId(), offer.userId(), offer.status(), offer.offeredAt(), offer.endedAt().plusMillis(1),
                null, offer.endedAt())));
    }

    @Test
    void acceptingAfterTheDeadlineBreaksP3() {
        assertBreaks("P3", changing(4, offer -> new Assignment(offer.id(), offer.showId(), offer.seatId(),
                offer.waitingId(), offer.userId(), offer.status(), offer.offeredAt(), offer.confirmedAt(),
                offer.confirmedAt(), offer.endedAt())));
    }

    @Test
    void twoLiveAssignmentsOnOneSeatBreakP1() {
        // 1번 좌석을 이미 가진 사람이 있는데 2번 좌석의 제안이 1번을 가리킨다.
        assertBreaks("P1", changing(5, offer -> new Assignment(offer.id(), offer.showId(), 1, offer.waitingId(),
                offer.userId(), offer.status(), offer.offeredAt(), offer.expiresAt(), offer.confirmedAt(),
                offer.endedAt())));
    }

    @Test
    void anOverlapThatIsAlreadyOverStillBreaksP1() {
        // 끝난 배정의 끝을 늦춰, 다음 사람이 받은 뒤에도 쥐고 있었던 것으로 만든다. 지금은 살아 있는 배정이 하나뿐이다.
        assertBreaks("P1", changing(1, first -> new Assignment(first.id(), first.showId(), first.seatId(), null,
                first.userId(), first.status(), null, null, first.confirmedAt(), first.endedAt().plusSeconds(1))));
    }

    @Test
    void anOfferThatEndedTwiceBreaksP2() {
        // 수락한 제안을 만료가 덮어썼다. 대기는 SEATED인데 배정은 EXPIRED다.
        assertBreaks("P2", changing(4, offer -> new Assignment(offer.id(), offer.showId(), offer.seatId(),
                offer.waitingId(), offer.userId(), AssignmentStatus.EXPIRED, offer.offeredAt(), offer.expiresAt(), null,
                offer.expiresAt())));
    }

    @Test
    void anOfferLeftOpenLongAfterItsDeadlineBreaksP6AndNothingElse() {
        // 아무도 만료하지 않는다. 좌석은 "제안 중"이라 빈 것이 아니므로 P1~P5로는 보이지 않는다.
        InMemoryRelayStore store = new InMemoryRelayStore(SHOW, 3, START);
        RelayEngine engine = new RelayEngine(store, WINDOW, 2);
        engine.join(SHOW, "a", "1", START);
        engine.join(SHOW, "b", "1", START.plusSeconds(1));
        engine.cancel(SHOW, 1, "buyer-1", START.plusSeconds(2));
        Instant deadline = store.findOpenOffer(1).orElseThrow().expiresAt();
        Duration patience = Duration.ofSeconds(1);

        assertThat(RelayPromises.broken(store.snapshot(), MIN)).isEmpty();
        assertThat(RelayPromises.late(store.snapshot(), deadline.plus(patience), patience)).isEmpty();
        assertThat(RelayPromises.late(store.snapshot(), deadline.plus(patience).plusMillis(1), patience))
                .singleElement().asString().startsWith("P6");

        engine.expireOverdue(SHOW, deadline.plusSeconds(5), 10);
        assertThat(RelayPromises.late(store.snapshot(), deadline.plusSeconds(6), patience)).hasSize(1);
    }

    @Test
    void anOfferThatGotNewTimeIsNotLateButIsReported() {
        // 스위퍼가 살아는 있는데 아주 가끔만 돈다. 마감이 미뤄져서 P6으로는 늦은 것이 보이지 않는다.
        InMemoryRelayStore store = new InMemoryRelayStore(SHOW, 3, START);
        RelayEngine engine = new RelayEngine(store, WINDOW, 2);
        engine.join(SHOW, "a", "1", START);
        engine.cancel(SHOW, 1, "buyer-1", START.plusSeconds(1));
        assertThat(RelayPromises.prolonged(store.snapshot(), WINDOW.max())).isEmpty();

        Instant found = store.findOpenOffer(1).orElseThrow().expiresAt().plusSeconds(60);
        engine.expireOverdue(SHOW, found, 10);

        assertThat(RelayPromises.late(store.snapshot(), found, Duration.ofSeconds(1))).isEmpty();
        assertThat(RelayPromises.prolonged(store.snapshot(), WINDOW.max())).hasSize(1);
    }

    private static InMemoryRelayStore sound() {
        return new InMemoryRelayStore(SHOW, 3, START);
    }

    /**
     * a, b, c, d가 줄을 서고 1번과 2번 좌석이 취소된다. a는 1번을 수락하고(4번 배정), b는 2번을 거절하고(5번), c는 답하지 않고
     * (6번), d가 받는다(7번).
     */
    private static RelaySnapshot play(InMemoryRelayStore store) {
        RelayEngine engine = new RelayEngine(store, WINDOW, 2);
        Instant now = START;
        for (String user : List.of("a", "b", "c", "d")) {
            now = now.plusSeconds(1);
            engine.join(SHOW, user, "1", now);
        }
        for (long seat = 1; seat <= 2; seat++) {
            now = now.plusSeconds(1);
            engine.cancel(SHOW, seat, "buyer-" + seat, now);
        }
        for (int minute = 0; minute < 12; minute++) {
            now = now.plus(Duration.ofMinutes(1));
            engine.expireOverdue(SHOW, now, 10);
            answer(engine, store, 1, now, true);
            answer(engine, store, 2, now, false);
        }
        return store.snapshot();
    }

    private static void answer(RelayEngine engine, InMemoryRelayStore store, long waitingId, Instant now, boolean accept) {
        store.findOpenOffer(waitingId).ifPresent(offer -> {
            if (accept) {
                engine.accept(SHOW, offer.id(), offer.userId(), now);
            } else {
                engine.decline(SHOW, offer.id(), offer.userId(), now);
            }
        });
    }

    private static RelaySnapshot changing(long assignmentId, UnaryOperator<Assignment> change) {
        RelaySnapshot sound = play(sound());
        return new RelaySnapshot(sound.show(), sound.seats(), sound.waitings(), sound.assignments().stream()
                .map(assignment -> assignment.id() == assignmentId ? change.apply(assignment) : assignment).toList());
    }

    private static void assertBreaks(String promise, RelaySnapshot snapshot) {
        assertThat(RelayPromises.broken(snapshot, MIN)).anyMatch(line -> line.startsWith(promise));
    }
}
