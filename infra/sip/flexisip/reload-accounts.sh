#!/bin/sh
# robby-reload-accounts: turns the accounts file into Flexisip's digest file.
#
#   robby-reload-accounts            read /run/secrets/accounts (the Docker secret)
#   robby-reload-accounts -          read the accounts file from stdin, e.g.
#       docker compose exec -T flexisip robby-reload-accounts - < accounts
#   robby-reload-accounts --init F   at container start (entrypoint): no Flexisip yet
#
# Accounts file: one account per line, "login password" separated by spaces or
# tabs; empty lines and lines starting with '#' are ignored.
#   login     [a-z0-9-], 1-32 characters, not digits only (digit-only user parts
#             are phone numbers); one line per login; "robby" is required;
#   password  at least 16 characters, no spaces, not the example placeholder.
#
# Output: /run/flexisip/passwd (tmpfs) with MD5 and SHA-256 digest hashes of
# user:realm:password only; it replaces the old file atomically, so Flexisip
# never reads a half-written one. Nothing of a password is printed.
#
# A running Flexisip re-reads this file by itself (module::Authentication,
# file backend, at most once per cache-expire = 60 s). In addition, for every
# account that was removed or got a new password, this script asks Flexisip
# (flexisip_cli.py, local socket) to forget the cached credential at once; for
# a removed account it also drops its registrations. Registrations of the other
# accounts stay as they are.
set -eu

PASSWD=/run/flexisip/passwd
log() { echo "[robby-accounts] $*"; }
die() { echo "[robby-accounts] ERROR: $*" >&2; exit 1; }

INIT=0
if [ "${1:-}" = "--init" ]; then INIT=1; shift; fi
SRC=${1:-/run/secrets/accounts}
[ "$SRC" = - ] && SRC=/dev/stdin
[ "$SRC" = /dev/stdin ] || [ -r "$SRC" ] || die "no accounts file at $SRC (the 'accounts' Docker secret, see README)"

SIP_DOMAIN=${SIP_DOMAIN:-}
echo "$SIP_DOMAIN" | grep -Eq '^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$' || die "SIP_DOMAIN is empty or not a host name"

# HA1 = H(user:realm:password), realm = SIP domain. printf is a shell builtin:
# the password never appears on a command line.
ha1() { printf '%s' "$1:$SIP_DOMAIN:$2" | md5sum | cut -d' ' -f1; }
ha256() { printf '%s' "$1:$SIP_DOMAIN:$2" | sha256sum | cut -d' ' -f1; }

dir=$(dirname "$PASSWD")
mkdir -p "$dir"
tmp=$(umask 077 && mktemp "$dir/.passwd.XXXXXX")
trap 'rm -f "$tmp"' EXIT

logins=" "
n=0
lineno=0
{
  echo "version:1"
  while IFS= read -r line || [ -n "$line" ]; do
    lineno=$((lineno + 1))
    line=$(printf '%s' "$line" | tr -d '\r')
    set -f
    # shellcheck disable=SC2086  # split "login password" on blanks
    set -- $line
    set +f
    [ $# -eq 0 ] && continue
    case "$1" in '#'*) continue ;; esac
    [ $# -eq 2 ] || die "line $lineno: expected 'login password' (the password must not contain spaces)"
    login=$1
    pass=$2
    echo "$login" | grep -Eq '^[a-z0-9-]{1,32}$' || die "line $lineno: login must be 1-32 characters of a-z, 0-9, '-'"
    case "$login" in *[!0-9]*) ;; *) die "line $lineno: login '$login' is digits only (reserved for phone numbers)" ;; esac
    case "$logins" in *" $login "*) die "line $lineno: login '$login' appears twice" ;; esac
    [ "${#pass}" -ge 16 ] || die "line $lineno: password of '$login' must be at least 16 characters"
    case "$pass" in *change-me*|*CHANGE_ME*|*CHANGE-ME*) die "line $lineno: password of '$login' is still the placeholder from accounts.example" ;; esac
    logins="$logins$login "
    n=$((n + 1))
    echo "$login@$SIP_DOMAIN md5:$(ha1 "$login" "$pass") sha256:$(ha256 "$login" "$pass") ;"
  done < "$SRC"
} > "$tmp"
unset pass line
case "$logins" in *" robby "*) ;; *) die "there is no 'robby' account (Robby's own login)" ;; esac

# What changed, judged by the hashes (for the log and for the cache flush below).
added="" changed="" removed="" same=""
for login in $logins; do
  new=$(grep -m1 "^$login@" "$tmp")
  old=$(grep -m1 "^$login@" "$PASSWD" 2>/dev/null || true)
  if [ -z "$old" ]; then added="$added $login"
  elif [ "$old" != "$new" ]; then changed="$changed $login"
  else same="$same $login"; fi
done
if [ -s "$PASSWD" ]; then
  for login in $(sed -n 's/^\([a-z0-9-]*\)@.*/\1/p' "$PASSWD"); do
    case "$logins" in *" $login "*) ;; *) removed="$removed $login" ;; esac
  done
fi

chmod 0640 "$tmp"
chgrp flexisip "$tmp" 2>/dev/null || true
mv -f "$tmp" "$PASSWD"
trap - EXIT

if [ "$INIT" = 1 ]; then
  log "$n accounts:$logins"
  exit 0
fi
log "$n accounts; added:${added:- -}; new password:${changed:- -}; removed:${removed:- -}; unchanged:${same:- -}"

# Flexisip's control socket (/tmp/flexisip-proxy-<pid>); Flexisip is PID 1.
cli() { python3 /opt/belledonne-communications/bin/flexisip_cli.py --pid 1 "$@" 2>&1 | tr '\n' ' '; }
for login in $changed $removed; do
  log "  $login: cached credential dropped: $(cli AUTH_CACHE_DELETE "$login" "$SIP_DOMAIN")"
done
for login in $removed; do
  # REGISTRAR_CLEAR of an address with no registration crashes Flexisip 2.6.2
  # (src/cli.cc dereferences a null record), so clear only what exists.
  if cli REGISTRAR_GET "sip:$login@$SIP_DOMAIN" | grep -q '"contact"'; then
    log "  $login: registrations dropped: $(cli REGISTRAR_CLEAR "sip:$login@$SIP_DOMAIN")"
  else
    log "  $login: no registrations"
  fi
done
log "Flexisip re-reads the file within 60 s (module::Authentication cache-expire); no restart, registrations kept."
