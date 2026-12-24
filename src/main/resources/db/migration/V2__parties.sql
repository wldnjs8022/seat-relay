-- 일행. 한 사람이 붙은 좌석을 넷까지 한 번에 제안받는다. 배정 하나는 이제 좌석 하나가 아니라 붙은 좌석 묶음 하나다.

-- 제외 제약(EXCLUDE)에서 bigint를 =로 견주려면 있어야 한다. PostgreSQL 공식 이미지에 들어 있고, 데이터베이스의 주인이면 만들 수 있다.
CREATE EXTENSION IF NOT EXISTS btree_gist;

-- 좌석의 위치. 위치가 이어지면 붙은 좌석이다. 줄이 바뀌면 셋 이상 건너뛴다(A40은 1040, B1은 2001). 지금까지의 좌석은 모두 이름이 "글자
-- 하나 + 번호"다. 아닌 것이 있으면 여기서 멈추고 아무것도 바꾸지 않는다.
ALTER TABLE seats ADD COLUMN position int;
UPDATE seats SET position = (ascii(label) - 64) * 1000 + substr(label, 2)::int;
ALTER TABLE seats
    ALTER COLUMN position SET NOT NULL,
    ADD CONSTRAINT seats_position UNIQUE (show_id, position);

-- 함께 줄을 설 수 있는 가장 큰 인원. 나란히 앉을 수 있는 만큼이고 많아도 4명이다. 좌석의 배치는 바뀌지 않으므로 공연을 만들 때 정한다.
ALTER TABLE shows ADD COLUMN max_party int CHECK (max_party BETWEEN 1 AND 4);
UPDATE shows SET max_party = least(4, coalesce((
    SELECT max(seats) FROM (
        SELECT count(*) AS seats
        -- 이어지는 위치에서는 위치와 차례가 함께 하나씩 늘어서 둘의 차이가 같다.
        FROM (SELECT position - row_number() OVER (ORDER BY position) AS run FROM seats WHERE show_id = shows.id) s
        GROUP BY run) runs), 1));
ALTER TABLE shows ALTER COLUMN max_party SET NOT NULL;

-- 인원. 지금까지는 모두 혼자다. 앞으로는 인원을 빠뜨린 INSERT를 혼자로 치지 않고 막는다.
ALTER TABLE waitings ADD COLUMN party_size int NOT NULL DEFAULT 1 CHECK (party_size BETWEEN 1 AND 4);
ALTER TABLE waitings
    ALTER COLUMN party_size DROP DEFAULT,
    -- 배정이 대기를 인원까지 함께 가리키게 한다(as_many_seats_as_people).
    ADD CONSTRAINT waitings_party UNIQUE (show_id, id, party_size);

-- 배정은 first_position부터 seat_count개의 좌석이다. 지금까지의 배정은 모두 한 좌석이다.
ALTER TABLE assignments ADD COLUMN first_position int, ADD COLUMN seat_count int NOT NULL DEFAULT 1;
UPDATE assignments a SET first_position = s.position FROM seats s WHERE s.id = a.seat_id;
-- 저장하는 생성 열을 더하면 테이블을 새로 쓰면서 UPDATE가 남긴 옛 행을 버린다. 그래서 제약보다 먼저 한다. 옛 행은 first_position이 NULL이라
-- 끝없는 범위로 읽힌다. 남겨 두면 제약을 만드는 동안 모든 행이 그것들과 겹쳐서 몇 배 느려진다.
ALTER TABLE assignments
    DROP COLUMN seat_id,
    ALTER COLUMN first_position SET NOT NULL,
    ALTER COLUMN seat_count DROP DEFAULT,
    ADD COLUMN last_position int NOT NULL GENERATED ALWAYS AS (first_position + seat_count - 1) STORED;

ALTER TABLE assignments
    -- 넷까지만 받는다. 더 긴 묶음은 양 끝에 좌석이 있어도 다음 줄로 넘어갈 수 있다(1001부터 1001개면 A1에서 B1까지다).
    ADD CONSTRAINT one_to_four_seats CHECK (seat_count BETWEEN 1 AND 4),
    -- 제안은 인원만큼의 좌석이다. 다른 공연의 대기와 섞이지 않는 것도 여기서 지킨다.
    DROP CONSTRAINT assignments_show_id_waiting_id_fkey,
    ADD CONSTRAINT as_many_seats_as_people
        FOREIGN KEY (show_id, waiting_id, seat_count) REFERENCES waitings (show_id, id, party_size),
    -- 대기가 없는 배정은 처음 예매한 표뿐이다. 대기도 마감도 없는 제안은 위의 외래 키와 offer_has_deadline을 지나간다.
    ADD CONSTRAINT offer_has_waiting CHECK (waiting_id IS NOT NULL OR status IN ('CONFIRMED', 'CANCELLED')),
    -- 묶음의 양 끝에 좌석이 있다. 줄이 바뀔 때 셋 이상 건너뛰고 묶음은 넷을 넘지 않으므로, 양 끝이 있으면 다음 줄로 넘어가지 않는다.
    ADD CONSTRAINT first_seat_exists FOREIGN KEY (show_id, first_position) REFERENCES seats (show_id, position),
    ADD CONSTRAINT last_seat_exists FOREIGN KEY (show_id, last_position) REFERENCES seats (show_id, position),
    -- 살아 있는 배정끼리는 좌석이 겹치지 않는다. 코드가 틀려도 DB가 막는다.
    ADD CONSTRAINT assignments_one_live_per_seat EXCLUDE USING gist
        (show_id WITH =, int4range(first_position, last_position, '[]') WITH &&) WHERE (status IN ('OFFERED', 'CONFIRMED')),
    -- 한 번 제안한 좌석은 같은 대기에게 다시 제안하지 않는다. 줄을 읽을 때도 이 인덱스로 그 사람에게 제안했던 좌석을 찾는다.
    ADD CONSTRAINT assignments_never_same_seat_twice EXCLUDE USING gist
        (waiting_id WITH =, int4range(first_position, last_position, '[]') WITH &&) WHERE (waiting_id IS NOT NULL);

-- 배정의 외래 키만 쓰던 것이다. 배정은 이제 좌석을 위치로 가리킨다.
ALTER TABLE seats DROP CONSTRAINT seats_show_id_id_key;

-- 한 자리만 비었으면 혼자 온 사람만, 둘이 붙어서 비었으면 둘까지 온 사람만 앞에서부터 찾는다. 인원마다 인덱스를 두면 앉을 수 없는 일행이 앞에 길게
-- 서 있어도 읽지 않고, 통계가 낡아도 그렇다. 넷까지 찾을 때는 waitings_line을 쓴다.
CREATE INDEX waitings_line_1 ON waitings (show_id, id) WHERE status = 'WAITING' AND party_size <= 1;
CREATE INDEX waitings_line_2 ON waitings (show_id, id) WHERE status = 'WAITING' AND party_size <= 2;
CREATE INDEX waitings_line_3 ON waitings (show_id, id) WHERE status = 'WAITING' AND party_size <= 3;
