package com.seatrelay.lab;

import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.Match;
import com.seatrelay.service.OfferSweeper;
import com.seatrelay.service.RelayProperties;
import com.seatrelay.service.RelayService;
import com.seatrelay.store.JdbcRelayStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.ObjectProvider;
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
 * 실험 4의 비교 대상. 다른 것은 모두 같고, 제안의 마감을 표에서 찾지 않고 서버 메모리의 타이머가 기억한다. 제안마다 그 제안을 만든
 * 서버가 타이머를 하나 걸고, 타이머가 울리면 그 제안만 만료한다.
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
    JdbcRelayStore storeWithTimers(JdbcClient jdbc, ObjectProvider<RelayService> relay) {
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        ThreadLocal<Long> ringing = new ThreadLocal<>();
        return new JdbcRelayStore(jdbc) {
            @Override
            public void offer(Match match, Instant now, Instant expiresAt) {
                super.offer(match, now, expiresAt);
                Assignment offer = findOpenOffer(match.waiting().id()).orElseThrow();
                timers.schedule(() -> {
                    ringing.set(offer.id());
                    return relay.getObject().expireOverdue(offer.showId(), 1);
                }, Duration.between(now, expiresAt).toMillis() + 5, TimeUnit.MILLISECONDS);
            }

            @Override
            public List<Assignment> findOverdueOffers(long showId, Instant now, int limit) {
                return findAssignment(ringing.get())
                        .filter(offer -> offer.status() == AssignmentStatus.OFFERED && !now.isBefore(offer.expiresAt()))
                        .stream().toList();
            }
        };
    }
}
