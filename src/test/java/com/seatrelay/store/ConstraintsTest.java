package com.seatrelay.store;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.seatrelay.IntegrationTest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 공연 잠금을 잊거나 규칙을 잘못 고친 코드가 와도 DB가 마지막에 막는지 본다. 규칙을 거치지 않고 테이블에 바로 쓴다. */
@IntegrationTest
class ConstraintsTest {

    @Autowired
    JdbcClient jdbc;
    @Autowired
    ShowStore shows;
    @Autowired
    PlatformTransactionManager transactionManager;

    long showId;
    long offeredSeat;
    long soldSeat;
    long kim;
    long lee;
    long toKim;

    @BeforeEach
    void kimHoldsAnOfferAndLeeIsWaiting() {
        showId = aSoldOutShow();
        List<Long> seats = seatsOf(showId);
        offeredSeat = seats.getFirst();
        soldSeat = seats.getLast();
        kim = putInLine(showId, "kim", "OFFERED");
        lee = putInLine(showId, "lee", "WAITING");
        cancelTicket(offeredSeat);
        toKim = offer(showId, offeredSeat, kim);
    }

    @Test
    void aSeatHasOneHolder() {
        assertRefused("assignments_one_live_per_seat", () -> offer(showId, soldSeat, lee));
        assertRefused("assignments_one_live_per_seat", () -> offer(showId, offeredSeat, lee));
    }

    @Test
    void aPersonHoldsOneOffer() {
        assertRefused("assignments_one_open_offer_per_waiting", () -> {
            cancelTicket(soldSeat);
            offer(showId, soldSeat, kim);
        });
    }

    @Test
    void aSeatIsOfferedToTheSamePersonOnlyOnce() {
        assertRefused("assignments_never_same_seat_twice", () -> {
            update("UPDATE assignments SET status = 'DECLINED', ended_at = now() WHERE id = :id", toKim);
            offer(showId, offeredSeat, kim);
        });
    }

    @Test
    void anAnswerComesBeforeTheDeadlineAndAnExpiryAfterIt() {
        assertRefused("accepted_in_time", () ->
                update("UPDATE assignments SET status = 'CONFIRMED', confirmed_at = expires_at WHERE id = :id", toKim));
        assertRefused("declined_in_time", () ->
                update("UPDATE assignments SET status = 'DECLINED', ended_at = expires_at WHERE id = :id", toKim));
        assertRefused("expired_after_deadline", () -> update("""
                UPDATE assignments SET status = 'EXPIRED', ended_at = expires_at - interval '1 microsecond' WHERE id = :id
                """, toKim));
    }

    @Test
    void everyStatusComesWithItsTimes() {
        assertRefused("offer_has_deadline", () -> update("UPDATE assignments SET expires_at = NULL WHERE id = :id", toKim));
        assertRefused("confirmed_has_confirmed_at", () ->
                update("UPDATE assignments SET status = 'CONFIRMED' WHERE id = :id", toKim));
        assertRefused("confirmed_has_confirmed_at", () ->
                update("UPDATE assignments SET confirmed_at = now() WHERE id = :id", toKim));
        assertRefused("over_has_ended_at", () -> update("UPDATE assignments SET status = 'DECLINED' WHERE id = :id", toKim));
        assertRefused("over_has_ended_at", () -> update("UPDATE assignments SET ended_at = now() WHERE id = :id", toKim));
        assertRefused("over_has_ended_at", () -> update("UPDATE waitings SET status = 'LEFT' WHERE id = :id", lee));
    }

    @Test
    void aPersonStandsInALineOnlyOnce() {
        assertRefused("waitings_one_live_per_user", () -> putInLine(showId, "kim", "WAITING"));
        assertRefused("waitings_one_live_per_user", () -> putInLine(showId, "lee", "WAITING"));
    }

    @Test
    void seatsAndPeopleOfAnotherShowDoNotMix() {
        long otherShow = aSoldOutShow();
        long otherSeat = seatsOf(otherShow).getFirst();
        cancelTicket(otherSeat);
        long park = putInLine(otherShow, "park", "WAITING");

        assertRefused("assignments_show_id_seat_id_fkey", () -> offer(showId, otherSeat, lee));
        assertRefused("assignments_show_id_waiting_id_fkey", () -> offer(otherShow, otherSeat, lee));
        offer(otherShow, otherSeat, park);
    }

    private void assertRefused(String constraint, Runnable write) {
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> write.run()))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining('"' + constraint + '"');
    }

    private long aSoldOutShow() {
        return shows.createSoldOut("겨울 공연", Instant.now().plus(Duration.ofHours(2)), 1, 2);
    }

    private List<Long> seatsOf(long showId) {
        return jdbc.sql("SELECT id FROM seats WHERE show_id = :id ORDER BY id").param("id", showId).query(Long.class).list();
    }

    private void cancelTicket(long seatId) {
        update("UPDATE assignments SET status = 'CANCELLED', ended_at = now() WHERE seat_id = :id", seatId);
    }

    private long putInLine(long showId, String userId, String status) {
        return jdbc.sql("""
                        INSERT INTO waitings (show_id, user_id, status, joined_at)
                        VALUES (:showId, :userId, :status, now()) RETURNING id
                        """)
                .param("showId", showId).param("userId", userId).param("status", status).query(Long.class).single();
    }

    /** 스위퍼가 건드리지 않게 마감을 한 시간 뒤로 둔다. */
    private long offer(long showId, long seatId, long waitingId) {
        return jdbc.sql("""
                        INSERT INTO assignments (show_id, seat_id, waiting_id, user_id, status, offered_at, expires_at)
                        VALUES (:showId, :seatId, :waitingId, 'someone', 'OFFERED', now(), now() + interval '1 hour')
                        RETURNING id
                        """)
                .param("showId", showId).param("seatId", seatId).param("waitingId", waitingId).query(Long.class).single();
    }

    private void update(String sql, long id) {
        jdbc.sql(sql).param("id", id).update();
    }
}
