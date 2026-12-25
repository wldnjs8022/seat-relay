#!/usr/bin/env bash
# docker compose로 띄운 서버 두 대에 HTTP로 이야기 셋을 끝까지 시켜 본다. 중간에 서버를 죽이고 통신사를 끊는다.
#   docker compose up -d --build --wait && scripts/smoke.sh
set -euo pipefail

api=${API:-http://localhost:8090/api}
carrier=${CARRIER:-http://localhost:8090/carrier}

# call <사람> <메서드> <경로> [JSON]. 사람마다 줄을 한 번만 서므로 요청 번호는 늘 1이다.
call() {
  local user=$1 method=$2 path=$3 body=${4:-}
  curl --fail-with-body -sS -X "$method" -H "X-User-Id: $user" -H "Idempotency-Key: 1" \
    ${body:+-H "Content-Type: application/json" -d "$body"} "$api$path"
}

# 가짜 통신사의 상태를 바꾼다. OK, SLOW, SILENT, DOWN 가운데 하나다.
carrier_becomes() {
  curl --fail-with-body -sS -o /dev/null -X PUT -d "$1" "$carrier/mode"
}

# cancel <사람> <배정>. 취소를 받아 제안을 만든 서버의 이름을 돌려준다. 답의 헤더에 적혀 있다.
cancel() {
  curl --fail-with-body -sS -o /dev/null -D - -X POST -H "X-User-Id: $1" "$api/assignments/$2/cancel" |
    tr -d '\r' | awk 'tolower($1) == "x-served-by:" { print $2 }'
}

expect() {
  local what=$1 expected=$2 actual=$3
  if [[ $expected != "$actual" ]]; then
    echo "실패: $what 이(가) $expected 이어야 하는데 $actual 이다" >&2
    exit 1
  fi
  echo "확인: $what = $actual"
}

# expect_notice <공연> <사람> <대기>. 통신사에 알림이 닿기를 기다렸다가, 적힌 좌석과 마감이 그 사람이 쥔 제안과 같은지 본다.
expect_notice() {
  local show=$1 user=$2 waiting=$3 notice offer
  for _ in $(seq 40); do
    notice=$(curl --fail-with-body -sS "$carrier/notices?show=$show" |
      jq -r --arg user "$user" 'map(.notice | select(.to == $user))[0] // empty | "\(.seats | join(" ")) \(.until)"')
    [[ -n $notice ]] && break
    sleep 0.25
  done
  offer=$(call "$user" GET "/waitings/$waiting" | jq -r '.offer | "\(.seats | join(" ")) \(.expiresAt)"')
  expect "${user}의 알림에 적힌 좌석과 마감" "$offer" "$notice"
}

carrier_becomes OK

show=$(call nobody POST /shows '{"title": "스모크 테스트", "rows": 1, "seatsPerRow": 2, "closesInMinutes": 30}' | jq .id)
kim=$(call kim POST "/shows/$show/waitings" | jq .waitingId)
lee=$(call lee POST "/shows/$show/waitings" | jq .waitingId)
expect "같은 등록을 다시 보냈을 때 kim의 순번" "$kim" "$(call kim POST "/shows/$show/waitings" | jq .waitingId)"

ticket=$(call nobody GET "/shows/$show" | jq '.seats[0].assignmentId')
maker=$(cancel buyer-A1 "$ticket")
expect "취소표를 제안받은 첫 사람의 상태" OFFERED "$(call kim GET "/waitings/$kim" | jq -r .status)"
expect_notice "$show" kim "$kim"

echo "제안을 만든 ${maker}을(를) 죽인다"
docker compose kill "$maker" > /dev/null 2>&1

# kim은 답하지 않는다. 제안을 만든 서버가 죽었어도 남은 서버가 마감을 보고 lee에게 넘긴다.
for _ in $(seq 60); do
  status=$(call lee GET "/waitings/$lee" | jq -r .status)
  [[ $status == OFFERED ]] && break
  sleep 0.5
done
expect "답하지 않은 첫 사람의 상태" LAPSED "$(call kim GET "/waitings/$kim" | jq -r .status)"
expect "이어서 제안받은 다음 사람의 상태" OFFERED "$status"
expect_notice "$show" lee "$lee"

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

# 통신사가 알림을 받지 않을 때 좌석이 나고, 제안을 만든 서버까지 죽는다. 통신사가 살아나면 남은 서버가 알린다.
show=$(call nobody POST /shows '{"title": "알림", "rows": 1, "seatsPerRow": 1, "closesInMinutes": 30}' | jq .id)
kim=$(call kim POST "/shows/$show/waitings" | jq .waitingId)
ticket=$(call nobody GET "/shows/$show" | jq '.seats[0].assignmentId')
echo "통신사를 끊는다"
carrier_becomes DOWN
maker=$(cancel buyer-A1 "$ticket")
sleep 2
expect "통신사가 끊긴 동안 난 좌석의 상태와 알린 때" "OFFERED null" \
  "$(call nobody GET "/shows/$show" | jq -r '.seats[0] | "\(.state) \(.notifiedAt)"')"
echo "제안을 만든 ${maker}을(를) 죽이고 통신사를 잇는다"
docker compose kill "$maker" > /dev/null 2>&1
carrier_becomes OK
expect_notice "$show" kim "$kim"
offer=$(call kim GET "/waitings/$kim" | jq .offer.assignmentId)
expect "알림을 받은 kim이 수락했을 때의 답" CONFIRMED "$(call kim POST "/assignments/$offer/accept" | jq -r .status)"
docker compose up -d --wait "$maker" > /dev/null 2>&1
echo "통과"
