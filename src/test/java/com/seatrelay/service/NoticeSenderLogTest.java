package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.seatrelay.carrier.FakeCarrier;
import com.seatrelay.carrier.FakeCarrier.Mode;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.Windows;
import com.seatrelay.store.Notice;
import com.seatrelay.store.NoticeStore;
import java.net.ConnectException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;

/** 통신사가 죽어 있으면 알림마다, DB가 죽어 있으면 1초에 한 번쯤 실패한다. 다른 테스트의 로그가 섞이지 않게 혼자 돈다. */
@Isolated
@ExtendWith(OutputCaptureExtension.class)
class NoticeSenderLogTest {

    @Test
    void aDeadCarrierIsLoggedOnceInAWhileAndADeadDatabaseInOneLineEachTime(CapturedOutput log) throws Exception {
        AtomicInteger claims = new AtomicInteger();
        NoticeStore store = new NoticeStore(null) {
            @Override
            public List<Notice> claim(int limit, OfferWindow window) {
                int nth = claims.incrementAndGet();
                if (nth % 10 == 0) {
                    throw new DataAccessResourceFailureException("no connection", new ConnectException("the database is gone"));
                }
                return List.of(new Notice(nth, 1, "kim", List.of("A1"), Instant.parse("2100-01-01T00:00:00Z")));
            }
        };
        try (FakeCarrier carrier = new FakeCarrier("127.0.0.1", 0)) {
            carrier.become(Mode.DOWN);
            NoticeSender sender = new NoticeSender(store, new Carrier("http://127.0.0.1:" + carrier.port()),
                    new RelayProperties(Windows.fixed(Duration.ofMinutes(10)), 2, Duration.ZERO), Duration.ofMillis(5));
            sender.start();
            await().until(() -> claims.get() > 30);
            sender.stop();
        }

        assertThat(log.getOut().lines().filter(line -> line.contains("The carrier did not take"))).hasSize(1);
        assertThat(log.getOut().lines().filter(line -> line.contains("Could not look for offers"))).hasSize(claims.get() / 10)
                .allSatisfy(line -> assertThat(line).contains("the database is gone"));
    }
}
