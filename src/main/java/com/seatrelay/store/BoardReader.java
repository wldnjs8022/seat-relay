package com.seatrelay.store;

import com.seatrelay.relay.Show;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 화면이 보여 줄 현황을 읽는다. 잠그지 않는다. */
@Repository
public class BoardReader {

    private static final int LINE_SHOWN = 30;
    private static final int MOVES_SHOWN = 40;
    /**
     * 줄 선 사람은 여기까지만 센다. 줄이 10만 명일 때 끝까지 세면 한 번에 4ms쯤 걸린다. 그중 천 명만 화면을 켜 두고 1초마다 물어도, CPU 두
     * 개를 준 DB가 세는 일로 바빠져서 마감이 지난 제안을 제때 넘기지 못했다.
     */
    private static final int COUNTED = 1000;

    public enum SeatState { TAKEN, OFFERED, EMPTY }

    /** @param waitingCount 줄에서 기다리는 사람의 수. {@value #COUNTED}이면 그보다 많을 수도 있다. */
    public record Board(Show show, Instant now, List<BoardSeat> seats, List<Person> line, int waitingCount,
            List<Move> moves) {
    }

    /** @param assignmentId 좌석을 쥔 배정. 비어 있으면 null이다. waitingId와 expiresAt은 제안받은 좌석에만 있다. */
    public record BoardSeat(long id, String label, SeatState state, Long assignmentId, String userId, Long waitingId,
            Instant offeredAt, Instant expiresAt) {
    }

    public record Person(long waitingId, String userId) {
    }

    /** 배정에 일어난 일 하나. kind는 OFFERED, CONFIRMED, DECLINED, EXPIRED, CANCELLED다. */
    public record Move(Instant at, String kind, String seat, Long waitingId, String userId) {
    }

    /** 좌석 하나를 거쳐 간 사람 하나. */
    public record Holder(long assignmentId, String status, Long waitingId, String userId, Instant from, Instant until) {
    }

    /**
     * 대기 하나의 지금 모습. offer는 답할 차례일 때만 있다.
     *
     * @param ahead 내 앞에 있는 사람의 수. {@value #COUNTED}이면 그보다 많을 수도 있다.
     */
    public record Place(long waitingId, long showId, String status, int ahead, OpenOffer offer, Instant now) {
    }

    /** @param last 거절하면 줄에서 빠지는 마지막 제안인가 */
    public record OpenOffer(long assignmentId, String seat, Instant expiresAt, boolean last) {
    }

    private final JdbcClient jdbc;
    private final ShowStore shows;
    private final int maxOffers;

    public BoardReader(JdbcClient jdbc, ShowStore shows, @Value("${relay.max-offers}") int maxOffers) {
        this.jdbc = jdbc;
        this.shows = shows;
        this.maxOffers = maxOffers;
    }

    public List<Show> shows() {
        return jdbc.sql("SELECT * FROM shows ORDER BY id DESC LIMIT 50").query(ShowStore::show).list();
    }

    /**
     * 공연 하나의 현황. 여러 문장으로 읽으므로 한 스냅숏(REPEATABLE READ)에서 읽는다. 그러지 않으면 문장 사이에 일어난 배정 때문에 "빈
     * 좌석과 받을 사람이 함께 있는" 있을 수 없는 모습이 보일 수 있다.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<Board> board(long showId) {
        return shows.findWithDbTime(showId).map(at -> new Board(at.show(), at.now(), seats(showId), line(showId),
                waitingCount(showId), moves(showId)));
    }

    private List<BoardSeat> seats(long showId) {
        return jdbc.sql("""
                        SELECT s.id, s.label, a.id AS assignment_id, a.status, a.user_id, a.waiting_id, a.offered_at,
                               a.expires_at
                        FROM seats s
                        LEFT JOIN assignments a ON a.seat_id = s.id AND a.status IN ('OFFERED', 'CONFIRMED')
                        WHERE s.show_id = :showId
                        ORDER BY s.id
                        """)
                .param("showId", showId)
                .query((rs, row) -> {
                    String status = rs.getString("status");
                    SeatState state = status == null ? SeatState.EMPTY
                            : status.equals("OFFERED") ? SeatState.OFFERED : SeatState.TAKEN;
                    return new BoardSeat(rs.getLong("id"), rs.getString("label"), state,
                            rs.getObject("assignment_id", Long.class), rs.getString("user_id"),
                            rs.getObject("waiting_id", Long.class), JdbcRelayStore.instant(rs, "offered_at"),
                            JdbcRelayStore.instant(rs, "expires_at"));
                })
                .list();
    }

    private List<Person> line(long showId) {
        return jdbc.sql("""
                        SELECT id, user_id FROM waitings
                        WHERE show_id = :showId AND status = 'WAITING' ORDER BY id LIMIT :limit
                        """)
                .param("showId", showId)
                .param("limit", LINE_SHOWN)
                .query((rs, row) -> new Person(rs.getLong("id"), rs.getString("user_id")))
                .list();
    }

    private int waitingCount(long showId) {
        return jdbc.sql("""
                        SELECT count(*) FROM
                            (SELECT 1 FROM waitings WHERE show_id = :showId AND status = 'WAITING' LIMIT :most) counted
                        """)
                .param("showId", showId)
                .param("most", COUNTED)
                .query(Integer.class)
                .single();
    }

    private List<Move> moves(long showId) {
        return jdbc.sql("""
                        SELECT m.at, m.kind, s.label, a.waiting_id, a.user_id
                        FROM assignments a
                        JOIN seats s ON s.id = a.seat_id
                        CROSS JOIN LATERAL (VALUES
                            (1, 'OFFERED', a.offered_at),
                            (2, 'CONFIRMED', CASE WHEN a.waiting_id IS NOT NULL THEN a.confirmed_at END),
                            (3, a.status, a.ended_at)
                        ) AS m (step, kind, at)
                        WHERE a.show_id = :showId AND m.at IS NOT NULL
                        ORDER BY m.at DESC, a.id DESC, m.step DESC
                        LIMIT :limit
                        """)
                .param("showId", showId)
                .param("limit", MOVES_SHOWN)
                .query((rs, row) -> new Move(JdbcRelayStore.instant(rs, "at"), rs.getString("kind"),
                        rs.getString("label"), rs.getObject("waiting_id", Long.class), rs.getString("user_id")))
                .list();
    }

    /** 좌석이 처음 팔린 뒤로 거쳐 간 사람들. */
    public List<Holder> holders(long showId, long seatId) {
        return jdbc.sql("""
                        SELECT id, status, waiting_id, user_id, coalesce(offered_at, confirmed_at) AS since, ended_at
                        FROM assignments
                        WHERE show_id = :showId AND seat_id = :seatId
                        ORDER BY id
                        """)
                .param("showId", showId)
                .param("seatId", seatId)
                .query((rs, row) -> new Holder(rs.getLong("id"), rs.getString("status"),
                        rs.getObject("waiting_id", Long.class), rs.getString("user_id"),
                        JdbcRelayStore.instant(rs, "since"), JdbcRelayStore.instant(rs, "ended_at")))
                .list();
    }

    /** 내 순번과 제안. 남의 대기면 없는 것으로 친다. */
    public Optional<Place> place(long waitingId, String userId) {
        return jdbc.sql("""
                        SELECT w.id, w.show_id, w.status, w.offers, clock_timestamp() AS now,
                               a.id AS assignment_id, s.label, a.expires_at,
                               CASE WHEN w.status = 'WAITING' THEN
                                   (SELECT count(*) FROM
                                        (SELECT 1 FROM waitings ahead
                                         WHERE ahead.show_id = w.show_id AND ahead.status = 'WAITING' AND ahead.id < w.id
                                         LIMIT :most) counted)
                               ELSE 0 END AS ahead
                        FROM waitings w
                        LEFT JOIN assignments a ON a.waiting_id = w.id AND a.status = 'OFFERED'
                        LEFT JOIN seats s ON s.id = a.seat_id
                        WHERE w.id = :waitingId AND w.user_id = :userId
                        """)
                .param("waitingId", waitingId)
                .param("userId", userId)
                .param("most", COUNTED)
                .query((rs, row) -> {
                    Long assignmentId = rs.getObject("assignment_id", Long.class);
                    OpenOffer offer = assignmentId == null ? null
                            : new OpenOffer(assignmentId, rs.getString("label"), JdbcRelayStore.instant(rs, "expires_at"),
                                    rs.getInt("offers") >= maxOffers);
                    return new Place(rs.getLong("id"), rs.getLong("show_id"), rs.getString("status"), rs.getInt("ahead"),
                            offer, JdbcRelayStore.instant(rs, "now"));
                })
                .optional();
    }
}
