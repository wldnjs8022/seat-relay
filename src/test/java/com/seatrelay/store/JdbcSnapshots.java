package com.seatrelay.store;

import com.seatrelay.carrier.FakeCarrier;
import com.seatrelay.relay.RelayPromises.Delivered;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.relay.RelaySnapshot.Seat;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** {@link com.seatrelay.relay.RelayPromises}가 볼 것을 PostgreSQL과 가짜 통신사에서 읽는다. */
public final class JdbcSnapshots {

    private static final JsonMapper JSON = new JsonMapper();

    private JdbcSnapshots() {
    }

    /** 공연 하나의 모든 행. 부하가 도는 중이면 REPEATABLE READ 트랜잭션 안에서 불러야 한 순간의 모습이 된다. */
    public static RelaySnapshot read(JdbcClient jdbc, long showId) {
        return new RelaySnapshot(
                jdbc.sql("SELECT * FROM shows WHERE id = :id").param("id", showId)
                        .query(ShowStore::show).single(),
                jdbc.sql("SELECT * FROM seats WHERE show_id = :id ORDER BY position").param("id", showId)
                        .query((rs, row) -> new Seat(rs.getInt("position"), JdbcRelayStore.instant(rs, "empty_since")))
                        .list(),
                jdbc.sql("SELECT * FROM waitings WHERE show_id = :id ORDER BY id").param("id", showId)
                        .query(JdbcRelayStore::waiting).list(),
                jdbc.sql("SELECT * FROM assignments WHERE show_id = :id ORDER BY id").param("id", showId)
                        .query(JdbcRelayStore::assignment).list());
    }

    /** 통신사가 이 공연의 것으로 받아 둔 알림. 부하가 도는 중이면 {@link #read}보다 먼저 읽어야 아직 커밋하지 않은 제안의 알림을 놓치지 않는다. */
    public static List<Delivered> delivered(JdbcClient jdbc, long showId, FakeCarrier carrier) {
        Map<String, Integer> positions = jdbc.sql("SELECT label, position FROM seats WHERE show_id = :id").param("id", showId)
                .query((rs, row) -> Map.entry(rs.getString("label"), rs.getInt("position"))).list().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        return carrier.received().stream().filter(notice -> notice.show().equals(String.valueOf(showId))).map(notice -> {
            JsonNode body = JSON.readTree(notice.body());
            return new Delivered(Long.parseLong(notice.key().replaceFirst("-.*", "")), body.get("to").asString(),
                    body.get("seats").valueStream().map(seat -> positions.get(seat.asString())).collect(Collectors.toSet()),
                    Instant.parse(body.get("until").asString()));
        }).toList();
    }
}
