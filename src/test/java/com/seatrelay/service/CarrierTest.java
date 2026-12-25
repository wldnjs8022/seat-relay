package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.seatrelay.carrier.FakeCarrier;
import com.seatrelay.carrier.FakeCarrier.Mode;
import com.seatrelay.store.Notice;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/** 통신사에 알림을 맡기는 쪽과 가짜 통신사가 서로 맞는지 본다. */
class CarrierTest {

    private static final Notice NOTICE =
            new Notice(7, 12, "kim", List.of("A1", "A2"), Instant.parse("2026-12-24T12:00:00Z"));

    @Test
    void aNoticeArrivesAsItIs() throws Exception {
        try (var fake = new FakeCarrier("127.0.0.1", 0)) {
            carrierAt(fake.port()).take(NOTICE);

            assertThat(fake.received()).singleElement().satisfies(notice -> {
                assertThat(notice.key()).isEqualTo("7-2026-12-24T12:00:00Z");
                assertThat(notice.show()).isEqualTo("12");
                assertThat(notice.body())
                        .isEqualTo("{\"to\":\"kim\",\"seats\":[\"A1\",\"A2\"],\"until\":\"2026-12-24T12:00:00Z\"}");
            });
        }
    }

    @Test
    void theSameNoticeIsDeliveredOnceHoweverOftenItIsSent() throws Exception {
        try (var fake = new FakeCarrier("127.0.0.1", 0)) {
            Carrier carrier = carrierAt(fake.port());
            carrier.take(NOTICE);
            carrier.take(NOTICE);

            assertThat(fake.received()).singleElement().satisfies(notice -> assertThat(notice.repeats()).isEqualTo(1));
        }
    }

    @Test
    void anotherNoticeUnderTheSameKeyIsRefused() throws Exception {
        try (var fake = new FakeCarrier("127.0.0.1", 0)) {
            Carrier carrier = carrierAt(fake.port());
            carrier.take(NOTICE);
            var toSomeoneElse = new Notice(7, 12, "lee", NOTICE.seats(), NOTICE.until());

            assertThatThrownBy(() -> carrier.take(toSomeoneElse)).isInstanceOf(RestClientException.class);
            assertThat(fake.received()).singleElement().satisfies(notice -> assertThat(notice.repeats()).isZero());
        }
    }

    @Test
    void aSlowCarrierIsStillHeard() throws Exception {
        try (var fake = new FakeCarrier("127.0.0.1", 0)) {
            fake.become(Mode.SLOW);
            Instant start = Instant.now();
            carrierAt(fake.port()).take(NOTICE);

            assertThat(Duration.between(start, Instant.now())).isGreaterThan(Duration.ofMillis(900));
            assertThat(fake.received()).hasSize(1);
        }
    }

    /** 받아 놓고 답하지 않으면, 받았는지 알 수 없으니 못 보낸 것으로 친다. */
    @Test
    void aSilentCarrierIsLeftSoon() throws Exception {
        try (var fake = new FakeCarrier("127.0.0.1", 0)) {
            fake.become(Mode.SILENT);

            assertGivesUpInTime(carrierAt(fake.port()));
            assertThat(fake.received()).hasSize(1);
        }
    }

    @Test
    void aCarrierThatTakesNothingIsAFailure() throws Exception {
        try (var fake = new FakeCarrier("127.0.0.1", 0)) {
            fake.become(Mode.DOWN);

            // 스프링이 던지는 RestClientResponseException은 본문을 통째로 담는다. 본문이 끝나지 않으면 메모리가 다 찬다.
            assertThatThrownBy(() -> carrierAt(fake.port()).take(NOTICE)).isInstanceOf(RestClientException.class)
                    .isNotInstanceOf(RestClientResponseException.class).isNotInstanceOf(Carrier.Unreachable.class);
            assertThat(fake.received()).isEmpty();
        }
    }

    /** 화면은 보고 있는 공연의 알림만 새것부터 읽고, 통신사의 상태를 바꾼다. */
    @Test
    void theScreenReadsOneShowAndChangesTheCarrier() throws Exception {
        try (var fake = new FakeCarrier("127.0.0.1", 0)) {
            Carrier carrier = carrierAt(fake.port());
            carrier.take(NOTICE);
            carrier.take(new Notice(8, 13, "lee", List.of("B1"), NOTICE.until()));
            carrier.take(new Notice(9, 12, "park", List.of("A3"), NOTICE.until()));
            RestClient screen = RestClient.create("http://127.0.0.1:" + fake.port());

            assertThat(screen.get().uri("/notices?show=12").retrieve().body(String.class))
                    .containsSubsequence("park", "kim").doesNotContain("lee");

            screen.put().uri("/mode").body("DOWN").retrieve().toBodilessEntity();
            assertThat(screen.get().uri("/mode").retrieve().body(String.class)).isEqualTo("{\"mode\":\"DOWN\"}");
            assertThatThrownBy(() -> carrier.take(NOTICE)).isInstanceOf(RestClientException.class);
        }
    }

    /** 떠나지도 못한 알림은 다른 서버가 곧바로 보내도 겹치지 않는다. 받아 놓고 답하지 않은 것과 가려야 한다. */
    @Test
    void aCarrierThatCannotBeConnectedToIsToldApart() throws Exception {
        int closed;
        try (var gone = new FakeCarrier("127.0.0.1", 0)) {
            closed = gone.port();
        }
        assertThatThrownBy(() -> carrierAt(closed).take(NOTICE)).isInstanceOf(Carrier.Unreachable.class);
        assertThatThrownBy(() -> new Carrier("http://no-such-carrier.invalid:8092").take(NOTICE))
                .isInstanceOf(Carrier.Unreachable.class);
    }

    /** 방화벽이 연결을 조용히 버리면 거절하는 답도 오지 않는다. 받을 줄이 가득 찬 상대에게 연결해 흉내 낸다. */
    @Test
    void aConnectionThatHangsIsLeftSoon() throws Exception {
        List<Socket> crowd = new ArrayList<>();
        try (ServerSocket full = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            for (int i = 0; i < 20; i++) {
                Socket one = new Socket();
                crowd.add(one);
                try {
                    one.connect(full.getLocalSocketAddress(), 100);
                } catch (IOException e) {
                    break;
                }
            }
            assertIsUnreachableSoon(carrierAt(full.getLocalPort()));
        } finally {
            for (Socket one : crowd) {
                one.close();
            }
        }
    }

    /** 이름 서버가 멎은 서버는 연결을 시작하지도 못한다. HttpClient는 이름을 찾는 시간을 연결하는 시간에 넣지 않아서 따로 봐야 한다. */
    @Test
    void aNameThatIsNeverFoundIsLeftSoon() {
        assertIsUnreachableSoon(new Carrier("http://" + SilentNameServer.NAME + ":8092"));
    }

    /** 다른 데로 가 보라는 답은 받아 두었다는 답이 아니다. */
    @Test
    void aRedirectIsNotATakenNotice() throws Exception {
        HttpServer moved = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        moved.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("Location", "/elsewhere");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        moved.createContext("/elsewhere", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        moved.start();
        try {
            assertThatThrownBy(() -> carrierAt(moved.getAddress().getPort()).take(NOTICE))
                    .isInstanceOf(RestClientException.class);
        } finally {
            moved.stop(0);
        }
    }

    /** 답을 조금씩 흘리는 상대에게 끝없이 붙들리지 않는다. */
    @Test
    void anAnswerThatNeverEndsIsLeftSoon() throws Exception {
        HttpServer endless = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endless.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        endless.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            for (var body = exchange.getResponseBody(); ; body.flush()) {
                body.write(' ');
                sleep(Duration.ofMillis(100));
            }
        });
        endless.start();
        try {
            Carrier carrier = carrierAt(endless.getAddress().getPort());
            Instant start = Instant.now();
            try {
                carrier.take(NOTICE);
            } catch (RestClientException expected) {
                // 200을 이미 들었으므로 받은 것으로 쳐도, 못 받은 것으로 쳐도 된다. 붙들리지만 않으면 된다.
            }
            assertThat(Duration.between(start, Instant.now())).isLessThan(Carrier.PATIENCE.plusSeconds(1));
        } finally {
            endless.stop(0);
        }
    }

    /** 답을 기다리는 시간까지는 가지 않는다. */
    private static void assertIsUnreachableSoon(Carrier carrier) {
        Instant start = Instant.now();
        assertThatThrownBy(() -> carrier.take(NOTICE)).isInstanceOf(Carrier.Unreachable.class);
        assertThat(Duration.between(start, Instant.now())).isLessThan(Carrier.PATIENCE);
    }

    private static void assertGivesUpInTime(Carrier carrier) {
        Instant start = Instant.now();
        assertThatThrownBy(() -> carrier.take(NOTICE)).isInstanceOf(RestClientException.class)
                .isNotInstanceOf(Carrier.Unreachable.class);
        assertThat(Duration.between(start, Instant.now()))
                .isBetween(Carrier.PATIENCE.minusMillis(100), Carrier.PATIENCE.plusSeconds(1));
    }

    private static Carrier carrierAt(int port) {
        return new Carrier("http://127.0.0.1:" + port);
    }

    static void sleep(Duration time) {
        try {
            Thread.sleep(time);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
