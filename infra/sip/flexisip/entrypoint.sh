#!/bin/sh
# Prepares Flexisip's runtime files from the environment, then runs Flexisip
# as the unprivileged user "flexisip".
#
#   robby-flexisip-entrypoint [ARGS]        the proxy (service "flexisip")
#   robby-flexisip-entrypoint b2bua [ARGS]  the B2BUA (service "b2bua")
#
# Proxy:
#   - /run/flexisip/passwd: the accounts from the "accounts" Docker secret, as
#     digest hashes only (robby-reload-accounts, also used for live reloads);
#   - /etc/flexisip/tls/{cert,key}.pem: Let's Encrypt (written by the certbot
#     service) or, if there is none yet, a self-signed fallback;
# Both:
#   - /run/flexisip/flexisip.conf: rendered from flexisip.conf.template;
# B2BUA:
#   - /run/flexisip/sip-bridge.json: rendered from sip-bridge.json.template.
set -eu

SERVER=proxy
if [ "${1:-}" = b2bua ]; then SERVER=b2bua; shift; fi

log() { echo "[robby-flexisip] $*"; }
die() { log "ERROR: $*"; exit 1; }

SIP_DOMAIN=${SIP_DOMAIN:-}
echo "$SIP_DOMAIN" | grep -Eq '^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$' || die "SIP_DOMAIN is empty or not a host name"
BIND_ADDRESS=${BIND_ADDRESS:-0.0.0.0}
RTP_PORT_MIN=${RTP_PORT_MIN:-40000}
RTP_PORT_MAX=${RTP_PORT_MAX:-40199}
LOG_LEVEL=${FLEXISIP_LOG_LEVEL:-message}
SIP_TCP_DIAG=${SIP_TCP_DIAG:-0}
STUN_ENABLED=${STUN_ENABLED:-true}
MEDIARELAY_PREVENT_LOOPS=${MEDIARELAY_PREVENT_LOOPS:-true}
MAX_CONTACTS_PER_ACCOUNT=${MAX_CONTACTS_PER_ACCOUNT:-5}
MEDIARELAY_MAX_CALLS=${MEDIARELAY_MAX_CALLS:-8}
B2BUA_NET_PREFIX=${B2BUA_NET_PREFIX:-172.31.41}
B2BUA_MAX_CALLS=${B2BUA_MAX_CALLS:-4}

case "$RTP_PORT_MIN$RTP_PORT_MAX" in *[!0-9]*) die "RTP_PORT_MIN/RTP_PORT_MAX must be numbers";; esac
[ "$RTP_PORT_MIN" -ge 1024 ] && [ "$RTP_PORT_MAX" -gt "$RTP_PORT_MIN" ] && [ "$RTP_PORT_MAX" -le 65535 ] \
  || die "bad RTP port range $RTP_PORT_MIN-$RTP_PORT_MAX"
echo "$BIND_ADDRESS" | grep -Eq '^[0-9.]+$' || die "BIND_ADDRESS must be an IPv4 address"
case "$LOG_LEVEL" in debug|message|warning|error) ;; *) die "FLEXISIP_LOG_LEVEL must be debug|message|warning|error";; esac
case "$MEDIARELAY_PREVENT_LOOPS" in true|false) ;; *) die "MEDIARELAY_PREVENT_LOOPS must be true|false";; esac
case "$STUN_ENABLED" in true|false) ;; *) die "STUN_ENABLED must be true|false";; esac
case "$MAX_CONTACTS_PER_ACCOUNT" in ''|*[!0-9]*) die "MAX_CONTACTS_PER_ACCOUNT must be a number";; esac
[ "$MAX_CONTACTS_PER_ACCOUNT" -ge 1 ] && [ "$MAX_CONTACTS_PER_ACCOUNT" -le 50 ] || die "MAX_CONTACTS_PER_ACCOUNT must be 1-50"
case "$MEDIARELAY_MAX_CALLS" in ''|*[!0-9]*) die "MEDIARELAY_MAX_CALLS must be a number";; esac
# 0 would mean "no limit" to Flexisip; not offered.
[ "$MEDIARELAY_MAX_CALLS" -ge 1 ] && [ "$MEDIARELAY_MAX_CALLS" -le 500 ] || die "MEDIARELAY_MAX_CALLS must be 1-500"
# A relayed call takes 4 ports (RTP + RTCP on both sides) per forked device.
if [ $(( (RTP_PORT_MAX - RTP_PORT_MIN + 1) / 4 )) -lt "$MEDIARELAY_MAX_CALLS" ]; then
  log "WARNING: RTP_PORT_MIN-RTP_PORT_MAX ($RTP_PORT_MIN-$RTP_PORT_MAX) is small for MEDIARELAY_MAX_CALLS=$MEDIARELAY_MAX_CALLS"
fi
# The B2BUA's Docker network is $B2BUA_NET_PREFIX.0/24: the host (the proxy's
# internal transport) is .1, the B2BUA is .2 (see docker-compose.yml).
echo "$B2BUA_NET_PREFIX" | grep -Eq '^[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}$' || die "B2BUA_NET_PREFIX must be three octets, e.g. 172.31.41"
B2BUA_PROXY_IP=$B2BUA_NET_PREFIX.1
B2BUA_IP=$B2BUA_NET_PREFIX.2
case "$B2BUA_MAX_CALLS" in ''|*[!0-9]*) die "B2BUA_MAX_CALLS must be a number";; esac
[ "$B2BUA_MAX_CALLS" -ge 1 ] && [ "$B2BUA_MAX_CALLS" -le 100 ] || die "B2BUA_MAX_CALLS must be 1-100"
# A call through the B2BUA is two relayed calls (one per leg).
if [ $((2 * B2BUA_MAX_CALLS)) -gt "$MEDIARELAY_MAX_CALLS" ]; then
  log "WARNING: MEDIARELAY_MAX_CALLS=$MEDIARELAY_MAX_CALLS is below 2 x B2BUA_MAX_CALLS ($B2BUA_MAX_CALLS): number calls may get 503"
fi

RUN=/run/flexisip
mkdir -p "$RUN"
chmod 0750 "$RUN"
LOGDIR=/var/opt/belledonne-communications/log/flexisip
LIBDIR=/var/opt/belledonne-communications/lib/flexisip

# The domain in a regular expression: sip[.]sbkubric[.]com.
SIP_DOMAIN_REGEX=$(echo "$SIP_DOMAIN" | sed 's/[.]/[.]/g')
render() { # template -> stdout
  sed -e "s/@SIP_DOMAIN@/$SIP_DOMAIN/g" \
      -e "s/@SIP_DOMAIN_REGEX@/$SIP_DOMAIN_REGEX/g" \
      -e "s/@BIND_ADDRESS@/$BIND_ADDRESS/g" \
      -e "s/@EXTRA_TRANSPORTS@/$EXTRA_TRANSPORTS/g" \
      -e "s/@STUN_ENABLED@/$STUN_ENABLED/g" \
      -e "s/@RTP_PORT_MIN@/$RTP_PORT_MIN/g" \
      -e "s/@RTP_PORT_MAX@/$RTP_PORT_MAX/g" \
      -e "s/@LOG_LEVEL@/$LOG_LEVEL/g" \
      -e "s/@MEDIARELAY_PREVENT_LOOPS@/$MEDIARELAY_PREVENT_LOOPS/g" \
      -e "s/@MAX_CONTACTS_PER_ACCOUNT@/$MAX_CONTACTS_PER_ACCOUNT/g" \
      -e "s/@MEDIARELAY_MAX_CALLS@/$MEDIARELAY_MAX_CALLS/g" \
      -e "s/@B2BUA_PROXY_IP@/$B2BUA_PROXY_IP/g" \
      -e "s/@B2BUA_IP@/$B2BUA_IP/g" \
      -e "s/@B2BUA_MAX_CALLS@/$B2BUA_MAX_CALLS/g" \
      "$1"
}
EXTRA_TRANSPORTS=""
if [ "$SIP_TCP_DIAG" = 1 ]; then
  EXTRA_TRANSPORTS=" sip:$SIP_DOMAIN:5060;transport=tcp;maddr=$BIND_ADDRESS"
fi
render /etc/flexisip/flexisip.conf.template > "$RUN/flexisip.conf"
grep -Eq '^[^#]*@[A-Z_]+@' "$RUN/flexisip.conf" && die "unrendered placeholder in flexisip.conf"

if [ "$SERVER" = b2bua ]; then
  render /etc/flexisip/sip-bridge.json.template > "$RUN/sip-bridge.json"
  grep -Eq '@[A-Z_]+@' "$RUN/sip-bridge.json" && die "unrendered placeholder in sip-bridge.json"
  python3 -c 'import json, sys; json.load(open(sys.argv[1]))' "$RUN/sip-bridge.json" || die "sip-bridge.json is not valid JSON"
  mkdir -p "$LOGDIR" "$LIBDIR/b2bua"
  chown -R flexisip:flexisip "$LOGDIR" "$LIBDIR"
  chgrp flexisip "$RUN" "$RUN/flexisip.conf" "$RUN/sip-bridge.json"
  chmod 0640 "$RUN/flexisip.conf" "$RUN/sip-bridge.json"
  log "B2BUA (sip-bridge): $B2BUA_IP:6067/tcp on its Docker network, proxy at $B2BUA_PROXY_IP:5070/tcp"
  log "phone-number calls of $SIP_DOMAIN -> sip:robby@$SIP_DOMAIN with X-Robby-Number; up to $B2BUA_MAX_CALLS calls"
  # shellcheck disable=SC2086  # FLEXISIP_EXTRA_ARGS is a list of options
  exec setpriv --reuid=flexisip --regid=flexisip --init-groups --inh-caps=-all \
    flexisip --server b2bua -c "$RUN/flexisip.conf" ${FLEXISIP_EXTRA_ARGS:-} "$@"
fi

# Accounts: the "accounts" secret -> $RUN/passwd (hashes only, see the script).
[ -s /run/secrets/accounts ] || die "no accounts: the 'accounts' secret (ACCOUNTS_FILE, default ./accounts) is missing or empty, see README"
robby-reload-accounts --init /run/secrets/accounts

# TLS certificate.
TLS=/etc/flexisip/tls
mkdir -p "$TLS"
if [ ! -s "$TLS/cert.pem" ] || [ ! -s "$TLS/key.pem" ]; then
  san="DNS:$SIP_DOMAIN"
  [ -n "${SELFSIGNED_EXTRA_SAN:-}" ] && san="$san,$SELFSIGNED_EXTRA_SAN"
  log "WARNING: no certificate in $TLS, generating a SELF-SIGNED one for $SIP_DOMAIN ($san)."
  log "WARNING: clients with certificate verification will refuse it; the certbot service replaces it."
  openssl req -x509 -newkey rsa:2048 -nodes -days 90 -sha256 -subj "/CN=$SIP_DOMAIN" \
    -addext "subjectAltName=$san" -keyout "$TLS/key.pem.tmp" -out "$TLS/cert.pem.tmp" 2>/dev/null
  mv "$TLS/key.pem.tmp" "$TLS/key.pem"
  mv "$TLS/cert.pem.tmp" "$TLS/cert.pem"
  touch "$TLS/SELF-SIGNED"
fi
log "certificate: $(openssl x509 -in "$TLS/cert.pem" -noout -subject -issuer -enddate | tr '\n' ' ')"

if [ "$SIP_TCP_DIAG" = 1 ]; then
  log "WARNING: SIP over plain TCP on 5060 is ON (diagnostics only; SRTP keys travel in clear text)."
fi

# Files the unprivileged user needs.
mkdir -p "$LOGDIR" "$LIBDIR"
chown -R flexisip:flexisip "$LOGDIR" "$LIBDIR"
chgrp flexisip "$RUN" "$RUN/passwd" "$RUN/flexisip.conf"
chmod 0640 "$RUN/passwd" "$RUN/flexisip.conf"
chgrp flexisip "$TLS/key.pem" "$TLS/cert.pem"
chmod 0640 "$TLS/key.pem"
chmod 0644 "$TLS/cert.pem"

log "domain $SIP_DOMAIN, TLS on $BIND_ADDRESS:5061, built-in STUN: $STUN_ENABLED, media relay ports $RTP_PORT_MIN-$RTP_PORT_MAX/udp"
log "limits: $MAX_CONTACTS_PER_ACCOUNT devices per account, $MEDIARELAY_MAX_CALLS relayed calls"
log "phone-number calls -> B2BUA at $B2BUA_IP:6067 (internal transport $B2BUA_PROXY_IP:5070/tcp, trusted host $B2BUA_IP)"
# shellcheck disable=SC2086  # FLEXISIP_EXTRA_ARGS is a list of options
exec setpriv --reuid=flexisip --regid=flexisip --init-groups --inh-caps=-all \
  flexisip --server proxy -c "$RUN/flexisip.conf" ${FLEXISIP_EXTRA_ARGS:-} "$@"
