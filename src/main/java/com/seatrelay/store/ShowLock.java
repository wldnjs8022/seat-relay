package com.seatrelay.store;

import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

/**
 * 공연 잠금. 공연 번호로 거는 PostgreSQL 권고 잠금이고, 트랜잭션이 끝나면 저절로 풀린다.
 *
 * <p>줄에 서기만 하는 등록은 공유로, 그 밖의 모든 일은 배타로 건다. 자세한 규칙과 고른 까닭은 docs/design.md의 "잠금 규칙"에 있다.
 *
 * <p>잠금을 얻는 문장에서는 아무것도 읽지 않는다. READ COMMITTED에서 문장은 시작할 때의 스냅숏으로 읽으므로, 같은 문장에서
 * 읽으면 잠금을 기다리는 동안 커밋된 것을 보지 못한다.
 */
@Component
public class ShowLock {

    private static final String LOCK_NOT_AVAILABLE = "55P03";

    private final JdbcClient jdbc;

    public ShowLock(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void shared(long showId) {
        lock("SELECT pg_advisory_xact_lock_shared(:showId)", showId);
    }

    public void exclusive(long showId) {
        lock("SELECT pg_advisory_xact_lock(:showId)", showId);
    }

    /** 배타로 걸되 잠깐만 기다린다. DB가 재는 시간이라, 기다리던 서버가 멈춰도 줄에서 빠진다. */
    public void exclusiveBriefly(long showId) {
        jdbc.sql("SET LOCAL lock_timeout = '300ms'").update();
        exclusive(showId);
    }

    private void lock(String sql, long showId) {
        // 트랜잭션 밖이면 문장이 끝나자마자 풀려서 아무것도 지키지 못한다.
        Assert.state(TransactionSynchronizationManager.isActualTransactionActive(), "a show lock needs a transaction");
        try {
            jdbc.sql(sql).param("showId", showId).query((rs, row) -> 1).single();
        } catch (UncategorizedSQLException e) {
            // 스프링의 기본 번역기는 PostgreSQL의 코드표를 보지 않아서 lock_timeout을 잠금 실패로 옮겨 주지 않는다. 그대로 두면 503이
            // 아니라 500으로 답하게 된다.
            if (LOCK_NOT_AVAILABLE.equals(e.getSQLException().getSQLState())) {
                throw new CannotAcquireLockException("Gave up waiting for the lock of show " + showId, e);
            }
            throw e;
        }
    }
}
