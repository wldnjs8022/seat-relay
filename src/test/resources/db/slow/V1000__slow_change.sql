-- 트랜잭션을 연 채 쉬는 연결을 DB가 끊는 시간(1.5초)보다 오래 걸리는 변경. SlowMigrationTest가 쓴다.
SELECT pg_sleep(2);
