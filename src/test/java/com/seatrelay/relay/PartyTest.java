package com.seatrelay.relay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.seatrelay.relay.RelayException.Code;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 일행이 섞인 줄. 한 자리씩 받을 때의 규칙은 {@link RelayEngineTest}에 있다.
 *
 * <p>좌석은 세 줄이다. 첫 줄의 1번부터 4번까지는 저마다 다른 사람이 한 장씩 샀고, 둘째 줄의 11번과 12번은 한 사람이 함께 샀고, 셋째 줄에는
 * 21번 하나뿐이다.
 */
class PartyTest {

    private static final Instant START = Instant.parse("2026-12-23T10:00:00Z");
    private static final Duration WINDOW = Duration.ofMinutes(5);

    private final Show show = new Show(1, "겨울 공연", START.plus(Duration.ofHours(10)), 4);
    private final InMemoryRelayStore store = new InMemoryRelayStore(show,
            List.of(seats(1, 1), seats(2, 1), seats(3, 1), seats(4, 1), seats(11, 2), seats(21, 1)),
            START.minus(Duration.ofDays(30)));
    private final RelayEngine engine =
            new RelayEngine(store, Windows.sharing(Duration.ofMinutes(1), WINDOW, 1), 2);

    private Instant now = START;

    @AfterEach
    void everyPromiseWasKept() {
        assertThat(RelayPromises.broken(store.snapshot(), Duration.ofMinutes(1), 2)).isEmpty();
    }

    @Test
    void aCoupleWaitsUntilTwoSeatsSideBySideAreEmpty() {
        Waiting couple = join("couple", 2);

        cancel(1);
        assertThat(store.findOpenOffer(couple.id())).isEmpty();
        cancel(3);
        assertThat(store.findOpenOffer(couple.id())).as("1 and 3 are not side by side").isEmpty();
        cancel(21);
        assertThat(store.findOpenOffer(couple.id())).as("neither are 3 and 21").isEmpty();
        cancel(2);

        assertThat(openOffer(couple).seats()).isEqualTo(seats(1, 2));
        assertThat(store.snapshot().seats()).filteredOn(seat -> seat.emptySince() != null)
                .extracting(RelaySnapshot.Seat::position).containsExactly(3, 21);
    }

    @Test
    void aSeatThatTheCoupleInFrontCannotUseGoesToThePersonBehindThem() {
        Waiting couple = join("couple", 2);
        Waiting lee = join("lee", 1);
        Waiting park = join("park", 1);

        cancel(1);
        assertThat(openOffer(lee).seats()).isEqualTo(seats(1, 1));

        // 순번은 그대로다. 둘이 앉을 자리가 나면 뒤에 선 park보다 먼저 받는다.
        cancel(11);
        assertThat(openOffer(couple).seats()).isEqualTo(seats(11, 2));
        assertThat(store.findOpenOffer(park.id())).isEmpty();
    }

    @Test
    void aBlockIsAnsweredAsAWholeAndEndsAsAWhole() {
        Waiting accepts = join("accepts", 2);
        cancel(1);
        cancel(2);
        Assignment ticket = engine.accept(show, openOffer(accepts).id(), "accepts", tick());
        assertThat(ticket.seats()).isEqualTo(seats(1, 2));

        Waiting declines = join("declines", 2);
        Waiting lapses = join("lapses", 2);
        Waiting lee = join("lee", 1);
        Waiting park = join("park", 1);
        engine.cancel(show, ticket.id(), "accepts", tick());
        decline(declines);
        assertThat(openOffer(lapses).seats()).isEqualTo(seats(1, 2));
        now = now.plus(WINDOW);
        engine.expireOverdue(show, now, 100);

        // 둘이 앉을 자리였어도 받을 일행이 없으면 한 자리씩 나뉜다.
        assertThat(openOffer(lee).seats()).isEqualTo(seats(1, 1));
        assertThat(openOffer(park).seats()).isEqualTo(seats(2, 1));
    }

    @Test
    void someoneWhoDeclinedABlockNeverSeesAnyOfItsSeatsAgain() {
        Waiting couple = join("couple", 2);
        cancel(1);
        cancel(2);
        decline(couple);

        cancel(3);
        assertThat(store.findOpenOffer(couple.id())).as("2 and 3 are empty, but 2 was declined").isEmpty();
        cancel(4);

        assertThat(openOffer(couple).seats()).isEqualTo(seats(3, 2));
    }

    @Test
    void aBlockThatWasCompleteFirstIsOfferedFirst() {
        cancel(1);
        cancel(3);
        cancel(4);
        cancel(2);

        Waiting couple = engine.join(show, "couple", 2, "1", tick());

        // 1번이 가장 먼저 비었지만, 둘이 앉을 수 있게 된 것은 3번과 4번이 먼저다.
        assertThat(openOffer(couple).seats()).isEqualTo(seats(3, 2));
    }

    @Test
    void oneCancellationCanSeatSeveralPeople() {
        Waiting three = join("three", 3);
        Waiting lee = join("lee", 1);
        Waiting park = join("park", 1);

        cancel(11);

        assertThat(openOffer(lee).seats()).isEqualTo(seats(11, 1));
        assertThat(openOffer(park).seats()).isEqualTo(seats(12, 1));
        assertThat(store.findOpenOffer(three.id())).isEmpty();
    }

    @Test
    void aSeatThatEveryoneDeclinedBecomesPartOfABlock() {
        Waiting couple = join("couple", 2);
        Waiting lee = join("lee", 1);
        cancel(4);
        decline(lee);
        assertThat(store.findEmptySeats(show.id())).containsOnlyKeys(4);

        cancel(3);

        assertThat(openOffer(couple).seats()).isEqualTo(seats(3, 2));
        assertThat(store.findOpenOffer(lee.id())).isEmpty();
    }

    @Test
    void aPartyThatCannotSitTogetherYetJoinsWithoutWaitingForTheExclusiveLock() {
        cancel(1);

        assertThat(engine.joinIfNothingFits(show, "lee", 1, "1", tick())).isEmpty();
        assertThat(engine.joinIfNothingFits(show, "couple", 2, "1", tick())).get().extracting(Waiting::status)
                .isEqualTo(WaitingStatus.WAITING);
        assertThat(engine.join(show, "lee", 1, "1", tick()).status()).isEqualTo(WaitingStatus.OFFERED);
    }

    @Test
    void askingAgainForMoreSeatsKeepsThePlaceAndTheParty() {
        Waiting kim = join("kim", 1);

        assertThat(engine.joinIfNothingFits(show, "kim", 2, "again", tick())).contains(kim);
        assertThat(engine.join(show, "kim", 2, "and again", tick())).isEqualTo(kim);
    }

    /** 받으면 끝없이 맨 앞에서 기다린다. 이미 줄에 선 사람에게는 인원이 어떻든 선 대기를 알려 준다. */
    @Test
    void aPartyThatCanNeverSitTogetherIsRefused() {
        Waiting four = join("four", 4);

        assertThatExceptionOfType(RelayException.class).isThrownBy(() -> join("five", 5))
                .satisfies(refused -> assertThat(refused.code()).isEqualTo(Code.PARTY_TOO_LARGE));
        assertThatExceptionOfType(RelayException.class)
                .isThrownBy(() -> engine.join(show, "five", 5, "1", tick()))
                .satisfies(refused -> assertThat(refused.code()).isEqualTo(Code.PARTY_TOO_LARGE));
        assertThat(engine.joinIfNothingFits(show, "four", 5, "again", tick())).contains(four);
        assertThat(engine.join(show, "four", 5, "and again", tick())).isEqualTo(four);

        List.of(1, 2, 3, 4).forEach(this::cancel);
        assertThat(openOffer(four).seats()).isEqualTo(seats(1, 4));
    }

    /** 일마다 시각이 달라야 한다. 검사기는 시각이 같은 일을 한 트랜잭션으로 본다. */
    private Instant tick() {
        now = now.plusMillis(1);
        return now;
    }

    private Waiting join(String userId, int partySize) {
        return engine.joinIfNothingFits(show, userId, partySize, "1", tick()).orElseThrow();
    }

    /** 처음 예매한 사람이 통째로 취소한다. {@code first}는 그 예매의 첫 좌석이다. */
    private void cancel(int first) {
        Assignment ticket = store.snapshot().assignments().stream().filter(assignment ->
                assignment.waitingId() == null && assignment.seats().first() == first).findFirst().orElseThrow();
        engine.cancel(show, ticket.id(), ticket.userId(), tick());
    }

    private void decline(Waiting waiting) {
        engine.decline(show, openOffer(waiting).id(), waiting.userId(), tick());
    }

    private Assignment openOffer(Waiting waiting) {
        return store.findOpenOffer(waiting.id()).orElseThrow();
    }

    private static SeatBlock seats(int first, int count) {
        return new SeatBlock(first, count);
    }
}
