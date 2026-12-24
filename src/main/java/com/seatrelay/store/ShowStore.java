package com.seatrelay.store;

import com.seatrelay.relay.SeatBlock;
import com.seatrelay.relay.Show;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 공연을 만들고 찾는다. */
@Repository
public class ShowStore {

    /** @param now 공연을 읽은 순간의 DB 시각 */
    public record ShowAt(Show show, Instant now) {
    }

    private final JdbcClient jdbc;

    public ShowStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** now()가 아니라 clock_timestamp()다. now()는 트랜잭션이 시작한 시각이라 잠금을 기다린 만큼 낡았다. */
    public Optional<ShowAt> findWithDbTime(long showId) {
        return jdbc.sql("SELECT *, clock_timestamp() AS now FROM shows WHERE id = :id")
                .param("id", showId)
                .query((rs, row) -> new ShowAt(show(rs, row), JdbcRelayStore.instant(rs, "now")))
                .optional();
    }

    static Show show(ResultSet rs, int row) throws SQLException {
        return new Show(rs.getLong("id"), rs.getString("title"), JdbcRelayStore.instant(rs, "offers_close_at"),
                rs.getInt("max_party"));
    }

    /**
     * 마감이 지났는데 아직 끝나지 않은 제안이 있는 공연. 오래 밀린 공연부터다.
     *
     * <p>여기서는 clock_timestamp()가 아니라 now()다. 트랜잭션 없이 도는 문장이라 now()도 지금이고, clock_timestamp()로는
     * PostgreSQL이 마감 인덱스를 범위로 읽지 못해 열린 제안을 모두 읽는다.
     */
    public List<Long> findIdsWithOverdueOffers() {
        return jdbc.sql("""
                        SELECT show_id FROM assignments
                        WHERE status = 'OFFERED' AND expires_at <= now()
                        GROUP BY show_id
                        ORDER BY min(expires_at)
                        """)
                .query(Long.class)
                .list();
    }

    /** 모두 한 장씩 사서 매진된 공연을 만든다. */
    @Transactional
    public long createSoldOut(String title, Instant offersCloseAt, int rows, int seatsPerRow) {
        return createSoldOut(title, offersCloseAt, rows, seatsPerRow, List.of(1));
    }

    /**
     * 매진된 공연을 만든다. 예매마다 확정된 배정이 하나씩 있고, 산 사람의 이름은 첫 좌석에서 딴다(buyer-A1, buyer-A3, ...).
     *
     * @param bookings 예매 하나가 산 좌석의 수. 줄마다 왼쪽부터 이 차례로 되풀이하고, 줄의 끝에서는 남은 만큼만 산다.
     */
    @Transactional
    public long createSoldOut(String title, Instant offersCloseAt, int rows, int seatsPerRow, List<Integer> bookings) {
        long showId = jdbc.sql("""
                        INSERT INTO shows (title, offers_close_at, max_party)
                        VALUES (:title, :closeAt, least(:seatsPerRow, 4))
                        RETURNING id
                        """)
                .param("title", title)
                .param("closeAt", JdbcRelayStore.utc(offersCloseAt))
                .param("seatsPerRow", seatsPerRow)
                .query(Long.class)
                .single();
        // 줄이 바뀌면 위치가 천 단위로 뛴다. 그래서 어느 묶음도 다음 줄로 넘어가지 않는다.
        jdbc.sql("""
                        INSERT INTO seats (show_id, label, position)
                        SELECT :showId, chr(64 + r) || n, r * 1000 + n
                        FROM generate_series(1, :rows) r, generate_series(1, :seatsPerRow) n
                        ORDER BY r, n
                        """)
                .param("showId", showId)
                .param("rows", rows)
                .param("seatsPerRow", seatsPerRow)
                .update();
        List<SeatBlock> row = split(seatsPerRow, bookings);
        jdbc.sql("""
                        INSERT INTO assignments (show_id, first_position, seat_count, user_id, status, confirmed_at)
                        SELECT s.show_id, s.position, b.count, 'buyer-' || s.label, 'CONFIRMED', clock_timestamp()
                        FROM generate_series(1, :rows) r
                        CROSS JOIN unnest(:firsts::int[], :counts::int[]) AS b (first, count)
                        JOIN seats s ON s.show_id = :showId AND s.position = r * 1000 + b.first
                        ORDER BY s.position
                        """)
                .param("showId", showId)
                .param("rows", rows)
                .param("firsts", row.stream().mapToInt(SeatBlock::first).toArray())
                .param("counts", row.stream().mapToInt(SeatBlock::count).toArray())
                .update();
        return showId;
    }

    /** 한 줄을 예매로 나눈다. */
    private static List<SeatBlock> split(int seatsPerRow, List<Integer> bookings) {
        List<SeatBlock> blocks = new ArrayList<>();
        for (int seat = 1; seat <= seatsPerRow; seat = blocks.getLast().last() + 1) {
            int wanted = bookings.get(blocks.size() % bookings.size());
            blocks.add(new SeatBlock(seat, Math.min(wanted, seatsPerRow - seat + 1)));
        }
        return blocks;
    }
}
