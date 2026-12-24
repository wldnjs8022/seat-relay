-- 취소표 릴레이의 테이블과 제약. 상태의 뜻과 전이는 docs/design.md에 있다.
-- 번호는 모두 IDENTITY(CACHE 1)다. waitings.id는 순번이라서 캐시를 늘리면 안 된다. 연결마다 번호를 미리 받아 두면 늦게 온
-- 사람이 앞 번호를 받는다.

-- 공연 회차. offers_close_at 뒤에는 취소표를 제안하지 않는다.
CREATE TABLE shows (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    title           text        NOT NULL,
    offers_close_at timestamptz NOT NULL
);

-- 좌석. empty_since가 NULL이면 주인이 있고, 값이 있으면 그때부터 비어 있다. 배정에서 셈할 수 있는 값이지만, 대기 등록이 "빈
-- 좌석이 있나"를 좌석 수와 상관없이 바로 알아야 해서 둔다.
CREATE TABLE seats (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    show_id     bigint NOT NULL REFERENCES shows,
    label       text   NOT NULL,
    empty_since timestamptz,
    UNIQUE (show_id, label),
    UNIQUE (show_id, id)
);

CREATE INDEX seats_empty ON seats (show_id, empty_since, id) WHERE empty_since IS NOT NULL;

-- 대기. id가 작을수록 앞 순번이다.
CREATE TABLE waitings (
    id         bigint GENERATED ALWAYS AS IDENTITY,
    show_id    bigint      NOT NULL REFERENCES shows,
    user_id    text        NOT NULL,
    status     text        NOT NULL CHECK (status IN ('WAITING', 'OFFERED', 'SEATED', 'LAPSED', 'LEFT')),
    offers     int         NOT NULL DEFAULT 0, -- 지금까지 받은 제안의 수
    joined_at  timestamptz NOT NULL,
    ended_at   timestamptz,
    -- id만의 B-tree는 두지 않는다. 있으면 PostgreSQL이 줄의 맨 앞을 찾을 때 통계에 따라 그쪽을 골라서, 모든 공연의 끝난 대기를 처음부터
    -- 훑는다.
    PRIMARY KEY (show_id, id),
    CONSTRAINT over_has_ended_at CHECK ((status IN ('WAITING', 'OFFERED')) = (ended_at IS NULL))
);

-- 한 사람은 한 공연에 살아 있는 대기를 하나만 가진다.
CREATE UNIQUE INDEX waitings_one_live_per_user ON waitings (show_id, user_id) WHERE status IN ('WAITING', 'OFFERED');
-- 줄의 맨 앞부터 읽는다.
CREATE INDEX waitings_line ON waitings (show_id, id) WHERE status = 'WAITING';
-- 번호로 대기 하나를 찾는다. hash는 순서대로 읽을 수 없어서 위에 적은 일이 생기지 않는다.
CREATE INDEX waitings_by_id ON waitings USING hash (id);

-- 등록 요청과 그때 알려 준 대기. 같은 요청은 언제 다시 와도, 그 대기가 이미 끝났어도 같은 것을 알려 준다. 줄을 새로 세운 요청뿐 아니라 이미
-- 서 있던 자리를 알려 준 요청도 적는다.
CREATE TABLE join_requests (
    show_id    bigint NOT NULL,
    user_id    text   NOT NULL,
    request_id text   NOT NULL,
    waiting_id bigint NOT NULL,
    PRIMARY KEY (show_id, user_id, request_id),
    FOREIGN KEY (show_id, waiting_id) REFERENCES waitings (show_id, id)
);

-- 배정. 좌석 하나가 한 사람에게 간 기록이다. 처음 예매한 표(waiting_id가 NULL)도, 제안받은 취소표도 여기에 있다.
-- 복합 외래 키는 다른 공연의 좌석이나 대기와 섞이지 않게 한다.
CREATE TABLE assignments (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    show_id      bigint NOT NULL,
    seat_id      bigint NOT NULL,
    waiting_id   bigint,
    user_id      text   NOT NULL,
    status       text   NOT NULL CHECK (status IN ('OFFERED', 'CONFIRMED', 'DECLINED', 'EXPIRED', 'CANCELLED')),
    offered_at   timestamptz,
    expires_at   timestamptz,
    confirmed_at timestamptz,
    ended_at     timestamptz,
    FOREIGN KEY (show_id, seat_id) REFERENCES seats (show_id, id),
    FOREIGN KEY (show_id, waiting_id) REFERENCES waitings (show_id, id),
    -- 처음 예매한 표에는 제안이 없다. 제안에는 늘 마감이 있다.
    CONSTRAINT offer_has_deadline
        CHECK ((waiting_id IS NULL) = (offered_at IS NULL) AND (waiting_id IS NULL) = (expires_at IS NULL)),
    CONSTRAINT confirmed_has_confirmed_at CHECK ((status IN ('CONFIRMED', 'CANCELLED')) = (confirmed_at IS NOT NULL)),
    CONSTRAINT over_has_ended_at CHECK ((status IN ('OFFERED', 'CONFIRMED')) = (ended_at IS NULL)),
    -- 수락과 거절은 마감 전에만 받고, 만료는 마감 뒤에만 한다.
    CONSTRAINT accepted_in_time CHECK (confirmed_at < expires_at),
    CONSTRAINT declined_in_time CHECK (status <> 'DECLINED' OR ended_at < expires_at),
    CONSTRAINT expired_after_deadline CHECK (status <> 'EXPIRED' OR ended_at >= expires_at)
);

-- 좌석 하나에 살아 있는 배정은 하나뿐이다. 코드가 틀려도 DB가 막는다.
CREATE UNIQUE INDEX assignments_one_live_per_seat ON assignments (seat_id) WHERE status IN ('OFFERED', 'CONFIRMED');
-- 한 사람이 받아 둔 제안은 하나뿐이다.
CREATE UNIQUE INDEX assignments_one_open_offer_per_waiting ON assignments (waiting_id) WHERE status = 'OFFERED';
-- 같은 좌석을 같은 대기에게 두 번 제안하지 않는다. 다음 사람을 고르는 쿼리도 이 인덱스로, 그 사람에게 이미 제안했던 좌석을 거른다.
CREATE UNIQUE INDEX assignments_never_same_seat_twice ON assignments (seat_id, waiting_id);
-- 스위퍼가 마감이 지난 제안을 찾는다.
CREATE INDEX assignments_deadline ON assignments (expires_at) WHERE status = 'OFFERED';
-- 현황판이 한 공연의 움직임을 읽는다.
CREATE INDEX assignments_of_show ON assignments (show_id);
