package com.seatrelay.relay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.seatrelay.relay.RelayException.Code;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

/**
 * 규칙을 메모리 저장소와 손으로 돌리는 시각으로 확인한다. 좌석이 셋인 매진 공연이고, 답할 시간은 늘 5분이다. 따로 말하지 않으면 제안하자마자
 * 알린다.
 */
class RelayEngineTest {

    private static final Instant START = Instant.parse("2026-12-23T10:00:00Z");
    private static final Duration WINDOW = Duration.ofMinutes(5);

    private final Show show = new Show(1, "겨울 공연", START.plus(Duration.ofHours(10)), 4);
    private final InMemoryRelayStore store = new InMemoryRelayStore(show, 3, START.minus(Duration.ofDays(30))) {
        @Override
        public void offer(Waiting waiting, SeatBlock seats, Instant now, Instant expiresAt) {
            super.offer(waiting, seats, now, expiresAt);
            if (!noticesAreStuck) {
                markTold(findOpenOffer(waiting.id()).orElseThrow(), now);
            }
        }
    };
    private final RelayEngine engine =
            new RelayEngine(store, Windows.sharing(Duration.ofMinutes(1), WINDOW, 1), 2);

    private Instant now = START;
    private int requests;
    private boolean noticesAreStuck;

    @Test
    void aCancelledSeatIsOfferedToTheHeadOfTheLineAtOnce() {
        Waiting first = join("kim");
        join("lee");

        cancel(1);

        Assignment offer = openOffer(first);
        assertThat(offer.seats()).isEqualTo(seat(1));
        assertThat(offer.userId()).isEqualTo("kim");
        assertThat(offer.offeredAt()).isEqualTo(now);
        assertThat(offer.expiresAt()).isEqualTo(now.plus(WINDOW));
        assertThat(status(first)).isEqualTo(WaitingStatus.OFFERED);
        assertThat(store.findEmptySeats(show.id())).isEmpty();
    }

    @Test
    void anAcceptedOfferBecomesATicketAndTheWaitingIsOver() {
        Waiting kim = join("kim");
        cancel(1);
        tick(Duration.ofMinutes(2));

        Assignment ticket = engine.accept(show, openOffer(kim).id(), "kim", now);

        assertThat(ticket.status()).isEqualTo(AssignmentStatus.CONFIRMED);
        assertThat(ticket.confirmedAt()).isEqualTo(now);
        assertThat(status(kim)).isEqualTo(WaitingStatus.SEATED);
    }

    @Test
    void acceptingAgainReturnsTheSameTicketAndChangesNothing() {
        Waiting kim = join("kim");
        cancel(1);
        long offerId = openOffer(kim).id();
        Assignment ticket = engine.accept(show, offerId, "kim", now);
        tick(Duration.ofHours(1));

        assertThat(engine.accept(show, offerId, "kim", now)).isEqualTo(ticket);
    }

    @Test
    void theDeadlineItselfIsTooLateAndOneMicrosecondBeforeIsNot() {
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);
        cancel(2);
        Instant deadline = openOffer(kim).expiresAt();

        now = deadline.minusNanos(1_000);
        engine.accept(show, openOffer(kim).id(), "kim", now);
        now = deadline;
        assertRefused(Code.OFFER_EXPIRED, () -> engine.accept(show, openOffer(lee).id(), "lee", now));

        assertThat(status(kim)).isEqualTo(WaitingStatus.SEATED);
        assertThat(status(lee)).isEqualTo(WaitingStatus.OFFERED);
    }

    @Test
    void anExpiredOfferEndsTheWaitingAndMovesTheSeatToTheNextPerson() {
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);
        long offerId = openOffer(kim).id();
        tick(WINDOW);

        assertThat(engine.expireOverdue(show, now, 100)).isEqualTo(1);

        assertThat(store.findAssignment(offerId).orElseThrow().status()).isEqualTo(AssignmentStatus.EXPIRED);
        assertThat(status(kim)).isEqualTo(WaitingStatus.LAPSED);
        assertThat(openOffer(lee).seats()).isEqualTo(seat(1));
        assertRefused(Code.OFFER_EXPIRED, () -> engine.accept(show, offerId, "kim", now));
        assertRefused(Code.OFFER_EXPIRED, () -> engine.decline(show, offerId, "kim", now));
    }

    @Test
    void nothingExpiresBeforeTheDeadline() {
        Waiting kim = join("kim");
        cancel(1);
        tick(WINDOW.minusNanos(1_000));

        assertThat(engine.expireOverdue(show, now, 100)).isZero();
        assertThat(status(kim)).isEqualTo(WaitingStatus.OFFERED);
    }

    @Test
    void someoneWhoDeclinesKeepsTheirPlaceButNeverSeesThatSeatAgain() {
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);

        engine.decline(show, openOffer(kim).id(), "kim", now);
        assertThat(status(kim)).isEqualTo(WaitingStatus.WAITING);
        assertThat(openOffer(lee).seats()).isEqualTo(seat(1));

        // lee가 거절해도 더 앞에 선 kim에게 돌아오지 않는다.
        engine.decline(show, openOffer(lee).id(), "lee", now);
        assertThat(store.findOpenOffer(kim.id())).isEmpty();
        assertThat(store.findEmptySeats(show.id())).isNotEmpty();

        // 다음 취소표는 여전히 맨 앞인 kim에게 간다.
        cancel(2);
        assertThat(openOffer(kim).seats()).isEqualTo(seat(2));
        assertThat(store.findOpenOffer(lee.id())).isEmpty();
    }

    /** 줄은 한 명, 두 명, 네 명으로 늘려 읽는다. 여러 번 나눠 읽을 만큼 많은 사람이 거절한 좌석도 다음 사람을 찾아간다. */
    @Test
    void aSeatThatManyPeopleDeclinedStillReachesTheNextOne() {
        List<Waiting> line = IntStream.rangeClosed(1, 120).mapToObj(n -> join("person-" + n)).toList();
        cancel(1);

        for (Waiting waiting : line.subList(0, 119)) {
            engine.decline(show, openOffer(waiting).id(), waiting.userId(), now);
        }

        assertThat(openOffer(line.getLast()).seats()).isEqualTo(seat(1));
        assertThat(line.subList(0, 119)).allSatisfy(waiting -> assertThat(status(waiting)).isEqualTo(WaitingStatus.WAITING));
    }

    @Test
    void decliningTheLastOfferMeansLeavingTheLine() {
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);
        engine.decline(show, openOffer(kim).id(), "kim", now);
        engine.accept(show, openOffer(lee).id(), "lee", now);
        cancel(2);
        long last = openOffer(kim).id();

        Assignment declined = engine.decline(show, last, "kim", now);

        assertThat(declined.status()).isEqualTo(AssignmentStatus.DECLINED);
        assertThat(status(kim)).isEqualTo(WaitingStatus.LEFT);
        assertThat(engine.decline(show, last, "kim", now)).isEqualTo(declined);
        // 다시 서면 새로 선 것이다. 전에 거절한 좌석도 받을 수 있고, 제안도 처음부터 센다.
        Waiting again = engine.join(show, "kim", 1, "kim-again", now);
        assertThat(openOffer(again).seats()).isEqualTo(seat(2));
        engine.decline(show, openOffer(again).id(), "kim", now);
        assertThat(status(again)).isEqualTo(WaitingStatus.WAITING);
    }

    @Test
    void decliningOneSeatCanBringAnotherEmptySeatAtOnce() {
        cancel(1);
        cancel(2);
        Waiting kim = engine.join(show, "kim", 1, "kim-1", now);
        assertThat(openOffer(kim).seats()).isEqualTo(seat(1));

        engine.decline(show, openOffer(kim).id(), "kim", now);

        assertThat(openOffer(kim).seats()).isEqualTo(seat(2));
    }

    @Test
    void decliningAgainChangesNothingAndAnAnsweredOfferCannotBeAnsweredDifferently() {
        Waiting kim = join("kim");
        cancel(1);
        long offerId = openOffer(kim).id();
        Assignment declined = engine.decline(show, offerId, "kim", now);

        assertThat(engine.decline(show, offerId, "kim", now)).isEqualTo(declined);
        assertRefused(Code.OFFER_ALREADY_ANSWERED, () -> engine.accept(show, offerId, "kim", now));

        cancel(2);
        long second = openOffer(kim).id();
        engine.accept(show, second, "kim", now);
        assertRefused(Code.OFFER_ALREADY_ANSWERED, () -> engine.decline(show, second, "kim", now));
    }

    @Test
    void joiningWhenASeatIsEmptyBringsAnOfferAtOnce() {
        cancel(1);
        assertThat(engine.joinIfNothingFits(show, "kim", 1, "kim-1", now)).isEmpty();
        assertThat(store.snapshot().waitings()).isEmpty();

        Waiting kim = engine.join(show, "kim", 1, "kim-1", now);

        assertThat(kim.status()).isEqualTo(WaitingStatus.OFFERED);
        assertThat(openOffer(kim).seats()).isEqualTo(seat(1));
    }

    @Test
    void joiningTwiceKeepsTheFirstPlace() {
        Waiting kim = join("kim");
        join("lee");

        assertThat(engine.joinIfNothingFits(show, "kim", 1, "again", now)).contains(kim);
        assertThat(engine.join(show, "kim", 1, "again", now)).isEqualTo(kim);
        assertThat(store.snapshot().waitings()).hasSize(2);
    }

    @Test
    void aJoinThatWasOnlyToldThePlaceAlreadyHeldIsRememberedToo() {
        // 전화로 줄을 선 kim이 노트북과 태블릿으로도 줄을 섰고, 전화로 선 자리를 알려 주었다. 그 요청들이 kim이 나간 뒤에 다시 온다.
        Waiting kim = engine.joinIfNothingFits(show, "kim", 1, "phone", now).orElseThrow();
        assertThat(engine.joinIfNothingFits(show, "kim", 1, "laptop", now)).contains(kim);
        assertThat(engine.join(show, "kim", 1, "tablet", now)).isEqualTo(kim);
        Waiting left = engine.leave(show, kim.id(), "kim", now);

        assertThat(engine.joinIfNothingFits(show, "kim", 1, "laptop", now)).contains(left);
        assertThat(engine.join(show, "kim", 1, "tablet", now)).isEqualTo(left);
        assertThat(store.snapshot().waitings()).containsExactly(left);
    }

    @Test
    void aJoinThatArrivesAgainLongAfterItIsOverDoesNotPutThePersonBackInLine() {
        // 첫 요청을 받은 서버가 멈췄고, 프록시가 다른 서버로 다시 보냈다. kim은 줄을 섰다가 나갔다. 이제 멈췄던 서버가 깨어난다.
        Waiting kim = engine.joinIfNothingFits(show, "kim", 1, "kim-1", now).orElseThrow();
        Waiting left = engine.leave(show, kim.id(), "kim", now);

        assertThat(engine.joinIfNothingFits(show, "kim", 1, "kim-1", now)).contains(left);
        cancel(1);
        assertThat(engine.joinIfNothingFits(show, "kim", 1, "kim-1", now)).contains(left);
        assertThat(engine.join(show, "kim", 1, "kim-1", now)).isEqualTo(left);

        assertThat(store.snapshot().waitings()).containsExactly(left);
        // 마음이 바뀌어 다시 누른 것은 새 요청이다.
        assertThat(engine.join(show, "kim", 1, "kim-2", now).status()).isEqualTo(WaitingStatus.OFFERED);
    }

    @Test
    void someoneWhoLapsedCanJoinAgainAtTheBack() {
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);
        tick(WINDOW);
        engine.expireOverdue(show, now, 100);

        Waiting again = join("kim");

        assertThat(again.id()).isGreaterThan(lee.id());
        assertThat(status(kim)).isEqualTo(WaitingStatus.LAPSED);
    }

    @Test
    void joiningAgainAfterTheDeadlineStartsANewPlaceWhetherOrNotTheSweeperHasRun() {
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);
        tick(WINDOW);

        // 공유 잠금으로는 만료할 수 없으므로 배타 잠금으로 다시 오라고 한다.
        assertThat(engine.joinIfNothingFits(show, "kim", 1, "again", now)).isEmpty();
        Waiting again = engine.join(show, "kim", 1, "again", now);

        assertThat(status(kim)).isEqualTo(WaitingStatus.LAPSED);
        assertThat(again.id()).isGreaterThan(lee.id());
        assertThat(again.status()).isEqualTo(WaitingStatus.WAITING);
        assertThat(openOffer(lee).seats()).isEqualTo(seat(1));
    }

    @Test
    void leavingWithAnOfferInHandPassesTheSeatOn() {
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);
        long offerId = openOffer(kim).id();

        assertThat(engine.leave(show, kim.id(), "kim", now).status()).isEqualTo(WaitingStatus.LEFT);

        assertThat(store.findAssignment(offerId).orElseThrow().status()).isEqualTo(AssignmentStatus.DECLINED);
        assertThat(openOffer(lee).seats()).isEqualTo(seat(1));
    }

    @Test
    void leavingAfterTheDeadlineIsALapseWhetherOrNotTheSweeperHasRun() {
        Waiting kim = join("kim");
        cancel(1);
        long offerId = openOffer(kim).id();
        tick(WINDOW);

        assertThat(engine.leave(show, kim.id(), "kim", now).status()).isEqualTo(WaitingStatus.LAPSED);
        assertThat(store.findAssignment(offerId).orElseThrow().status()).isEqualTo(AssignmentStatus.EXPIRED);
    }

    @Test
    void leavingAnEndedWaitingChangesNothing() {
        Waiting kim = join("kim");
        cancel(1);
        engine.accept(show, openOffer(kim).id(), "kim", now);

        assertThat(engine.leave(show, kim.id(), "kim", now).status()).isEqualTo(WaitingStatus.SEATED);
    }

    @Test
    void aSeatWonFromTheLineCanBeCancelledAndMovesOnAgain() {
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);
        long ticketId = openOffer(kim).id();
        engine.accept(show, ticketId, "kim", now);

        Assignment cancelled = engine.cancel(show, ticketId, "kim", now);

        assertThat(cancelled.status()).isEqualTo(AssignmentStatus.CANCELLED);
        assertThat(engine.cancel(show, ticketId, "kim", now)).isEqualTo(cancelled);
        assertThat(openOffer(lee).seats()).isEqualTo(seat(1));
        assertRefused(Code.OFFER_ALREADY_ANSWERED, () -> engine.accept(show, ticketId, "kim", now));
    }

    @Test
    void onlyAConfirmedTicketCanBeCancelled() {
        Waiting kim = join("kim");
        cancel(1);

        assertRefused(Code.NOT_CONFIRMED, () -> engine.cancel(show, openOffer(kim).id(), "kim", now));
    }

    @Test
    void anOfferNeverOutlivesTheCloseAndNearTheCloseThereAreNone() {
        Waiting kim = join("kim");
        join("lee");
        now = show.offersCloseAt().minus(Duration.ofMinutes(3));
        cancel(1);
        assertThat(openOffer(kim).expiresAt()).isEqualTo(show.offersCloseAt());

        now = show.offersCloseAt().minusSeconds(30);
        cancel(2);

        assertThat(store.findEmptySeats(show.id())).isNotEmpty();
        assertRefused(Code.SHOW_CLOSED, () -> engine.joinIfNothingFits(show, "park", 1, "park-1", now));
        assertRefused(Code.SHOW_CLOSED, () -> engine.join(show, "park", 1, "park-1", now));
    }

    @Test
    void someoneAlreadyInLineIsToldTheirPlaceEvenWhenNobodyNewCanJoin() {
        Waiting kim = join("kim");
        now = show.offersCloseAt().minusSeconds(30);

        assertThat(engine.joinIfNothingFits(show, "kim", 1, "again", now)).contains(kim);
        assertThat(engine.join(show, "kim", 1, "once more", now)).isEqualTo(kim);
    }

    @Test
    void anOfferThatRanOutWhileEveryServerWasDownGetsItsTimeBack() {
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);
        Instant deadline = openOffer(kim).expiresAt();
        tick(WINDOW.plus(RelayEngine.OUTAGE));

        assertThat(engine.expireOverdue(show, now, 100)).isEqualTo(1);

        assertThat(now).isAfterOrEqualTo(deadline.plus(RelayEngine.OUTAGE));
        assertThat(status(kim)).isEqualTo(WaitingStatus.OFFERED);
        assertThat(openOffer(kim).expiresAt()).isEqualTo(now.plus(WINDOW));
        assertThat(store.findOpenOffer(lee.id())).isEmpty();
        assertThat(engine.expireOverdue(show, now, 100)).isZero();
        // 전에 알린 마감은 지났으므로 다시 알려야 한다.
        assertThat(openOffer(kim).notifiedAt()).isNull();
        store.markTold(openOffer(kim), now);
        // 새로 받은 시간마저 넘기면 이번에는 만료다.
        tick(WINDOW);
        engine.expireOverdue(show, now, 100);
        assertThat(status(kim)).isEqualTo(WaitingStatus.LAPSED);
    }

    @Test
    void theFirstRequestAfterAnOutageIsNotTooLateWhetherOrNotTheSweeperHasRun() {
        List<Waiting> line = List.of(join("accepts"), join("declines"), join("leaves"), join("joins again"));
        cancel(1);
        cancel(2);
        cancel(3);
        tick(WINDOW.plus(RelayEngine.OUTAGE));

        engine.accept(show, openOffer(line.get(0)).id(), "accepts", now);
        engine.decline(show, openOffer(line.get(1)).id(), "declines", now);
        engine.leave(show, line.get(2).id(), "leaves", now);

        assertThat(line.subList(0, 3)).extracting(this::status)
                .containsExactly(WaitingStatus.SEATED, WaitingStatus.OFFERED, WaitingStatus.LEFT);
        // 거절한 좌석은 네 번째 사람에게, 나간 사람의 좌석은 거절하고 맨 앞에 남은 사람에게 갔다.
        assertThat(openOffer(line.get(3)).seats()).isEqualTo(seat(2));
        assertThat(openOffer(line.get(1)).seats()).isEqualTo(seat(3));

        tick(WINDOW.plus(RelayEngine.OUTAGE));
        assertThat(engine.joinIfNothingFits(show, "joins again", 1, "again", now)).isEmpty();
        assertThat(engine.join(show, "joins again", 1, "again", now).id()).isEqualTo(line.get(3).id());
        assertThat(openOffer(line.get(3)).expiresAt()).isEqualTo(now.plus(WINDOW));
    }

    @Test
    void aLittleLateIsJustLateAndSoIsAnOutageThatLastedUntilTheClose() {
        Waiting kim = join("kim");
        cancel(1);
        tick(WINDOW.plus(RelayEngine.OUTAGE).minusNanos(1_000));
        assertRefused(Code.OFFER_EXPIRED, () -> engine.accept(show, openOffer(kim).id(), "kim", now));
        engine.expireOverdue(show, now, 100);
        assertThat(status(kim)).isEqualTo(WaitingStatus.LAPSED);

        Waiting lee = engine.join(show, "lee", 1, "lee-1", now);
        now = show.offersCloseAt().minusSeconds(30);
        engine.expireOverdue(show, now, 100);
        assertThat(status(lee)).isEqualTo(WaitingStatus.LAPSED);
    }

    @Test
    void someoneWhoWasNeverToldKeepsTheirPlaceAndTheSeatMovesOn() {
        noticesAreStuck = true;
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        Waiting park = join("park");
        cancel(1);
        tick(WINDOW);
        engine.expireOverdue(show, now, 100);

        assertThat(status(kim)).isEqualTo(WaitingStatus.WAITING);
        assertThat(openOffer(lee).seats()).isEqualTo(seat(1));
        // 다음 좌석은 여전히 맨 앞인 kim에게 간다.
        cancel(2);
        assertThat(openOffer(kim).seats()).isEqualTo(seat(2));
        assertThat(status(park)).isEqualTo(WaitingStatus.WAITING);
    }

    /** 가장 짧은 답할 시간은 1분이다. 알림이 닿고 30초 만에 답하지 못했다고 빼지 않는다. */
    @Test
    void someoneWhoWasToldTooLateToAnswerKeepsTheirPlaceToo() {
        noticesAreStuck = true;
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);
        store.markTold(openOffer(kim), now.plus(WINDOW).minusMillis(29_999));
        tick(WINDOW);
        engine.expireOverdue(show, now, 100);
        assertThat(status(kim)).isEqualTo(WaitingStatus.WAITING);

        store.markTold(openOffer(lee), now.plus(WINDOW).minusMillis(30_000));
        tick(WINDOW);
        engine.expireOverdue(show, now, 100);
        assertThat(status(lee)).isEqualTo(WaitingStatus.LAPSED);
    }

    /** 끝내 알릴 수 없는 사람이 맨 앞에 있어도 좌석이 그 앞에서 끝없이 멈추지는 않는다. */
    @Test
    void theLastOfferEndsTheWaitingEvenIfNobodyWasTold() {
        noticesAreStuck = true;
        Waiting kim = join("kim");
        cancel(1);
        tick(WINDOW);
        engine.expireOverdue(show, now, 100);
        cancel(2);
        tick(WINDOW);
        engine.expireOverdue(show, now, 100);

        assertThat(status(kim)).isEqualTo(WaitingStatus.LAPSED);
    }

    /** 만료하면 줄로 돌아올 사람이지만, 나가겠다고 했으면 나간다. */
    @Test
    void someoneWhoWasNeverToldCanStillLeaveAfterTheDeadline() {
        noticesAreStuck = true;
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);
        tick(WINDOW);

        assertThat(engine.leave(show, kim.id(), "kim", now).status()).isEqualTo(WaitingStatus.LEFT);
        assertThat(openOffer(lee).seats()).isEqualTo(seat(1));
    }

    @Test
    void someoneWhoWasNeverToldKeepsTheirPlaceWhenTheyJoinAgain() {
        noticesAreStuck = true;
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);
        tick(WINDOW);

        Waiting again = engine.join(show, "kim", 1, "again", now);

        assertThat(again.id()).isEqualTo(kim.id());
        assertThat(again.status()).isEqualTo(WaitingStatus.WAITING);
        assertThat(openOffer(lee).seats()).isEqualTo(seat(1));
        assertThat(engine.join(show, "kim", 1, "again", now)).isEqualTo(again);
        assertThat(store.snapshot().waitings()).hasSize(2);
    }

    @Test
    void otherPeoplesThingsLookLikeTheyDoNotExist() {
        Waiting kim = join("kim");
        cancel(1);
        long offerId = openOffer(kim).id();
        Show other = new Show(2, "다른 공연", show.offersCloseAt(), 4);

        assertRefused(Code.NOT_FOUND, () -> engine.accept(show, offerId, "lee", now));
        assertRefused(Code.NOT_FOUND, () -> engine.decline(show, offerId, "lee", now));
        assertRefused(Code.NOT_FOUND, () -> engine.cancel(show, 2, "lee", now));
        assertRefused(Code.NOT_FOUND, () -> engine.leave(show, kim.id(), "lee", now));
        assertRefused(Code.NOT_FOUND, () -> engine.accept(other, offerId, "kim", now));
        assertRefused(Code.NOT_FOUND, () -> engine.accept(show, 999, "kim", now));
    }

    @Test
    void manyOverdueOffersMoveToTheNextPeopleInOrder() {
        List<Waiting> line = List.of(join("a"), join("b"), join("c"), join("d"), join("e"), join("f"));
        cancel(1);
        cancel(2);
        cancel(3);
        tick(WINDOW);

        assertThat(engine.expireOverdue(show, now, 100)).isEqualTo(3);

        assertThat(line.subList(0, 3)).extracting(this::status).containsOnly(WaitingStatus.LAPSED);
        assertThat(line.subList(3, 6)).extracting(waiting -> openOffer(waiting).seats())
                .containsExactly(seat(1), seat(2), seat(3));
    }

    private Waiting join(String userId) {
        tick(Duration.ofMillis(1));
        return engine.joinIfNothingFits(show, userId, 1, "request-" + ++requests, now).orElseThrow();
    }

    /** 처음 예매한 사람이 취소한다. 처음 표의 배정 번호는 좌석 번호와 같다. */
    private void cancel(long seatId) {
        engine.cancel(show, seatId, "buyer-" + seatId, now);
    }

    private Assignment openOffer(Waiting waiting) {
        return store.findOpenOffer(waiting.id()).orElseThrow();
    }

    private static SeatBlock seat(int position) {
        return new SeatBlock(position, 1);
    }

    private WaitingStatus status(Waiting waiting) {
        return store.findWaiting(waiting.id()).orElseThrow().status();
    }

    private void tick(Duration time) {
        now = now.plus(time);
    }

    private static void assertRefused(Code code, ThrowingCallable request) {
        assertThatThrownBy(request)
                .isInstanceOfSatisfying(RelayException.class, e -> assertThat(e.code()).isEqualTo(code));
    }
}
