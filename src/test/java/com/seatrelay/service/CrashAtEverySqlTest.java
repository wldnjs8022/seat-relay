package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.seatrelay.FreshDatabase;
import com.seatrelay.IntegrationTest;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.relay.Waiting;
import com.seatrelay.relay.Windows;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

/**
 * 요청 하나가 DB에 보내는 것(SQL과 COMMIT) 사이의 모든 틈에서 서버를 죽여 보고, 멈춰도 본다. 죽였을 때는 틈마다 셋을 확인한다.
 *
 * <ol>
 *   <li>죽은 직후, 아무도 손대지 않은 DB에서 약속 P1~P5와 P7이 맞다. 복구할 것이 없다.</li>
 *   <li>DB는 그 요청을 아예 안 한 모습이거나 다 한 모습이다. 하다 만 모습은 없다.</li>
 *   <li>답을 못 받은 사람이 같은 요청을 다시 보내면, 한 번도 죽지 않았을 때와 같은 모습이 된다.</li>
 * </ol>
 */
@IntegrationTest
class CrashAtEverySqlTest {

    private static final OfferWindow LONG = window(Duration.ofMinutes(10));
    private static final OfferWindow SHORT = window(Duration.ofMillis(1));

    /** 멈춘 서버의 연결을 DB가 끊는 데 걸리는 시간. 진짜 서버는 1.5초다. */
    private static final String IDLE_TIMEOUT = "200ms";
    private static final Duration FREEZE = Duration.ofMillis(500);

    /** 요청마다 그 앞까지의 준비와 요청 자체. 좌석이 둘이고 따로 팔린 매진 공연에서 시작한다. */
    enum Request {
        JOIN_A_FULL_SHOW(LONG) {
            @Override
            void send(World world) {
                world.join("kim");
            }
        },
        JOIN_WHEN_A_SEAT_IS_EMPTY(LONG) {
            @Override
            void prepare(World world) {
                world.cancelFirstBuyer(0);
            }

            @Override
            void send(World world) {
                world.join("kim");
            }
        },
        CANCEL(LONG) {
            @Override
            void prepare(World world) {
                world.join("kim", "lee");
            }

            @Override
            void send(World world) {
                world.cancelFirstBuyer(0);
            }
        },
        ACCEPT(LONG) {
            @Override
            void prepare(World world) {
                CANCEL.prepare(world);
                CANCEL.send(world);
            }

            @Override
            void send(World world) {
                world.relay.accept(world.assignment(2).id(), "kim");
            }
        },
        DECLINE(LONG) {
            @Override
            void prepare(World world) {
                ACCEPT.prepare(world);
            }

            @Override
            void send(World world) {
                world.relay.decline(world.assignment(2).id(), "kim");
            }
        },
        LEAVE_WITH_AN_OFFER(LONG) {
            @Override
            void prepare(World world) {
                ACCEPT.prepare(world);
            }

            @Override
            void send(World world) {
                world.relay.leave(world.waiting(0).id(), "kim");
            }
        },
        LEAVE_THE_LINE(LONG) {
            @Override
            void prepare(World world) {
                world.join("kim", "lee");
            }

            @Override
            void send(World world) {
                world.relay.leave(world.waiting(0).id(), "kim");
            }
        },
        EXPIRE_TWO_AT_ONCE(SHORT) {
            @Override
            void prepare(World world) {
                world.join("kim", "lee");
                world.cancelFirstBuyer(0);
                world.cancelFirstBuyer(1);
                world.tellEveryone();
                LockSupport.parkNanos(Duration.ofMillis(2).toNanos());
            }

            @Override
            void send(World world) {
                world.relay.expireOverdue(world.showId, 10);
            }
        },
        /** 옆자리가 이미 비어 있다. 이 취소로 둘이 앉을 묶음이 갖춰진다. */
        CANCEL_THE_SECOND_SEAT_OF_A_PAIR(LONG) {
            @Override
            void prepare(World world) {
                world.joinAsPair("kim");
                world.cancelFirstBuyer(0);
            }

            @Override
            void send(World world) {
                world.cancelFirstBuyer(1);
            }
        },
        /** 둘이 거절한 묶음이 혼자 온 두 사람에게 나뉘어 간다. */
        DECLINE_AS_A_PAIR(LONG) {
            @Override
            void prepare(World world) {
                CANCEL_THE_SECOND_SEAT_OF_A_PAIR.prepare(world);
                CANCEL_THE_SECOND_SEAT_OF_A_PAIR.send(world);
                world.join("lee", "park");
            }

            @Override
            void send(World world) {
                world.relay.decline(world.assignment(2).id(), "kim");
            }
        };

        private final OfferWindow window;

        Request(OfferWindow window) {
            this.window = window;
        }

        void prepare(World world) {
        }

        abstract void send(World world);
    }

    /** 스위퍼가 없는 데이터베이스. 테스트가 시킨 것 말고는 아무 일도 일어나지 않는다. */
    private static DataSource database;
    /** 준비하고 들여다보는 쪽이 쓰는 연결 풀. 죽을 서버는 풀 없이 {@link #database}에 바로 붙는다. */
    private static HikariDataSource pool;

    @BeforeAll
    static void aDatabaseWithoutASweeper(@Autowired JdbcConnectionDetails server) {
        database = FreshDatabase.create(server.getJdbcUrl(), server.getUsername(), server.getPassword(), "crash_at_every_sql");
        pool = new HikariDataSource();
        pool.setDataSource(database);
        pool.setMaximumPoolSize(8);
    }

    @AfterAll
    static void closePool() {
        pool.close();
    }

    private final JdbcClient jdbc = JdbcClient.create(pool);
    private final ShowStore shows = new ShowStore(jdbc);

    @ParameterizedTest
    @EnumSource(Request.class)
    @Execution(ExecutionMode.CONCURRENT)
    void everyGapIsSafeToDieIn(Request request) {
        Calm calm = Calm.watch(new World(request));

        for (int gap = 0; gap <= calm.roundTrips(); gap++) {
            World world = new World(request);
            world.connection.dieAfter(gap);

            Throwable thrown = catchThrowable(() -> request.send(world));

            String where = request + ", died after " + gap + " of " + calm.roundTrips() + " round trips";
            assertThat(thrown).as(where).isInstanceOf(CuttingDataSource.Crash.class);
            assertThat(world.brokenPromises()).as(where).isEmpty();
            // 마지막 틈은 커밋한 뒤다. 그 앞의 틈에서는 아무 일도 없었어야 한다.
            assertThat(world.shape()).as(where).isEqualTo(gap == calm.roundTrips() ? calm.after() : calm.before());

            world.sendAgainToAnotherServer();
            assertThat(world.shape()).as(where + ", then sent again").isEqualTo(calm.after());
            assertThat(world.brokenPromises()).as(where + ", then sent again").isEmpty();
        }
    }

    /**
     * 트랜잭션 안에서 멈추면 DB가 그사이 연결을 끊는다. 깨어난 서버는 아무것도 바꾸지 못하고, 503으로 답하게 되는 예외를 낸다. 트랜잭션
     * 밖에서 멈추면 하던 일을 마저 한다. 어느 쪽이든 하다 만 모습은 없다.
     */
    @ParameterizedTest
    @EnumSource(Request.class)
    @Execution(ExecutionMode.CONCURRENT)
    void everyGapIsSafeToFreezeIn(Request request) throws Exception {
        Calm calm = Calm.watch(new World(request));

        List<Future<Boolean>> gaps = new ArrayList<>();
        try (ExecutorService sideBySide = Executors.newFixedThreadPool(8)) {
            for (int gap = 0; gap <= calm.roundTrips(); gap++) {
                int frozenAfter = gap;
                gaps.add(sideBySide.submit(() -> {
                    try (HikariDataSource ownPool = new HikariDataSource()) {
                        World world = new World(request);
                        world.connection.freezeAfter(frozenAfter, FREEZE);
                        ownPool.setDataSource(world.connection);
                        ownPool.setMaximumPoolSize(1);
                        ownPool.setConnectionInitSql("SET idle_in_transaction_session_timeout = '" + IDLE_TIMEOUT + "'");
                        world.relay = world.server(ownPool, new JdbcTransactionManager(ownPool));

                        Throwable thrown = catchThrowable(() -> request.send(world));

                        String where = request + ", froze after " + frozenAfter + " of " + calm.roundTrips() + " round trips";
                        if (thrown != null) {
                            assertThat(thrown).as(where).isInstanceOf(TransactionSystemException.class);
                            assertThat(world.shape()).as(where).isEqualTo(calm.before());
                            world.sendAgainToAnotherServer();
                        }
                        assertThat(world.shape()).as(where).isEqualTo(calm.after());
                        assertThat(world.brokenPromises()).as(where).isEmpty();
                        return thrown != null;
                    }
                }));
            }
        }
        int cutOff = 0;
        for (Future<Boolean> gap : gaps) {
            cutOff += gap.get() ? 1 : 0;
        }
        assertThat(cutOff).isGreaterThan(2);
    }

    /** 위의 테스트가 정말로 잡아내는지 본다. SQL마다 따로 커밋하는 서버를 같은 틈에서 죽이면 약속이 깨진 채로 남아야 한다. */
    @Test
    void aServerThatCommitsEverySqlOnItsOwnIsCaught() {
        int roundTrips = Calm.watch(new World(Request.CANCEL, new NoTransactions())).roundTrips();

        List<String> broken = new ArrayList<>();
        for (int gap = 0; gap <= roundTrips; gap++) {
            World world = new World(Request.CANCEL, new NoTransactions());
            world.connection.dieAfter(gap);
            catchThrowable(() -> Request.CANCEL.send(world));
            broken.addAll(world.brokenPromises());
        }

        // 취소된 좌석을 비우기만 하고 죽었다. 좌석은 비어 있고 사람은 기다리는데 아무도 짝지어 주지 않는다.
        assertThat(broken).anyMatch(line -> line.startsWith("P5"));
    }

    /** 트랜잭션을 여는 척만 한다. */
    private static final class NoTransactions extends AbstractPlatformTransactionManager {

        @Override
        protected Object doGetTransaction() {
            return this;
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }

    /** 아무 일도 없을 때 그 요청이 하는 일. 왕복 수만큼 틈이 있다. */
    private record Calm(List<String> before, List<String> after, int roundTrips) {

        private static Calm watch(World world) {
            List<String> before = world.shape();
            world.connection.stayAlive();
            world.request.send(world);
            Calm calm = new Calm(before, world.shape(), world.connection.sent());
            assertThat(calm.after()).isNotEqualTo(before);
            assertThat(calm.roundTrips()).isGreaterThan(3);
            return calm;
        }
    }

    private static OfferWindow window(Duration fixed) {
        return Windows.fixed(fixed);
    }

    /** 공연 하나와, 연결을 끊을 수 있는 서버 하나. */
    private final class World {

        private final Request request;
        private final CuttingDataSource connection = new CuttingDataSource(database);
        private final long showId;
        private RelayService relay;

        private World(Request request) {
            this(request, null);
        }

        /** @param transactions null이면 진짜 트랜잭션 */
        private World(Request request, PlatformTransactionManager transactions) {
            this.request = request;
            showId = shows.createSoldOut(request.name(), Instant.now().plus(Duration.ofHours(1)), 1, 2);
            relay = server(pool, new JdbcTransactionManager(pool));
            request.prepare(this);
            relay = server(connection, transactions == null ? new JdbcTransactionManager(connection) : transactions);
        }

        private RelayService server(DataSource dataSource, PlatformTransactionManager transactions) {
            JdbcClient client = JdbcClient.create(dataSource);
            return new RelayService(new JdbcRelayStore(client), new ShowStore(client), new ShowLock(client),
                    new RelayProperties(request.window, 2, Duration.ZERO), transactions);
        }

        private void sendAgainToAnotherServer() {
            relay = server(pool, new JdbcTransactionManager(pool));
            request.send(this);
        }

        private void join(String... userIds) {
            for (String userId : userIds) {
                relay.join(showId, userId, 1, "1");
            }
        }

        private void joinAsPair(String userId) {
            relay.join(showId, userId, 2, "1");
        }

        private void cancelFirstBuyer(int seat) {
            Assignment ticket = assignment(seat);
            relay.cancel(ticket.id(), ticket.userId());
        }

        /** 이 DB에는 알림을 보내는 서버가 없다. */
        private void tellEveryone() {
            jdbc.sql("UPDATE assignments SET notified_at = offered_at WHERE show_id = :id AND status = 'OFFERED'")
                    .param("id", showId).update();
        }

        private Assignment assignment(int index) {
            return snapshot().assignments().get(index);
        }

        private Waiting waiting(int index) {
            return snapshot().waitings().get(index);
        }

        private RelaySnapshot snapshot() {
            return JdbcSnapshots.read(jdbc, showId);
        }

        private List<String> brokenPromises() {
            return RelayPromises.broken(snapshot(), request.window.min(), 2);
        }

        /** 번호와 시각을 뺀 DB의 모습. 견줄 수 있게 줄과 배정을 순서대로 적는다. */
        private List<String> shape() {
            RelaySnapshot now = snapshot();
            return Stream.of(
                    now.seats().stream().map(seat -> "seat " + (seat.emptySince() == null ? "held" : "empty")),
                    now.waitings().stream().map(waiting -> waiting.userId() + " " + waiting.status()),
                    now.assignments().stream().map(assignment ->
                            assignment.seats() + " " + assignment.userId() + " " + assignment.status()))
                    .flatMap(lines -> lines).toList();
        }
    }
}
