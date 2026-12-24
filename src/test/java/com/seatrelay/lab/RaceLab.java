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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionDefinition;

/**
 * 실험 1. 공연 잠금 대신 다른 방법을 쓰면 무엇이 틀리나.
 *
 * <p>요청 둘을 같은 때에 쏘는 판 셋과, 등록과 취소가 한꺼번에 몰리는 판 하나를 방법마다 똑같이 되풀이한다. 끝난 뒤 테이블을 읽고 사람들이
 * 들은 답과 견준다.
 *
 * <p>SQL 500번에 한 번은 보내기 전에 서버가 50ms 멈춘다({@link StutteringDataSource}). 일부러 가장 많이 겹치게 했으므로 숫자는 실제
 * 서비스에서 생기는 빈도가 아니다. 0이냐 아니냐를 본다.
 */
@Tag("lab")
@Tag("race")
class RaceLab {

    private static final String THIS = "이 구현";
    private static final double STUTTER = 1.0 / 500;

    /** 함께 도는 판의 수. 판마다 요청이 둘이다. */
    private static final int LANES = 16;
    private static final Duration UNTIL_DEADLINE = Duration.ofMillis(5);
    /** 한 판이 끝날 때마다 수락을 쏘는 때를 옮기는 폭. */
    private static final long LEAD_STEP_NANOS = 20_000;

    private static final int RUSHES = 60;
    private static final int PEOPLE = 100;
    private static final int SEATS = 20;

    /** 무엇이 겹치나. */
    private enum Race {
        ACCEPT_AND_EXPIRE("수락과 만료", 10_000),
        DECLINE_AND_CANCEL("거절과 다른 좌석의 취소", 4_000),
        JOIN_AND_CANCEL("등록과 취소", 4_000),
        RUSH("등록 " + PEOPLE + "건과 취소 " + SEATS + "건", RUSHES);

        private final String label;
        private final int rounds;

        Race(String label, int rounds) {
            this.label = label;
            this.rounds = rounds;
        }
    }

    /** @param keepsConstraints 거짓이면 DB의 유니크 인덱스와 CHECK를 뺀다. 무엇을 어기는지 끝까지 보려는 것이다. */
    private record Method(String name, boolean keepsConstraints, Function<LabDatabase, Contender> on) {
    }

    /**
     * @param overlapped 두 요청이 정말로 겹쳐서 돈 판
     * @param heldByTwo 살아 있는 배정이 둘인 좌석
     * @param takenAway 확정됐다는 답을 듣고도 좌석을 뺏긴 사람
     * @param leftEmpty 받을 수 있는 사람이 기다리는데 모든 요청이 끝난 뒤에도 비어 있는 좌석
     * @param skipping 앞사람이 기다리는데 뒷사람에게 간 제안
     * @param passedOver 나온 좌석 수 안에 드는 앞 순번인데 끝내 못 받은 사람
     */
    private record Tally(String method, Race race, int overlapped, int heldByTwo, int takenAway, int leftEmpty,
            int skipping, int passedOver, int errors, int retries, double millisPerRound) {

        private int harmed() {
            return heldByTwo + takenAway + leftEmpty + skipping + passedOver + errors;
        }
    }

    /** 요청 하나를 쏜 결과. 오류로 끝났으면 answer가 null이다. */
    private record Shot(long from, long until, Boolean answer) {

        private boolean overlaps(Shot other) {
            return from < other.until && other.from < until;
        }
    }

    private record Played(long offerId, Shot first, Shot second) {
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
            try (LabDatabase db = new LabDatabase("race_" + tallies.size(), 2 * LANES, STUTTER)) {
                if (!method.keepsConstraints()) {
                    db.dropConstraints();
                }
                Contender contender = method.on().apply(db);
                for (Race race : Race.values()) {
                    tallies.add(race == Race.RUSH ? rush(method.name(), db, contender)
                            : duel(method.name(), race, db, contender));
                    System.out.println(tallies.getLast());
                }
            }
        }
        report(tallies);

        assertThat(tallies).filteredOn(tally -> tally.method().equals(THIS))
                .allSatisfy(tally -> assertThat(tally.harmed()).isZero());
        // 겹치지 않았거나 아무도 틀리지 않았다면, 0은 아무것도 말해 주지 않는다.
        assertThat(tallies).filteredOn(tally -> tally.race() != Race.RUSH)
                .allSatisfy(tally -> assertThat(tally.overlapped()).isGreaterThan(tally.race().rounds / 3));
        assertThat(tallies).filteredOn(tally -> tally.method().equals(methods.getFirst().name()))
                .allSatisfy(tally -> assertThat(tally.harmed()).isPositive());
    }

    // ---- 요청 둘이 겹치는 판 ----

    /**
     * 다시 한 트랜잭션의 수와 걸린 시간은 적지 않는다. 서로 다른 공연 {@value #LANES}개를 함께 돌리는데, SERIALIZABLE은 다른 공연의
     * 트랜잭션과도 부딪쳐 되돌려진다. 이 둘은 공연을 하나씩 돌리는 {@link #rush}에서만 잰다.
     */
    private static Tally duel(String method, Race race, LabDatabase db, Contender contender) throws Exception {
        List<Played> played = new ArrayList<>();
        try (ExecutorService lanes = Executors.newFixedThreadPool(LANES);
                ExecutorService partners = Executors.newFixedThreadPool(LANES)) {
            List<Future<List<Played>>> running = new ArrayList<>();
            for (int lane = 0; lane < LANES; lane++) {
                SplittableRandom random = new SplittableRandom(lane);
                running.add(lanes.submit(() -> {
                    List<Played> mine = new ArrayList<>();
                    long lead = 1_000_000;
                    for (int round = 0; round < race.rounds / LANES; round++) {
                        Played one = play(race, db, contender, lead, random, partners);
                        mine.add(one);
                        // 방법마다 요청이 DB에 닿는 데 걸리는 시간이 다르다. 어느 방법이든 수락의 절반쯤이 마감 전에 닿게 맞춘다.
                        lead += Boolean.TRUE.equals(one.first().answer()) ? -LEAD_STEP_NANOS : LEAD_STEP_NANOS;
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
                .filter(one -> Boolean.TRUE.equals(one.first().answer()) && !statuses.get(one.offerId()).equals("CONFIRMED"))
                .count();
        int errors = (int) played.stream().flatMap(one -> List.of(one.first(), one.second()).stream())
                .filter(shot -> shot.answer() == null).count();
        int overlapped = (int) played.stream().filter(one -> one.first().overlaps(one.second())).count();
        return new Tally(method, race, overlapped, heldByTwo(db, race), takenAway, leftEmpty(db, race), 0, 0, errors,
                0, 0);
    }

    private static Played play(Race race, LabDatabase db, Contender contender, long lead, SplittableRandom random,
            ExecutorService partners) throws Exception {
        if (race == Race.ACCEPT_AND_EXPIRE) {
            Stage stage = Stage.set(db.jdbc, race, UNTIL_DEADLINE, true);
            Future<Shot> accepted = partners.submit(() -> shoot(stage.deadline() - lead + random(random, 500_000), () ->
                    contender.accept(stage.offerId(), "first")));
            Shot expired = shoot(stage.deadline() + random(random, 300_000), () -> {
                contender.sweep(stage.showId());
                return true;
            });
            Shot answer = accepted.get();
            // 만료가 조금 일러 아무것도 못 찾았을 수 있다. 스위퍼의 다음 차례처럼 한 번 더 돈다.
            waitUntil(stage.deadline() + 1_000_000);
            contender.sweep(stage.showId());
            return new Played(stage.offerId(), answer, expired);
        }
        Stage stage = Stage.set(db.jdbc, race, Duration.ofMinutes(10), false);
        long at = System.nanoTime() + 300_000;
        Future<Shot> first = partners.submit(() -> shoot(at + random(random, 200_000), () -> {
            if (race == Race.DECLINE_AND_CANCEL) {
                contender.decline(stage.offerId(), "first");
            } else {
                contender.join(stage.showId(), "newcomer");
            }
            return true;
        }));
        Shot second = shoot(at + random(random, 200_000), () -> {
            contender.cancel(stage.ticketId(), "buyer");
            return true;
        });
        return new Played(stage.offerId(), first.get(), second);
    }

    /**
     * 한 판이 시작할 때의 공연. 좌석 하나는 줄의 첫 사람({@code first})에게 제안했고, 하나는 {@code buyer}가 예매했다.
     *
     * @param deadline 제안의 마감을 이 JVM의 {@link System#nanoTime()}으로 옮긴 것. 오차는 왕복 시간의 절반을 넘지 않는다.
     */
    private record Stage(long showId, long offerId, long ticketId, long deadline) {

        private record Offer(long id, OffsetDateTime offeredAt, OffsetDateTime expiresAt) {
        }

        private static Stage set(JdbcClient jdbc, Race race, Duration window, boolean someoneBehind) {
            long showId = jdbc.sql("""
                            INSERT INTO shows (title, offers_close_at) VALUES (:race, clock_timestamp() + interval '1 day')
                            RETURNING id
                            """).param("race", race.name()).query(Long.class).single();
            List<Long> seats = jdbc.sql("INSERT INTO seats (show_id, label) VALUES (:id, 'A1'), (:id, 'A2') RETURNING id")
                    .param("id", showId).query(Long.class).list();
            long ticketId = jdbc.sql("""
                            INSERT INTO assignments (show_id, seat_id, user_id, status, confirmed_at)
                            VALUES (:showId, :seatId, 'buyer', 'CONFIRMED', clock_timestamp()) RETURNING id
                            """).param("showId", showId).param("seatId", seats.get(1)).query(Long.class).single();
            long first = line(jdbc, showId, "first", "OFFERED");
            if (someoneBehind) {
                line(jdbc, showId, "second", "WAITING");
            }
            long sent = System.nanoTime();
            Offer offer = jdbc.sql("""
                            INSERT INTO assignments (show_id, seat_id, waiting_id, user_id, status, offered_at, expires_at)
                            SELECT :showId, :seatId, :waitingId, 'first', 'OFFERED', now, now + :window * interval '1 ms'
                            FROM (SELECT clock_timestamp() AS now) t
                            RETURNING id, offered_at, expires_at
                            """)
                    .param("showId", showId).param("seatId", seats.getFirst()).param("waitingId", first)
                    .param("window", window.toMillis()).query(Offer.class).single();
            long deadline = (sent + System.nanoTime()) / 2
                    + Duration.between(offer.offeredAt(), offer.expiresAt()).toNanos();
            return new Stage(showId, offer.id(), ticketId, deadline);
        }

        private static long line(JdbcClient jdbc, long showId, String userId, String status) {
            return jdbc.sql("""
                            INSERT INTO waitings (show_id, user_id, status, joined_at)
                            VALUES (:showId, :userId, :status, clock_timestamp()) RETURNING id
                            """)
                    .param("showId", showId).param("userId", userId).param("status", status).query(Long.class).single();
        }
    }

    // ---- 한꺼번에 몰리는 판 ----

    /** 매진된 공연에 등록과 취소를 섞어 한꺼번에 쏜다. 끝나면 좌석이 순번 1번부터 차례로 가 있어야 한다. */
    private static Tally rush(String method, LabDatabase db, Contender contender) throws Exception {
        int retriesBefore = contender.retries();
        ShowStore shows = new ShowStore(db.jdbc);
        List<Long> showIds = new ArrayList<>();
        int errors = 0;
        long nanos = 0;
        try (ExecutorService threads = Executors.newFixedThreadPool(2 * LANES)) {
            for (int round = 0; round < RUSHES; round++) {
                long showId = shows.createSoldOut(Race.RUSH.name(), Instant.now().plus(Duration.ofHours(1)), 1, SEATS);
                showIds.add(showId);
                List<Callable<Shot>> requests = new ArrayList<>();
                for (int person = 0; person < PEOPLE; person++) {
                    String userId = "person-" + person;
                    requests.add(() -> shoot(0, () -> {
                        contender.join(showId, userId);
                        return true;
                    }));
                }
                record Ticket(long id, String userId) {
                }
                for (Ticket ticket : db.jdbc.sql("SELECT id, user_id FROM assignments WHERE show_id = :showId")
                        .param("showId", showId).query(Ticket.class).list()) {
                    requests.add(() -> shoot(0, () -> {
                        contender.cancel(ticket.id(), ticket.userId());
                        return true;
                    }));
                }
                Collections.shuffle(requests, new Random(round));
                long started = System.nanoTime();
                for (Future<Shot> done : threads.invokeAll(requests)) {
                    errors += done.get().answer() == null ? 1 : 0;
                }
                nanos += System.nanoTime() - started;
            }
        }
        int leftEmpty = leftEmpty(db, Race.RUSH);
        int skipping = (int) showIds.stream()
                .flatMap(showId -> RelayPromises.broken(JdbcSnapshots.read(db.jdbc, showId), Duration.ZERO).stream())
                .filter(broken -> broken.startsWith("P4")).count();
        // 건너뛰었어도 곧 다른 좌석을 받은 사람이 많다. 남은 빈 좌석을 스위퍼가 앞사람부터 메운 뒤에도 못 받은 사람은 따로 센다.
        showIds.forEach(contender::sweep);
        int passedOver = db.jdbc.sql("""
                        SELECT count(*) FROM (
                            SELECT w.id, w.show_id, row_number() OVER (PARTITION BY w.show_id ORDER BY w.id) AS place
                            FROM waitings w JOIN shows ON shows.id = w.show_id WHERE shows.title = :race
                        ) line
                        WHERE place <= (SELECT count(*) FROM assignments a
                                        WHERE a.show_id = line.show_id AND a.status = 'CANCELLED')
                          AND NOT EXISTS (SELECT 1 FROM assignments a WHERE a.waiting_id = line.id)
                        """)
                .param("race", Race.RUSH.name()).query(Integer.class).single();
        return new Tally(method, Race.RUSH, RUSHES, heldByTwo(db, Race.RUSH), 0, leftEmpty, skipping, passedOver,
                errors, contender.retries() - retriesBefore, nanos / 1e6 / RUSHES);
    }

    // ---- 끝난 뒤 테이블 읽기 ----

    private static int heldByTwo(LabDatabase db, Race race) {
        return db.jdbc.sql("""
                        SELECT count(*) FROM (
                            SELECT a.seat_id FROM assignments a JOIN shows ON shows.id = a.show_id
                            WHERE shows.title = :race AND a.status IN ('OFFERED', 'CONFIRMED')
                            GROUP BY a.seat_id HAVING count(*) > 1
                        ) held
                        """).param("race", race.name()).query(Integer.class).single();
    }

    private static int leftEmpty(LabDatabase db, Race race) {
        return db.jdbc.sql("""
                        SELECT count(*) FROM seats s JOIN shows ON shows.id = s.show_id
                        WHERE shows.title = :race AND s.empty_since IS NOT NULL AND EXISTS (
                            SELECT 1 FROM waitings w WHERE w.show_id = s.show_id AND w.status = 'WAITING' AND NOT EXISTS (
                                SELECT 1 FROM assignments a WHERE a.waiting_id = w.id AND a.seat_id = s.id))
                        """).param("race", race.name()).query(Integer.class).single();
    }

    private static void report(List<Tally> tallies) throws IOException {
        StringBuilder csv = new StringBuilder("방법,겹친 요청,판,정말 겹쳐서 돈 판,둘이 가진 좌석,확정된 뒤 뺏긴 사람,"
                + "사람을 두고 비어 있는 좌석,오류로 끝난 요청,앞사람을 건너뛴 제안,앞인데 못 받은 사람,다시 한 트랜잭션,"
                + "한 판에 걸린 시간(ms)\n");
        for (Tally tally : tallies) {
            boolean rush = tally.race() == Race.RUSH;
            csv.append(String.join(",", tally.method(), tally.race().label, "" + tally.race().rounds,
                    rush ? "" : "" + tally.overlapped(), "" + tally.heldByTwo(), "" + tally.takenAway(),
                    "" + tally.leftEmpty(), "" + tally.errors(), rush ? "%d,%d,%d,%.1f".formatted(tally.skipping(),
                            tally.passedOver(), tally.retries(), tally.millisPerRound()) : ",,,")).append('\n');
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
