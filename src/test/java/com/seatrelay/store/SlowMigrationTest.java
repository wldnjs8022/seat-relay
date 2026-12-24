package com.seatrelay.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.FreshDatabase;
import com.seatrelay.IntegrationTest;
import com.seatrelay.SeatRelayApplication;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 멈춘 서버를 끊으려고 요청에 건 제한 시간이, 서버가 뜰 때 테이블을 바꾸는 일까지 끊지 않는지 본다. */
@IntegrationTest
class SlowMigrationTest {

    @Autowired
    PostgreSQLContainer postgres;

    @Test
    void theServerStartsEvenIfAMigrationTakesLongerThanARequestMay() {
        String url = FreshDatabase.create(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), "slow_migration")
                .getUrl();

        // 테스트의 설정은 Flyway에도 따로 연결을 준다. 운영과 같은 길로 가려고 서버를 하나 더 띄운다.
        try (ConfigurableApplicationContext server = SpringApplication.run(SeatRelayApplication.class,
                "--server.port=0", "--spring.datasource.url=" + url, "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.flyway.locations=classpath:db/migration,classpath:db/slow")) {
            assertThat(server.getBean(Flyway.class).info().current().getVersion().getVersion()).isEqualTo("1000");
        }
    }
}
