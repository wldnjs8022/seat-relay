package com.seatrelay.store;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.seatrelay.IntegrationTest;
import java.time.Duration;
import java.time.Instant;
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
    long kim;
    long lee;
    long toKim;

    /** 좌석은 1001, 1002, 1003과 2001, 2002, 2003이고 모두 한 장씩 팔렸다. 1001과 1002가 취소됐고, 둘이 온 kim이 제안을 받았다. */
    @BeforeEach
    void aPartyOfTwoHoldsAnOfferAndLeeIsWaiting() {
        showId = aSoldOutShow();
        cancelTicket(1001);
        cancelTicket(1002);
        kim = putInLine(showId, "kim", 2, "OFFERED");
        lee = putInLine(showId, "lee", 1, "WAITING");
        toKim = offer(showId, 1001, 2, kim);
    }

    @Test
    void aSeatHasOneHolder() {
        assertRefused("assignments_one_live_per_seat", () -> offer(showId, 1003, 1, lee));
        // 묶음의 첫 좌석뿐 아니라 어느 좌석이 겹쳐도 막는다.
        assertRefused("assignments_one_live_per_seat", () -> offer(showId, 1001, 1, lee));
        assertRefused("assignments_one_live_per_seat", () -> offer(showId, 1002, 1, lee));
    }

    @Test
    void aPersonHoldsOneOffer() {
        assertRefused("assignments_one_open_offer_per_waiting", () -> {
            cancelTicket(2001);
            cancelTicket(2002);
            offer(showId, 2001, 2, kim);
        });
    }

    @Test
    void aSeatIsOfferedToTheSamePersonOnlyOnce() {
        assertRefused("assignments_never_same_seat_twice", () -> {
            declineByKim();
            offer(showId, 1001, 2, kim);
        });
        assertRefused("assignments_never_same_seat_twice", () -> {
            declineByKim();
            cancelTicket(1003);
            offer(showId, 1002, 2, kim);
        });
    }

    @Test
    void anOfferHasAsManySeatsAsThereArePeople() {
        cancelTicket(2001);
        cancelTicket(2002);
        assertRefused("as_many_seats_as_people", () -> offer(showId, 2001, 2, lee));
        assertRefused("as_many_seats_as_people", () -> {
            declineByKim();
            offer(showId, 2001, 1, kim);
        });
        assertRefused("as_many_seats_as_people", () -> update("UPDATE waitings SET party_size = 1 WHERE id = :id", kim));
        // 누구에게 하는지 적지 않은 제안은 인원과 견줄 수 없다.
        assertRefused("offer_has_waiting", () -> update("""
                INSERT INTO assignments (show_id, first_position, seat_count, user_id, status)
                VALUES (:id, 2001, 2, 'nobody', 'OFFERED')
                """, showId));
    }

    @Test
    void aPartyIsOneToFourPeople() {
        assertRefused("one_to_four_seats", () -> offer(showId, 1001, 0, lee));
        assertRefused("one_to_four_seats", () -> offer(showId, 1001, 5, lee));
        assertRefused("waitings_party_size_check", () -> putInLine(showId, "park", 0, "WAITING"));
        assertRefused("waitings_party_size_check", () -> putInLine(showId, "park", 5, "WAITING"));
        assertRefused("party_size", () -> update("""
                INSERT INTO waitings (show_id, user_id, status, joined_at) VALUES (:id, 'park', 'WAITING', now())
                """, showId));
        assertRefused("seat_count", () -> update("""
                INSERT INTO assignments (show_id, first_position, user_id, status, confirmed_at)
                VALUES (:id, 1001, 'park', 'CONFIRMED', now())
                """, showId));
        assertRefused("shows_max_party_check", () -> update("UPDATE shows SET max_party = 5 WHERE id = :id", showId));
    }

    @Test
    void aBlockStaysInsideItsRow() {
        cancelTicket(1003);
        cancelTicket(2001);
        long park = putInLine(showId, "park", 2, "WAITING");
        assertRefused("last_seat_exists", () -> offer(showId, 1003, 2, park));
        assertRefused("first_seat_exists", () -> offer(showId, 2000, 2, park));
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
        assertRefused("waitings_one_live_per_user", () -> putInLine(showId, "kim", 2, "WAITING"));
        assertRefused("waitings_one_live_per_user", () -> putInLine(showId, "lee", 3, "WAITING"));
    }

    @Test
    void peopleOfAnotherShowDoNotMix() {
        long otherShow = aSoldOutShow();
        jdbc.sql("UPDATE assignments SET status = 'CANCELLED', ended_at = now() WHERE show_id = :id")
                .param("id", otherShow).update();
        long park = putInLine(otherShow, "park", 1, "WAITING");

        assertRefused("as_many_seats_as_people", () -> offer(otherShow, 1001, 1, lee));
        offer(otherShow, 1001, 1, park);
    }

    private void assertRefused(String constraint, Runnable write) {
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> write.run()))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining('"' + constraint + '"');
    }

    private long aSoldOutShow() {
        return shows.createSoldOut("겨울 공연", Instant.now().plus(Duration.ofHours(2)), 2, 3);
    }

    private void cancelTicket(int position) {
        jdbc.sql("""
                        UPDATE assignments SET status = 'CANCELLED', ended_at = now()
                        WHERE show_id = :showId AND first_position = :position AND status = 'CONFIRMED'
                        """)
                .param("showId", showId).param("position", position).update();
    }

    private void declineByKim() {
        update("UPDATE assignments SET status = 'DECLINED', ended_at = now() WHERE id = :id", toKim);
    }

    private long putInLine(long showId, String userId, int partySize, String status) {
        return jdbc.sql("""
                        INSERT INTO waitings (show_id, user_id, party_size, status, joined_at)
                        VALUES (:showId, :userId, :partySize, :status, now()) RETURNING id
                        """)
                .param("showId", showId).param("userId", userId).param("partySize", partySize)
                .param("status", status).query(Long.class).single();
    }

    /** 스위퍼가 건드리지 않게 마감을 한 시간 뒤로 둔다. */
    private long offer(long showId, int first, int count, long waitingId) {
        return jdbc.sql("""
                        INSERT INTO assignments (show_id, first_position, seat_count, waiting_id, user_id, status, offered_at,
                                                 expires_at)
                        VALUES (:showId, :first, :count, :waitingId, 'someone', 'OFFERED', now(), now() + interval '1 hour')
                        RETURNING id
                        """)
                .param("showId", showId).param("first", first).param("count", count).param("waitingId", waitingId)
                .query(Long.class).single();
    }

    private void update(String sql, long id) {
        jdbc.sql(sql).param("id", id).update();
    }
}
