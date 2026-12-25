package com.seatrelay.carrier;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 알림을 받아 두기만 하는 가짜 통신사. 진짜 문자나 메일은 어디로도 보내지 않는다. 라이브러리 없이 파일 하나로 되어 있어서 compose와 테스트가
 * 똑같은 것을 띄운다.
 *
 * <p>같은 번호({@code Idempotency-Key})로 다시 온 알림은 사람에게 두 번 전하지 않고 횟수만 센다. 번호가 같은데 내용이 다르면 잘못 보낸 것이라
 * 거절한다. 진짜 통신사처럼 느려지거나, 받아 놓고 답하지 않거나, 아예 받지 않게 할 수 있다.
 */
public class FakeCarrier implements AutoCloseable {

    public enum Mode {
        /** 받자마자 답한다. */
        OK,
        /** 받아 놓고 늦게 답한다. */
        SLOW,
        /** 받아 놓고 답하지 않는다. 보낸 쪽은 전해졌는지 알 수 없다. */
        SILENT,
        /** 받지 않는다. */
        DOWN
    }

    /**
     * 사람에게 전한 알림 하나.
     *
     * @param show 화면이 공연마다 골라 볼 수 있게 함께 받는 번호
     * @param body 받은 JSON 그대로
     * @param repeats 같은 번호로 다시 온 횟수
     */
    public record Notice(String key, String show, String body, Instant receivedAt, int repeats) {
    }

    private static final Duration SLOW = Duration.ofSeconds(1);
    /** 보낸 쪽은 2초 만에 끊는다(Carrier.PATIENCE). 그보다 조금만 더 붙들고 있는다. 오래 붙들면 끊긴 연결이 수천 개씩 쌓인다. */
    private static final Duration SILENCE = Duration.ofSeconds(5);
    /** 이만큼만 기억한다. */
    private static final int KEPT = 100_000;
    private static final int SHOWN = 30;

    private final Map<String, Notice> notices = new LinkedHashMap<>();
    private final CountDownLatch closing = new CountDownLatch(1);
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer http;
    private volatile Mode mode = Mode.OK;

    public FakeCarrier(String address, int port) throws IOException {
        http = HttpServer.create(new InetSocketAddress(address, port), 1_024);
        http.setExecutor(threads);
        http.createContext("/notices", this::notices);
        http.createContext("/mode", this::mode);
        http.start();
    }

    public static void main(String[] args) throws IOException {
        new FakeCarrier("0.0.0.0", 8092);
    }

    public int port() {
        return http.getAddress().getPort();
    }

    public void become(Mode next) {
        mode = next;
    }

    /** 지금까지 전한 알림. 먼저 받은 것부터다. */
    public List<Notice> received() {
        synchronized (notices) {
            return new ArrayList<>(notices.values());
        }
    }

    @Override
    public void close() {
        closing.countDown();
        http.stop(0);
        threads.shutdownNow();
    }

    /** {@code POST /notices?show=12}로 받고 {@code GET /notices?show=12}로 보여 준다. 새로 받은 것부터다. */
    private void notices(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getQuery();
        String show = query == null ? "" : query.replaceFirst("^show=", "");
        switch (exchange.getRequestMethod()) {
            case "GET" -> answer(exchange, 200, received().reversed().stream()
                    .filter(notice -> notice.show().equals(show)).limit(SHOWN)
                    .map(notice -> "{\"key\":\"%s\",\"receivedAt\":\"%s\",\"repeats\":%d,\"notice\":%s}"
                            .formatted(notice.key(), notice.receivedAt(), notice.repeats(), notice.body()))
                    .collect(Collectors.joining(",", "[", "]")));
            case "POST" -> receive(exchange, exchange.getRequestHeaders().getFirst("Idempotency-Key"), show);
            default -> answer(exchange, 405, "{}");
        }
    }

    private void receive(HttpExchange exchange, String key, String show) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Mode now = mode;
        if (now == Mode.DOWN) {
            answer(exchange, 503, "{}");
            return;
        }
        if (key == null) {
            answer(exchange, 400, "{}");
            return;
        }
        if (!deliver(key, show, body)) {
            answer(exchange, 422, "{}");
            return;
        }
        if (now == Mode.SLOW && !closesWithin(SLOW) || now == Mode.OK) {
            answer(exchange, 200, "{}");
            return;
        }
        // 받아 놓고 답하지 않는다.
        closesWithin(SILENCE);
        exchange.close();
    }

    /** @return 같은 번호로 다른 내용이 이미 와 있으면 거짓 */
    private boolean deliver(String key, String show, String body) {
        synchronized (notices) {
            Notice first = notices.get(key);
            if (first != null && !(first.show().equals(show) && first.body().equals(body))) {
                return false;
            }
            notices.put(key, first == null ? new Notice(key, show, body, Instant.now(), 0)
                    : new Notice(key, show, body, first.receivedAt(), first.repeats() + 1));
            if (notices.size() > KEPT) {
                notices.remove(notices.keySet().iterator().next());
            }
            return true;
        }
    }

    private boolean closesWithin(Duration time) {
        try {
            return closing.await(time.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            return true;
        }
    }

    /** {@code PUT /mode}의 본문에 적힌 대로 바꾸고, 지금 상태를 돌려준다. */
    private void mode(HttpExchange exchange) throws IOException {
        if (exchange.getRequestMethod().equals("PUT")) {
            String asked = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).strip();
            try {
                become(Mode.valueOf(asked));
            } catch (IllegalArgumentException e) {
                answer(exchange, 400, "{}");
                return;
            }
        }
        answer(exchange, 200, "{\"mode\":\"" + mode + "\"}");
    }

    private static void answer(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var body = exchange.getResponseBody()) {
            body.write(bytes);
        }
    }
}
