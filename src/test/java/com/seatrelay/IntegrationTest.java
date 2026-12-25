package com.seatrelay;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;

/**
 * 서버 전체를 진짜 PostgreSQL(Testcontainers)과 함께 띄우는 테스트에 붙인다.
 *
 * <p>이 애너테이션을 붙인 테스트는 설정이 모두 같아서 컨텍스트와 DB를 하나만 띄워 함께 쓴다. 그래서 테스트마다 공연을 새로 만들고
 * 자기 공연만 본다. 답할 시간은 {@value #WINDOW}로 짧게 고정하고, 스위퍼도 알림도 진짜로 돈다.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(properties = {
        "relay.offer-window.min=" + IntegrationTest.WINDOW,
        "relay.offer-window.max=" + IntegrationTest.WINDOW,
        "relay.offer-window.rounds=1",
        "relay.offer-window.night.until=00:00",
        "relay.offer-window.notice-grace=0s",
        "relay.sweep-interval=20ms",
        "relay.notice-interval=20ms"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
public @interface IntegrationTest {

    String WINDOW = "1s";
}
