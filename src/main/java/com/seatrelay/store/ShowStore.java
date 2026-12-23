package com.seatrelay.store;

import com.seatrelay.relay.Show;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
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
        return new Show(rs.getLong("id"), rs.getString("title"), JdbcRelayStore.instant(rs, "offers_close_at"));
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

    /** 매진된 공연을 만든다. 좌석마다 처음 예매한 사람(buyer-A1, buyer-A2, ...)의 확정된 배정이 하나씩 있다. */
    @Transactional
    public long createSoldOut(String title, Instant offersCloseAt, int rows, int seatsPerRow) {
        long showId = jdbc.sql("INSERT INTO shows (title, offers_close_at) VALUES (:title, :closeAt) RETURNING id")
                .param("title", title)
                .param("closeAt", JdbcRelayStore.utc(offersCloseAt))
                .query(Long.class)
                .single();
        jdbc.sql("""
                        INSERT INTO seats (show_id, label)
                        SELECT :showId, chr(64 + r) || n
                        FROM generate_series(1, :rows) r, generate_series(1, :seatsPerRow) n
                        ORDER BY r, n
                        """)
                .param("showId", showId)
                .param("rows", rows)
                .param("seatsPerRow", seatsPerRow)
                .update();
        jdbc.sql("""
                        INSERT INTO assignments (show_id, seat_id, user_id, status, confirmed_at)
                        SELECT show_id, id, 'buyer-' || label, 'CONFIRMED', clock_timestamp()
                        FROM seats WHERE show_id = :showId ORDER BY id
                        """)
                .param("showId", showId)
                .update();
        return showId;
    }
}
