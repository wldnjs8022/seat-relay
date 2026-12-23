package com.seatrelay.relay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.seatrelay.relay.RelayException.Code;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

/**
 * 규칙을 메모리 저장소와 손으로 돌리는 시각으로 확인한다. 좌석이 셋인 매진 공연이고, 제안 시간은 늘 5분이다.
 */
class RelayEngineTest {

    private static final Instant START = Instant.parse("2026-12-23T10:00:00Z");
    private static final Duration WINDOW = Duration.ofMinutes(5);

    private final Show show = new Show(1, "겨울 공연", START.plus(Duration.ofHours(10)));
    private final InMemoryRelayStore store = new InMemoryRelayStore(show, 3, START.minus(Duration.ofDays(30)));
    private final RelayEngine engine =
            new RelayEngine(store, new OfferWindow(Duration.ofMinutes(1), WINDOW, 1));

    private Instant now = START;

    @Test
    void aCancelledSeatIsOfferedToTheHeadOfTheLineAtOnce() {
        Waiting first = join("kim");
        join("lee");

        cancel(1);

        Assignment offer = openOffer(first);
        assertThat(offer.seatId()).isEqualTo(1);
        assertThat(offer.userId()).isEqualTo("kim");
        assertThat(offer.offeredAt()).isEqualTo(now);
        assertThat(offer.expiresAt()).isEqualTo(now.plus(WINDOW));
        assertThat(status(first)).isEqualTo(WaitingStatus.OFFERED);
        assertThat(store.hasEmptySeat(show.id())).isFalse();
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
        assertThat(openOffer(lee).seatId()).isEqualTo(1);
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
        long declined = openOffer(kim).id();

        engine.decline(show, declined, "kim", now);
        assertThat(status(kim)).isEqualTo(WaitingStatus.WAITING);
        assertThat(openOffer(lee).seatId()).isEqualTo(1);

        // 다음 취소표는 여전히 맨 앞인 kim에게 간다.
        cancel(2);
        assertThat(openOffer(kim).seatId()).isEqualTo(2);

        // lee가 1번 좌석을 거절해도 kim에게 돌아오지 않는다.
        engine.decline(show, openOffer(kim).id(), "kim", now);
        engine.decline(show, openOffer(lee).id(), "lee", now);
        assertThat(openOffer(lee).seatId()).isEqualTo(2);
        assertThat(store.findOpenOffer(kim.id())).isEmpty();
        assertThat(store.hasEmptySeat(show.id())).isTrue();
    }

    @Test
    void decliningOneSeatCanBringAnotherEmptySeatAtOnce() {
        cancel(1);
        cancel(2);
        Waiting kim = engine.join(show, "kim", now);
        assertThat(openOffer(kim).seatId()).isEqualTo(1);

        engine.decline(show, openOffer(kim).id(), "kim", now);

        assertThat(openOffer(kim).seatId()).isEqualTo(2);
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
        assertThat(engine.joinIfFull(show, "kim", now)).isEmpty();
        assertThat(store.snapshot().waitings()).isEmpty();

        Waiting kim = engine.join(show, "kim", now);

        assertThat(kim.status()).isEqualTo(WaitingStatus.OFFERED);
        assertThat(openOffer(kim).seatId()).isEqualTo(1);
    }

    @Test
    void joiningTwiceKeepsTheFirstPlace() {
        Waiting kim = join("kim");
        join("lee");

        assertThat(engine.joinIfFull(show, "kim", now)).contains(kim);
        assertThat(store.snapshot().waitings()).hasSize(2);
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
        assertThat(engine.joinIfFull(show, "kim", now)).isEmpty();
        Waiting again = engine.join(show, "kim", now);

        assertThat(status(kim)).isEqualTo(WaitingStatus.LAPSED);
        assertThat(again.id()).isGreaterThan(lee.id());
        assertThat(again.status()).isEqualTo(WaitingStatus.WAITING);
        assertThat(openOffer(lee).seatId()).isEqualTo(1);
    }

    @Test
    void leavingWithAnOfferInHandPassesTheSeatOn() {
        Waiting kim = join("kim");
        Waiting lee = join("lee");
        cancel(1);
        long offerId = openOffer(kim).id();

        assertThat(engine.leave(show, kim.id(), "kim", now).status()).isEqualTo(WaitingStatus.LEFT);

        assertThat(store.findAssignment(offerId).orElseThrow().status()).isEqualTo(AssignmentStatus.DECLINED);
        assertThat(openOffer(lee).seatId()).isEqualTo(1);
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
        assertThat(openOffer(lee).seatId()).isEqualTo(1);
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

        assertThat(store.hasEmptySeat(show.id())).isTrue();
        assertRefused(Code.SHOW_CLOSED, () -> engine.joinIfFull(show, "park", now));
        assertRefused(Code.SHOW_CLOSED, () -> engine.join(show, "park", now));
    }

    @Test
    void otherPeoplesThingsLookLikeTheyDoNotExist() {
        Waiting kim = join("kim");
        cancel(1);
        long offerId = openOffer(kim).id();
        Show other = new Show(2, "다른 공연", show.offersCloseAt());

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
        assertThat(line.subList(3, 6)).extracting(waiting -> openOffer(waiting).seatId()).containsExactly(1L, 2L, 3L);
    }

    private Waiting join(String userId) {
        tick(Duration.ofMillis(1));
        return engine.joinIfFull(show, userId, now).orElseThrow();
    }

    /** 처음 예매한 사람이 취소한다. 처음 표의 배정 번호는 좌석 번호와 같다. */
    private void cancel(long seatId) {
        engine.cancel(show, seatId, "buyer-" + seatId, now);
    }

    private Assignment openOffer(Waiting waiting) {
        return store.findOpenOffer(waiting.id()).orElseThrow();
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
