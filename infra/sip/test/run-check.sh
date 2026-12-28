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
#   4. office-phone -> mobile (an account name: normal routing);
#   5. phone numbers through the B2BUA (sip-bridge): office-phone dials
#      +79001234567 -> robby gets the call with X-Robby-Number, rings, answers;
#      tones both ways, SRTP on both legs with different keys (the B2BUA
#      re-encrypts); robby rejects with 486/403/480/404 -> office-phone gets
#      the same code; office-phone hangs up while ringing -> robby gets CANCEL;
#      robby offline; robby dials a number -> refused (404), nothing reaches it;
#      a forged caller (sip-identity.py): office-phone's credentials with
#      another login in From or P-Preferred-Identity, an anonymous From, no
#      credentials -> robby never gets a call with another account's login;
#   6. device limit: MAX_CONTACTS_PER_ACCOUNT=2, a third device of "mobile";
#   7. live reload of the accounts file (robby-reload-accounts): new account,
#      new password, removed account, a broken file; no restart, robby's
#      registration from before the reload still gets calls;
#   8. certificate renewal through certbot/deploy-hook.sh without a restart.
#
# Needs root (the clients run in a private mount namespace with their own
# /etc/hosts), Docker with compose, openssl, python3, and pjsua:
#   PJSUA=/path/to/pjsua ./test/run-check.sh
# Without root, where the kernel allows unprivileged user namespaces and the
# user may use Docker: ROOTLESS=1 (the clients run in a user + mount namespace;
# the server is the same).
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
ROOTLESS=${ROOTLESS:-0}
PROJECT=${COMPOSE_PROJECT:-robby-sip-test}
IMAGE=robby-flexisip:2.6.2-1
NUMBER=+79001234567
# The B2BUA's Docker network for this run (not the production default, so a
# local deployment on the same machine does not collide).
B2BUA_NET_PREFIX=${B2BUA_NET_PREFIX:-172.31.141}

[[ -n "$PJSUA" && -x "$PJSUA" ]] || { echo "set PJSUA=/path/to/pjsua (test/build-pjsua-linux.sh builds one)" >&2; exit 2; }
UNSHARE=(unshare -m)
if [[ "$ROOTLESS" == 1 ]]; then
  UNSHARE=(unshare -r -m)
  "${UNSHARE[@]}" true || { echo "ROOTLESS=1: this kernel refuses unprivileged user namespaces, run as root" >&2; exit 2; }
else
  [[ $(id -u) -eq 0 ]] || { echo "run as root (unshare + bind-mount of /etc/hosts for the clients), or try ROOTLESS=1" >&2; exit 2; }
fi
for t in docker openssl python3 unshare; do command -v "$t" >/dev/null || { echo "missing: $t" >&2; exit 2; }; done

# Without root, the server's own files from an earlier run (its log directory
# belongs to the container's user) can only be removed from a container.
if [[ "$ROOTLESS" == 1 && -d "$GEN" ]] && ! rm -rf "$GEN" 2>/dev/null; then
  docker run --rm --entrypoint rm -v "$TEST:/t" "$IMAGE" -rf /t/generated
fi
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
spare         $(pwgen)
EOF
# After the reload: mobile gets a new password, tablet is new, office-phone and
# spare (never registered) are gone.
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
B2BUA_NET_PREFIX=$B2BUA_NET_PREFIX
FLEXISIP_LOG_LEVEL=${FLEXISIP_LOG_LEVEL:-message}
EOF
)

COMPOSE_FILES=(-f "$ROOT/docker-compose.yml" -f "$TEST/compose.test.yml")
# A kernel without IPv6 (some CI sandboxes): the B2BUA's liblinphone listens on
# [::0] and cannot start there; a test-only shim maps its IPv6 sockets to IPv4
# (see no-ipv6-shim.c). A normal kernel, such as the VPS's, does not need it.
NO_IPV6=0
if [[ ! -e /proc/net/if_inet6 ]]; then
  NO_IPV6=1
  command -v gcc >/dev/null || { echo "this kernel has no IPv6: gcc is needed for test/no-ipv6-shim.c" >&2; exit 2; }
  gcc -shared -fPIC -O2 -o "$GEN/no-ipv6-shim.so" "$TEST/no-ipv6-shim.c" -ldl
  cat > "$GEN/compose.no-ipv6.yml" <<EOF
services:
  b2bua:
    environment:
      LD_PRELOAD: /opt/robby-test/no-ipv6-shim.so
    volumes:
      - $GEN/no-ipv6-shim.so:/opt/robby-test/no-ipv6-shim.so:ro
EOF
  COMPOSE_FILES+=(-f "$GEN/compose.no-ipv6.yml")
fi
compose() {
  docker compose -p "$PROJECT" --project-directory "$ROOT" --env-file "$GEN/test.env" "${COMPOSE_FILES[@]}" "$@"
}
fcli() { compose exec -T flexisip python3 /opt/belledonne-communications/bin/flexisip_cli.py --pid 1 "$@" 2>&1; }
# REGISTRAR_CLEAR of an address with no registration crashes Flexisip 2.6.2
# (null record in src/cli.cc), so clear only an address that has one.
fclear() { # login
  if fcli REGISTRAR_GET "sip:$1@$DOMAIN" | grep -q '"contact"'; then fcli REGISTRAR_CLEAR "sip:$1@$DOMAIN" > /dev/null || true; fi
}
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
in_ns() { "${UNSHARE[@]}" sh -c 'mount --bind "$0" /etc/hosts && exec "$@"' "$GEN/hosts" "$@"; }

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
b2bua_up() { compose exec -T b2bua bash -c 'exec 3<>/dev/tcp/127.0.0.1/6067' >/dev/null 2>&1; }
for _ in $(seq 1 30); do b2bua_up && break; sleep 1; done
compose logs --no-color flexisip > "$OUT/flexisip-start.log" 2>&1 || true
compose logs --no-color b2bua > "$OUT/b2bua-start.log" 2>&1 || true
openssl s_client -connect 127.0.0.1:5061 -brief </dev/null >/dev/null 2>&1 || { echo "Flexisip did not start, see out/flexisip-start.log" >&2; exit 1; }
b2bua_up || { echo "B2BUA did not start, see out/b2bua-start.log" >&2; exit 1; }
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
# pjsua writes its log with a delay: for short-lived clients ask the registrar.
wait_bound() { # login [timeout s]
  for _ in $(seq 1 $((${2:-15} * 2))); do
    fcli REGISTRAR_GET "sip:$1@$DOMAIN" | grep -q '"contact"' && return 0
    sleep 0.5
  done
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

# 4. Routing: an account name, with robby and mobile online.
pj route-robby 30 "${REG[@]}" "${ROBBY[@]}" --local-port=6060 --auto-answer=200 &
PIDS+=($!)
pj route-mobile 30 "${REG[@]}" "${MOBILE[@]}" --local-port=6110 --auto-answer=200 &
PIDS+=($!)
wait_reg route-robby || true; wait_reg route-mobile || true
pj route-to-mobile 9 "${REG[@]}" "${OFFICE[@]}" --local-port=6070 --duration=3 "sip:mobile@$DOMAIN" || true
wait || true

# 5. Phone numbers through the B2BUA. Each robby client is started first and
# waited for in the registrar (fresh binding), then office-phone calls.
robby_up() { # name lifetime extra-args... (robby in the background, registered)
  local name=$1 life=$2; shift 2
  fclear robby
  pj "$name" "$life" "${REG[@]}" "${ROBBY[@]}" --local-port=6060 "$@" &
  PIDS+=($!)
  wait_bound robby || true
}
# 5a. office-phone dials the number; robby rings for RING_SECS, then answers
# (as Robby does once the GSM side answers); tones both ways.
RING_SECS=4
fclear robby
( for _ in $(seq 1 120); do [[ -e "$GEN/num-office-started" ]] && break; sleep 0.25; done
  sleep $((RING_SECS + 1)); echo a; echo 200; sleep $((CALL_SECS + 8)); echo q ) |
  in_ns "$PJSUA" "${COMMON[@]}" "${REG[@]}" --log-file="$OUT/num-robby-pjsua.log" "${ROBBY[@]}" \
    --local-port=6060 --rtp-port=4000 --auto-answer=180 \
    --play-file="$GEN/robby-tone.wav" --auto-play --rec-file="$OUT/num-robby-heard.wav" --auto-rec \
    > "$OUT/num-robby-console.log" 2>&1 &
PIDS+=($!)
wait_bound robby || true
touch "$GEN/num-office-started"
( sleep $((CALL_SECS + RING_SECS + 12)); echo q ) |
  in_ns "$PJSUA" "${COMMON[@]}" "${REG[@]}" --log-file="$OUT/num-office-pjsua.log" "${OFFICE[@]}" \
    --local-port=6070 --rtp-port=4100 --duration="$CALL_SECS" \
    --play-file="$GEN/office-tone.wav" --auto-play --rec-file="$OUT/num-office-heard.wav" --auto-rec \
    "sip:$NUMBER@$DOMAIN" > "$OUT/num-office-console.log" 2>&1 || true
wait || true
compose exec -T b2bua python3 /opt/belledonne-communications/bin/flexisip_cli.py --server b2bua --pid 1 \
  SIP_BRIDGE INFO > "$OUT/b2bua-info.json" 2>&1 || true

# 5b. robby rejects: the caller must get the same code.
REJECT_CODES="486 403 480 404"
for code in $REJECT_CODES; do
  robby_up "rej$code-robby" 14 --auto-answer="$code"
  pj "rej$code-office" 6 "${REG[@]}" "${OFFICE[@]}" --local-port=6070 "sip:$NUMBER@$DOMAIN" || true
  wait || true
done

# 5c. office-phone gives up while robby rings: robby must get the CANCEL.
robby_up cancel-robby 16 --auto-answer=180
( sleep 5; echo h; sleep 3; echo q ) |
  in_ns "$PJSUA" "${COMMON[@]}" "${REG[@]}" --log-file="$OUT/cancel-office-pjsua.log" "${OFFICE[@]}" \
    --local-port=6070 "sip:$NUMBER@$DOMAIN" > "$OUT/cancel-office-console.log" 2>&1 || true
wait || true

# 5d. robby offline (no registration): what the caller gets.
fclear robby
pj offline-office 6 "${REG[@]}" "${OFFICE[@]}" --local-port=6070 "sip:$NUMBER@$DOMAIN" || true

# 5e. robby dials a number: refused; it must not come back to robby through
# the B2BUA (a second robby device is online to see it).
robby_up loop-robby-rx 14 --auto-answer=200
pj loop-robby-tx 6 "${REG[@]}" "${ROBBY[@]}" --local-port=6080 "sip:$NUMBER@$DOMAIN" || true
wait || true

# 5f. Known limit, reported, not a check: a caller without SRTP (RTP/AVP offer).
# Flexisip 2.6.2's B2BUA cannot require SRTP on the incoming leg; only the
# caller's own setting ("media encryption mandatory" in Linphone) does.
robby_up nosrtp-robby 14 --auto-answer=200
pj nosrtp-office 8 "${REG[@]}" "${OFFICE[@]}" --local-port=6070 --use-srtp=0 --duration=2 "sip:$NUMBER@$DOMAIN" || true
wait || true

# 5g. Who the caller may claim to be. Robby decides by the login in From of the
# second leg, so office-phone (its own valid password) must not get a call to
# robby with the login of another account (mobile) there. pjsua cannot forge
# From: sip-identity.py sends these INVITEs. robby is online each time (it
# rejects with 486) and stays for some seconds after the caller is done.
id_call() { # tag sip-identity.py-args...
  local tag=$1; shift
  robby_up "id-$tag-robby" 12 --auto-answer=486
  SIP_PASSWORD=$OFFICE_PW python3 "$TEST/sip-identity.py" --domain "$DOMAIN" --ca "$CA" "$@" \
    > "$OUT/id-$tag-caller.log" 2>&1 || true
  wait || true
}
ID_A=sip:office-phone@$DOMAIN ID_B=sip:mobile@$DOMAIN ID_ANON=sip:anonymous@anonymous.invalid
# The same client with an honest From: proves that it can call at all.
id_call honest --to "$NUMBER" --login office-phone --from-uri "$ID_A"
id_call a --to "$NUMBER" --login office-phone --from-uri "$ID_B"
id_call b --to "$NUMBER" --login office-phone --from-uri "$ID_ANON" --header "P-Preferred-Identity: <$ID_A>"
id_call c --to "$NUMBER" --login office-phone --from-uri "$ID_ANON" --header "P-Preferred-Identity: <$ID_B>"
id_call d --to robby --login office-phone --from-uri "$ID_A" --header "X-Robby-Number: $NUMBER"
id_call e --to "$NUMBER" --from-uri "$ID_A"
compose logs --no-color b2bua > "$OUT/b2bua.log" 2>&1 || true

# 6. Device limit (MAX_CONTACTS_PER_ACCOUNT=2): three devices of "mobile", one
# after the other; after each one, which devices the registrar holds.
limit_devices() { python3 -c '
import json, sys
d = json.load(open(sys.argv[1]))
print(" ".join(sorted(c["unique-id"].strip("\"<>")[-1] for c in d.get("contacts", []))))' "$1" 2>/dev/null || true; }
fclear mobile   # mobile's device from step 4, if any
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

# 7. Live reload of the accounts file.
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

# 8. Certificate renewal: a new certificate installed by the real certbot deploy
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
# The first INVITE a client received (robby) or sent (office-phone): whole message.
rx_invite() { awk '/RX [0-9]+ bytes Request msg INVITE/{f=1; next} f&&/^--end msg--/{exit} f' "$1"; }
tx_invite() { awk '/TX [0-9]+ bytes Request msg INVITE/{f=1; next} f&&/^--end msg--/{exit} f' "$1"; }
keys() { grep -oE 'inline:[^ |]+' | sort -u; }
# Seconds between the first lines matching two patterns (HH:MM:SS.mmm stamps).
secs_between() { awk -v a="$2" -v b="$3" '
  function t(s) { split(s, x, ":"); return x[1] * 3600 + x[2] * 60 + x[3] }
  ta == "" && $0 ~ a { ta = t($1) } ta != "" && $0 ~ b { printf "%.1f", t($1) - ta; exit }' "$1"; }
reason() { grep -m1 -oE 'DISCONNECTED \[reason=[0-9]+[^]]*' "$1" 2>/dev/null | sed 's/DISCONNECTED \[reason=//' || true; }
# Step 5g: what the caller was told, what robby got.
id_answers() { sed -n 's/^got:  //p' "$OUT/id-$1-caller.log" | grep -v '^100 ' | paste -sd'>' | sed 's/>/ -> /g' || true; }
id_final() { sed -n 's/^final: \([0-9]*\).*/\1/p' "$OUT/id-$1-caller.log"; }
id_header() { rx_invite "$OUT/id-$1-robby-pjsua.log" | tr -d '\r' | grep -m1 "^$2: " || true; } # tag header
id_login() { id_header "$1" From | sed -nE 's/^From:[^<]*<sips?:([^@;>]*)@.*/\1/p'; }
id_robby() { # tag
  if no_invite "$OUT/id-$1-robby-pjsua.log"; then echo "nothing"; return; fi
  local number; number=$(id_header "$1" X-Robby-Number)
  echo "INVITE, $(id_header "$1" From | sed 's/;tag=.*//'), ${number:-no X-Robby-Number}"
}
id_line() { echo "    $2: caller got $(id_answers "$1"); robby got $(id_robby "$1")"; } # tag text
id_online() { grep -q "registration success" "$OUT/id-$1-robby-pjsua.log"; }
id_refused() { id_online "$1" && no_invite "$OUT/id-$1-robby-pjsua.log" && [[ "$(id_final "$1")" == 4?? ]]; }
id_got() { [[ "$(id_login "$1")" == "$2" && "$(id_header "$1" X-Robby-Number)" == "X-Robby-Number: $NUMBER" ]]; } # tag login
id_b_ok() { id_refused b || id_got b anonymous; }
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
  echo
  echo "[phone numbers through the B2BUA: office-phone dials $NUMBER]"
  echo "  B2BUA: $(grep -m1 -oE 'B2BUA \(sip-bridge\).*' "$OUT/b2bua-start.log")"
  echo "  INVITE robby got (leg 2, from the B2BUA through the proxy):"
  rx_invite "$OUT/num-robby-pjsua.log" | grep -E '^(INVITE|From|To|User-Agent|X-Robby-Number|X-Flexisip-B2BUA|m=audio|c=IN|o=)' \
    | sed -E 's/;tag=[^ ;>]+/;tag=…/; s/^/    /'
  echo "  office-phone: 180 Ringing -> 200 OK: $(secs_between "$OUT/num-office-pjsua.log" 'state changed to EARLY' 'state changed to CONFIRMED') s (robby rang ${RING_SECS} s)"
  echo "  SRTP office-phone (leg 1): $(grep -m1 -oE 'SRTP status: [A-Za-z]+[^]]*Crypto-suite: [A-Z0-9_]+' "$OUT/num-office-pjsua.log" || true)"
  echo "  SRTP robby (leg 2):        $(grep -m1 -oE 'SRTP status: [A-Za-z]+[^]]*Crypto-suite: [A-Z0-9_]+' "$OUT/num-robby-pjsua.log" || true)"
  echo "  SDES keys shared by the two legs: $(comm -12 <(tx_invite "$OUT/num-office-pjsua.log" | keys) <(rx_invite "$OUT/num-robby-pjsua.log" | keys) | wc -l)"
  echo "  codec: office $(grep -m1 -oE '(PCMU|PCMA) @[0-9]+kHz' "$OUT/num-office-pjsua.log" || true), robby $(grep -m1 -oE '(PCMU|PCMA) @[0-9]+kHz' "$OUT/num-robby-pjsua.log" || true)"
  python3 "$TEST/wavtool.py" analyze "$OUT/num-robby-heard.wav" 440 1000 | sed "s#$OUT/##; s/^/  /" || true
  python3 "$TEST/wavtool.py" analyze "$OUT/num-office-heard.wav" 1000 440 | sed "s#$OUT/##; s/^/  /" || true
  echo "  end: office-phone $(reason "$OUT/num-office-pjsua.log"), robby $(reason "$OUT/num-robby-pjsua.log")"
  for code in $REJECT_CODES; do
    echo "  robby answers $code -> office-phone gets: $(reason "$OUT/rej$code-office-pjsua.log")"
  done
  echo "  office-phone hangs up while robby rings: office-phone $(reason "$OUT/cancel-office-pjsua.log"), robby got $(grep -m1 -E '^CANCEL sip:' "$OUT/cancel-robby-pjsua.log" | cut -d' ' -f1 || true) -> $(reason "$OUT/cancel-robby-pjsua.log")"
  echo "  robby offline -> office-phone gets: $(reason "$OUT/offline-office-pjsua.log")"
  echo "  robby dials $NUMBER -> $(reason "$OUT/loop-robby-tx-pjsua.log"); INVITEs at robby's other device: $(grep -c '^INVITE sip:' "$OUT/loop-robby-rx-pjsua.log" || true)"
  echo "  known limit, caller without SRTP: office-phone $(grep -m1 -oE 'SRTP status: [A-Za-z ]+' "$OUT/nosrtp-office-pjsua.log" || true), call $(reason "$OUT/nosrtp-office-pjsua.log"); robby $(grep -m1 -oE 'SRTP status: [A-Za-z]+' "$OUT/nosrtp-robby-pjsua.log" || true)"
  echo "  caller's identity: credentials of office-phone (A); mobile is another account (B); robby is online and answers 486:"
  id_line honest "control: number, From A"
  id_line a "(a) number, From B"
  id_line b "(b) number, From anonymous, P-Preferred-Identity A"
  id_line c "(c) number, From anonymous, P-Preferred-Identity B"
  id_line d "(d) robby directly, From A, own X-Robby-Number"
  id_line e "(e) number, From A, no credentials"
  echo "  B2BUA state: $(tr -d ' \n' < "$OUT/b2bua-info.json" | cut -c1-200)"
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
  check "accounts: four from the file"           grep -q "4 accounts: robby office-phone mobile spare" "$OUT/flexisip-start.log"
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
  check "number: robby got the call from the B2BUA" bash -c "rx_invite() { awk '/RX [0-9]+ bytes Request msg INVITE/{f=1; next} f&&/^--end msg--/{exit} f' \"\$1\"; }; rx_invite '$OUT/num-robby-pjsua.log' | grep -q '^User-Agent: Flexisip-B2BUA/'"
  check "number: X-Robby-Number: $NUMBER"         bash -c "tr -d '\r' < '$OUT/num-robby-pjsua.log' | grep -qxF 'X-Robby-Number: $NUMBER'"
  check "number: caller's login in From"          grep -qE "^From: <sip:office-phone@$DOMAIN>" "$OUT/num-robby-pjsua.log"
  check "number: ringing until robby answers"     awk -v d="$(secs_between "$OUT/num-office-pjsua.log" 'state changed to EARLY' 'state changed to CONFIRMED')" -v r="$RING_SECS" 'BEGIN { exit !(d != "" && d >= r - 1) }'
  check "number: SRTP active (office-phone leg)"  grep -q "SRTP status: Active" "$OUT/num-office-pjsua.log"
  check "number: SRTP active (robby leg)"         grep -q "SRTP status: Active" "$OUT/num-robby-pjsua.log"
  check "number: own SRTP keys per leg"           test "$(comm -12 <(tx_invite "$OUT/num-office-pjsua.log" | keys) <(rx_invite "$OUT/num-robby-pjsua.log" | keys) | wc -l)" = 0 -a -n "$(rx_invite "$OUT/num-robby-pjsua.log" | keys)"
  check "number: office-phone hears robby (1000 Hz)" python3 "$TEST/wavtool.py" analyze "$OUT/num-office-heard.wav" 1000 440
  check "number: robby hears office-phone (440 Hz)"  python3 "$TEST/wavtool.py" analyze "$OUT/num-robby-heard.wav" 440 1000
  check "number: hang-up reaches robby (BYE)"     grep -qE "DISCONNECTED \[reason=200" "$OUT/num-robby-pjsua.log"
  for code in $REJECT_CODES; do
    check "number: robby $code -> office-phone $code" grep -qE "DISCONNECTED \[reason=$code" "$OUT/rej$code-office-pjsua.log"
  done
  check "number: caller's CANCEL reaches robby"   grep -qE '^CANCEL sip:' "$OUT/cancel-robby-pjsua.log"
  check "number: robby itself refused (404), no loop" bash -c "grep -qE 'DISCONNECTED \[reason=404' '$OUT/loop-robby-tx-pjsua.log' && ! grep -q '^INVITE sip:' '$OUT/loop-robby-rx-pjsua.log'"
  check "number: no client got 482 Loop Detected" bash -c "! grep -qh '^SIP/2.0 482' '$OUT'/*-pjsua.log"
  check "identity: control call reaches robby as A" id_got honest office-phone
  check "identity (a): From B refused"            id_refused a
  check "identity (b): anonymous never becomes an account" id_b_ok
  check "identity (c): P-Preferred-Identity B refused" id_refused c
  check "identity (d): direct call shows login A" test "$(id_login d)" = office-phone
  check "identity (e): no credentials refused"    id_refused e
  check "limit: third device accepted"           grep -q "registration success" "$OUT/limit-dev3-pjsua.log"
  check "limit: oldest device dropped (2 3 kept)" test "$(limit_devices "$OUT/limit-registrar.json")" = "2 3"
  check "reload: helper succeeded"               test "$RELOAD_RC" = 0
  check "reload: broken file rejected"           test "$BROKEN_RC" != 0
  check "reload: removed account unregistered"   bash -c "grep -q '\"contact\"' '$OUT/reload-office-before.json' && ! grep -q '\"contact\"' '$OUT/reload-office-after.json'"
  check "reload: removed unregistered account ok" grep -q "spare: no registrations" "$OUT/reload.log"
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
