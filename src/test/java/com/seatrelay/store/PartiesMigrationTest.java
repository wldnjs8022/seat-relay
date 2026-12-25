package com.seatrelay.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.seatrelay.FreshDatabase;
import com.seatrelay.IntegrationTest;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.RelayEngine;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.relay.SeatBlock;
import com.seatrelay.relay.Waiting;
import com.seatrelay.relay.Windows;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 한 사람에게 한 장씩만 주던 서버(V1)의 DB를 일행을 받고(V2) 알림을 보내는(V3) 서버의 것으로 옮긴다. */
@IntegrationTest
class PartiesMigrationTest {

    @Autowired
    PostgreSQLContainer postgres;

    /**
     * 릴레이가 한창인 공연이다. A1은 kim이 거절하고 lee가 받았다. A2는 kim에게 제안해 두었다. A3은 choi가 시간을 넘겨서 park에게 제안해
     * 두었다. 둘 다 답을 기다린다.
     */
    @Test
    void aRelayThatIsUnderWayGoesOnAfterTheMigration() {
        DataSource database = databaseOfV1("parties_migration");
        JdbcClient jdbc = JdbcClient.create(database);
        jdbc.sql("""
                        INSERT INTO shows (title, offers_close_at) VALUES ('under way', '2100-01-02Z'), ('largest', '2100-01-02Z');
                        INSERT INTO seats (show_id, label)
                        SELECT 1, chr(64 + r) || n FROM generate_series(1, 2) r, generate_series(1, 3) n ORDER BY r, n;
                        INSERT INTO seats (show_id, label)
                        SELECT 2, chr(64 + r) || n FROM generate_series(1, 26) r, generate_series(1, 40) n ORDER BY r, n;
                        INSERT INTO waitings (show_id, user_id, status, offers, joined_at, ended_at) VALUES
                            (1, 'kim', 'OFFERED', 2, '2100-01-01 10:01Z', NULL),
                            (1, 'lee', 'SEATED', 1, '2100-01-01 10:02Z', '2100-01-01 10:12Z'),
                            (1, 'choi', 'LAPSED', 1, '2100-01-01 10:03Z', '2100-01-01 10:25Z'),
                            (1, 'park', 'OFFERED', 1, '2100-01-01 10:04Z', NULL);
                        INSERT INTO assignments (show_id, seat_id, user_id, status, confirmed_at, ended_at) VALUES
                            (1, 1, 'buyer-A1', 'CANCELLED', '2100-01-01 10:00Z', '2100-01-01 10:10Z'),
                            (1, 2, 'buyer-A2', 'CANCELLED', '2100-01-01 10:00Z', '2100-01-01 10:13Z'),
                            (1, 3, 'buyer-A3', 'CANCELLED', '2100-01-01 10:00Z', '2100-01-01 10:14Z'),
                            (1, 4, 'buyer-B1', 'CONFIRMED', '2100-01-01 10:00Z', NULL),
                            (1, 5, 'buyer-B2', 'CONFIRMED', '2100-01-01 10:00Z', NULL),
                            (1, 6, 'buyer-B3', 'CONFIRMED', '2100-01-01 10:00Z', NULL);
                        INSERT INTO assignments (show_id, seat_id, waiting_id, user_id, status, offered_at, expires_at,
                                                 confirmed_at, ended_at) VALUES
                            (1, 1, 1, 'kim', 'DECLINED', '2100-01-01 10:10Z', '2100-01-01 10:20Z', NULL, '2100-01-01 10:11Z'),
                            (1, 1, 2, 'lee', 'CONFIRMED', '2100-01-01 10:11Z', '2100-01-01 10:21Z', '2100-01-01 10:12Z', NULL),
                            (1, 2, 1, 'kim', 'OFFERED', '2100-01-01 10:13Z', '2100-01-01 10:43Z', NULL, NULL),
                            (1, 3, 3, 'choi', 'EXPIRED', '2100-01-01 10:14Z', '2100-01-01 10:24Z', NULL, '2100-01-01 10:25Z'),
                            (1, 3, 4, 'park', 'OFFERED', '2100-01-01 10:25Z', '2100-01-01 10:55Z', NULL, NULL);
                        """).update();

        migrate(database);

        RelaySnapshot moved = JdbcSnapshots.read(jdbc, 1);
        onlyTheOldLapseLooksWrong(moved);
        assertThat(moved.assignments()).extracting(Assignment::seats).containsExactlyElementsOf(
                IntStream.of(1001, 1002, 1003, 2001, 2002, 2003, 1001, 1001, 1002, 1003, 1003)
                        .mapToObj(position -> new SeatBlock(position, 1)).toList());
        assertThat(moved.waitings()).hasSize(4).allSatisfy(waiting -> assertThat(waiting.partySize()).isEqualTo(1));
        assertThat(moved.show().maxParty()).isEqualTo(3);
        assertThat(JdbcSnapshots.read(jdbc, 2).show().maxParty()).isEqualTo(4);
        // 앞의 버전에는 알림이 없었다. 답을 기다리는 두 제안을 이제 알린다.
        assertThat(new NoticeStore(jdbc).claim(10, Windows.fixed(Duration.ofMinutes(10)))).extracting(Notice::to, Notice::seats)
                .containsExactlyInAnyOrder(tuple("kim", List.of("A2")), tuple("park", List.of("A3")));

        // 이어서 둘이 온 일행이 줄을 서고, 따로 팔렸던 두 자리가 모이자 한꺼번에 받는다.
        JdbcRelayStore store = new JdbcRelayStore(jdbc);
        RelayEngine engine = new RelayEngine(store, Windows.fixed(Duration.ofMinutes(10)), 2);
        Instant now = Instant.parse("2100-01-01T10:30:00Z");
        Waiting couple = engine.join(moved.show(), "couple", 2, "1", now);
        engine.cancel(moved.show(), 4, "buyer-B1", now.plusSeconds(1));
        assertThat(store.findOpenOffer(couple.id())).isEmpty();
        engine.cancel(moved.show(), 5, "buyer-B2", now.plusSeconds(2));
        assertThat(store.findOpenOffer(couple.id())).get().extracting(Assignment::seats).isEqualTo(new SeatBlock(2001, 2));
        onlyTheOldLapseLooksWrong(JdbcSnapshots.read(jdbc, 1));
    }

    /** 알림이 없던 때에 시간을 넘긴 choi는, 기록만 보면 알리지도 않고 줄에서 뺀 사람이다. */
    private static void onlyTheOldLapseLooksWrong(RelaySnapshot moved) {
        assertThat(RelayPromises.broken(moved, Duration.ZERO, 2)).singleElement().asString().startsWith("P10 waiting 3 ");
    }

    /** 이름으로 위치를 알 수 없는 좌석이 있으면 짐작해서 옮기지 않는다. */
    @Test
    void aSeatWithAnUnknownNameStopsTheMigrationBeforeAnythingChanges() {
        DataSource database = databaseOfV1("parties_migration_stops");
        JdbcClient jdbc = JdbcClient.create(database);
        jdbc.sql("""
                        INSERT INTO shows (title, offers_close_at) VALUES ('boxes', '2100-01-02Z');
                        INSERT INTO seats (show_id, label) VALUES (1, 'A1'), (1, '박스석');
                        """).update();

        assertThatThrownBy(() -> migrate(database)).isInstanceOf(FlywayException.class);

        assertThat(jdbc.sql("SELECT * FROM seats ORDER BY id").query().listOfRows())
                .allSatisfy(seat -> assertThat(seat).containsOnlyKeys("id", "show_id", "label", "empty_since"));
    }

    private DataSource databaseOfV1(String name) {
        DataSource created = FreshDatabase.createEmpty(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), name);
        Flyway.configure().dataSource(created).target("1").load().migrate();
        return created;
    }

    private static void migrate(DataSource database) {
        Flyway.configure().dataSource(database).load().migrate();
    }
}
