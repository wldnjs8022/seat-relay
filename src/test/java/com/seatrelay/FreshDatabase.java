package com.seatrelay;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * 테스트용 PostgreSQL 안에 새 데이터베이스를 하나 만든다. 서버의 스위퍼가 끼어들면 안 되거나 표의 제약을 일부러 빼야 하는 테스트와
 * 실험이 쓴다. 부를 때마다 새 연결을 여는 DataSource를 돌려준다.
 */
public final class FreshDatabase {

    private FreshDatabase() {
    }

    public static DataSource create(JdbcConnectionDetails server, String name) {
        DataSource admin =
                new DriverManagerDataSource(server.getJdbcUrl(), server.getUsername(), server.getPassword());
        JdbcClient.create(admin).sql("CREATE DATABASE " + name).update();
        String url = server.getJdbcUrl().replaceFirst("/[^/?]+(\\?.*)?$", "/" + name + "$1");
        DataSource created = new DriverManagerDataSource(url, server.getUsername(), server.getPassword());
        Flyway.configure().dataSource(created).load().migrate();
        return created;
    }
}
