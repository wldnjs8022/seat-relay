package com.seatrelay.store;

import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.Match;
import com.seatrelay.relay.RelayStore;
import com.seatrelay.relay.Waiting;
import com.seatrelay.relay.WaitingStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.stereotype.Repository;

/**
 * PostgreSQL 저장소. 부르는 쪽이 이미 공연 잠금({@link ShowLock})을 쥐고 있으므로 행을 따로 잠그지 않는다.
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
    public boolean hasEmptySeat(long showId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM seats WHERE show_id = :showId AND empty_since IS NOT NULL)")
                .param("showId", showId)
                .query(Boolean.class)
                .single();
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
    public Waiting joinLine(long showId, String userId, String requestId, Instant now) {
        // 같은 사람의 등록 둘이 겹치면(버튼 두 번 누르기) 뒤의 것은 앞의 것이 커밋하기를 기다렸다가 아무것도 넣지 않는다.
        Waiting joined = jdbc.sql("""
                        INSERT INTO waitings (show_id, user_id, status, joined_at)
                        VALUES (:showId, :userId, 'WAITING', :now)
                        ON CONFLICT DO NOTHING
                        RETURNING *
                        """)
                .param("showId", showId)
                .param("userId", userId)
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
     * 줄의 앞사람부터 보면서 받을 수 있는 가장 오래 빈 좌석을 찾는다. 빈 좌석마다 줄을 앞에서부터 훑으면 뜻은 같지만, 앞에서 3만 명이 빠져나간
     * 줄에 좌석 300개가 비었을 때 2초가 걸렸다. 마지막 EXISTS는 빈 좌석이 없을 때 줄을 끝까지 훑지 않게 한다.
     */
    @Override
    public Optional<Match> nextMatch(long showId) {
        return jdbc.sql("""
                        SELECT seat.id AS seat_id, w.*
                        FROM waitings w
                        CROSS JOIN LATERAL (
                            SELECT s.id FROM seats s
                            WHERE s.show_id = w.show_id AND s.empty_since IS NOT NULL
                              AND NOT EXISTS (SELECT 1 FROM assignments a WHERE a.seat_id = s.id AND a.waiting_id = w.id)
                            ORDER BY s.empty_since, s.id
                            LIMIT 1
                        ) seat
                        WHERE w.show_id = :showId AND w.status = 'WAITING'
                          AND EXISTS (SELECT 1 FROM seats WHERE show_id = :showId AND empty_since IS NOT NULL)
                        ORDER BY w.id
                        LIMIT 1
                        """)
                .param("showId", showId)
                .query((rs, row) -> new Match(rs.getLong("seat_id"), waiting(rs, row)))
                .optional();
    }

    @Override
    public void offer(Match match, Instant now, Instant expiresAt) {
        Waiting waiting = match.waiting();
        changeOne(jdbc.sql("UPDATE seats SET empty_since = NULL WHERE id = :seatId AND empty_since IS NOT NULL")
                .param("seatId", match.seatId()));
        changeOne(jdbc.sql("""
                        UPDATE waitings SET status = 'OFFERED', offers = offers + 1
                        WHERE id = :waitingId AND status = 'WAITING'
                        """)
                .param("waitingId", waiting.id()));
        changeOne(jdbc.sql("""
                        INSERT INTO assignments (show_id, seat_id, waiting_id, user_id, status, offered_at, expires_at)
                        VALUES (:showId, :seatId, :waitingId, :userId, 'OFFERED', :now, :expiresAt)
                        """)
                .param("showId", waiting.showId())
                .param("seatId", match.seatId())
                .param("waitingId", waiting.id())
                .param("userId", waiting.userId())
                .param("now", utc(now))
                .param("expiresAt", utc(expiresAt)));
    }

    @Override
    public Assignment extend(Assignment offer, Instant expiresAt) {
        return jdbc.sql("UPDATE assignments SET expires_at = :expiresAt WHERE id = :id AND status = 'OFFERED' RETURNING *")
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
        leaveLine(offer.waitingId(), WaitingStatus.SEATED, now);
    }

    @Override
    public void release(Assignment assignment, AssignmentStatus endedAs, Instant now) {
        changeOne(jdbc.sql("""
                        UPDATE assignments SET status = :endedAs, ended_at = :now
                        WHERE id = :id AND status = :status
                        """)
                .param("id", assignment.id())
                .param("status", assignment.status().name())
                .param("endedAs", endedAs.name())
                .param("now", utc(now)));
        changeOne(jdbc.sql("UPDATE seats SET empty_since = :now WHERE id = :seatId AND empty_since IS NULL")
                .param("seatId", assignment.seatId())
                .param("now", utc(now)));
    }

    @Override
    public void returnToLine(long waitingId) {
        changeOne(jdbc.sql("UPDATE waitings SET status = 'WAITING' WHERE id = :id AND status = 'OFFERED'")
                .param("id", waitingId));
    }

    @Override
    public void leaveLine(long waitingId, WaitingStatus endedAs, Instant now) {
        changeOne(jdbc.sql("""
                        UPDATE waitings SET status = :endedAs, ended_at = :now
                        WHERE id = :id AND status IN ('WAITING', 'OFFERED')
                        """)
                .param("id", waitingId)
                .param("endedAs", endedAs.name())
                .param("now", utc(now)));
    }

    private static void changeOne(StatementSpec statement) {
        int changed = statement.update();
        if (changed != 1) {
            throw new IllegalStateException("Expected to change exactly one row but changed " + changed
                    + "; the show lock was probably not held");
        }
    }

    static Waiting waiting(ResultSet rs, int row) throws SQLException {
        return new Waiting(rs.getLong("id"), rs.getLong("show_id"), rs.getString("user_id"),
                WaitingStatus.valueOf(rs.getString("status")), rs.getInt("offers"), instant(rs, "joined_at"),
                instant(rs, "ended_at"));
    }

    static Assignment assignment(ResultSet rs, int row) throws SQLException {
        return new Assignment(rs.getLong("id"), rs.getLong("show_id"), rs.getLong("seat_id"),
                rs.getObject("waiting_id", Long.class), rs.getString("user_id"),
                AssignmentStatus.valueOf(rs.getString("status")), instant(rs, "offered_at"), instant(rs, "expires_at"),
                instant(rs, "confirmed_at"), instant(rs, "ended_at"));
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
