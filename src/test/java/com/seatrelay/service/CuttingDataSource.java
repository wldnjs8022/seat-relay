package com.seatrelay.service;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.locks.LockSupport;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * DB에 무언가를 보내기 직전에 연결을 끊거나 멈추는 DataSource. 서버가 그 자리에서 죽거나 멈춘 것을 흉내 낸다.
 *
 * <p>DB가 보는 것은 진짜로 죽었을 때와 같다. 운영체제가 죽은 프로세스의 소켓을 닫듯이 여기서도 소켓을 닫고, 그 뒤로는 롤백도
 * 보내지 않는다. 보내는 것으로 세는 것은 SQL 하나하나와 COMMIT이다. 마지막 COMMIT 다음에서 끊으면 "커밋은 됐는데 답을 못 한"
 * 죽음이 된다.
 *
 * <p>죽일 때는 연결 풀 없이 쓴다. 풀은 끊긴 연결을 돌려받아 뒷정리하려 드는데, 죽은 프로세스에는 풀도 없다.
 */
public final class CuttingDataSource extends DelegatingDataSource {

    /** 프로세스가 사라졌다. 예외로 잡아 처리하는 코드가 없도록 Error로 둔다. */
    public static final class Crash extends Error {
        private Crash(int sent) {
            super("died after " + sent + " round trips", null, false, false);
        }
    }

    private int sent;
    private int dieAfter = Integer.MAX_VALUE;
    private int freezeAfter = Integer.MAX_VALUE;
    private Duration freeze;
    private boolean dead;

    public CuttingDataSource(DataSource target) {
        super(target);
    }

    /** 지금부터 {@code n}개를 보낸 뒤, 다음 것을 보내기 전에 죽는다. */
    public void dieAfter(int n) {
        sent = 0;
        dead = false;
        dieAfter = n;
    }

    /** 지금부터 {@code n}개를 보낸 뒤, 다음 것을 보내기 전에 {@code freeze}만큼 멈춘다. 그리고 아무 일 없던 듯이 이어 간다. */
    void freezeAfter(int n, Duration freeze) {
        stayAlive();
        freezeAfter = n;
        this.freeze = freeze;
    }

    /** 죽지 않고 세기만 한다. 죽어 있었다면 다시 켠다. */
    void stayAlive() {
        dieAfter(Integer.MAX_VALUE);
    }

    int sent() {
        return sent;
    }

    @Override
    public Connection getConnection() throws SQLException {
        Connection real = super.getConnection();
        return proxy(Connection.class, (method, args) -> {
            if (dead) {
                return nothing(method);
            }
            if (method.getName().equals("commit")) {
                gap(real);
                invoke(real, method, args);
                sent++;
                gap(real);
                return null;
            }
            Object result = invoke(real, method, args);
            return result instanceof PreparedStatement statement ? counting(real, statement) : result;
        });
    }

    private PreparedStatement counting(Connection real, PreparedStatement statement) {
        return proxy(PreparedStatement.class, (method, args) -> {
            if (dead) {
                return nothing(method);
            }
            if (!method.getName().startsWith("execute")) {
                return invoke(statement, method, args);
            }
            gap(real);
            Object result = invoke(statement, method, args);
            sent++;
            return result;
        });
    }

    private void gap(Connection real) throws SQLException {
        if (sent == dieAfter) {
            dead = true;
            real.abort(Runnable::run);
            throw new Crash(sent);
        }
        if (sent == freezeAfter) {
            freezeAfter = Integer.MAX_VALUE;
            LockSupport.parkNanos(freeze.toNanos());
        }
    }

    /** 죽은 프로세스는 롤백도 연결 닫기도 하지 못한다. 스프링이 뒷정리를 불러도 아무 일도 하지 않는다. */
    private static Object nothing(Method method) {
        Class<?> type = method.getReturnType();
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        return null;
    }

    private interface Handler {
        Object handle(Method method, Object[] args) throws Throwable;
    }

    private static <T> T proxy(Class<T> type, Handler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (self, method, args) -> handler.handle(method, args)));
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
