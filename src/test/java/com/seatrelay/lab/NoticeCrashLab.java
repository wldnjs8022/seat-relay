package com.seatrelay.lab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import com.seatrelay.carrier.FakeCarrier;
import com.seatrelay.carrier.FakeCarrier.Mode;
import com.seatrelay.lab.NoticeLabServer.Way;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.RelayPromises.Delivered;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.ShowStore;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 실험 7. 알림을 보내던 서버가 죽거나 멈추면, 또 통신사가 멎으면 알림은 어떻게 되나.
 *
 * <p>PostgreSQL 하나에 서버(JVM) 두 대를 붙이고, 한 대가 취소 {@value #OFFERS}건을 받아 알림을 보내는 동안 {@code kill -9}를 보낸다. 아무
 * 때나 죽이면 빠뜨리는 방법도 대개는 멀쩡해 보인다. 그래서 죽을 서버를 보내기 직전이나 답을 들은 직후에 붙들어 두고({@link Door}) 바로 그때 죽인다.
 * 얼마나 자주 그런 일이 생기는지가 아니라, 그 순간에 죽으면 어떻게 되는지를 본다.
 */
@Tag("lab")
@Tag("noticeCrash")
class NoticeCrashLab {

    /** 같은 순간에 걸려 있는 알림의 수. 공연마다 하나씩이라 서로를 기다리지 않는다. */
    private static final int OFFERS = 16;
    private static final Duration WINDOW = Duration.ofMinutes(1);
    /** 멈추거나 멎어 있는 시간. 이 구현은 5초마다 다시 보내므로 5초의 배수로 두면 마침 보낼 때 돌아와서 빨라 보인다. */
    private static final Duration FAULT = Duration.ofSeconds(12);
    private static final Set<Way> WAYS = EnumSet.complementOf(EnumSet.of(Way.NOBODY_IS_TOLD));

    private enum Scene {
        KILLED_BEFORE("보내기 직전에 kill -9"),
        /** 받아 두지 못한 채 끊겼으면 보내기 전에 죽은 것과 같다. 통신사에 알림이 없고 DB에 표시도 없다. */
        KILLED_DURING("보내는 도중에 kill -9 (통신사는 받아 둠)"),
        KILLED_AFTER("보낸 직후에 kill -9"),
        FROZEN_BEFORE("보내기 직전에 12초 동안 kill -STOP"),
        CARRIER_DOWN("통신사가 12초 동안 받지 않음");

        private final String label;

        Scene(String label) {
            this.label = label;
        }

        /** 살아 있는 서버가 이 안에 알려야 한다(P8). 통신사가 멎어 있던 동안은 뺀다. */
        private Duration patience() {
            return Duration.ofSeconds(10).plus(this == CARRIER_DOWN ? FAULT : Duration.ZERO);
        }
    }

    /**
     * @param lost 끝내 알리지 못한 제안
     * @param repeated 같은 제안의 알림이 더 온 횟수. 번호가 같으면 통신사가 거른다
     * @param phantom DB에 없는 제안의 알림
     * @param slowest 제안하고 알리기까지 가장 오래
     * @param slowestCancel 취소가 받아들여지기까지 가장 오래. 답이 없거나 503이면 다른 서버로 다시 보낸다
     */
    private record Row(Way way, Scene scene, int offers, int lost, int repeated, int phantom, Long slowest, long slowestCancel) {
    }

    private record Ticket(long showId, long id, String userId) {
    }

    @Test
    void whatHappensToTheNoticesOfAServerThatDies() throws Exception {
        List<Row> rows = new ArrayList<>();
        try (ExecutorService sideBySide = Executors.newFixedThreadPool(WAYS.size())) {
            List<Future<List<Row>>> running = new ArrayList<>();
            for (Way way : WAYS) {
                running.add(sideBySide.submit(() -> playAll(way, 18131 + 2 * way.ordinal())));
            }
            for (Future<List<Row>> one : running) {
                rows.addAll(one.get());
            }
        }

        StringBuilder csv = new StringBuilder("방법,일어난 일,제안,빠진 알림,겹친 알림,없는 제안의 알림,제안하고 알리기까지 가장 오래(ms),"
                + "취소가 받아들여지기까지 가장 오래(ms)\n");
        rows.forEach(row -> csv.append(String.join(",", row.way().label, row.scene().label, "" + row.offers(), "" + row.lost(),
                "" + row.repeated(), "" + row.phantom(), row.slowest() == null ? "" : "" + row.slowest(),
                "" + row.slowestCancel()))
                .append('\n'));
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/notice-crash.csv"), csv);

        assertThat(rows).allSatisfy(row -> assertThat(row.offers()).isEqualTo(OFFERS));
        assertThat(rows).filteredOn(row -> row.way() == Way.THIS).allSatisfy(row -> {
            assertThat(row.lost()).isZero();
            assertThat(row.phantom()).isZero();
            assertThat(row.slowest()).isLessThan(row.scene().patience().toMillis());
        });
        // 견주는 방법은 정해진 순간마다 모두 빠뜨리거나 모두 헛알려야 한다. 멀쩡했다면 그 순간을 맞히지 못한 것이다.
        assertThat(rows).filteredOn(row -> row.lost() == OFFERS).extracting(Row::way, Row::scene).containsExactlyInAnyOrder(
                tuple(Way.MARK_FIRST, Scene.KILLED_BEFORE), tuple(Way.IN_THE_REQUEST, Scene.KILLED_BEFORE),
                tuple(Way.IN_THE_REQUEST, Scene.CARRIER_DOWN), tuple(Way.IN_ANOTHER_THREAD, Scene.KILLED_BEFORE));
        assertThat(rows).filteredOn(row -> row.phantom() == OFFERS).extracting(Row::way, Row::scene).containsExactlyInAnyOrder(
                tuple(Way.INSIDE_THE_TRANSACTION, Scene.KILLED_DURING), tuple(Way.INSIDE_THE_TRANSACTION, Scene.KILLED_AFTER),
                tuple(Way.INSIDE_THE_TRANSACTION, Scene.FROZEN_BEFORE));
    }

    private static List<Row> playAll(Way way, int port) throws Exception {
        Path folder = Files.createDirectories(Path.of("build/notice-crash-lab"));
        Path doors = Files.createTempDirectory(folder, "doors-");
        List<Row> rows = new ArrayList<>();
        try (LabDatabase db = new LabDatabase("notice_" + way.name().toLowerCase(), 4);
                FakeCarrier carrier = new FakeCarrier("127.0.0.1", 0);
                ServerProcess victim = server(way, port, db, carrier, doors.resolve("victim"));
                ServerProcess survivor = server(way, port + 1, db, carrier, doors.resolve("survivor"));
                HttpClient http = HttpClient.newHttpClient()) {
            victim.start();
            survivor.start();
            for (Scene scene : Scene.values()) {
                victim.awaitHealthy(http);
                survivor.awaitHealthy(http);
                rows.add(play(way, scene, db, carrier, victim, doors.resolve("victim"), survivor, http));
                System.out.println(rows.getLast());
            }
        }
        return rows;
    }

    private static ServerProcess server(Way way, int port, LabDatabase db, FakeCarrier carrier, Path doors) {
        return new ServerProcess(NoticeLabServer.class, port, Path.of("build/notice-crash-lab/" + way + "-" + port + ".log"),
                List.of("--spring.datasource.url=" + db.url, "--spring.datasource.username=" + db.user,
                        "--spring.datasource.password=" + db.password, "--relay.offer-window.min=" + WINDOW.toSeconds() + "s",
                        "--relay.offer-window.max=" + WINDOW.toSeconds() + "s", "--relay.offer-window.night.until=00:00",
                        "--relay.carrier-url=http://127.0.0.1:" + carrier.port(), "--lab.way=" + way, "--lab.doors=" + doors,
                        "--spring.main.banner-mode=off", "--logging.level.root=warn"));
    }

    private static Row play(Way way, Scene scene, LabDatabase db, FakeCarrier carrier, ServerProcess victim, Path doors,
            ServerProcess survivor, HttpClient http) throws Exception {
        List<Ticket> tickets = new ArrayList<>();
        for (int i = 0; i < OFFERS; i++) {
            long showId = new ShowStore(db.jdbc).createSoldOut(scene.name(), Instant.now().plus(Duration.ofHours(1)), 1, 1);
            tickets.add(db.jdbc.sql("SELECT show_id, id, user_id FROM assignments WHERE show_id = :id").param("id", showId)
                    .query(Ticket.class).single());
            assertThat(post(http, survivor, "/api/shows/" + showId + "/waitings", "fan").statusCode()).isEqualTo(200);
        }
        Set<String> shows = tickets.stream().map(ticket -> "" + ticket.showId()).collect(Collectors.toSet());
        Door door = scene == Scene.KILLED_AFTER ? NoticeLabServer.afterSending(doors) : NoticeLabServer.beforeSending(doors);
        Callable<Integer> caught = switch (scene) {
            case KILLED_BEFORE, KILLED_AFTER, FROZEN_BEFORE -> {
                door.shut();
                yield door::waiting;
            }
            case KILLED_DURING -> {
                carrier.become(Mode.SILENT);
                yield () -> (int) carrier.received().stream().filter(notice -> shows.contains(notice.show())).count();
            }
            case CARRIER_DOWN -> {
                carrier.become(Mode.DOWN);
                yield () -> OFFERS;
            }
        };
        if (scene != Scene.CARRIER_DOWN) {
            // 죽을 서버가 알림을 모두 집게 한다. 이 구현에서는 어느 서버든 먼저 본 쪽이 집는다.
            survivor.freeze();
        }

        List<Future<Long>> cancels = new ArrayList<>();
        try (ExecutorService people = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Ticket ticket : tickets) {
                cancels.add(people.submit(() -> cancel(http, ticket, List.of(victim, survivor))));
            }
            await().pollInterval(Duration.ofMillis(1)).until(() -> caught.call() == OFFERS);
            switch (scene) {
                case KILLED_BEFORE, KILLED_DURING, KILLED_AFTER -> victim.kill();
                case FROZEN_BEFORE -> victim.freeze();
                case CARRIER_DOWN -> Thread.sleep(FAULT);
            }
            carrier.become(Mode.OK);
            if (Files.exists(door.folder())) {
                door.open();
            }
            if (scene != Scene.CARRIER_DOWN) {
                survivor.thaw();
            }
            // 남은 서버가 죽은 서버의 몫을 이어받거나 다시 보내는 데 5초가 걸린다. 넉넉히 넘긴다.
            Thread.sleep(scene == Scene.FROZEN_BEFORE ? FAULT : Duration.ofSeconds(7));
            switch (scene) {
                case KILLED_BEFORE, KILLED_DURING, KILLED_AFTER -> victim.start();
                case FROZEN_BEFORE -> {
                    victim.thaw();
                    Thread.sleep(2000);
                }
                case CARRIER_DOWN -> {
                }
            }
        }
        long slowestCancel = 0;
        for (Future<Long> cancel : cancels) {
            slowestCancel = Math.max(slowestCancel, cancel.get());
        }
        Row row = count(way, scene, db, carrier, shows, slowestCancel);
        // 다음 장면에 끼어들지 않게 제안을 모두 끝낸다.
        for (Ticket ticket : tickets) {
            long offer = db.jdbc.sql("SELECT id FROM assignments WHERE show_id = :id AND status = 'OFFERED'")
                    .param("id", ticket.showId()).query(Long.class).single();
            assertThat(post(http, survivor, "/api/assignments/" + offer + "/accept", "fan").statusCode()).isEqualTo(200);
        }
        return row;
    }

    /** 서버를 바꿔 가며 받아들여질 때까지 보낸다. 걸린 시간(ms)을 돌려준다. */
    private static long cancel(HttpClient http, Ticket ticket, List<ServerProcess> servers) throws Exception {
        long start = System.nanoTime();
        for (int attempt = 0; System.nanoTime() - start < Duration.ofMinutes(1).toNanos(); attempt++) {
            try {
                int status = post(http, servers.get(attempt % 2), "/api/assignments/" + ticket.id() + "/cancel", ticket.userId())
                        .statusCode();
                if (status == 200) {
                    return (System.nanoTime() - start) / 1_000_000;
                }
                assertThat(status).isEqualTo(503);
            } catch (IOException e) {
                // 죽었거나 멈췄다.
            }
            Thread.sleep(50);
        }
        throw new IllegalStateException("nobody cancelled " + ticket);
    }

    private static HttpResponse<String> post(HttpClient http, ServerProcess server, String path, String user) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(server.url + path)).header("X-User-Id", user)
                .header("Idempotency-Key", "1").timeout(Duration.ofSeconds(3)).POST(BodyPublishers.noBody()).build(),
                BodyHandlers.ofString());
    }

    private static Row count(Way way, Scene scene, LabDatabase db, FakeCarrier carrier, Set<String> shows, long slowestCancel) {
        Map<Long, List<FakeCarrier.Notice>> arrived = carrier.received().stream().filter(notice -> shows.contains(notice.show()))
                .collect(Collectors.groupingBy(notice -> Long.parseLong(notice.key().replaceFirst("-.*", ""))));
        int repeated = arrived.values().stream().mapToInt(same -> same.size() - 1
                + same.stream().mapToInt(FakeCarrier.Notice::repeats).sum()).sum();
        int offers = 0;
        int lost = 0;
        Long slowest = null;
        for (String show : shows) {
            RelaySnapshot after = JdbcSnapshots.read(db.jdbc, Long.parseLong(show));
            assertThat(RelayPromises.broken(after, WINDOW, 2)).isEmpty();
            if (way == Way.THIS) {
                List<Delivered> delivered = JdbcSnapshots.delivered(db.jdbc, Long.parseLong(show), carrier);
                assertThat(RelayPromises.misdelivered(after, delivered)).isEmpty();
                assertThat(RelayPromises.untold(after, Instant.now(), scene.patience())).isEmpty();
                // 두 번 간 것도 번호와 내용이 같아서 통신사가 버렸다. 그 사람은 한 번만 받는다.
                assertThat(delivered).extracting(Delivered::offerId).doesNotHaveDuplicates();
            }
            for (Assignment offer : after.assignments().stream().filter(one -> one.waitingId() != null).toList()) {
                offers++;
                List<FakeCarrier.Notice> notices = arrived.remove(offer.id());
                if (notices == null) {
                    lost++;
                    continue;
                }
                Instant told = notices.stream().map(FakeCarrier.Notice::receivedAt).min(Comparator.naturalOrder()).orElseThrow();
                slowest = Math.max(slowest == null ? 0 : slowest, Duration.between(offer.offeredAt(), told).toMillis());
            }
        }
        int phantom = arrived.values().stream().mapToInt(List::size).sum();
        return new Row(way, scene, offers, lost, repeated, phantom, slowest, slowestCancel);
    }
}
