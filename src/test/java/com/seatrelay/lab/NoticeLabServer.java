package com.seatrelay.lab;

import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayStore;
import com.seatrelay.service.Carrier;
import com.seatrelay.service.RelayProperties;
import com.seatrelay.service.RelayService;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.Notice;
import com.seatrelay.store.NoticeStore;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import java.nio.file.Path;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.RestClientException;

/**
 * 실험 7과 8의 서버. 나머지는 진짜 서버와 같고, 알림을 언제 어떻게 보내는지만 {@code lab.way}에 따라 다르다. 어느 방법이든 통신사에 보내기 직전과
 * 답을 들은 직후에 {@link Door}를 지난다.
 *
 * <p>{@code @Configuration}을 붙이면 안 되는 까닭은 {@link MemoryTimerServer}와 같다.
 */
@TestConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
@EnableScheduling
@EnableConfigurationProperties(RelayProperties.class)
@ComponentScan({"com.seatrelay.service", "com.seatrelay.store", "com.seatrelay.web"})
class NoticeLabServer {

    enum Way {
        /** 보내고 나서 적는다. */
        THIS("이 구현 (DB에서 찾아 보내고 적는다)"),
        /** 똑같이 DB에서 찾아 보내지만, 적고 나서 보낸다. 통신사가 거절하면 지우고 다시 보낸다. */
        MARK_FIRST("DB에서 찾아 먼저 적고 보낸다"),
        INSIDE_THE_TRANSACTION("트랜잭션 안에서 보낸다"),
        /** 제안을 만든 스레드가 한 번 보내고 나서 답한다({@link TellingService}). */
        IN_THE_REQUEST("커밋한 뒤 그 요청에서 한 번 보낸다"),
        /** 통신사가 받을 때까지 5초마다 다시 보낸다. */
        IN_ANOTHER_THREAD("커밋한 뒤 다른 스레드가 메모리만 보고 되풀이해 보낸다"),
        NOBODY_IS_TOLD("알리지 않는다");

        final String label;

        Way(String label) {
            this.label = label;
        }
    }

    public static void main(String[] args) {
        SpringApplication.run(NoticeLabServer.class, args);
    }

    static Door beforeSending(Path doors) {
        return new Door(doors.resolve("before"));
    }

    static Door afterSending(Path doors) {
        return new Door(doors.resolve("after"));
    }

    @Bean
    @Primary
    Carrier carrierBehindDoors(@Value("${relay.carrier-url}") String url, @Value("${lab.doors}") Path doors,
            @Value("${lab.way}") Way way, JdbcClient jdbc) {
        return new Carrier(url) {
            @Override
            public void take(Notice notice) {
                beforeSending(doors).pass("" + notice.offerId());
                try {
                    super.take(notice);
                } catch (RestClientException e) {
                    if (way == Way.MARK_FIRST) {
                        jdbc.sql("UPDATE assignments SET notified_at = NULL WHERE id = :id AND status = 'OFFERED'")
                                .param("id", notice.offerId()).update();
                    }
                    throw e;
                }
                afterSending(doors).pass("" + notice.offerId());
            }
        };
    }

    @Bean
    @Primary
    JdbcRelayStore storeThatMayTell(JdbcClient jdbc, Carrier carrier, @Value("${lab.way}") Way way) {
        return switch (way) {
            case THIS, MARK_FIRST, NOBODY_IS_TOLD -> new JdbcRelayStore(jdbc);
            case INSIDE_THE_TRANSACTION -> TellingStore.insideTheTransaction(jdbc, carrier);
            case IN_THE_REQUEST -> TellingStore.inTheRequest(jdbc);
            case IN_ANOTHER_THREAD -> TellingStore.inAnotherThread(jdbc, carrier);
        };
    }

    @Bean
    @Primary
    RelayService relayThatMayTell(RelayStore store, ShowStore shows, ShowLock lock, RelayProperties properties,
            PlatformTransactionManager transactions, Carrier carrier, @Value("${lab.way}") Way way) {
        return way == Way.IN_THE_REQUEST ? new TellingService(store, shows, lock, properties, transactions, carrier)
                : new RelayService(store, shows, lock, properties, transactions);
    }

    @Bean
    @Primary
    NoticeStore noticesToSend(JdbcClient jdbc, @Value("${lab.way}") Way way) {
        return switch (way) {
            case THIS -> new NoticeStore(jdbc);
            case MARK_FIRST -> new NoticeStore(jdbc) {
                @Override
                public List<Notice> claim(int limit, OfferWindow window) {
                    List<Notice> claimed = super.claim(limit, window);
                    List<Notice> unwritten = super.markTold(claimed);
                    // 적지 못한 것은 보내지 않는다. 다음에 다시 집는다.
                    return claimed.stream().filter(notice -> !unwritten.contains(notice)).toList();
                }

                @Override
                public List<Notice> markTold(List<Notice> told) {
                    // 집을 때 이미 적었다.
                    return List.of();
                }
            };
            case INSIDE_THE_TRANSACTION, IN_THE_REQUEST, IN_ANOTHER_THREAD, NOBODY_IS_TOLD -> new NoticeStore(jdbc) {
                @Override
                public List<Notice> claim(int limit, OfferWindow window) {
                    // DB에서 찾아 보내지 않는다.
                    return List.of();
                }
            };
        };
    }
}
