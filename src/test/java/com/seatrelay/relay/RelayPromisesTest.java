package com.seatrelay.relay;

import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.relay.RelaySnapshot.Seat;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * 검사기({@link RelayPromises})가 정말로 어긴 것을 잡는지 확인한다. 늘 "이상 없음"이라고만 하는 검사기로는 아무것도 증명할 수 없다.
 *
 * <p>저장소나 요청을 일부러 망가뜨리고 규칙을 돌리거나, 맞는 기록의 행 하나를 손으로 고친다.
 */
class RelayPromisesTest {

    private static final Instant START = Instant.parse("2026-12-23T10:00:00Z");
    private static final Duration MIN = Duration.ofMinutes(1);
    private static final OfferWindow WINDOW = new OfferWindow(MIN, Duration.ofMinutes(5), 1);
    private static final Show SHOW = new Show(1, "겨울 공연", START.plus(Duration.ofHours(10)), 4);

    @Test
    void aNormalHistoryIsClean() {
        assertThat(RelayPromises.broken(play(sound()), MIN)).isEmpty();
    }

    /** 거절하고 줄로 돌아온 사람, 마지막 제안까지 거절하고 나간 사람, 마감이 가까워 제안하지 않은 좌석은 약속을 어긴 것이 아니다. */
    @Test
    void decliningTwiceAndAnEmptySeatNearTheCloseAreClean() {
        InMemoryRelayStore store = sound();
        RelayEngine engine = new RelayEngine(store, WINDOW, 2);
        for (String user : List.of("a", "b", "c", "d")) {
            engine.join(SHOW, user, 1, "1", START.plusSeconds(1));
        }
        engine.cancel(SHOW, 1, "buyer-1", START.plusSeconds(2));
        answer(engine, store, 1, START.plusSeconds(3), false);
        engine.cancel(SHOW, 2, "buyer-2", START.plusSeconds(4));
        answer(engine, store, 1, START.plusSeconds(5), false);
        engine.cancel(SHOW, 3, "buyer-3", START.plusSeconds(6));
        answer(engine, store, 4, START.plusSeconds(7), false);
        long toB = store.findOpenOffer(2).orElseThrow().id();
        answer(engine, store, 2, START.plusSeconds(8), true);
        engine.cancel(SHOW, toB, "b", SHOW.offersCloseAt().minus(MIN).plusMillis(1));

        assertThat(store.findEmptySeats(SHOW.id())).containsOnlyKeys(1, 3);
        assertThat(store.findLive(SHOW.id(), "d")).get().extracting(Waiting::status).isEqualTo(WaitingStatus.WAITING);
        assertThat(RelayPromises.broken(store.snapshot(), MIN)).isEmpty();
        // 답할 시간의 최솟값이 1ms만 짧았어도 마지막 좌석은 d에게 제안해야 했다.
        assertThat(RelayPromises.broken(store.snapshot(), MIN.minusMillis(1))).singleElement().asString()
                .startsWith("P5 seat 1 ");
    }

    @Test
    void aStoreThatSkipsTheHeadOfTheLineBreaksP4() {
        InMemoryRelayStore store = new InMemoryRelayStore(SHOW, 3, START) {
            @Override
            public List<Candidate> findInLine(long showId, int maxParty, long after, int limit) {
                // SKIP LOCKED처럼, 뒤에 누가 더 있으면 맨 앞사람을 건너뛴다.
                List<Candidate> line = super.findInLine(showId, maxParty, after, limit + 1);
                return line.size() < 2 ? line : line.subList(1, line.size());
            }
        };

        RelaySnapshot skipped = play(store);
        assertBreaks("P4 offer 4 of seat 1 went to waiting 2 past waiting 1 ", skipped);
        // 좌석을 비운 때와 제안한 때를 따로 적어도 잡는다. 실험 1에서 견주는 방법들이 그렇게 적는다.
        assertBreaks("P4 offer 4 of seat 1 went to waiting 2 past waiting 1 ", changing(skipped, 4, offer ->
                new Assignment(offer.id(), offer.showId(), offer.seats(), offer.waitingId(), offer.userId(), offer.status(),
                        offer.offeredAt().plusMillis(1), offer.expiresAt(), offer.confirmedAt(), offer.endedAt())));
    }

    /** 두 자리가 한꺼번에 났다. 첫 제안은 맞게 갔고, 두 번째는 셋이 온 일행 뒤에 선 b를 지나 c에게 갔다. */
    @Test
    void passingSomeoneInTheMiddleOfTheLineBreaksP4() {
        InMemoryRelayStore store = rows();
        RelayEngine engine = new RelayEngine(store, WINDOW, 2);
        engine.join(SHOW, "three", 3, "1", START.plusSeconds(1));
        for (String user : List.of("a", "b", "c")) {
            engine.join(SHOW, user, 1, "1", START.plusSeconds(2));
        }
        engine.cancel(SHOW, 4, "buyer-11", START.plusSeconds(3));

        assertBreaks("P4 offer 6 of seat 12 went to waiting 4 past waiting 3 ", changing(store.snapshot(), 6, offer ->
                new Assignment(offer.id(), offer.showId(), offer.seats(), 4L, "c", offer.status(), offer.offeredAt(),
                        offer.expiresAt(), null, null)));
    }

    /** 거절한 좌석을 같은 사람에게 다시 준다. */
    @Test
    void aStoreThatForgetsWhatWasDeclinedBreaksP4() {
        InMemoryRelayStore store = new InMemoryRelayStore(SHOW, 3, START) {
            @Override
            public List<Candidate> findInLine(long showId, int maxParty, long after, int limit) {
                return super.findInLine(showId, maxParty, after, limit).stream()
                        .map(next -> new Candidate(next.waiting(), List.of())).toList();
            }
        };

        assertBreaks("P4 offer 6 of seat 2 went to waiting 2, who could not take it ", play(store));
    }

    @Test
    void aStoreThatForgetsAnEmptySeatBreaksP5() {
        InMemoryRelayStore store = new InMemoryRelayStore(SHOW, 3, START) {
            @Override
            public NavigableMap<Integer, Instant> findEmptySeats(long showId) {
                NavigableMap<Integer, Instant> seats = new TreeMap<>(super.findEmptySeats(showId));
                seats.remove(2);
                return seats;
            }
        };

        assertBreaks("P5", play(store));
    }

    @Test
    void expiringTooEarlyBreaksP3() {
        assertBreaks("P3", changing(6, offer -> withDeadline(offer, offer.endedAt().plusMillis(1))));
    }

    @Test
    void acceptingAtTheDeadlineBreaksP3() {
        assertBreaks("P3", changing(4, offer -> withDeadline(offer, offer.confirmedAt())));
    }

    @Test
    void decliningAtTheDeadlineBreaksP3() {
        assertBreaks("P3", changing(5, offer -> withDeadline(offer, offer.endedAt())));
    }

    @Test
    void anImpossibleDeadlineBreaksP3() {
        assertBreaks("P3", changing(6, offer -> withDeadline(offer, offer.offeredAt())));
        assertBreaks("P3", changing(4, offer -> withDeadline(offer, SHOW.offersCloseAt().plusMillis(1))));
    }

    @Test
    void anOverlapThatIsAlreadyOverStillBreaksP1() {
        // 끝난 배정의 끝을 늦춰, 다음 사람이 받은 뒤에도 쥐고 있었던 것으로 만든다. 지금은 살아 있는 배정이 하나뿐이다.
        assertBreaks("P1", changing(1, first -> new Assignment(first.id(), first.showId(), first.seats(), null,
                first.userId(), first.status(), null, null, first.confirmedAt(), first.endedAt().plusSeconds(1))));
    }

    /** 3번 좌석은 팔린 그대로이고 2번 좌석은 끝내 비었다. 빈 때를 틀리게 적으면 먼저 갖춰진 묶음을 잘못 고른다. */
    @Test
    void aSeatThatDisagreesWithItsAssignmentsBreaksP1() {
        assertBreaks("P1 seat 3 ", changingSeat(play(sound()), 3, seat -> new Seat(3, START)));
        assertBreaks("P1 seat 2 ", changingSeat(play(sound()), 2, seat -> new Seat(2, null)));
        assertBreaks("P1 seat 2 ", changingSeat(play(sound()), 2, seat -> new Seat(2, seat.emptySince().plusMillis(1))));
        assertBreaks("P1 seat 2 ", changingSeat(play(sound()), 2, seat -> new Seat(2, seat.emptySince().minusMillis(1))));
    }

    @Test
    void aWrongCountOfOffersBreaksP2() {
        for (int wrong : new int[] {-1, 1}) {
            assertBreaks("P2 waiting 1 ", changingWaiting(play(sound()), 1, waiting -> new Waiting(1, SHOW.id(),
                    waiting.userId(), waiting.partySize(), waiting.status(), waiting.offers() + wrong, waiting.joinedAt(),
                    waiting.endedAt())));
        }
    }

    /** 대기의 상태만 틀리게 적는다. a는 수락했고, b는 거절하고 줄에 서 있고, c는 답하지 않아 줄에서 빠졌다. */
    @Test
    void aWaitingInTheWrongStatusBreaksP2() {
        RelaySnapshot sound = play(sound());
        assertBreaks("P2 waiting 1 ", changingWaiting(sound, 1, a -> withStatus(a, WaitingStatus.LEFT)));
        for (WaitingStatus wrong : List.of(WaitingStatus.OFFERED, WaitingStatus.SEATED, WaitingStatus.LAPSED)) {
            assertBreaks("P2 waiting 2 ", changingWaiting(sound, 2, b -> withStatus(b, wrong)));
        }
        assertBreaks("P2 waiting 3 ", changingWaiting(sound, 3, c -> withStatus(c, WaitingStatus.WAITING)));
        // 여기서는 a가 제안을 쥐고 있다.
        assertBreaks("P2 waiting 2 ", changingWaiting(playWithParties(rows()), 2, a -> withStatus(a, WaitingStatus.WAITING)));
    }

    @Test
    void anOfferThatEndedTwiceBreaksP2() {
        // 수락한 제안을 만료가 덮어썼다. 대기는 SEATED인데 배정은 EXPIRED다.
        assertBreaks("P2 waiting 1 ", changing(4, offer -> new Assignment(offer.id(), offer.showId(), offer.seats(),
                offer.waitingId(), offer.userId(), AssignmentStatus.EXPIRED, offer.offeredAt(), offer.expiresAt(), null,
                offer.expiresAt())));
        // 수락이 두 번 적혔다. 대기는 처음 수락한 때 끝났는데 배정에는 1초 뒤가 남았다. 만료가 두 번 적혀도 그렇다.
        assertBreaks("P2 waiting 1 ", changing(4, offer -> new Assignment(offer.id(), offer.showId(), offer.seats(),
                offer.waitingId(), offer.userId(), offer.status(), offer.offeredAt(), offer.expiresAt(),
                offer.confirmedAt().plusSeconds(1), null)));
        assertBreaks("P2 waiting 3 ", changing(6, offer -> new Assignment(offer.id(), offer.showId(), offer.seats(),
                offer.waitingId(), offer.userId(), offer.status(), offer.offeredAt(), offer.expiresAt(), null,
                offer.endedAt().plusSeconds(1))));
    }

    /** 받은 사람이 그때 줄에 없었다. 앞사람을 건너뛰었는지만 보면 놓친다. */
    @Test
    void anOfferToSomeoneWhoIsNotInLineBreaksP4() {
        RelaySnapshot sound = play(sound());
        Assignment offer = sound.assignments().getLast();
        Instant before = offer.offeredAt().minusMillis(1);
        Instant after = offer.offeredAt().plusMillis(1);

        assertBreaks("P4", changingWaiting(sound, offer.waitingId(), waiting -> inLine(waiting, after, offer.endedAt())));
        assertBreaks("P4", changingWaiting(sound, offer.waitingId(), waiting -> inLine(waiting, START, before)));
    }

    @Test
    void anOfferLeftOpenLongAfterItsDeadlineBreaksP6AndNothingElse() {
        // 아무도 만료하지 않는다. 좌석은 "제안 중"이라 빈 것이 아니므로 P1~P5로는 보이지 않는다.
        InMemoryRelayStore store = new InMemoryRelayStore(SHOW, 3, START);
        RelayEngine engine = new RelayEngine(store, WINDOW, 2);
        engine.join(SHOW, "a", 1, "1", START);
        engine.join(SHOW, "b", 1, "1", START.plusSeconds(1));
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
        engine.join(SHOW, "a", 1, "1", START);
        engine.cancel(SHOW, 1, "buyer-1", START.plusSeconds(1));
        assertThat(RelayPromises.prolonged(store.snapshot(), WINDOW.max())).isEmpty();

        Instant found = store.findOpenOffer(1).orElseThrow().expiresAt().plusSeconds(60);
        engine.expireOverdue(SHOW, found, 10);

        assertThat(RelayPromises.late(store.snapshot(), found, Duration.ofSeconds(1))).isEmpty();
        assertThat(RelayPromises.prolonged(store.snapshot(), WINDOW.max())).hasSize(1);
        answer(engine, store, 1, found.plusSeconds(1), true);
        assertThat(RelayPromises.prolonged(store.snapshot(), WINDOW.max())).hasSize(1);
    }

    @Test
    void aNormalHistoryWithPartiesIsClean() {
        assertThat(RelayPromises.broken(playWithParties(rows()), MIN)).isEmpty();
    }

    /** 일행이 앉을 자리가 났는데 뒤에 선 한 사람에게 쪼개 준다. */
    @Test
    void aStoreThatPrefersPeopleOnTheirOwnBreaksP4() {
        InMemoryRelayStore store = new InMemoryRelayStore(SHOW, ROWS, START) {
            @Override
            public List<Candidate> findInLine(long showId, int maxParty, long after, int limit) {
                return super.findInLine(showId, maxParty, after, Integer.MAX_VALUE).stream()
                        .sorted(Comparator.comparing(next -> next.waiting().partySize())).limit(limit).toList();
            }
        };

        assertBreaks("P4", playWithParties(store));
    }

    /** 순번을 엄격하게 지키려고, 앞에 선 일행이 앉을 자리가 날 때까지 한 자리를 비워 둔다. */
    @Test
    void aStoreThatHoldsASeatForThePartyInFrontBreaksP5() {
        InMemoryRelayStore store = new InMemoryRelayStore(SHOW, ROWS, START) {
            @Override
            public List<Candidate> findInLine(long showId, int maxParty, long after, int limit) {
                // 맨 앞사람만 본다. 그 일행이 앉을 수 없어도 뒷사람을 보지 않는다.
                return after == 0 ? super.findInLine(showId, 4, 0, 1) : List.of();
            }
        };

        List<String> broken = RelayPromises.broken(playWithParties(store), MIN);

        // 표가 취소될 때마다, 일행이 수락할 때도 받을 수 있는 a나 b를 두고 한 자리가 비어 있다.
        assertThat(broken).hasSize(4).allMatch(line -> line.startsWith("P5"));
    }

    /** 줄에서 혼자 온 사람만 읽는다. 둘이 앉을 자리가 났는데 기다리는 것은 둘이 온 일행뿐이다. */
    @Test
    void aStoreThatForgetsPartiesBreaksP5() {
        InMemoryRelayStore store = new InMemoryRelayStore(SHOW, ROWS, START) {
            @Override
            public List<Candidate> findInLine(long showId, int maxParty, long after, int limit) {
                return super.findInLine(showId, 1, after, limit);
            }
        };
        RelayEngine engine = new RelayEngine(store, WINDOW, 2);
        engine.join(SHOW, "couple", 2, "1", START.plusSeconds(1));
        engine.cancel(SHOW, 4, "buyer-11", START.plusSeconds(2));

        assertThat(RelayPromises.broken(store.snapshot(), MIN)).singleElement().asString().startsWith("P5 seats 11-12");
    }

    @Test
    void offeringAPartyFewerSeatsThanItNeedsBreaksP7() {
        assertBreaks("P7", changing(playWithParties(rows()), COUPLES_OFFER, offer ->
                withSeats(offer, new SeatBlock(offer.seats().first(), 1))));
    }

    @Test
    void aBlockThatRunsPastTheEndOfTheRowBreaksP7() {
        assertBreaks("P7", changing(playWithParties(rows()), COUPLES_OFFER, offer ->
                withSeats(offer, new SeatBlock(3, 2))));
    }

    /** 일행이 받을 수 있는 묶음에서 한 자리 밀린 곳을 제안했다. */
    @Test
    void aBlockThatIsOnlyHalfEmptyBreaksP4() {
        assertBreaks("P4 offer 6 of seats 12-13 went to waiting 1, who could not take it ",
                changing(playWithParties(rows()), COUPLES_OFFER, offer -> withSeats(offer, new SeatBlock(12, 2))));
    }

    /** a가 답하지 않고 쥐고 있는 2번 좌석을 일행의 표가 함께 쥔다. 겹치는 좌석이 하나뿐이어도 두 사람이 쥔 것이다. */
    @Test
    void twoLiveAssignmentsThatShareOneSeatBreakP1() {
        assertBreaks("P1 seat 2 ", changing(playWithParties(rows()), COUPLES_OFFER, offer ->
                withSeats(offer, new SeatBlock(2, 2))));
    }

    private static InMemoryRelayStore sound() {
        return new InMemoryRelayStore(SHOW, 3, START);
    }

    /** 앞줄에 세 자리, 뒷줄에 두 자리. 뒷줄은 한 사람이 함께 샀다. */
    private static final List<SeatBlock> ROWS =
            List.of(new SeatBlock(1, 1), new SeatBlock(2, 1), new SeatBlock(3, 1), new SeatBlock(11, 2));
    /** {@link #playWithParties}에서 둘이 온 일행이 받은 제안. */
    private static final long COUPLES_OFFER = 6;

    private static InMemoryRelayStore rows() {
        return new InMemoryRelayStore(SHOW, ROWS, START);
    }

    /**
     * 둘이 온 일행, 혼자 온 a와 b가 차례로 줄을 선다. 2번 좌석이 취소돼 a가 받고(5번 배정), 뒷줄이 통째로 취소돼 일행이 받아
     * (6번) 수락한다. 마지막으로 1번이 취소돼 b가 받는다(7번).
     */
    private static RelaySnapshot playWithParties(InMemoryRelayStore store) {
        RelayEngine engine = new RelayEngine(store, WINDOW, 2);
        engine.join(SHOW, "couple", 2, "1", START.plusSeconds(1));
        engine.join(SHOW, "a", 1, "1", START.plusSeconds(2));
        engine.join(SHOW, "b", 1, "1", START.plusSeconds(3));
        engine.cancel(SHOW, 2, "buyer-2", START.plusSeconds(4));
        engine.cancel(SHOW, 4, "buyer-11", START.plusSeconds(5));
        answer(engine, store, 1, START.plusSeconds(6), true);
        engine.cancel(SHOW, 1, "buyer-1", START.plusSeconds(7));
        return store.snapshot();
    }

    private static Assignment withSeats(Assignment offer, SeatBlock seats) {
        return new Assignment(offer.id(), offer.showId(), seats, offer.waitingId(), offer.userId(), offer.status(),
                offer.offeredAt(), offer.expiresAt(), offer.confirmedAt(), offer.endedAt());
    }

    private static Assignment withDeadline(Assignment offer, Instant expiresAt) {
        return new Assignment(offer.id(), offer.showId(), offer.seats(), offer.waitingId(), offer.userId(), offer.status(),
                offer.offeredAt(), expiresAt, offer.confirmedAt(), offer.endedAt());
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
            engine.join(SHOW, user, 1, "1", now);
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
        return changing(play(sound()), assignmentId, change);
    }

    private static RelaySnapshot changing(RelaySnapshot sound, long assignmentId, UnaryOperator<Assignment> change) {
        return new RelaySnapshot(sound.show(), sound.seats(), sound.waitings(), sound.assignments().stream()
                .map(assignment -> assignment.id() == assignmentId ? change.apply(assignment) : assignment).toList());
    }

    private static RelaySnapshot changingWaiting(RelaySnapshot sound, long waitingId, UnaryOperator<Waiting> change) {
        return new RelaySnapshot(sound.show(), sound.seats(), sound.waitings().stream()
                .map(waiting -> waiting.id() == waitingId ? change.apply(waiting) : waiting).toList(), sound.assignments());
    }

    private static RelaySnapshot changingSeat(RelaySnapshot sound, int position, UnaryOperator<Seat> change) {
        return new RelaySnapshot(sound.show(), sound.seats().stream()
                .map(seat -> seat.position() == position ? change.apply(seat) : seat).toList(), sound.waitings(),
                sound.assignments());
    }

    private static Waiting withStatus(Waiting waiting, WaitingStatus status) {
        return new Waiting(waiting.id(), waiting.showId(), waiting.userId(), waiting.partySize(), status, waiting.offers(),
                waiting.joinedAt(), waiting.endedAt());
    }

    private static Waiting inLine(Waiting waiting, Instant joinedAt, Instant endedAt) {
        return new Waiting(waiting.id(), waiting.showId(), waiting.userId(), waiting.partySize(), waiting.status(),
                waiting.offers(), joinedAt, endedAt);
    }

    private static void assertBreaks(String promise, RelaySnapshot snapshot) {
        assertThat(RelayPromises.broken(snapshot, MIN)).anyMatch(line -> line.startsWith(promise));
    }
}
