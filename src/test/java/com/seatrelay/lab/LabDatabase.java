package com.seatrelay.lab;

import com.seatrelay.FreshDatabase;
import com.seatrelay.TestcontainersConfiguration;
import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 실험 하나가 쓰는 데이터베이스와 그 연결 풀. PostgreSQL 컨테이너는 실험끼리 함께 쓴다.
 *
 * <p>커밋할 때 디스크에 쓰기를 기다리는 것(fsync)은 끄지 않는다. Testcontainers가 기본으로 끄는 것이라, 테스트의 DB와는 다르다.
 */
final class LabDatabase implements AutoCloseable {

    /** 로그 줄마다 데이터베이스 이름을 적게 해서, 함께 도는 실험끼리 섞이지 않게 센다. 그다음은 트랜잭션 번호다. 아직 아무것도 쓰지 않았으면 0이다. */
    private static final PostgreSQLContainer SERVER = new PostgreSQLContainer(TestcontainersConfiguration.POSTGRES_IMAGE)
            .withCommand("postgres", "-c", "log_line_prefix=%d %x ", "-c", "max_connections=200");

    static {
        // 생성자에서 켜면 나란히 시작한 실험 둘이 저마다 컨테이너를 켜려 든다.
        SERVER.start();
    }

    /** 판을 차리고 끝난 뒤 테이블을 읽는 데 쓴다. */
    final JdbcClient jdbc;
    /** 시험받는 서비스가 쓴다. 가끔 멈추게 했다면 이쪽만 멈춘다. */
    final JdbcClient serviceJdbc;
    final JdbcTransactionManager serviceTransactions;

    final String url;
    final String user;
    final String password;
    private final String name;
    private final HikariDataSource pool = new HikariDataSource();

    LabDatabase(String name, int connections) {
        this(name, connections, 0);
    }

    /** @param stutter 서비스가 SQL 하나를 보내기 전에 멈출 확률({@link StutteringDataSource}) */
    LabDatabase(String name, int connections, double stutter) {
        this.name = name;
        url = SERVER.getJdbcUrl().replaceFirst("/[^/?]+(\\?.*)?$", "/" + name + "$1");
        user = SERVER.getUsername();
        password = SERVER.getPassword();
        pool.setDataSource(FreshDatabase.create(SERVER.getJdbcUrl(), user, password, name));
        pool.setMaximumPoolSize(connections);
        pool.setMinimumIdle(connections);
        DataSource service = stutter == 0 ? pool : new StutteringDataSource(pool, stutter);
        jdbc = JdbcClient.create(pool);
        serviceJdbc = JdbcClient.create(service);
        serviceTransactions = new JdbcTransactionManager(service);
    }

    /** 연결을 모두 SERIALIZABLE로 연다. 트랜잭션마다 바꾸면 SQL이 둘씩 더 오간다. 데이터베이스를 처음 쓰기 전에 부른다. */
    void serializable() {
        pool.setTransactionIsolation("TRANSACTION_SERIALIZABLE");
    }

    /**
     * DB가 되돌린 트랜잭션.
     *
     * @param open 열려 있던 것 모두
     * @param written 그 가운데 이미 무언가를 쓴 것
     */
    record Cut(long open, long written) {
    }

    /** 트랜잭션을 연 채 멈춰서 DB가 연결을 끊은 것. */
    Cut cutByFreezes() {
        return cut("due to idle-in-transaction timeout");
    }

    /** 트랜잭션을 연 채 프로세스가 죽은 것. */
    Cut cutByKills() {
        return cut("unexpected EOF on client connection with an open transaction");
    }

    private Cut cut(String message) {
        List<String> lines =
                SERVER.getLogs().lines().filter(line -> line.startsWith(name + " ") && line.contains(message)).toList();
        return new Cut(lines.size(), lines.stream().filter(line -> !line.startsWith(name + " 0 ")).count());
    }

    /** 배정 테이블의 CHECK와 유니크 인덱스를 뺀다. 약속을 어기는 구현이 무엇을 어기는지 끝까지 보려는 것이다. */
    void dropConstraints() {
        for (String check : jdbc.sql("""
                        SELECT conname FROM pg_constraint WHERE conrelid = 'assignments'::regclass AND contype = 'c'
                        """).query(String.class).list()) {
            jdbc.sql("ALTER TABLE assignments DROP CONSTRAINT " + check).update();
        }
        for (String index : List.of("assignments_one_live_per_seat", "assignments_one_open_offer_per_waiting",
                "assignments_never_same_seat_twice")) {
            jdbc.sql("DROP INDEX " + index).update();
        }
        jdbc.sql("CREATE INDEX ON assignments (seat_id, waiting_id)").update();
    }

    @Override
    public void close() {
        pool.close();
    }
}
