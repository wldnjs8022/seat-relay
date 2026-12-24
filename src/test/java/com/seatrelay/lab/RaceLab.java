package com.seatrelay.lab;

import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.lab.WithoutShowLock.RowLock;
import com.seatrelay.lab.WithoutShowLock.Way;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.SplittableRandom;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionDefinition;

/**
 * 실험 1. 공연 잠금 대신 다른 방법을 쓰면 무엇이 틀리나.
 *
 * <p>요청 둘이나 셋을 같은 때에 쏘는 판 여섯 가지와, 등록과 취소가 한꺼번에 몰리는 판 두 가지를 방법마다 똑같이 되풀이한다. 끝난 뒤
 * 테이블을 읽고 사람들이 들은 답과 견준다.
 *
 * <p>SQL 500번에 한 번은 보내기 전에 서버가 50ms 멈춘다({@link StutteringDataSource}). 일부러 가장 많이 겹치게 했으므로 숫자는 실제
 * 서비스에서 생기는 빈도가 아니다. 0이냐 아니냐를 본다.
 */
@Tag("lab")
@Tag("race")
class RaceLab {

    private static final String THIS = "이 구현";
    private static final double STUTTER = 1.0 / 500;

    /** 함께 도는 판의 수. 판마다 요청이 둘이나 셋이다. */
    private static final int LANES = 16;
    private static final Duration UNTIL_DEADLINE = Duration.ofMillis(5);
    /** 한 판이 끝날 때마다 수락을 쏘는 때를 옮기는 폭. */
    private static final long LEAD_STEP_NANOS = 20_000;

    private static final int RUSHES = 60;
    private static final int PARTIES = 100;
    private static final int SEATS = 20;
    /** 일행이 섞인 판에서는 좌석 20개가 1장, 2장, 1장, ... 씩 팔렸다. 마지막은 남은 한 장이다. */
    private static final List<Integer> BOOKINGS = List.of(1, 2);
    private static final int TICKETS = 14;

    /** 무엇이 겹치나. */
    private enum Race {
        ACCEPT_AND_EXPIRE("수락과 만료", 10_000),
        DECLINE_AND_CANCEL("거절과 다른 좌석의 취소", 4_000),
        /** 붙은 두 자리 가운데 하나만 비어 있다. 둘이 온 일행이 줄을 서는 순간 나머지 하나도 취소된다. */
        JOIN_AND_CANCEL("둘의 등록과 옆자리의 취소", 4_000),
        /** 붙은 두 자리를 두 사람이 함께 취소하고, 둘이 온 일행이 기다린다. */
        CANCEL_SIDE_BY_SIDE("옆자리끼리의 취소", 4_000),
        /** 빈 좌석의 양옆을 두 사람이 함께 취소하고, 둘이 온 일행 두 팀이 기다린다. 두 묶음이 가운데 좌석에서 겹친다. */
        CANCEL_BOTH_SIDES("빈 좌석 양옆의 취소", 4_000),
        /** 좌석 하나가 취소되는 때에 혼자 온 두 사람이 함께 줄을 선다. 앞 번호를 받은 등록이 늦게 커밋되면 뒷번호가 먼저 보인다. */
        TWO_JOINS_AND_CANCEL("두 사람의 등록과 취소", 4_000),
        RUSH("등록 " + PARTIES + "건과 취소 " + SEATS + "건", RUSHES),
        RUSH_OF_PARTIES("일행이 섞인 등록 " + PARTIES + "건과 취소 " + TICKETS + "건", RUSHES);

        private final String label;
        private final int rounds;

        Race(String label, int rounds) {
            this.label = label;
            this.rounds = rounds;
        }

        private boolean isRush() {
            return this == RUSH || this == RUSH_OF_PARTIES;
        }
    }

    /**
     * @param keepsConstraints 거짓이면 배정 테이블의 제약을 뺀다. 무엇을 어기는지 끝까지 보려는 것이다.
     * @param server 이 방법으로 도는 서버 한 대를 켠다.
     */
    private record Method(String name, boolean keepsConstraints, Function<LabDatabase, Contender> server) {
    }

    /**
     * @param overlapped 요청이 모두 함께 돌던 때가 있는 판
     * @param heldByTwo 살아 있는 배정이 둘인 좌석
     * @param takenAway 확정됐다는 답을 듣고도 좌석을 뺏긴 사람
     * @param leftEmpty 받을 수 있는 사람이 기다리는데 모든 요청이 끝난 뒤에도 비어 있는 좌석. 붙은 두 자리가 비었으면 둘로 센다.
     * @param skipping 앞사람이 기다리는데 뒷사람에게 간 제안. {@link Race#RUSH_OF_PARTIES}에서는 세지 않는다.
     * @param passedOver 나온 좌석 수 안에 드는 앞 순번인데 끝내 못 받은 사람. {@link Race#RUSH}에서만 센다.
     */
    private record Tally(String method, Race race, int overlapped, int heldByTwo, int takenAway, int leftEmpty,
            int skipping, int passedOver, int errors, int retries, double millisPerRound) {

        private int harmed() {
            return heldByTwo + takenAway + leftEmpty + skipping + passedOver + errors;
        }
    }

    /** 요청 하나를 쏜 결과. 오류로 끝났으면 answer가 null이다. */
    private record Shot(long from, long until, Boolean answer) {
    }

    private record Played(long offerId, List<Shot> shots) {

        private boolean accepted() {
            return Boolean.TRUE.equals(shots.getFirst().answer());
        }

        private boolean overlapped() {
            return shots.stream().mapToLong(Shot::from).max().getAsLong()
                    < shots.stream().mapToLong(Shot::until).min().getAsLong();
        }
    }

    @Test
    void whatBreaksWhenOneThingIsTakenAway() throws Exception {
        List<Method> methods = List.of(
                new Method("읽고 확인한 뒤 쓰기", false, db -> new WithoutShowLock(db, Way.readCommitted(false, RowLock.NONE))),
                new Method("거기에 DB 제약", true, db -> new WithoutShowLock(db, Way.readCommitted(false, RowLock.NONE))),
                new Method("조건부 UPDATE + FOR UPDATE", true,
                        db -> new WithoutShowLock(db, Way.readCommitted(true, RowLock.WAIT))),
                new Method("조건부 UPDATE + SKIP LOCKED", true,
                        db -> new WithoutShowLock(db, Way.readCommitted(true, RowLock.SKIP))),
                new Method("바꾸고 커밋한 뒤 따로 배정", true,
                        db -> new WithoutShowLock(db, new Way(true, RowLock.WAIT, true,
                                TransactionDefinition.ISOLATION_READ_COMMITTED))),
                new Method("SERIALIZABLE + 재시도", true,
                        db -> new WithoutShowLock(db, new Way(false, RowLock.NONE, false,
                                TransactionDefinition.ISOLATION_SERIALIZABLE))),
                new Method("이 구현에서 등록할 때의 잠금만 뺌", true, db -> new ThisProject(db, new ShowLock(db.serviceJdbc) {
                    @Override
                    public void shared(long showId) {
                        // 잠그지 않는다.
                    }
                })),
                new Method(THIS, true, db -> new ThisProject(db, new ShowLock(db.serviceJdbc))));

        List<Tally> tallies = new ArrayList<>();
        for (Method method : methods) {
            try (LabDatabase db = new LabDatabase("race_" + tallies.size(), 3 * LANES, STUTTER)) {
                if (!method.keepsConstraints()) {
                    db.dropConstraints();
                }
                List<Contender> servers = Stream.generate(() -> method.server().apply(db)).limit(3).toList();
                for (Race race : Race.values()) {
                    tallies.add(race.isRush() ? rush(method.name(), race, db, servers.subList(0, 2))
                            : duel(method.name(), race, db, servers));
                    System.out.println(tallies.getLast());
                }
            }
        }
        report(tallies);

        assertThat(tallies).filteredOn(tally -> tally.method().equals(THIS))
                .allSatisfy(tally -> assertThat(tally.harmed()).isZero());
        // 겹치지 않았거나 아무도 틀리지 않았다면, 0은 아무것도 말해 주지 않는다.
        assertThat(tallies).filteredOn(tally -> !tally.race().isRush())
                .allSatisfy(tally -> assertThat(tally.overlapped()).as(tally.toString()).isGreaterThan(tally.race().rounds / 3));
        assertThat(tallies).filteredOn(tally -> tally.method().equals(methods.getFirst().name()))
                .allSatisfy(tally -> assertThat(tally.harmed()).isPositive());
    }

    // ---- 요청 둘이나 셋이 겹치는 판 ----

    /**
     * 겹치는 요청은 저마다 다른 서버로 보낸다. 한 서버로 보내면 이 구현은 서버 안의 문이 먼저 줄을 세워서, DB 잠금이 없어도 틀리지 않는다.
     *
     * <p>다시 한 트랜잭션의 수와 걸린 시간은 적지 않는다. 서로 다른 공연 {@value #LANES}개를 함께 돌리는데, SERIALIZABLE은 다른 공연의
     * 트랜잭션과도 부딪쳐 되돌려진다. 이 둘은 공연을 하나씩 돌리는 {@link #rush}에서만 잰다.
     */
    private static Tally duel(String method, Race race, LabDatabase db, List<Contender> servers) throws Exception {
        List<Played> played = new ArrayList<>();
        try (ExecutorService lanes = Executors.newFixedThreadPool(LANES);
                ExecutorService partners = Executors.newFixedThreadPool(2 * LANES)) {
            List<Future<List<Played>>> running = new ArrayList<>();
            for (int lane = 0; lane < LANES; lane++) {
                SplittableRandom random = new SplittableRandom(lane);
                running.add(lanes.submit(() -> {
                    List<Played> mine = new ArrayList<>();
                    long lead = 1_000_000;
                    for (int round = 0; round < race.rounds / LANES; round++) {
                        Played one = play(race, db, servers, lead, random, partners);
                        mine.add(one);
                        // 방법마다 요청이 DB에 닿는 데 걸리는 시간이 다르다. 어느 방법이든 수락의 절반쯤이 마감 전에 닿게 맞춘다.
                        lead += one.accepted() ? -LEAD_STEP_NANOS : LEAD_STEP_NANOS;
                    }
                    return mine;
                }));
            }
            for (Future<List<Played>> lane : running) {
                played.addAll(lane.get());
            }
        }

        Map<Long, String> statuses = new HashMap<>();
        db.jdbc.sql("SELECT id, status FROM assignments").query(rs -> {
            statuses.put(rs.getLong("id"), rs.getString("status"));
        });
        int takenAway = race != Race.ACCEPT_AND_EXPIRE ? 0 : (int) played.stream()
                .filter(one -> one.accepted() && !statuses.get(one.offerId()).equals("CONFIRMED")).count();
        int errors = (int) played.stream().flatMap(one -> one.shots().stream()).filter(shot -> shot.answer() == null).count();
        int overlapped = (int) played.stream().filter(Played::overlapped).count();
        return new Tally(method, race, overlapped, heldByTwo(db, race), takenAway, leftEmpty(db, race),
                wentPastSomeone(db, race), 0, errors, 0, 0);
    }

    private static Played play(Race race, LabDatabase db, List<Contender> servers, long lead, SplittableRandom random,
            ExecutorService partners) throws Exception {
        Contender one = servers.get(0);
        Contender other = servers.get(1);
        Stage stage = Stage.set(db.jdbc, race);
        if (race == Race.ACCEPT_AND_EXPIRE) {
            Future<Shot> accepted = partners.submit(() -> shoot(stage.deadline() - lead + random(random, 500_000), () ->
                    one.accept(stage.otherId(), "first")));
            Shot expired = shoot(stage.deadline() + random(random, 300_000), () -> {
                other.sweep(stage.showId());
                return true;
            });
            Shot answer = accepted.get();
            // 만료가 조금 일러 아무것도 못 찾았을 수 있다. 스위퍼의 다음 차례처럼 한 번 더 돈다.
            waitUntil(stage.deadline() + 1_000_000);
            other.sweep(stage.showId());
            return new Played(stage.otherId(), List.of(answer, expired));
        }
        if (race == Race.TWO_JOINS_AND_CANCEL) {
            long at = System.nanoTime() + 1_500_000;
            // 취소가 줄을 읽기까지 걸리는 시간은 방법마다 다르다. 어느 방법에서나 그 순간에 걸리도록, 둘이 함께 줄을 서는 때를 4ms 안에 흩는다.
            long joinAt = at + 1_000_000 + random(random, 2_000_000);
            List<Future<Shot>> joined = new ArrayList<>();
            for (Contender server : List.of(one, other)) {
                joined.add(partners.submit(() -> shoot(joinAt + random(random, 200_000), () -> {
                    server.join(stage.showId(), server == one ? "person-1" : "person-2", 1);
                    return true;
                })));
            }
            Shot cancelled = shoot(at, () -> {
                servers.get(2).cancel(stage.ticketId(), "buyer");
                return true;
            });
            return new Played(0, List.of(joined.getFirst().get(), joined.getLast().get(), cancelled));
        }
        long at = System.nanoTime() + 300_000;
        Future<Shot> first = partners.submit(() -> shoot(at + random(random, 200_000), () -> {
            switch (race) {
                case DECLINE_AND_CANCEL -> one.decline(stage.otherId(), "first");
                case JOIN_AND_CANCEL -> one.join(stage.showId(), "couple", 2);
                default -> one.cancel(stage.otherId(), "neighbour");
            }
            return true;
        }));
        Shot second = shoot(at + random(random, 200_000), () -> {
            other.cancel(stage.ticketId(), "buyer");
            return true;
        });
        return new Played(stage.otherId(), List.of(first.get(), second));
    }

    /**
     * 한 판이 시작할 때의 공연. 좌석이 하나 있거나 붙은 좌석이 둘이나 셋 있고, 하나는 {@code buyer}가 예매했다.
     *
     * @param ticketId {@code buyer}의 예매
     * @param otherId 다른 요청이 건드릴 배정. {@code first}에게 간 제안이거나 {@code neighbour}의 예매다. 등록하는 판에는 없어서 0이다.
     * @param deadline 제안의 마감을 이 JVM의 {@link System#nanoTime()}으로 옮긴 것. 오차는 왕복 시간의 절반을 넘지 않는다.
     */
    private record Stage(long showId, long ticketId, long otherId, long deadline) {

        private static Stage set(JdbcClient jdbc, Race race) {
            switch (race) {
                case ACCEPT_AND_EXPIRE, DECLINE_AND_CANCEL -> {
                    long showId = show(jdbc, race, 2, 0);
                    long ticketId = sold(jdbc, showId, 2, "buyer");
                    long first = line(jdbc, showId, "first", 1, 1);
                    if (race == Race.DECLINE_AND_CANCEL) {
                        return offered(jdbc, showId, ticketId, first, Duration.ofMinutes(10));
                    }
                    line(jdbc, showId, "second", 1, 0);
                    return offered(jdbc, showId, ticketId, first, UNTIL_DEADLINE);
                }
                case JOIN_AND_CANCEL -> {
                    long showId = show(jdbc, race, 2, 1);
                    return new Stage(showId, sold(jdbc, showId, 2, "buyer"), 0, 0);
                }
                case CANCEL_SIDE_BY_SIDE -> {
                    long showId = show(jdbc, race, 2, 0);
                    line(jdbc, showId, "couple", 2, 0);
                    return new Stage(showId, sold(jdbc, showId, 2, "buyer"), sold(jdbc, showId, 1, "neighbour"), 0);
                }
                case CANCEL_BOTH_SIDES -> {
                    long showId = show(jdbc, race, 3, 2);
                    line(jdbc, showId, "couple-1", 2, 0);
                    line(jdbc, showId, "couple-2", 2, 0);
                    return new Stage(showId, sold(jdbc, showId, 3, "buyer"), sold(jdbc, showId, 1, "neighbour"), 0);
                }
                case TWO_JOINS_AND_CANCEL -> {
                    long showId = show(jdbc, race, 1, 0);
                    return new Stage(showId, sold(jdbc, showId, 1, "buyer"), 0, 0);
                }
                default -> throw new IllegalArgumentException(race.name());
            }
        }

        /** @param empty 비어 있는 좌석의 위치. 0이면 빈 좌석이 없다. */
        private static long show(JdbcClient jdbc, Race race, int seats, int empty) {
            long showId = jdbc.sql("""
                            INSERT INTO shows (title, offers_close_at, max_party)
                            VALUES (:race, clock_timestamp() + interval '1 day', 2) RETURNING id
                            """).param("race", race.name()).query(Long.class).single();
            jdbc.sql("""
                            INSERT INTO seats (show_id, label, position, empty_since)
                            SELECT :showId, 'A' || n, n, CASE WHEN n = :empty THEN clock_timestamp() END
                            FROM generate_series(1, :seats) n
                            """).param("showId", showId).param("seats", seats).param("empty", empty).update();
            return showId;
        }

        private static long sold(JdbcClient jdbc, long showId, int position, String userId) {
            return jdbc.sql("""
                            INSERT INTO assignments (show_id, first_position, seat_count, user_id, status, confirmed_at)
                            VALUES (:showId, :position, 1, :userId, 'CONFIRMED', clock_timestamp()) RETURNING id
                            """).param("showId", showId).param("position", position).param("userId", userId)
                    .query(Long.class).single();
        }

        /** @param offers 1이면 제안을 받아 둔 사람이고, 0이면 기다리는 사람이다. */
        private static long line(JdbcClient jdbc, long showId, String userId, int partySize, int offers) {
            return jdbc.sql("""
                            INSERT INTO waitings (show_id, user_id, party_size, status, offers, joined_at)
                            VALUES (:showId, :userId, :partySize, :status, :offers, clock_timestamp()) RETURNING id
                            """)
                    .param("showId", showId).param("userId", userId).param("partySize", partySize)
                    .param("status", offers > 0 ? "OFFERED" : "WAITING").param("offers", offers)
                    .query(Long.class).single();
        }

        /** 1번 좌석을 {@code first}에게 제안한다. 답할 시간이 흐르기 시작하므로 나머지를 다 차린 뒤에 부른다. */
        private static Stage offered(JdbcClient jdbc, long showId, long ticketId, long first, Duration window) {
            record Offer(long id, OffsetDateTime offeredAt, OffsetDateTime expiresAt) {
            }
            long sent = System.nanoTime();
            Offer offer = jdbc.sql("""
                            INSERT INTO assignments (show_id, first_position, seat_count, waiting_id, user_id, status,
                                                     offered_at, expires_at)
                            SELECT :showId, 1, 1, :waitingId, 'first', 'OFFERED', now, now + :window * interval '1 ms'
                            FROM (SELECT clock_timestamp() AS now) t
                            RETURNING id, offered_at, expires_at
                            """)
                    .param("showId", showId).param("waitingId", first).param("window", window.toMillis())
                    .query(Offer.class).single();
            long deadline = (sent + System.nanoTime()) / 2
                    + Duration.between(offer.offeredAt(), offer.expiresAt()).toNanos();
            return new Stage(showId, ticketId, offer.id(), deadline);
        }
    }

    // ---- 한꺼번에 몰리는 판 ----

    /** 매진된 공연에 등록과 취소를 섞어 두 서버에 한꺼번에 쏜다. 좌석이 모두 한 번씩 취소된다. */
    private static Tally rush(String method, Race race, LabDatabase db, List<Contender> servers) throws Exception {
        boolean alone = race == Race.RUSH;
        int retriesBefore = retries(servers);
        ShowStore shows = new ShowStore(db.jdbc);
        List<Long> showIds = new ArrayList<>();
        int errors = 0;
        long nanos = 0;
        try (ExecutorService threads = Executors.newFixedThreadPool(2 * LANES)) {
            for (int round = 0; round < RUSHES; round++) {
                long showId = shows.createSoldOut(race.name(), Instant.now().plus(Duration.ofHours(1)), 1, SEATS,
                        alone ? List.of(1) : BOOKINGS);
                showIds.add(showId);
                List<Callable<Shot>> requests = new ArrayList<>();
                Random random = new Random(round);
                for (int party = 0; party < PARTIES; party++) {
                    String userId = "person-" + party;
                    int partySize = alone ? 1 : partySize(random.nextInt(100));
                    Contender server = servers.get(random.nextInt(2));
                    requests.add(() -> shoot(0, () -> {
                        server.join(showId, userId, partySize);
                        return true;
                    }));
                }
                record Ticket(long id, String userId) {
                }
                for (Ticket ticket : db.jdbc.sql("SELECT id, user_id FROM assignments WHERE show_id = :showId")
                        .param("showId", showId).query(Ticket.class).list()) {
                    Contender server = servers.get(random.nextInt(2));
                    requests.add(() -> shoot(0, () -> {
                        server.cancel(ticket.id(), ticket.userId());
                        return true;
                    }));
                }
                assertThat(requests).hasSize(PARTIES + (alone ? SEATS : TICKETS));
                Collections.shuffle(requests, random);
                long started = System.nanoTime();
                for (Future<Shot> done : threads.invokeAll(requests)) {
                    errors += done.get().answer() == null ? 1 : 0;
                }
                nanos += System.nanoTime() - started;
            }
        }
        int leftEmpty = leftEmpty(db, race);
        // 일행이 섞이면 건너뛴 것을 세지 않는다. 검사기는 적힌 시각의 순서대로 따라가는데, 공연을 잠그지 않으면 커밋한 순서가 그와 다를 수
        // 있다. 그래서 앞의 둘이 앉을 수 있었던 것처럼 보여도, 그때 옆자리의 취소는 아직 커밋되지 않아 아무에게도 보이지 않았을 수 있다.
        int skipping = alone ? skipping(db, showIds) : 0;
        int passedOver = alone ? passedOver(db, servers.getFirst(), showIds) : 0;
        return new Tally(method, race, RUSHES, heldByTwo(db, race), 0, leftEmpty, skipping, passedOver, errors,
                retries(servers) - retriesBefore, nanos / 1e6 / RUSHES);
    }

    /** 실험 5의 보통 공연처럼 혼자 46%, 둘 40%, 셋 8%, 넷 6%다. */
    private static int partySize(int percent) {
        return percent < 46 ? 1 : percent < 86 ? 2 : percent < 94 ? 3 : 4;
    }

    private static int retries(List<Contender> servers) {
        return servers.stream().mapToInt(Contender::retries).sum();
    }

    // ---- 끝난 뒤 테이블 읽기 ----

    private static int heldByTwo(LabDatabase db, Race race) {
        return db.jdbc.sql("""
                        SELECT count(*) FROM (
                            SELECT s.id FROM shows
                            JOIN seats s ON s.show_id = shows.id
                            JOIN assignments a
                                 ON a.show_id = s.show_id AND s.position BETWEEN a.first_position AND a.last_position
                            WHERE shows.title = :race AND a.status IN ('OFFERED', 'CONFIRMED')
                            GROUP BY s.id HAVING count(*) > 1
                        ) held
                        """).param("race", race.name()).query(Integer.class).single();
    }

    private static int leftEmpty(LabDatabase db, Race race) {
        return db.jdbc.sql("""
                        SELECT count(DISTINCT s.id)
                        FROM shows
                        JOIN waitings w ON w.show_id = shows.id AND w.status = 'WAITING'
                        JOIN seats first ON first.show_id = shows.id AND first.empty_since IS NOT NULL
                        CROSS JOIN LATERAL (SELECT first.position + w.party_size - 1 AS last) block
                        JOIN seats s ON s.show_id = shows.id AND s.position BETWEEN first.position AND block.last
                        WHERE shows.title = :race
                          AND (SELECT count(*) FROM seats e WHERE e.show_id = shows.id AND e.empty_since IS NOT NULL
                                 AND e.position BETWEEN first.position AND block.last) = w.party_size
                          AND NOT EXISTS (SELECT 1 FROM assignments a WHERE a.waiting_id = w.id
                                 AND a.first_position <= block.last AND first.position <= a.last_position)
                        """).param("race", race.name()).query(Integer.class).single();
    }

    /** 요청 둘이나 셋이 겹친 판에는 줄을 선 팀이 많아야 둘이다. 앞 번호는 끝내 기다리는데 뒷번호가 제안을 받은 것을 센다. */
    private static int wentPastSomeone(LabDatabase db, Race race) {
        return db.jdbc.sql("""
                        SELECT count(*) FROM shows
                        JOIN waitings ahead ON ahead.show_id = shows.id AND ahead.status = 'WAITING'
                        JOIN waitings behind ON behind.show_id = shows.id AND behind.status = 'OFFERED' AND behind.id > ahead.id
                        WHERE shows.title = :race
                        """).param("race", race.name()).query(Integer.class).single();
    }

    /** 검사기는 이미 제안을 쥔 사람에게 하나 더 준 것도 P4로 알려 준다. 그것은 앞사람을 건너뛴 것이 아니므로 세지 않는다. */
    private static int skipping(LabDatabase db, List<Long> showIds) {
        return (int) showIds.stream()
                .flatMap(showId -> RelayPromises.broken(JdbcSnapshots.read(db.jdbc, showId), Duration.ZERO).stream())
                .filter(broken -> broken.startsWith("P4") && broken.contains(" past waiting ")).count();
    }

    /**
     * 건너뛰었어도 곧 다른 좌석을 받은 사람이 많다. 스위퍼를 한 번 돌린 뒤에도 못 받은 사람만 센다. WithoutShowLock의 스위퍼는 남은 빈
     * 좌석도 메우고, 이 구현의 스위퍼는 만료한 것이 있을 때만 메운다. 모두 혼자 왔을 때는 나온 좌석이 스물이면 앞의 스무 명이 받았어야 한다.
     */
    private static int passedOver(LabDatabase db, Contender server, List<Long> showIds) {
        showIds.forEach(server::sweep);
        return db.jdbc.sql("""
                        SELECT count(*) FROM (
                            SELECT w.id, w.show_id, row_number() OVER (PARTITION BY w.show_id ORDER BY w.id) AS place
                            FROM waitings w WHERE w.show_id IN (:shows)
                        ) line
                        WHERE place <= (SELECT count(*) FROM assignments a
                                        WHERE a.show_id = line.show_id AND a.status = 'CANCELLED')
                          AND NOT EXISTS (SELECT 1 FROM assignments a WHERE a.waiting_id = line.id)
                        """).param("shows", showIds).query(Integer.class).single();
    }

    private static void report(List<Tally> tallies) throws IOException {
        StringBuilder csv = new StringBuilder("방법,겹친 요청,판,정말 겹쳐서 돈 판,둘이 가진 좌석,확정된 뒤 뺏긴 사람,"
                + "사람을 두고 비어 있는 좌석,오류로 끝난 요청,앞사람을 건너뛴 제안,앞인데 못 받은 사람,다시 한 트랜잭션,"
                + "한 판에 걸린 시간(ms)\n");
        for (Tally tally : tallies) {
            Race race = tally.race();
            csv.append(String.join(",", tally.method(), race.label, "" + race.rounds,
                    race.isRush() ? "" : "" + tally.overlapped(), "" + tally.heldByTwo(), "" + tally.takenAway(),
                    "" + tally.leftEmpty(), "" + tally.errors(),
                    race == Race.RUSH_OF_PARTIES ? "" : "" + tally.skipping(), race == Race.RUSH ? "" + tally.passedOver() : "",
                    race.isRush() ? "%d,%.1f".formatted(tally.retries(), tally.millisPerRound()) : ",")).append('\n');
        }
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/race.csv"), csv);
    }

    // ---- 때 맞춰 쏘기 ----

    private static Shot shoot(long at, Callable<Boolean> request) throws Exception {
        waitUntil(at);
        long from = System.nanoTime();
        Boolean answer;
        try {
            answer = request.call();
        } catch (DataAccessException e) {
            answer = null;
        }
        return new Shot(from, System.nanoTime(), answer);
    }

    private static long random(SplittableRandom random, long spread) {
        synchronized (random) {
            return random.nextLong(-spread, spread);
        }
    }

    private static void waitUntil(long nanoTime) {
        long left;
        while (nanoTime != 0 && (left = nanoTime - System.nanoTime()) > 0) {
            if (left > 300_000) {
                LockSupport.parkNanos(left - 200_000);
            } else {
                Thread.onSpinWait();
            }
        }
    }
}
