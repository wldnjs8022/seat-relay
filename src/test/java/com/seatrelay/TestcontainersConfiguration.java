package com.seatrelay;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 테스트용 PostgreSQL. {@code @ServiceConnection}이 컨테이너의 주소와 계정을 spring.datasource 대신 넣어 준다. compose로 띄운
 * DB와는 따로다.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    /** compose.yaml과 같은 이미지. */
    public static final String POSTGRES_IMAGE = "postgres:18.4";

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer(POSTGRES_IMAGE);
    }
}
