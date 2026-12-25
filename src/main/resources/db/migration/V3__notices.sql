-- 알림. 제안하면 받은 사람에게 알린다. 보낼 알림을 따로 적어 두지 않는다. 답을 기다리는 제안 가운데 아직 알리지 못한 것이 곧 보낼 알림이다.

ALTER TABLE assignments
    -- 통신사가 알림을 받아 두었다는 답을 적은 때. 아직 알리지 못했으면 NULL이다. 앞의 버전에서 끝난 제안도 알린 적이 없으므로 NULL이다.
    ADD COLUMN notified_at timestamptz,
    -- 이때가 되면 보낸다. 보내려고 집은 서버가 뒤로 미룬다. 그 서버가 보내다 죽으면 이때 다른 서버가 다시 집는다. 값을 넣지 않으면 제안한 때가
    -- 들어가 곧바로 보낼 알림이 된다. 그래서 제안하는 코드가 알림을 잊을 수 없다. 앞의 버전이 제안해 둔 것도 서버가 뜨는 대로 알린다.
    ADD COLUMN notice_due_at timestamptz NOT NULL DEFAULT now(),
    -- 마지막으로 집은 서버. 서버가 뜰 때마다 새로 짓는 이름이다. 다시 집을 때는 이 서버가 다른 서버에게 양보한다.
    ADD COLUMN notice_claimed_by uuid;

-- 보낼 때가 된 알림을 찾는다. 알리거나 답이 오면 여기서 빠지므로, 팔린 표가 아무리 많아도 작다.
CREATE INDEX assignments_to_notify ON assignments (notice_due_at) WHERE status = 'OFFERED' AND notified_at IS NULL;
