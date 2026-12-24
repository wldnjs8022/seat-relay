#!/usr/bin/env bash
# docker compose로 띄운 서버 두 대에 HTTP로 이야기 하나를 끝까지 시켜 본다. 중간에 서버 한 대를 죽인다.
#   docker compose up -d --wait && scripts/smoke.sh
set -euo pipefail

api=${API:-http://localhost:8090/api}

# call <사람> <메서드> <경로> [JSON]. 사람마다 줄을 한 번만 서므로 요청 번호는 늘 1이다.
call() {
  local user=$1 method=$2 path=$3 body=${4:-}
  curl --fail-with-body -sS -X "$method" -H "X-User-Id: $user" -H "Idempotency-Key: 1" \
    ${body:+-H "Content-Type: application/json" -d "$body"} "$api$path"
}

expect() {
  local what=$1 expected=$2 actual=$3
  if [[ $expected != "$actual" ]]; then
    echo "실패: $what 이(가) $expected 이어야 하는데 $actual 이다" >&2
    exit 1
  fi
  echo "확인: $what = $actual"
}

show=$(call nobody POST /shows '{"title": "스모크 테스트", "rows": 1, "seatsPerRow": 2, "closesInMinutes": 30}' | jq .id)
kim=$(call kim POST "/shows/$show/waitings" | jq .waitingId)
lee=$(call lee POST "/shows/$show/waitings" | jq .waitingId)
expect "같은 등록을 다시 보냈을 때 kim의 순번" "$kim" "$(call kim POST "/shows/$show/waitings" | jq .waitingId)"

ticket=$(call nobody GET "/shows/$show" | jq '.seats[0].assignmentId')
# 이 취소를 받은 서버가 제안을 만든다. 어느 서버인지는 답의 헤더에 적혀 있다.
maker=$(curl --fail-with-body -sS -o /dev/null -D - -X POST -H "X-User-Id: buyer-A1" "$api/assignments/$ticket/cancel" |
  tr -d '\r' | awk 'tolower($1) == "x-served-by:" { print $2 }')
expect "취소표를 제안받은 첫 사람의 상태" OFFERED "$(call kim GET "/waitings/$kim" | jq -r .status)"

echo "제안을 만든 $maker을(를) 죽인다"
docker compose kill "$maker" > /dev/null 2>&1

# kim은 답하지 않는다. 제안을 만든 서버가 죽었어도 남은 서버가 마감을 보고 lee에게 넘긴다.
for _ in $(seq 60); do
  status=$(call lee GET "/waitings/$lee" | jq -r .status)
  [[ $status == OFFERED ]] && break
  sleep 0.5
done
expect "답하지 않은 첫 사람의 상태" LAPSED "$(call kim GET "/waitings/$kim" | jq -r .status)"
expect "이어서 제안받은 다음 사람의 상태" OFFERED "$status"

offer=$(call lee GET "/waitings/$lee" | jq .offer.assignmentId)
call lee POST "/assignments/$offer/accept" > /dev/null
expect "같은 수락을 다시 보냈을 때의 답" CONFIRMED "$(call lee POST "/assignments/$offer/accept" | jq -r .status)"
expect "A1의 주인" lee "$(call nobody GET "/shows/$show" | jq -r '.seats[0].userId')"

docker compose up -d --wait "$maker" > /dev/null 2>&1

# 둘이 온 kim이 앞이고 혼자 온 lee가 뒤다. 두 자리가 하나씩 취소되면 먼저 난 자리는 lee에게 간다. lee가 거절해 두 자리가 모이면 kim이 한꺼번에
# 받는다.
show=$(call nobody POST /shows '{"title": "일행", "rows": 1, "seatsPerRow": 2, "closesInMinutes": 30}' | jq .id)
kim=$(call kim POST "/shows/$show/waitings" '{"partySize": 2}' | jq .waitingId)
lee=$(call lee POST "/shows/$show/waitings" | jq .waitingId)
tickets=$(call nobody GET "/shows/$show" | jq -r '.seats[] | "\(.userId) \(.assignmentId)"')
while read -r buyer ticket; do
  call "$buyer" POST "/assignments/$ticket/cancel" > /dev/null
done <<< "$tickets"
expect "한 자리씩 났을 때 둘이 온 앞사람의 상태" WAITING "$(call kim GET "/waitings/$kim" | jq -r .status)"
expect "먼저 난 자리를 제안받은 뒷사람의 좌석" A1 "$(call lee GET "/waitings/$lee" | jq -r '.offer.seats | join(" ")')"
offer=$(call lee GET "/waitings/$lee" | jq .offer.assignmentId)
call lee POST "/assignments/$offer/decline" > /dev/null
expect "두 자리가 모이자 앞사람이 제안받은 좌석" "A1 A2" "$(call kim GET "/waitings/$kim" | jq -r '.offer.seats | join(" ")')"
offer=$(call kim GET "/waitings/$kim" | jq .offer.assignmentId)
call kim POST "/assignments/$offer/accept" > /dev/null
expect "A1과 A2의 주인" "kim kim" "$(call nobody GET "/shows/$show" | jq -r '[.seats[].userId] | join(" ")')"
echo "통과"
