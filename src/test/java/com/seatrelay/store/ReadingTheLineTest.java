package com.seatrelay.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.TestcontainersConfiguration;
import com.seatrelay.relay.Candidate;
import com.seatrelay.relay.Windows;
import com.seatrelay.store.BoardReader.Board;
import com.seatrelay.store.BoardReader.SeatState;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 빈 좌석을 나눠 주는 일은 공연 잠금을 쥔 채로 한다. 누구에게 주는지는 다른 테스트가 보고, 여기서는 줄이 길어도 몇 줄만 읽는지 본다. 알림을 찾는
 * 일도 서버마다 0.5초에 한 번씩 돌므로 함께 본다.
 *
 * <p>PostgreSQL은 통계를 보고 계획을 고르는데, 줄이 갑자기 바뀐 뒤에는 통계가 한동안 낡아 있다. 그래서 통계를 낸 뒤에 줄을 바꾼다.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ReadingTheLineTest {

    private static final int LONG_LINE = 20_000;
    private static final int PAGE = 50;
    /** 여러 번 부르면 드라이버와 PostgreSQL이 값을 모르는 채로 세운 계획을 다시 쓰기 시작한다. 그 계획도 보려면 열한 번은 넘어야 한다. */
    private static final int CALLS = 12;

    @Autowired
    JdbcClient jdbc;
    @Autowired
    ShowStore shows;
    @Autowired
    JdbcRelayStore store;
    @Autowired
    NoticeStore notices;
    @Autowired
    BoardReader boards;
    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void peopleWhoLeftAreNotRead() {
        inAShow(showId -> {
            join(showId, "early", 1, LONG_LINE);
            join(showId, "late", 1, PAGE);
            jdbc.sql("ANALYZE waitings").update();
            jdbc.sql("""
                            UPDATE waitings SET status = 'LEFT', ended_at = clock_timestamp()
                            WHERE show_id = :showId AND user_id LIKE 'early%'
                            """).param("showId", showId).update();

            List<Candidate> line = readingAtMost(PAGE, "waitings", () -> store.findInLine(showId, 1, 0, PAGE));

            assertThat(line).hasSize(PAGE).allSatisfy(next -> assertThat(next.waiting().userId()).startsWith("late"));
        });
    }

    /** 통계를 낼 때는 모두 혼자였다. 그 뒤로, 앉을 수 있는 인원보다 한 명 많은 일행이 앞에 길게 섰다. */
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void partiesThatCannotSitAreNotRead(int seatsSideBySide) {
        inAShow(showId -> {
            join(showId, "alone", 1, 1);
            jdbc.sql("ANALYZE waitings").update();
            join(showId, "too-many", seatsSideBySide + 1, LONG_LINE);
            join(showId, "behind", seatsSideBySide, 1);

            List<Candidate> line = readingAtMost(2, "waitings", () -> store.findInLine(showId, seatsSideBySide, 0, PAGE));

            assertThat(line).extracting(next -> next.waiting().userId()).containsExactly("alone-1", "behind-1");
        });
    }

    @Test
    void seatsThatAreTakenAreNotRead() {
        inAShow(showId -> {
            jdbc.sql("""
                            INSERT INTO seats (show_id, label, position)
                            SELECT :showId, 'far-' || n, 100000 + n FROM generate_series(1, 10000) n
                            """).param("showId", showId).update();
            jdbc.sql("ANALYZE seats").update();
            jdbc.sql("UPDATE seats SET empty_since = clock_timestamp() WHERE show_id = :showId AND position IN (1001, 109999)")
                    .param("showId", showId).update();

            assertThat(readingAtMost(2, "seats", () -> store.findEmptySeats(showId)).navigableKeySet())
                    .containsExactly(1001, 109999);
        });
    }

    /** 현황은 잠그지 않고 읽지만 화면마다 1초에 한 번 읽는다. 통계를 낸 뒤에 생긴 공연이라고 좌석마다 배정을 모두 다시 읽으면 백만 행이 넘는다. */
    @Test
    void theBoardOfANewShowDoesNotReadEveryAssignmentForEverySeat() {
        inAShow(showId -> {
            jdbc.sql("ANALYZE seats, assignments").update();
            long newer = shows.createSoldOut("newer", Instant.now().plus(Duration.ofDays(1)), 26, 40);

            Board board = readingAtMost(10 * 26 * 40, "assignments", () -> boards.board(newer).orElseThrow());

            assertThat(board.seats()).hasSize(26 * 40).allMatch(seat -> seat.state() == SeatState.TAKEN);
        });
    }

    /** 이미 알리고 답을 기다리는 제안이 만 개 있다. 통계를 낸 뒤에 셋을 새로 제안했다. */
    @Test
    void offersThatWereToldAreNotRead() {
        inAShow(showId -> {
            offerSeats(showId, "told", 100_000, 10_000, true);
            jdbc.sql("ANALYZE assignments").update();
            offerSeats(showId, "new", 200_000, 3, false);

            for (int i = 1; i <= CALLS; i++) {
                long before = rowsRead("assignments");
                List<Notice> due = notices.claim(PAGE, Windows.fixed(Duration.ofMinutes(10)));

                assertThat(due).extracting(Notice::to).containsExactlyInAnyOrder("new-1", "new-2", "new-3");
                assertThat(rowsRead("assignments") - before).as("rows read by call " + i).isLessThanOrEqualTo(5 * due.size());
                jdbc.sql("UPDATE assignments SET notice_due_at = now(), notice_claimed_by = NULL WHERE id IN (:ids)")
                        .param("ids", due.stream().map(Notice::offerId).toList()).update();
            }
        });
    }

    /** 좌석을 새로 놓고 한 사람에게 하나씩 제안한다. */
    private void offerSeats(long showId, String name, int firstPosition, int people, boolean told) {
        jdbc.sql("""
                        WITH seat AS (
                            INSERT INTO seats (show_id, label, position)
                            SELECT :showId, :name || '-' || n, :firstPosition + n FROM generate_series(1, :people) n
                            RETURNING label, position),
                        person AS (
                            INSERT INTO waitings (show_id, user_id, party_size, status, offers, joined_at)
                            SELECT :showId, label, 1, 'OFFERED', 1, now() FROM seat
                            RETURNING id, user_id)
                        INSERT INTO assignments (show_id, first_position, seat_count, waiting_id, user_id, status, offered_at,
                                                 expires_at, notified_at)
                        SELECT :showId, position, 1, id, user_id, 'OFFERED', now(), now() + interval '1 hour',
                               CASE WHEN :told THEN now() END
                        FROM seat JOIN person ON label = user_id
                        """)
                .param("showId", showId).param("name", name).param("firstPosition", firstPosition).param("people", people)
                .param("told", told).update();
    }

    private void inAShow(LongConsumer test) {
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            jdbc.sql("SET LOCAL transaction_timeout = 0").update();
            test.accept(shows.createSoldOut("long line", Instant.now().plus(Duration.ofDays(1)), 1, 4));
            transaction.setRollbackOnly();
        });
    }

    private void join(long showId, String name, int partySize, int parties) {
        jdbc.sql("""
                        INSERT INTO waitings (show_id, user_id, party_size, status, joined_at)
                        SELECT :showId, :name || '-' || n, :partySize, 'WAITING', clock_timestamp()
                        FROM generate_series(1, :parties) n
                        """)
                .param("showId", showId).param("name", name).param("partySize", partySize).param("parties", parties).update();
    }

    private <T> T readingAtMost(int rows, String table, Supplier<T> call) {
        T result = null;
        for (int i = 1; i <= CALLS; i++) {
            long before = rowsRead(table);
            result = call.get();
            assertThat(rowsRead(table) - before).as("rows of " + table + " read by call " + i).isLessThanOrEqualTo(rows);
        }
        return result;
    }

    /** 이 트랜잭션이 읽은 행의 수. 테이블을 다 훑은 것은 seq_tup_read에, 인덱스를 타고 읽은 것은 idx_tup_fetch에 쌓인다. */
    private long rowsRead(String table) {
        return jdbc.sql("SELECT seq_tup_read + idx_tup_fetch FROM pg_stat_xact_user_tables WHERE relname = :table")
                .param("table", table).query(Long.class).single();
    }
}
