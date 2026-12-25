package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;

import com.seatrelay.relay.Night;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.Windows;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.yaml.snakeyaml.Yaml;

class RelayPropertiesTest {

    /** docs/adr/0002-offer-window.md와 0004-count-from-notice.md에서 고른 값. */
    @Test
    void theServerUsesTheChosenWindow() throws IOException {
        assertThat(bound(Map.of()).offerWindow()).isEqualTo(new OfferWindow(Duration.ofMinutes(2), Duration.ofHours(1), 2,
                new Night(LocalTime.MIDNIGHT, LocalTime.of(8, 0), ZoneId.of("Asia/Seoul")), Duration.ofMinutes(5)));
    }

    /** compose.yaml은 환경 변수로 시간을 줄인다. 이름이 틀리면 아무 말 없이 무시되어, 시연하는 사람이 한 시간을 기다리게 된다. */
    @Test
    void theDemoIsShortAndHasNoNight() throws IOException {
        Map<String, Map<String, Map<String, Object>>> compose = new Yaml().load(Files.readString(Path.of("compose.yaml")));

        OfferWindow demo = bound(compose.get("x-app").get("environment")).offerWindow();

        assertThat(demo.noticeGrace()).isEqualTo(Duration.ofSeconds(30));
        Instant midnight = Instant.parse("2026-12-24T15:00:00Z");
        assertThat(demo.expiresAt(midnight, midnight.plus(Duration.ofDays(1)))).contains(midnight.plusSeconds(15));
    }

    private static RelayProperties bound(Map<String, Object> environment) throws IOException {
        StandardEnvironment server = new StandardEnvironment();
        server.getPropertySources().addFirst(new SystemEnvironmentPropertySource("environment", environment));
        new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"))
                .forEach(server.getPropertySources()::addLast);
        return Binder.get(server).bind("relay", RelayProperties.class).get();
    }

    /** 스위퍼가 뜸하면 서버가 멈춘 적이 없는데도 마감을 10초 넘게 지나 발견하는 제안이 생긴다. */
    @Test
    void aSweeperThatRunsTooSeldomIsRefused() {
        assertThatNoException().isThrownBy(() -> sweepingEvery(Duration.ofSeconds(5)));
        assertThatIllegalArgumentException().isThrownBy(() -> sweepingEvery(Duration.ofSeconds(6)))
                .withMessageContaining("relay.sweep-interval");
    }

    private static RelayProperties sweepingEvery(Duration interval) {
        return new RelayProperties(Windows.sharing(Duration.ofMinutes(2), Duration.ofHours(8), 2), 2, interval);
    }
}
