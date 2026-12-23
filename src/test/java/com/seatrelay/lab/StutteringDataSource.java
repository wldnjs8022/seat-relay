package com.seatrelay.lab;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * SQL이나 COMMIT을 보내기 전에 가끔 {@link #PAUSE}만큼 멈추는 DataSource. 긴 GC나 끊겼다 이어진 네트워크처럼, 요청을 처리하던 서버가
 * 아무 데서나 잠깐 서는 것을 흉내 낸다.
 */
final class StutteringDataSource extends DelegatingDataSource {

    private static final Duration PAUSE = Duration.ofMillis(50);

    private final double chance;

    StutteringDataSource(DataSource target, double chance) {
        super(target);
        this.chance = chance;
    }

    @Override
    public Connection getConnection() throws SQLException {
        Connection real = super.getConnection();
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                (self, method, args) -> {
                    boolean sends = method.getName().equals("prepareStatement") || method.getName().equals("commit");
                    if (sends && ThreadLocalRandom.current().nextDouble() < chance) {
                        LockSupport.parkNanos(PAUSE.toNanos());
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
