package com.seatrelay.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.TestcontainersConfiguration;
import com.seatrelay.relay.Match;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 다음 사람을 고르는 일은 공연 잠금을 쥔 채로 한다. 무엇을 고르는지는 다른 테스트가 보고, 여기서는 몇 줄을 읽는지 본다. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class NextMatchTest {

    @Autowired
    JdbcClient jdbc;
    @Autowired
    ShowStore shows;
    @Autowired
    JdbcRelayStore store;
    @Autowired
    PlatformTransactionManager transactionManager;

    /** PostgreSQL은 통계를 보고 계획을 고르는데, 사람들이 한꺼번에 빠져나간 뒤에는 통계가 한동안 낡아 있다. */
    @Test
    void findingTheNextPersonDoesNotReadThePeopleWhoLeft() {
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            jdbc.sql("SET LOCAL transaction_timeout = 0").update();
            long showId = shows.createSoldOut("long line", Instant.now().plus(Duration.ofDays(1)), 1, 3);
            jdbc.sql("""
                            INSERT INTO waitings (show_id, user_id, status, joined_at)
                            SELECT :showId, 'user-' || n, 'WAITING', clock_timestamp()
                            FROM generate_series(1, 20000) n
                            """).param("showId", showId).update();
            jdbc.sql("ANALYZE waitings").update();
            long next = jdbc.sql("SELECT id FROM waitings WHERE show_id = :showId AND user_id = 'user-15001'")
                    .param("showId", showId).query(Long.class).single();
            jdbc.sql("""
                            UPDATE waitings SET status = 'LEFT', ended_at = clock_timestamp()
                            WHERE show_id = :showId AND id < :next
                            """).param("showId", showId).param("next", next).update();
            jdbc.sql("UPDATE seats SET empty_since = clock_timestamp() WHERE show_id = :showId")
                    .param("showId", showId).update();

            long before = waitingsRead();
            Optional<Match> match = store.nextMatch(showId);

            assertThat(match.orElseThrow().waiting().id()).isEqualTo(next);
            assertThat(waitingsRead() - before).isLessThan(10);
            transaction.setRollbackOnly();
        });
    }

    /** 이 트랜잭션이 읽은 대기의 수. 테이블을 다 훑은 것은 seq_tup_read에, 인덱스를 타고 읽은 것은 idx_tup_fetch에 쌓인다. */
    private long waitingsRead() {
        return jdbc.sql("SELECT seq_tup_read + idx_tup_fetch FROM pg_stat_xact_user_tables WHERE relname = 'waitings'")
                .query(Long.class).single();
    }
}
