#!/usr/bin/env bash
# Local check of infra/sip (Flexisip) with its self-signed fallback certificate.
#
# Runs the real docker-compose.yml (plus test/compose.test.yml) on this machine
# with SIP_DOMAIN=sip.sbkubric.com resolving to 127.0.0.1 and an accounts file
# of three accounts (robby, office-phone, mobile), and Linux pjsua clients
# (PJSIP 2.18) with the spike's settings: SIP over TLS with certificate
# verification, digest auth, mandatory SDES-SRTP, G.711 only, 20 ms, null
# audio. Checks:
#   1. negative: wrong password, no credentials, call to another domain;
#   2. call A, spike settings (ICE + STUN on the server's own STUN);
#   3. call B, ICE off: media can only go through Flexisip's MediaRelay;
#      each call: robby -> office-phone, auto-answer, 1000 Hz / 440 Hz tones
#      both ways, recordings checked, SRTP suite, clean hang-up;
#   4. office-phone -> mobile (an account name: normal routing), and
#      office-phone -> +79001234567 (a phone number: what reaches robby);
#   5. device limit: MAX_CONTACTS_PER_ACCOUNT=2, a third device of "mobile";
#   6. live reload of the accounts file (robby-reload-accounts): new account,
#      new password, removed account, a broken file; no restart, robby's
#      registration from before the reload still gets calls;
#   7. certificate renewal through certbot/deploy-hook.sh without a restart.
#
# Needs root (the clients run in a private mount namespace with their own
# /etc/hosts), Docker with compose, openssl, python3, and pjsua:
#   PJSUA=/path/to/pjsua ./test/run-check.sh
# Behind a TLS-inspecting proxy pass its CA for the image build:
#   EXTRA_CA_FILE=/path/to/ca.pem
# KEEP=1 leaves the server running. Output: test/out/summary.txt and logs.
set -euo pipefail

TEST=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$TEST/.." && pwd)
GEN=$TEST/generated
OUT=$TEST/out
PJSUA=${PJSUA:-$(command -v pjsua || true)}
DOMAIN=${SIP_DOMAIN:-sip.sbkubric.com}
CALL_SECS=${CALL_SECS:-10}
KEEP=${KEEP:-0}
PROJECT=${COMPOSE_PROJECT:-robby-sip-test}
IMAGE=robby-flexisip:2.6.2-1
NUMBER=+79001234567

[[ -n "$PJSUA" && -x "$PJSUA" ]] || { echo "set PJSUA=/path/to/pjsua (test/build-pjsua-linux.sh builds one)" >&2; exit 2; }
[[ $(id -u) -eq 0 ]] || { echo "run as root (unshare + bind-mount of /etc/hosts for the clients)" >&2; exit 2; }
for t in docker openssl python3 unshare; do command -v "$t" >/dev/null || { echo "missing: $t" >&2; exit 2; }; done

rm -rf "$OUT" "$GEN"
mkdir -p "$OUT" "$GEN/data/tls" "$GEN/data/log"

pwgen() { openssl rand -hex 16; }
ROBBY_PW=$(pwgen); OFFICE_PW=$(pwgen); MOBILE_PW=$(pwgen); MOBILE_PW2=$(pwgen); TABLET_PW=$(pwgen)
(umask 077
cat > "$GEN/accounts" <<EOF
# test accounts (generated)
robby         $ROBBY_PW
office-phone  $OFFICE_PW

mobile	$MOBILE_PW
EOF
# After the reload: mobile gets a new password, tablet is new, office-phone is gone.
cat > "$GEN/accounts.reload" <<EOF
robby   $ROBBY_PW
mobile  $MOBILE_PW2
tablet  $TABLET_PW
EOF
printf 'robby %s\nshort tooshort\n' "$ROBBY_PW" > "$GEN/accounts.broken"
cat > "$GEN/test.env" <<EOF
SIP_DOMAIN=$DOMAIN
ACCOUNTS_FILE=$GEN/accounts
COMPOSE_PROFILES=
MEDIARELAY_PREVENT_LOOPS=false
MAX_CONTACTS_PER_ACCOUNT=2
FLEXISIP_LOG_LEVEL=${FLEXISIP_LOG_LEVEL:-message}
EOF
)

compose() {
  docker compose -p "$PROJECT" --project-directory "$ROOT" --env-file "$GEN/test.env" \
    -f "$ROOT/docker-compose.yml" -f "$TEST/compose.test.yml" "$@"
}
fcli() { compose exec -T flexisip python3 /opt/belledonne-communications/bin/flexisip_cli.py --pid 1 "$@" 2>&1; }
PIDS=()
# Stops this run's pjsua clients (killing the background job leaves pjsua running).
stop_clients() {
  for p in "${PIDS[@]}"; do kill "$p" 2>/dev/null || true; done
  pkill -f -- "--log-file=$OUT/" 2>/dev/null || true
}
cleanup() {
  stop_clients
  if [[ "$KEEP" != 1 ]]; then compose down -v --remove-orphans >/dev/null 2>&1 || true; fi
}
trap cleanup EXIT

# Clients see the domain as this machine.
printf '127.0.0.1 localhost\n127.0.0.1 %s\n' "$DOMAIN" > "$GEN/hosts"
in_ns() { unshare -m sh -c 'mount --bind "$0" /etc/hosts && exec "$@"' "$GEN/hosts" "$@"; }

python3 "$TEST/wavtool.py" tone "$GEN/robby-tone.wav" 1000 60
python3 "$TEST/wavtool.py" tone "$GEN/office-tone.wav" 440 60

# Server.
if [[ -n "${EXTRA_CA_FILE:-}" ]]; then
  docker build -q --secret "id=extra_ca,src=$EXTRA_CA_FILE" -t "$IMAGE" "$ROOT/flexisip" >/dev/null
  compose up -d --no-build --force-recreate >/dev/null 2>&1
else
  compose up -d --build --force-recreate >/dev/null 2>&1
fi
for _ in $(seq 1 60); do
  [[ -s "$GEN/data/tls/cert.pem" ]] && openssl s_client -connect 127.0.0.1:5061 -brief </dev/null >/dev/null 2>&1 && break
  sleep 1
done
compose logs --no-color flexisip > "$OUT/flexisip-start.log" 2>&1 || true
openssl s_client -connect 127.0.0.1:5061 -brief </dev/null >/dev/null 2>&1 || { echo "Flexisip did not start, see out/flexisip-start.log" >&2; exit 1; }
CA=$GEN/data/tls/cert.pem   # the self-signed fallback is its own trust anchor
compose exec -T flexisip grep -E '^(max-contacts-by-aor|max-calls|cache-expire)=' /run/flexisip/flexisip.conf \
  > "$OUT/limits.txt" 2>&1 || true
STARTED=$(docker inspect -f '{{.State.StartedAt}}' "$(compose ps -q flexisip)")

COMMON=(
  --null-audio --clock-rate=8000 --snd-clock-rate=8000 --ptime=20 --no-vad --ec-tail=0
  --use-tls --no-udp --tls-ca-file="$CA" --tls-verify-server
  --use-srtp=2 --srtp-secure=1 --srtp-keying=0
  --dis-codec=speex --dis-codec=iLBC --dis-codec=GSM --dis-codec=G722 --dis-codec=L16 --dis-codec=opus
  --proxy="sip:$DOMAIN;transport=tls;lr"
  --realm='*' --reg-timeout=300 --max-calls=1
  --log-level=5 --app-log-level=3 --no-color
)
REG=(--registrar="sip:$DOMAIN;transport=tls")
ICE_ON=(--use-ice --stun-srv="$DOMAIN:3478")
ICE_OFF=()
# pjsua listens on --local-port (TCP) and the next port (TLS): keep ports 10 apart.
as() { # login password -> pjsua account args
  printf '%s\n' --id="sip:$1@$DOMAIN" --username="$1" --password="$2"
}
ROBBY=($(as robby "$ROBBY_PW")); OFFICE=($(as office-phone "$OFFICE_PW")); MOBILE=($(as mobile "$MOBILE_PW"))

# pjsua as <who>, lifetime in seconds, extra args...
pj() {
  local name=$1 life=$2; shift 2
  ( sleep "$life"; echo q ) | in_ns "$PJSUA" "${COMMON[@]}" --log-file="$OUT/$name-pjsua.log" "$@" \
    > "$OUT/$name-console.log" 2>&1
}
wait_reg() { # name [timeout s]
  for _ in $(seq 1 $((${2:-10} * 2))); do grep -q "registration success" "$OUT/$1-pjsua.log" 2>/dev/null && return 0; sleep 0.5; done
  return 1
}
# The first INVITE a client received: request line and To.
got_invite() { awk '/^INVITE sip:/{print; f=1; next} f&&/^To:/{print; exit}' "$1"; }

# 1. Negative checks.
pj neg-wrongpass 6 "${REG[@]}" --id="sip:robby@$DOMAIN" --username=robby --password="wrong-$(openssl rand -hex 8)" \
  --local-port=6080 || true
pj neg-noauth 8 --id="sip:robby@$DOMAIN" --local-port=6090 "sip:office-phone@$DOMAIN" || true
pj neg-otherdomain 8 "${REG[@]}" "${ROBBY[@]}" --local-port=6100 "sip:someone@example.com" || true

# 2-3. Calls robby -> office-phone with audio.
call() { # tag, ice-args-array-name
  local tag=$1; local -n ice=$2
  pj "$tag-office" $((CALL_SECS + 22)) "${REG[@]}" "${OFFICE[@]}" \
    --local-port=6070 --rtp-port=4100 "${ice[@]}" --auto-answer=200 \
    --play-file="$GEN/office-tone.wav" --auto-play --rec-file="$OUT/$tag-office-heard.wav" --auto-rec &
  local office=$!; PIDS+=("$office")
  wait_reg "$tag-office" || true
  ( sleep $((CALL_SECS / 2 + 3)); echo dq; sleep $((CALL_SECS / 2 + 8)); echo q ) |
    in_ns "$PJSUA" "${COMMON[@]}" "${REG[@]}" --log-file="$OUT/$tag-robby-pjsua.log" "${ROBBY[@]}" \
      --local-port=6060 --rtp-port=4000 "${ice[@]}" --duration="$CALL_SECS" \
      --play-file="$GEN/robby-tone.wav" --auto-play --rec-file="$OUT/$tag-robby-heard.wav" --auto-rec \
      "sip:office-phone@$DOMAIN" > "$OUT/$tag-robby-console.log" 2>&1 || true
  wait "$office" || true
}
call a ICE_ON
call b ICE_OFF

# 4. Routing: an account name and a phone number, with robby and mobile online.
pj route-robby 30 "${REG[@]}" "${ROBBY[@]}" --local-port=6060 --auto-answer=200 &
PIDS+=($!)
pj route-mobile 30 "${REG[@]}" "${MOBILE[@]}" --local-port=6110 --auto-answer=200 &
PIDS+=($!)
wait_reg route-robby || true; wait_reg route-mobile || true
pj route-to-mobile 9 "${REG[@]}" "${OFFICE[@]}" --local-port=6070 --duration=3 "sip:mobile@$DOMAIN" || true
pj route-to-number 6 "${REG[@]}" "${OFFICE[@]}" --local-port=6070 --duration=3 "sip:$NUMBER@$DOMAIN" || true
wait || true

# 5. Device limit (MAX_CONTACTS_PER_ACCOUNT=2): three devices of "mobile", one
# after the other; after each one, which devices the registrar holds.
limit_devices() { python3 -c '
import json, sys
d = json.load(open(sys.argv[1]))
print(" ".join(sorted(c["unique-id"].strip("\"<>")[-1] for c in d.get("contacts", []))))' "$1" 2>/dev/null || true; }
fcli REGISTRAR_CLEAR "sip:mobile@$DOMAIN" > /dev/null || true   # mobile's device from step 4
for d in 1 2 3; do
  pj "limit-dev$d" 30 "${REG[@]}" "${MOBILE[@]}" --local-port=$((6120 + 10 * d)) \
    --instance-id="urn:uuid:00000000-0000-4000-8000-00000000000$d" &
  PIDS+=($!)
  for _ in $(seq 1 30); do
    fcli REGISTRAR_GET "sip:mobile@$DOMAIN" > "$OUT/limit-registrar-$d.json" || true
    [[ " $(limit_devices "$OUT/limit-registrar-$d.json") " == *" $d "* ]] && break
    sleep 0.5
  done
  sleep 2   # pjsua may re-register once after the first 200 OK (contact rewrite)
done
fcli REGISTRAR_GET "sip:mobile@$DOMAIN" > "$OUT/limit-registrar.json" || true
wait || true

# 6. Live reload of the accounts file.
pj reload-robby 150 "${REG[@]}" "${ROBBY[@]}" --local-port=6060 --auto-answer=200 &
PIDS+=($!)
pj reload-office 150 "${REG[@]}" "${OFFICE[@]}" --local-port=6070 &
PIDS+=($!)
wait_reg reload-robby || true; wait_reg reload-office || true
fcli REGISTRAR_GET "sip:office-phone@$DOMAIN" > "$OUT/reload-office-before.json" || true
compose exec -T flexisip robby-reload-accounts - < "$GEN/accounts.reload" > "$OUT/reload.log" 2>&1 \
  && RELOAD_RC=0 || RELOAD_RC=$?
RELOAD_T0=$(date +%s)
compose exec -T flexisip robby-reload-accounts - < "$GEN/accounts.broken" > "$OUT/reload-broken.log" 2>&1 \
  && BROKEN_RC=0 || BROKEN_RC=$?
fcli REGISTRAR_GET "sip:office-phone@$DOMAIN" > "$OUT/reload-office-after.json" || true
pj reload-mobile-oldpw 5 "${REG[@]}" "${MOBILE[@]}" --local-port=6200 || true
pj reload-office-login 5 "${REG[@]}" "${OFFICE[@]}" --local-port=6210 || true
# New account and new password: try every 5 s until Flexisip has re-read the file.
TABLET_SECS="" MOBILE2_SECS=""
for i in $(seq 1 20); do
  if [[ -z "$TABLET_SECS" ]]; then
    pj "reload-tablet-$i" 3 "${REG[@]}" $(as tablet "$TABLET_PW") --local-port=6220 || true
    grep -q "registration success" "$OUT/reload-tablet-$i-pjsua.log" && TABLET_SECS=$(( $(date +%s) - RELOAD_T0 ))
  fi
  if [[ -z "$MOBILE2_SECS" ]]; then
    pj "reload-mobile2-$i" 3 "${REG[@]}" $(as mobile "$MOBILE_PW2") --local-port=6230 || true
    grep -q "registration success" "$OUT/reload-mobile2-$i-pjsua.log" && MOBILE2_SECS=$(( $(date +%s) - RELOAD_T0 ))
  fi
  [[ -n "$TABLET_SECS" && -n "$MOBILE2_SECS" ]] && break
  sleep 2
done
# robby registered before the reload and never since: does it still get calls?
pj reload-tablet-call 10 "${REG[@]}" $(as tablet "$TABLET_PW") --local-port=6220 --duration=3 "sip:robby@$DOMAIN" || true
STARTED_AFTER=$(docker inspect -f '{{.State.StartedAt}}' "$(compose ps -q flexisip)")
RESTARTS=$(docker inspect -f '{{.RestartCount}}' "$(compose ps -q flexisip)")
stop_clients
wait 2>/dev/null || true

# 7. Certificate renewal: a new certificate installed by the real certbot deploy
# hook (as after a Let's Encrypt renewal) must be served without a restart.
fpr() { openssl s_client -connect 127.0.0.1:5061 </dev/null 2>/dev/null | openssl x509 -noout -fingerprint -sha256 2>/dev/null | cut -d= -f2; }
OLD_FPR=$(fpr)
NEW_FPR=""
RELOAD_SECS=""
if [[ "${CHECK_CERT_RELOAD:-1}" == 1 ]]; then
  mkdir -p "$GEN/le"
  openssl req -x509 -newkey rsa:2048 -nodes -days 30 -sha256 -subj "/CN=$DOMAIN" -addext "subjectAltName=DNS:$DOMAIN" \
    -keyout "$GEN/le/privkey.pem" -out "$GEN/le/fullchain.pem" 2>/dev/null
  CERTBOT_IMAGE=$(compose config --images 2>/dev/null | grep certbot || true)
  CERTBOT_IMAGE=${CERTBOT_IMAGE:-$(grep -oE 'certbot/certbot:[^ ]+' "$ROOT/docker-compose.yml")}
  docker run --rm --entrypoint sh -e RENEWED_LINEAGE=/le -v "$GEN/le:/le:ro" -v "$GEN/data/tls:/tls" \
    -v "$ROOT/certbot:/scripts:ro" "$CERTBOT_IMAGE" /scripts/deploy-hook.sh > "$OUT/deploy-hook.log" 2>&1 || true
  WANT=$(openssl x509 -in "$GEN/le/fullchain.pem" -noout -fingerprint -sha256 | cut -d= -f2)
  start=$(date +%s)
  for _ in $(seq 1 30); do
    sleep 5
    NEW_FPR=$(fpr)
    [[ "$NEW_FPR" == "$WANT" ]] && { RELOAD_SECS=$(( $(date +%s) - start )); break; }
  done
  CA=$GEN/le/fullchain.pem
  # A client with the new trust anchor registers over the reloaded certificate.
  pj after-reload 5 "${REG[@]}" "${ROBBY[@]}" --local-port=6240 --tls-ca-file="$CA" || true
fi
compose logs --no-color flexisip > "$OUT/flexisip.log" 2>&1 || true

# Verdict.
fails=0
check() { local n=$1; shift; if "$@" >/dev/null 2>&1; then echo "OK    $n"; else echo "FAIL  $n"; fails=$((fails + 1)); fi; }
first() { grep -m1 -E "$1" "$2" 2>/dev/null | sed -E 's/^[0-9:.]+ +//; s/inline:[^ ]+/inline:<hidden>/' || true; }
# The SDP answer robby got for the call (from the 200 OK): where media goes.
answer_sdp() { awk '/SIP\/2.0 200 OK/{p=1} p&&/^CSeq: [0-9]+ INVITE/{inv=1} p&&inv&&/^(c=|m=audio|a=candidate)/{print} /^--end msg--/{if(inv)exit; p=0}' "$1"; }
relayed() { answer_sdp "$1" | grep -qE "^m=audio (4[0-9]{4}) " && answer_sdp "$1" | grep -qE "^c=IN IP4 127\.0\.0\.1"; }
no_invite() { ! grep -q "^INVITE sip:" "$1"; }
{
  echo "Flexisip local check, $(date -u '+%F %T UTC'), domain $DOMAIN -> 127.0.0.1"
  echo "Flexisip: $(docker run --rm --entrypoint flexisip "$IMAGE" --version 2>/dev/null | grep -m1 -oE 'version: [0-9.]+')"
  echo "PJSUA: PJSIP $("$PJSUA" --version 2>&1 | grep -m1 -oE 'PJ_VERSION +: [0-9.]+' | awk '{print $3}')"
  echo "Certificate: $(openssl x509 -in "$CA" -noout -subject -ext subjectAltName 2>/dev/null | tr '\n' ' ')"
  echo "Accounts at start: $(grep -m1 '\[robby-accounts\]' "$OUT/flexisip-start.log" | sed 's/^.*\[robby-accounts\] //')"
  echo "Limits in flexisip.conf: $(tr '\n' ' ' < "$OUT/limits.txt")"
  echo
  echo "[negative]"
  echo "  wrong password:  $(first 'registration (failed|success)|status=40[13]' "$OUT/neg-wrongpass-pjsua.log")"
  echo "  no credentials:  $(first 'is DISCONNECTED' "$OUT/neg-noauth-pjsua.log")"
  echo "  other domain:    $(first 'is DISCONNECTED' "$OUT/neg-otherdomain-pjsua.log")"
  echo
  for tag in a b; do
    [[ $tag == a ]] && echo "[call A: robby -> office-phone, spike settings, ICE + STUN $DOMAIN:3478]" \
      || echo "[call B: robby -> office-phone, ICE off, media only via MediaRelay]"
    for who in robby office; do
      log=$OUT/$tag-$who-pjsua.log
      echo "  $who:"
      echo "    registration: $(first 'registration success' "$log")"
      echo "    TLS:          $(first 'TLS cipher used' "$log")"
      echo "    auth:         $(grep -m1 -oE 'algorithm=[A-Z0-9-]+' "$log" || true)"
      echo "    SRTP:         $(grep -m1 -oE 'SRTP status: [A-Za-z]+[^]]*Crypto-suite: [A-Z0-9_]+' "$log" || true)"
      echo "    ICE:          $(first 'ICE negotiation (success|failed)|ICE.*disabled' "$log")"
      echo "    ICE pair:     $(grep -m1 -E 'nominated, state=Succeeded' "$log" | sed -E 's/^.*\[1\] //' || true)"
      echo "    codec:        $(grep -m1 -oE '(PCMU|PCMA) @[0-9]+kHz' "$log" || true)"
      echo "    disconnect:   $(first 'is DISCONNECTED' "$log")"
    done
    echo "  SDP answer from Flexisip to robby:"
    answer_sdp "$OUT/$tag-robby-pjsua.log" | sed 's/^/    /'
    python3 "$TEST/wavtool.py" analyze "$OUT/$tag-robby-heard.wav" 440 1000 | sed "s#$OUT/##; s/^/  /" || true
    python3 "$TEST/wavtool.py" analyze "$OUT/$tag-office-heard.wav" 1000 440 | sed "s#$OUT/##; s/^/  /" || true
    echo
  done
  echo "[routing: office-phone calls]"
  echo "  -> mobile:      caller $(first 'is DISCONNECTED' "$OUT/route-to-mobile-pjsua.log")"
  echo "                  mobile got: $(got_invite "$OUT/route-mobile-pjsua.log" | tr '\n' ' ')"
  echo "  -> $NUMBER: caller $(first 'is DISCONNECTED' "$OUT/route-to-number-pjsua.log")"
  echo "                  robby got: $(got_invite "$OUT/route-robby-pjsua.log" | tr '\n' ' ')"
  echo
  echo "[device limit: MAX_CONTACTS_PER_ACCOUNT=2, devices 1, 2, 3 of mobile registered in this order]"
  for d in 1 2 3; do
    echo "  device $d: $(first 'registration (success|failed)' "$OUT/limit-dev$d-pjsua.log")"
    echo "    registrar after it: devices $(limit_devices "$OUT/limit-registrar-$d.json")"
  done
  echo "  registrar at the end: devices $(limit_devices "$OUT/limit-registrar.json")"
  echo
  echo "[accounts reload: robby-reload-accounts, no restart]"
  sed 's/^/  /' "$OUT/reload.log"
  echo "  exit code: $RELOAD_RC"
  echo "  broken file (short password): exit $BROKEN_RC: $(tr '\n' ' ' < "$OUT/reload-broken.log")"
  echo "  office-phone bindings before/after: $(grep -c '"contact"' "$OUT/reload-office-before.json" || true) / $(grep -c '"contact"' "$OUT/reload-office-after.json" || true)"
  echo "  mobile, old password, right after: $(first 'registration (success|failed)' "$OUT/reload-mobile-oldpw-pjsua.log")"
  echo "  office-phone (removed), right after: $(first 'registration (success|failed)' "$OUT/reload-office-login-pjsua.log")"
  echo "  tablet (new) registered ${TABLET_SECS:-never} s after the reload; mobile with the new password ${MOBILE2_SECS:-never} s after"
  echo "  tablet -> robby (robby registered before the reload): $(first 'is DISCONNECTED' "$OUT/reload-tablet-call-pjsua.log")"
  echo "  container started: $STARTED, after: $STARTED_AFTER, restarts: $RESTARTS"
  echo
  if [[ "${CHECK_CERT_RELOAD:-1}" == 1 ]]; then
    echo "[certificate renewal via certbot/deploy-hook.sh]"
    echo "  before: $OLD_FPR"
    echo "  after:  $NEW_FPR (served ${RELOAD_SECS:-?} s after the hook, no restart)"
    echo "  $(cat "$OUT/deploy-hook.log" 2>/dev/null)"
    echo "  register with the new certificate: $(first 'registration success|registration failed' "$OUT/after-reload-pjsua.log")"
    echo
  fi
  echo "[checks]"
  if [[ "${CHECK_CERT_RELOAD:-1}" == 1 ]]; then
    check "renewed certificate served without restart" test -n "$RELOAD_SECS"
    check "registration over renewed certificate"      grep -q "registration success" "$OUT/after-reload-pjsua.log"
  fi
  check "accounts: three from the file"          grep -q "3 accounts: robby office-phone mobile" "$OUT/flexisip-start.log"
  check "limits rendered from .env"              grep -qx "max-contacts-by-aor=2" "$OUT/limits.txt"
  check "wrong password refused (403)"           grep -qE 'status=403' "$OUT/neg-wrongpass-pjsua.log"
  check "wrong password never registered"        bash -c "! grep -q 'registration success' '$OUT/neg-wrongpass-pjsua.log'"
  check "INVITE without credentials refused"     grep -qE 'DISCONNECTED \[reason=40[37]' "$OUT/neg-noauth-pjsua.log"
  check "call to another domain refused"         grep -qE 'DISCONNECTED \[reason=4[0-9][0-9]' "$OUT/neg-otherdomain-pjsua.log"
  for tag in a b; do
    T=${tag^^}
    check "$T: robby registered (TLS, digest)"   grep -q "registration success" "$OUT/$tag-robby-pjsua.log"
    check "$T: office-phone registered"          grep -q "registration success" "$OUT/$tag-office-pjsua.log"
    check "$T: SRTP active (robby)"              grep -q "SRTP status: Active" "$OUT/$tag-robby-pjsua.log"
    check "$T: SRTP active (office-phone)"       grep -q "SRTP status: Active" "$OUT/$tag-office-pjsua.log"
    check "$T: office-phone hears robby (1000 Hz)" python3 "$TEST/wavtool.py" analyze "$OUT/$tag-office-heard.wav" 1000 440
    check "$T: robby hears office-phone (440 Hz)"  python3 "$TEST/wavtool.py" analyze "$OUT/$tag-robby-heard.wav" 440 1000
    check "$T: robby hung up normally"           grep -qE "DISCONNECTED \[reason=200" "$OUT/$tag-robby-pjsua.log"
    check "$T: office-phone got BYE"             grep -qE "DISCONNECTED \[reason=200" "$OUT/$tag-office-pjsua.log"
  done
  check "B: SDP answer points to MediaRelay"     relayed "$OUT/b-robby-pjsua.log"
  check "office-phone -> mobile answered"        grep -qE "DISCONNECTED \[reason=200" "$OUT/route-to-mobile-pjsua.log"
  check "mobile got the call, To: mobile"        bash -c "got_invite() { awk '/^INVITE sip:/{print; f=1; next} f&&/^To:/{print; exit}' \"\$1\"; }; got_invite '$OUT/route-mobile-pjsua.log' | grep -q '^To: .*sip:mobile@'"
  check "number call: not relayed (404), robby got nothing" \
    bash -c "grep -qE 'DISCONNECTED \[reason=404' '$OUT/route-to-number-pjsua.log' && ! grep -q '^INVITE sip:' '$OUT/route-robby-pjsua.log'"
  check "limit: third device accepted"           grep -q "registration success" "$OUT/limit-dev3-pjsua.log"
  check "limit: oldest device dropped (2 3 kept)" test "$(limit_devices "$OUT/limit-registrar.json")" = "2 3"
  check "reload: helper succeeded"               test "$RELOAD_RC" = 0
  check "reload: broken file rejected"           test "$BROKEN_RC" != 0
  check "reload: removed account unregistered"   bash -c "grep -q '\"contact\"' '$OUT/reload-office-before.json' && ! grep -q '\"contact\"' '$OUT/reload-office-after.json'"
  check "reload: old password refused at once"   grep -qE 'status=403' "$OUT/reload-mobile-oldpw-pjsua.log"
  check "reload: removed account refused"        grep -qE 'status=403' "$OUT/reload-office-login-pjsua.log"
  check "reload: new account works (<= 65 s)"    test -n "$TABLET_SECS" -a "${TABLET_SECS:-999}" -le 65
  check "reload: new password works (<= 65 s)"   test -n "$MOBILE2_SECS" -a "${MOBILE2_SECS:-999}" -le 65
  check "reload: robby's old registration kept"  grep -qE "DISCONNECTED \[reason=200" "$OUT/reload-tablet-call-pjsua.log"
  check "reload: no restart"                     test "$STARTED" = "$STARTED_AFTER" -a "$RESTARTS" = 0
  echo
  [[ $fails -eq 0 ]] && echo "RESULT: PASS" || echo "RESULT: FAIL ($fails)"
} | tee "$OUT/summary.txt"
grep -q "RESULT: PASS" "$OUT/summary.txt"
