package com.seatrelay.lab;

import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.SeatBlock;
import com.seatrelay.relay.Waiting;
import com.seatrelay.service.OfferSweeper;
import com.seatrelay.service.RelayProperties;
import com.seatrelay.service.RelayService;
import com.seatrelay.store.JdbcRelayStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 실험 4의 비교 대상. 다른 것은 모두 같고, 제안의 마감을 DB에서 찾지 않고 서버 메모리의 타이머가 기억한다. 제안마다 그 제안을 만든
 * 서버가 타이머를 하나 걸고, 타이머가 울리면 그 제안만 만료한다.
 *
 * <p>잃은 타이머를 되살리는 일도 할 만큼 한다. 서버를 켤 때 열려 있는 제안의 타이머를 모두 다시 걸고, 만료하지 못했으면 잠시 뒤에 다시
 * 한다.
 *
 * <p>{@code @Configuration}을 붙이면 안 된다. 통합 테스트의 컴포넌트 스캔에 걸려서, 테스트 서버가 스위퍼 대신 이 타이머로 돈다.
 */
@TestConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
@EnableConfigurationProperties(RelayProperties.class)
@ComponentScan(basePackages = {"com.seatrelay.service", "com.seatrelay.store", "com.seatrelay.web"},
        excludeFilters = @Filter(type = FilterType.ASSIGNABLE_TYPE, classes = OfferSweeper.class))
class MemoryTimerServer {

    public static void main(String[] args) {
        SpringApplication.run(MemoryTimerServer.class, args);
    }

    @Bean
    @Primary
    StoreWithTimers storeWithTimers(JdbcClient jdbc, ObjectProvider<RelayService> relay) {
        return new StoreWithTimers(jdbc, relay);
    }

    @Bean
    ApplicationRunner setTimersAgain(JdbcClient jdbc, StoreWithTimers store) {
        return args -> store.setTimersAgain(
                jdbc.sql("SELECT id FROM assignments WHERE status = 'OFFERED'").query(Long.class).list());
    }

    static class StoreWithTimers extends JdbcRelayStore {

        private static final Duration TRY_AGAIN = Duration.ofMillis(500);

        private final ObjectProvider<RelayService> relay;
        private final ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        private final ThreadLocal<Long> ringing = new ThreadLocal<>();

        StoreWithTimers(JdbcClient jdbc, ObjectProvider<RelayService> relay) {
            super(jdbc);
            this.relay = relay;
        }

        @Override
        public void offer(Waiting waiting, SeatBlock seats, Instant now, Instant expiresAt) {
            super.offer(waiting, seats, now, expiresAt);
            setTimer(findOpenOffer(waiting.id()).orElseThrow(), now);
        }

        /** 서버를 켰다. 지난 프로세스와 함께 사라진 타이머를 다시 건다. 다른 서버의 것까지 걸리지만 둘 중 하나만 만료한다. */
        public void setTimersAgain(List<Long> openOffers) {
            openOffers.forEach(id -> stillOpen(id).ifPresent(offer -> setTimer(offer, Instant.now())));
        }

        @Override
        public List<Assignment> findOverdueOffers(long showId, Instant now, int limit) {
            return stillOpen(ringing.get()).filter(offer -> !now.isBefore(offer.expiresAt())).stream().toList();
        }

        private void setTimer(Assignment offer, Instant now) {
            timers.schedule(() -> ring(offer), Duration.between(now, offer.expiresAt()).toMillis() + 5, TimeUnit.MILLISECONDS);
        }

        private void ring(Assignment offer) {
            try {
                ringing.set(offer.id());
                relay.getObject().expireOverdue(offer.showId(), 1);
                Optional<Assignment> open = stillOpen(offer.id());
                Instant now = Instant.now();
                if (open.isEmpty()) {
                    return;
                }
                if (now.isBefore(open.get().expiresAt())) {
                    // 알림이 늦어서 마감이 미뤄졌다.
                    setTimer(open.get(), now);
                    return;
                }
            } catch (RuntimeException e) {
                // 잠금이나 연결을 얻지 못했거나, 하던 중에 끊겼다.
            }
            timers.schedule(() -> ring(offer), TRY_AGAIN.toMillis(), TimeUnit.MILLISECONDS);
        }

        private Optional<Assignment> stillOpen(long offerId) {
            return findAssignment(offerId).filter(offer -> offer.status() == AssignmentStatus.OFFERED);
        }
    }
}
