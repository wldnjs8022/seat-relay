package com.seatrelay.service;

import com.seatrelay.store.Notice;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * 알림을 사람에게 전해 주는 바깥 서비스. 이 저장소에서는 가짜 통신사(src/carrier)가 받는다.
 *
 * <p>느리거나 죽어 있을 수 있다. DB 연결이나 잠금을 쥔 채로 부르면 안 된다.
 */
@Component
public class Carrier {

    /** 연결할 때부터 답을 다 읽을 때까지 이만큼만 기다린다. */
    static final Duration PATIENCE = Duration.ofSeconds(2);
    /** 이만큼 지나도 주소를 찾지 못하거나, 찾은 주소에 이만큼 지나도 연결되지 않으면 닿지 못하는 것으로 본다. */
    static final Duration CONNECTS_WITHIN = Duration.ofSeconds(1);

    private record Message(String to, List<String> seats, Instant until) {
    }

    /** 통신사에 연결하지 못했다. 알림은 떠나지도 않았다. */
    static final class Unreachable extends RestClientException {

        Unreachable(Throwable cause) {
            super("Could not connect to the carrier", cause);
        }
    }

    private final RestClient http;
    private final String host;
    /** 이름 서버가 멎으면 주소를 찾는 스레드가 몇십 초씩 돌아오지 않는다. 그런 스레드가 쌓이지 않게 하나만 둔다. */
    private final ExecutorService lookups =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().name("carrier-lookup").daemon().factory());

    public Carrier(@Value("${relay.carrier-url}") String url) {
        host = URI.create(url).getHost();
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(CONNECTS_WITHIN).build());
        // 이름은 "읽기 제한"이지만 스프링은 연결할 때부터 답의 본문이 끝날 때까지를 잰다. CarrierTest가 확인한다.
        requests.setReadTimeout(PATIENCE);
        http = RestClient.builder().baseUrl(url).requestFactory(requests).build();
    }

    /**
     * 알림을 맡긴다. 통신사가 받아 두었다고 답했을 때만 예외 없이 끝난다.
     *
     * @throws Unreachable 연결하지 못했다.
     * @throws RestClientException 그 답을 듣지 못했다. 받아 놓고 답하지 못한 것일 수도 있다. 같은 알림을 다시 맡기면 통신사가 번호로 거른다.
     */
    public void take(Notice notice) {
        findAddress();
        try {
            http.post().uri("/notices?show={show}", notice.showId())
                    .header("Idempotency-Key", notice.key())
                    .body(new Message(notice.to(), notice.seats(), notice.until()))
                    .retrieve()
                    // 스프링의 기본 처리는 거절한 까닭을 읽으려고 본문을 메모리에 모두 담는다. 본문이 끝나지 않으면 서버가 죽는다.
                    .onStatus(status -> !status.is2xxSuccessful(), (request, response) -> {
                        throw new RestClientException("The carrier answered " + response.getStatusCode());
                    })
                    .toBodilessEntity();
        } catch (ResourceAccessException e) {
            Throwable cause = e.getCause();
            throw cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException ? new Unreachable(cause) : e;
        }
    }

    /**
     * HttpClient는 이름으로 주소를 찾는 시간을 연결하는 시간에 넣지 않는다. 그냥 맡기면, 찾다가 멎어 보내지도 못한 것을 답을 듣지 못한 것과 가리지
     * 못한다. 그래서 먼저 찾아 본다. 찾은 주소는 JVM이 잠깐 기억하므로 HttpClient가 곧이어 찾을 때는 기다리지 않는다.
     */
    private void findAddress() {
        Future<InetAddress> address = lookups.submit(() -> InetAddress.getByName(host));
        try {
            address.get(CONNECTS_WITHIN.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException | InterruptedException e) {
            address.cancel(false);
            throw new Unreachable(e);
        }
    }
}
