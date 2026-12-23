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
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;

/**
 * 요청 하나가 DB에 보내는 것(SQL과 COMMIT) 사이의 모든 틈에서 서버를 죽여 본다. 틈마다 셋을 확인한다.
 *
 * <ol>
 *   <li>죽은 직후, 아무도 손대지 않은 표에서 약속 P1~P5가 맞다. 복구할 것이 없다.</li>
 *   <li>표는 그 요청을 아예 안 한 모습이거나 다 한 모습이다. 하다 만 모습은 없다.</li>
 *   <li>답을 못 받은 사람이 같은 요청을 다시 보내면, 한 번도 죽지 않았을 때와 같은 모습이 된다.</li>
 * </ol>
 */
@IntegrationTest
class CrashAtEverySqlTest {

    private static final OfferWindow LONG = window(Duration.ofMinutes(10));
    private static final OfferWindow SHORT = window(Duration.ofMillis(1));

    /** 요청마다 그 앞까지의 준비와 요청 자체. 좌석이 둘인 매진 공연에서 시작한다. */
    enum Request {
        JOIN_A_FULL_SHOW(LONG) {
            @Override
            void send(World world) {
                world.relay.join(world.showId, "kim");
            }
        },
        JOIN_WHEN_A_SEAT_IS_EMPTY(LONG) {
            @Override
            void prepare(World world) {
                world.cancelFirstBuyer(0);
            }

            @Override
            void send(World world) {
                world.relay.join(world.showId, "kim");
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
                LockSupport.parkNanos(Duration.ofMillis(2).toNanos());
            }

            @Override
            void send(World world) {
                world.relay.expireOverdue(world.showId, 10);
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
        World calm = new World(request);
        List<String> before = calm.shape();
        calm.connection.stayAlive();
        request.send(calm);
        List<String> after = calm.shape();
        int roundTrips = calm.connection.sent();
        assertThat(after).isNotEqualTo(before);
        assertThat(roundTrips).isGreaterThan(3);

        for (int gap = 0; gap <= roundTrips; gap++) {
            World world = new World(request);
            world.connection.dieAfter(gap);

            Throwable thrown = catchThrowable(() -> request.send(world));

            String where = request + ", died after " + gap + " of " + roundTrips + " round trips";
            assertThat(thrown).as(where).isInstanceOf(CuttingDataSource.Crash.class);
            assertThat(world.brokenPromises()).as(where).isEmpty();
            // 마지막 틈은 커밋한 뒤다. 그 앞의 틈에서는 아무 일도 없었어야 한다.
            assertThat(world.shape()).as(where).isEqualTo(gap == roundTrips ? after : before);

            world.connection.stayAlive();
            request.send(world);

            assertThat(world.shape()).as(where + ", then sent again").isEqualTo(after);
            assertThat(world.brokenPromises()).as(where + ", then sent again").isEmpty();
        }
    }

    private static OfferWindow window(Duration fixed) {
        return new OfferWindow(fixed, fixed, 1);
    }

    /** 공연 하나와, 연결을 끊을 수 있는 서버 하나. */
    private final class World {

        private final OfferWindow window;
        private final CuttingDataSource connection = new CuttingDataSource(database);
        private final long showId;
        private RelayService relay;

        private World(Request request) {
            window = request.window;
            showId = shows.createSoldOut(request.name(), Instant.now().plus(Duration.ofHours(1)), 1, 2);
            relay = server(pool);
            request.prepare(this);
            relay = server(connection);
        }

        private RelayService server(DataSource dataSource) {
            JdbcClient client = JdbcClient.create(dataSource);
            return new RelayService(new JdbcRelayStore(client), new ShowStore(client), new ShowLock(client),
                    new RelayProperties(window, Duration.ZERO), new JdbcTransactionManager(dataSource));
        }

        private void join(String... userIds) {
            for (String userId : userIds) {
                relay.join(showId, userId);
            }
        }

        private void cancelFirstBuyer(int seat) {
            Assignment ticket = assignment(seat);
            relay.cancel(ticket.id(), ticket.userId());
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
            return RelayPromises.broken(snapshot(), window.min());
        }

        /** 번호와 시각을 뺀 표의 모습. 견줄 수 있게 줄과 배정을 순서대로 적는다. */
        private List<String> shape() {
            RelaySnapshot now = snapshot();
            List<Long> seats = now.seats().stream().map(RelaySnapshot.Seat::id).toList();
            return Stream.of(
                    now.seats().stream().map(seat -> "seat " + (seat.emptySince() == null ? "held" : "empty")),
                    now.waitings().stream().map(waiting -> waiting.userId() + " " + waiting.status()),
                    now.assignments().stream().map(assignment -> "seat " + seats.indexOf(assignment.seatId()) + " "
                            + assignment.userId() + " " + assignment.status()))
                    .flatMap(lines -> lines).toList();
        }
    }
}
