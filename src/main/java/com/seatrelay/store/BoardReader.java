package com.seatrelay.store;

import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.Show;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    /** 배정 하나의 좌석 이름. 좌석을 조인하면 배정이 좌석 수만큼 되풀이되므로 배열 하나로 모은다. */
    static final String LABELS = """
            (SELECT array_agg(s.label ORDER BY s.position) FROM seats s
             WHERE s.show_id = a.show_id AND s.position BETWEEN a.first_position AND a.last_position) AS labels
            """;

    public enum SeatState { TAKEN, OFFERED, EMPTY }

    /** @param waitingCount 줄에서 기다리는 팀의 수. {@value #COUNTED}이면 그보다 많을 수도 있다. */
    public record Board(Show show, Instant now, List<BoardSeat> seats, List<Person> line, int waitingCount,
            List<Move> moves) {
    }

    /**
     * @param assignmentId 좌석을 쥔 배정. 비어 있으면 null이다. 한 묶음의 좌석은 이 번호가 같다. waitingId와 expiresAt은 제안받은 좌석에만
     *     있다.
     * @param notifiedAt 알린 때. 제안했지만 아직 알리지 못했으면 null이다.
     */
    public record BoardSeat(long id, String label, SeatState state, Long assignmentId, String userId, Long waitingId,
            Instant offeredAt, Instant expiresAt, Instant notifiedAt) {
    }

    public record Person(long waitingId, String userId, int partySize) {
    }

    /** 배정에 일어난 일 하나. kind는 OFFERED, CONFIRMED, DECLINED, EXPIRED, CANCELLED다. */
    public record Move(Instant at, String kind, List<String> seats, Long waitingId, String userId) {
    }

    /** 좌석 하나를 거쳐 간 사람 하나. */
    public record Holder(long assignmentId, String status, Long waitingId, String userId, Instant from, Instant until) {
    }

    /**
     * 대기 하나의 지금 모습. offer는 답할 차례일 때만 있다.
     *
     * @param ahead 내 앞에서 기다리는 팀의 수. 제안을 쥔 팀은 세지 않는다. {@value #COUNTED}이면 그보다 많을 수도 있다.
     */
    public record Place(long waitingId, long showId, int partySize, String status, int ahead, OpenOffer offer,
            Instant now) {
    }

    /** @param last 거절하면 줄에서 빠지는 마지막 제안인가 */
    public record OpenOffer(long assignmentId, List<String> seats, Instant expiresAt, boolean last) {
    }

    /** 답하거나 취소한 배정의 지금 모습. */
    public record Answer(long assignmentId, List<String> seats, AssignmentStatus status) {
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

    /**
     * 좌석과 묶음을 따로 읽어 여기서 잇는다. SQL로 이으면 통계가 이 공연보다 낡았을 때 PostgreSQL이 좌석마다 모든 묶음을 다시 읽는 계획을
     * 고르기도 한다. 1,040석이면 2ms가 200ms가 된다.
     */
    private List<BoardSeat> seats(long showId) {
        Map<Integer, Assignment> held = new HashMap<>();
        jdbc.sql("SELECT * FROM assignments WHERE show_id = :showId AND status IN ('OFFERED', 'CONFIRMED')")
                .param("showId", showId)
                .query(JdbcRelayStore::assignment)
                .list()
                .forEach(block -> {
                    for (int position = block.seats().first(); position <= block.seats().last(); position++) {
                        held.put(position, block);
                    }
                });
        return jdbc.sql("SELECT id, label, position FROM seats WHERE show_id = :showId ORDER BY position")
                .param("showId", showId)
                .query((rs, row) -> seat(rs.getLong("id"), rs.getString("label"), held.get(rs.getInt("position"))))
                .list();
    }

    private static BoardSeat seat(long id, String label, Assignment holder) {
        if (holder == null) {
            return new BoardSeat(id, label, SeatState.EMPTY, null, null, null, null, null, null);
        }
        return new BoardSeat(id, label, holder.status() == AssignmentStatus.OFFERED ? SeatState.OFFERED : SeatState.TAKEN,
                holder.id(), holder.userId(), holder.waitingId(), holder.offeredAt(), holder.expiresAt(), holder.notifiedAt());
    }

    private List<Person> line(long showId) {
        return jdbc.sql("""
                        SELECT id, user_id, party_size FROM waitings
                        WHERE show_id = :showId AND status = 'WAITING' ORDER BY id LIMIT :limit
                        """)
                .param("showId", showId)
                .param("limit", LINE_SHOWN)
                .query((rs, row) -> new Person(rs.getLong("id"), rs.getString("user_id"), rs.getInt("party_size")))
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
                        SELECT m.at, m.kind, a.waiting_id, a.user_id, %s
                        FROM assignments a
                        CROSS JOIN LATERAL (VALUES
                            (1, 'OFFERED', a.offered_at),
                            (2, 'CONFIRMED', CASE WHEN a.waiting_id IS NOT NULL THEN a.confirmed_at END),
                            (3, a.status, a.ended_at)
                        ) AS m (step, kind, at)
                        WHERE a.show_id = :showId AND m.at IS NOT NULL
                        ORDER BY m.at DESC, a.id DESC, m.step DESC
                        LIMIT :limit
                        """.formatted(LABELS))
                .param("showId", showId)
                .param("limit", MOVES_SHOWN)
                .query((rs, row) -> new Move(JdbcRelayStore.instant(rs, "at"), rs.getString("kind"), labels(rs),
                        rs.getObject("waiting_id", Long.class), rs.getString("user_id")))
                .list();
    }

    /** 좌석이 처음 팔린 뒤로 거쳐 간 사람들. */
    public List<Holder> holders(long showId, long seatId) {
        return jdbc.sql("""
                        SELECT a.id, a.status, a.waiting_id, a.user_id, coalesce(a.offered_at, a.confirmed_at) AS since,
                               a.ended_at
                        FROM seats s
                        JOIN assignments a ON a.show_id = s.show_id
                                AND s.position BETWEEN a.first_position AND a.last_position
                        WHERE s.show_id = :showId AND s.id = :seatId
                        ORDER BY a.id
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
                        SELECT w.id, w.show_id, w.party_size, w.status, w.offers, clock_timestamp() AS now,
                               a.id AS assignment_id, a.expires_at, %s,
                               CASE WHEN w.status = 'WAITING' THEN
                                   (SELECT count(*) FROM
                                        (SELECT 1 FROM waitings ahead
                                         WHERE ahead.show_id = w.show_id AND ahead.status = 'WAITING' AND ahead.id < w.id
                                         LIMIT :most) counted)
                               ELSE 0 END AS ahead
                        FROM waitings w
                        LEFT JOIN assignments a ON a.waiting_id = w.id AND a.status = 'OFFERED'
                        WHERE w.id = :waitingId AND w.user_id = :userId
                        """.formatted(LABELS))
                .param("waitingId", waitingId)
                .param("userId", userId)
                .param("most", COUNTED)
                .query((rs, row) -> {
                    Long assignmentId = rs.getObject("assignment_id", Long.class);
                    OpenOffer offer = assignmentId == null ? null
                            : new OpenOffer(assignmentId, labels(rs), JdbcRelayStore.instant(rs, "expires_at"),
                                    rs.getInt("offers") >= maxOffers);
                    return new Place(rs.getLong("id"), rs.getLong("show_id"), rs.getInt("party_size"),
                            rs.getString("status"), rs.getInt("ahead"), offer, JdbcRelayStore.instant(rs, "now"));
                })
                .optional();
    }

    /** 배정의 좌석을 화면에 보이는 이름으로 바꾼다. */
    public Answer answer(Assignment assignment) {
        List<String> seats = jdbc.sql("""
                        SELECT label FROM seats
                        WHERE show_id = :showId AND position BETWEEN :first AND :last ORDER BY position
                        """)
                .param("showId", assignment.showId())
                .param("first", assignment.seats().first())
                .param("last", assignment.seats().last())
                .query(String.class)
                .list();
        return new Answer(assignment.id(), seats, assignment.status());
    }

    static List<String> labels(ResultSet rs) throws SQLException {
        return List.of((String[]) rs.getArray("labels").getArray());
    }
}
