package com.seatrelay.store;

import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.Candidate;
import com.seatrelay.relay.RelayStore;
import com.seatrelay.relay.SeatBlock;
import com.seatrelay.relay.Waiting;
import com.seatrelay.relay.WaitingStatus;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.stereotype.Repository;

/**
 * PostgreSQL 저장소. 부르는 쪽이 이미 공연 잠금({@link ShowLock})을 쥐고 있으므로 행을 따로 잠그지 않는다. 공연 잠금 없이 배정을 고치는 것은
 * {@link NoticeStore}뿐이고, 왜 부딪히지 않는지도 거기에 적었다.
 *
 * <p>상태를 바꾸는 UPDATE에는 모두 지금 상태를 조건으로 단다. 공연 잠금이 있으면 늘 맞는 조건이지만, 잠금을 잊은 코드가 생겼을
 * 때 남의 결과를 조용히 덮어쓰지 않고 실패하게 한다.
 */
@Repository
public class JdbcRelayStore implements RelayStore {

    private final JdbcClient jdbc;

    public JdbcRelayStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Waiting> findWaiting(long waitingId) {
        return jdbc.sql("SELECT * FROM waitings WHERE id = :id")
                .param("id", waitingId)
                .query(JdbcRelayStore::waiting)
                .optional();
    }

    @Override
    public Optional<Assignment> findAssignment(long assignmentId) {
        return jdbc.sql("SELECT * FROM assignments WHERE id = :id")
                .param("id", assignmentId)
                .query(JdbcRelayStore::assignment)
                .optional();
    }

    @Override
    public Optional<Assignment> findOpenOffer(long waitingId) {
        return jdbc.sql("SELECT * FROM assignments WHERE waiting_id = :waitingId AND status = 'OFFERED'")
                .param("waitingId", waitingId)
                .query(JdbcRelayStore::assignment)
                .optional();
    }

    @Override
    public List<Assignment> findOverdueOffers(long showId, Instant now, int limit) {
        return jdbc.sql("""
                        SELECT * FROM assignments
                        WHERE show_id = :showId AND status = 'OFFERED' AND expires_at <= :now
                        ORDER BY expires_at, id
                        LIMIT :limit
                        """)
                .param("showId", showId)
                .param("now", utc(now))
                .param("limit", limit)
                .query(JdbcRelayStore::assignment)
                .list();
    }

    @Override
    public NavigableMap<Integer, Instant> findEmptySeats(long showId) {
        NavigableMap<Integer, Instant> emptySince = new TreeMap<>();
        jdbc.sql("SELECT position, empty_since FROM seats WHERE show_id = :showId AND empty_since IS NOT NULL")
                .param("showId", showId)
                .query(rs -> {
                    emptySince.put(rs.getInt("position"), instant(rs, "empty_since"));
                });
        return emptySince;
    }

    /**
     * 가장 큰 인원은 값으로 넘기지 않고 문장에 적는다. 그래야 PostgreSQL이 그 인원까지만 담은 부분 인덱스(V2의 waitings_line_1부터 3까지)를
     * 언제나 쓸 수 있다. 앉을 수 없는 일행이 앞에 수만 팀 서 있어도 읽지 않는다.
     */
    @Override
    public List<Candidate> findInLine(long showId, int maxParty, long after, int limit) {
        return jdbc.sql("""
                        SELECT w.*, CASE WHEN offers > 0 THEN
                                        ARRAY(SELECT first_position FROM assignments WHERE waiting_id = w.id) END AS offered
                        FROM waitings w
                        WHERE show_id = :showId AND status = 'WAITING' AND party_size <= %d AND id > :after
                        ORDER BY id
                        LIMIT :limit
                        """.formatted(maxParty))
                .param("showId", showId)
                .param("after", after)
                .param("limit", limit)
                .query(JdbcRelayStore::candidate)
                .list();
    }

    @Override
    public Optional<Waiting> findByRequest(long showId, String userId, String requestId) {
        return jdbc.sql("""
                        SELECT w.*
                        FROM join_requests r
                        JOIN waitings w ON w.show_id = r.show_id AND w.id = r.waiting_id
                        WHERE r.show_id = :showId AND r.user_id = :userId AND r.request_id = :requestId
                        """)
                .param("showId", showId)
                .param("userId", userId)
                .param("requestId", requestId)
                .query(JdbcRelayStore::waiting)
                .optional();
    }

    @Override
    public Optional<Waiting> findLive(long showId, String userId) {
        return jdbc.sql("""
                        SELECT * FROM waitings
                        WHERE show_id = :showId AND user_id = :userId AND status IN ('WAITING', 'OFFERED')
                        """)
                .param("showId", showId)
                .param("userId", userId)
                .query(JdbcRelayStore::waiting)
                .optional();
    }

    @Override
    public Waiting joinLine(long showId, String userId, int partySize, String requestId, Instant now) {
        // 같은 사람의 등록 둘이 겹치면(버튼 두 번 누르기) 뒤의 것은 앞의 것이 커밋하기를 기다렸다가 아무것도 넣지 않는다.
        Waiting joined = jdbc.sql("""
                        INSERT INTO waitings (show_id, user_id, party_size, status, joined_at)
                        VALUES (:showId, :userId, :partySize, 'WAITING', :now)
                        ON CONFLICT DO NOTHING
                        RETURNING *
                        """)
                .param("showId", showId)
                .param("userId", userId)
                .param("partySize", partySize)
                .param("now", utc(now))
                .query(JdbcRelayStore::waiting)
                .optional()
                .or(() -> findLive(showId, userId))
                .orElseThrow();
        rememberRequest(requestId, joined);
        return joined;
    }

    @Override
    public void rememberRequest(String requestId, Waiting waiting) {
        // 같은 요청 둘이 겹쳤으면 앞의 것이 벌써 같은 답을 적었다.
        jdbc.sql("""
                        INSERT INTO join_requests (show_id, user_id, request_id, waiting_id)
                        VALUES (:showId, :userId, :requestId, :waitingId)
                        ON CONFLICT DO NOTHING
                        """)
                .param("showId", waiting.showId())
                .param("userId", waiting.userId())
                .param("requestId", requestId)
                .param("waitingId", waiting.id())
                .update();
    }

    /**
     * 좌석부터 바꾸고 배정을 적는다. 잠금을 잊은 코드 둘이 겹치면 좌석의 행에서 하나가 기다렸다가 실패한다. 배정부터 적으면 둘이 먼저 적고 나서
     * 서로를 기다리느라 교착이 된다. 제외 제약은 유니크 인덱스와 달리 적은 뒤에 견주기 때문이다.
     */
    @Override
    public void offer(Waiting waiting, SeatBlock seats, Instant now, Instant expiresAt) {
        change(seats.count(), jdbc.sql("""
                        UPDATE seats SET empty_since = NULL
                        WHERE show_id = :showId AND position BETWEEN :first AND :last AND empty_since IS NOT NULL
                        """)
                .param("showId", waiting.showId())
                .param("first", seats.first())
                .param("last", seats.last()));
        changeOne(jdbc.sql("""
                        UPDATE waitings SET status = 'OFFERED', offers = offers + 1
                        WHERE id = :waitingId AND status = 'WAITING'
                        """)
                .param("waitingId", waiting.id()));
        changeOne(jdbc.sql("""
                        INSERT INTO assignments (show_id, first_position, seat_count, waiting_id, user_id, status, offered_at,
                                                 expires_at)
                        VALUES (:showId, :first, :count, :waitingId, :userId, 'OFFERED', :now, :expiresAt)
                        """)
                .param("showId", waiting.showId())
                .param("first", seats.first())
                .param("count", seats.count())
                .param("waitingId", waiting.id())
                .param("userId", waiting.userId())
                .param("now", utc(now))
                .param("expiresAt", utc(expiresAt)));
    }

    @Override
    public Assignment extend(Assignment offer, Instant expiresAt) {
        return jdbc.sql("""
                        UPDATE assignments SET expires_at = :expiresAt, notified_at = NULL, notice_due_at = offered_at
                        WHERE id = :id AND status = 'OFFERED'
                        RETURNING *
                        """)
                .param("id", offer.id())
                .param("expiresAt", utc(expiresAt))
                .query(JdbcRelayStore::assignment)
                .single();
    }

    @Override
    public void confirm(Assignment offer, Instant now) {
        changeOne(jdbc.sql("""
                        UPDATE assignments SET status = 'CONFIRMED', confirmed_at = :now
                        WHERE id = :id AND status = 'OFFERED'
                        """)
                .param("id", offer.id())
                .param("now", utc(now)));
        leaveLine(offer.waitingId(), WaitingStatus.OFFERED, WaitingStatus.SEATED, now);
    }

    @Override
    public Assignment release(Assignment assignment, AssignmentStatus endedAs, Instant now) {
        Assignment ended = jdbc.sql("""
                        UPDATE assignments SET status = :endedAs, ended_at = :now
                        WHERE id = :id AND status = :status
                        RETURNING *
                        """)
                .param("id", assignment.id())
                .param("status", assignment.status().name())
                .param("endedAs", endedAs.name())
                .param("now", utc(now))
                .query(JdbcRelayStore::assignment)
                .single();
        SeatBlock seats = assignment.seats();
        change(seats.count(), jdbc.sql("""
                        UPDATE seats SET empty_since = :now
                        WHERE show_id = :showId AND position BETWEEN :first AND :last AND empty_since IS NULL
                        """)
                .param("showId", assignment.showId())
                .param("first", seats.first())
                .param("last", seats.last())
                .param("now", utc(now)));
        return ended;
    }

    @Override
    public void returnToLine(long waitingId) {
        changeOne(jdbc.sql("UPDATE waitings SET status = 'WAITING' WHERE id = :id AND status = 'OFFERED'")
                .param("id", waitingId));
    }

    @Override
    public void leaveLine(long waitingId, WaitingStatus from, WaitingStatus endedAs, Instant now) {
        changeOne(jdbc.sql("UPDATE waitings SET status = :endedAs, ended_at = :now WHERE id = :id AND status = :from")
                .param("id", waitingId)
                .param("from", from.name())
                .param("endedAs", endedAs.name())
                .param("now", utc(now)));
    }

    private static void changeOne(StatementSpec statement) {
        change(1, statement);
    }

    private static void change(int rows, StatementSpec statement) {
        int changed = statement.update();
        if (changed != rows) {
            throw new IllegalStateException("Expected to change exactly " + rows + " row(s) but changed " + changed
                    + "; the show lock was probably not held");
        }
    }

    static Waiting waiting(ResultSet rs, int row) throws SQLException {
        return new Waiting(rs.getLong("id"), rs.getLong("show_id"), rs.getString("user_id"), rs.getInt("party_size"),
                WaitingStatus.valueOf(rs.getString("status")), rs.getInt("offers"), instant(rs, "joined_at"),
                instant(rs, "ended_at"));
    }

    private static Candidate candidate(ResultSet rs, int row) throws SQLException {
        Waiting waiting = waiting(rs, row);
        Array offered = rs.getArray("offered");
        return new Candidate(waiting, offered == null ? List.of() : Stream.of((Integer[]) offered.getArray())
                .map(first -> new SeatBlock(first, waiting.partySize())).toList());
    }

    static Assignment assignment(ResultSet rs, int row) throws SQLException {
        return new Assignment(rs.getLong("id"), rs.getLong("show_id"),
                new SeatBlock(rs.getInt("first_position"), rs.getInt("seat_count")),
                rs.getObject("waiting_id", Long.class), rs.getString("user_id"),
                AssignmentStatus.valueOf(rs.getString("status")), instant(rs, "offered_at"), instant(rs, "expires_at"),
                instant(rs, "notified_at"), instant(rs, "confirmed_at"), instant(rs, "ended_at"));
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    /** PostgreSQL 드라이버는 Instant를 바로 받지 않는다. */
    static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
