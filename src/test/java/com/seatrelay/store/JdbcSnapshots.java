package com.seatrelay.store;

import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.relay.RelaySnapshot.Seat;
import com.seatrelay.relay.Show;
import org.springframework.jdbc.core.simple.JdbcClient;

/** PostgreSQL에서 공연 하나의 모든 행을 읽는다. 부하가 도는 중이면 REPEATABLE READ 트랜잭션 안에서 불러야 한 순간의 모습이 된다. */
public final class JdbcSnapshots {

    private JdbcSnapshots() {
    }

    public static RelaySnapshot read(JdbcClient jdbc, long showId) {
        return new RelaySnapshot(
                jdbc.sql("SELECT * FROM shows WHERE id = :id").param("id", showId)
                        .query((rs, row) -> new Show(rs.getLong("id"), rs.getString("title"),
                                JdbcRelayStore.instant(rs, "offers_close_at"))).single(),
                jdbc.sql("SELECT * FROM seats WHERE show_id = :id ORDER BY id").param("id", showId)
                        .query((rs, row) -> new Seat(rs.getLong("id"), JdbcRelayStore.instant(rs, "empty_since")))
                        .list(),
                jdbc.sql("SELECT * FROM waitings WHERE show_id = :id ORDER BY id").param("id", showId)
                        .query(JdbcRelayStore::waiting).list(),
                jdbc.sql("SELECT * FROM assignments WHERE show_id = :id ORDER BY id").param("id", showId)
                        .query(JdbcRelayStore::assignment).list());
    }
}
