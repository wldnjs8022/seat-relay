package com.seatrelay;

import java.security.Security;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class SeatRelayApplication {

    public static void main(String[] args) {
        // 자바는 찾은 주소를 30초 동안 쓰고, 못 찾은 이름을 10초 동안 다시 찾지 않는다. 통신사가 다른 주소로 되살아나도 곧바로 알림을 보내야 한다.
        Security.setProperty("networkaddress.cache.ttl", "1");
        Security.setProperty("networkaddress.cache.negative.ttl", "1");
        SpringApplication.run(SeatRelayApplication.class, args);
    }
}
