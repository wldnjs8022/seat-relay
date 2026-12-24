package com.seatrelay;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * 테스트용 PostgreSQL 안에 새 데이터베이스를 하나 만들고 테이블을 만든다. 서버의 스위퍼가 끼어들면 안 되거나 테이블의 제약을 일부러 빼야
 * 하는 테스트와 실험이 쓴다. 부를 때마다 새 연결을 여는 DataSource를 돌려준다.
 */
public final class FreshDatabase {

    private FreshDatabase() {
    }

    public static DriverManagerDataSource create(String serverUrl, String user, String password, String name) {
        DriverManagerDataSource created = createEmpty(serverUrl, user, password, name);
        Flyway.configure().dataSource(created).load().migrate();
        return created;
    }

    /** 테이블은 만들지 않는다. */
    public static DriverManagerDataSource createEmpty(String serverUrl, String user, String password, String name) {
        JdbcClient.create(new DriverManagerDataSource(serverUrl, user, password)).sql("CREATE DATABASE " + name).update();
        return new DriverManagerDataSource(serverUrl.replaceFirst("/[^/?]+(\\?.*)?$", "/" + name + "$1"), user, password);
    }
}
