#!/usr/bin/env bash
# Tests the XMPP accounts against a real server: Prosody in Docker, on this computer only, with throwaway names and
# certificates. The unit tests in CI do without it.
#   tools/prosody.sh test    starts the server, runs the tests that need it, and takes it away again
#   tools/prosody.sh up      only starts it (127.0.0.1:15222; an emulator reaches it as 10.0.2.2)
#   tools/prosody.sh down    takes it away with everything it made
set -euo pipefail
here=$(cd "$(dirname "$0")/.." && pwd)
dir=$here/build/prosody
name=etesian-chat-test-prosody
hosts=(10.0.2.2 chat.test unknownca.test wrongname.test expired.test noarchive.test)

certs() {
  mkdir -p "$dir/certs"; cd "$dir/certs"
  for ca in ca-good ca-evil; do
    openssl req -x509 -newkey rsa:2048 -nodes -keyout $ca.key -out $ca.crt -days 300 -subj "/CN=etesian test $ca" -addext "basicConstraints=critical,CA:TRUE" 2>/dev/null
  done
  sign() { # host, names, CA, validity
    openssl req -newkey rsa:2048 -nodes -keyout "$1.key" -subj "/CN=$1" -out r.csr 2>/dev/null; echo "subjectAltName=$2" > r.ext
    # shellcheck disable=SC2086
    openssl x509 -req -in r.csr -CA "$3.crt" -CAkey "$3.key" -CAcreateserial $4 -extfile r.ext -out "$1.crt" 2>/dev/null; rm r.csr r.ext
  }
  sign 10.0.2.2 IP:10.0.2.2,DNS:10.0.2.2 ca-good "-days 300"
  sign chat.test DNS:chat.test ca-good "-days 300"
  sign noarchive.test DNS:noarchive.test ca-good "-days 300"
  sign unknownca.test DNS:unknownca.test ca-evil "-days 300"
  # the title says the right name, the list of names does not: a strict client refuses it
  sign wrongname.test DNS:other.test ca-good "-days 300"
  sign expired.test DNS:expired.test ca-good "-not_before 20250101000000Z -not_after 20250201000000Z"
  chmod 644 ./*; cd "$here"
}

config() {
  cat <<'LUA'
modules_enabled = { "disco", "roster", "saslauth", "tls", "blocklist", "carbons", "pep", "smacks", "mam", "csi_simple", "ping", "time" }
c2s_require_encryption = true
s2s_ports = {}
c2s_direct_tls_ports = {}
authentication = "internal_hashed"
storage = "internal"
archive_expires_after = "1w"
default_archive_policy = true
smacks_hibernation_time = 600
log = { info = "*console" }
LUA
  for h in "${hosts[@]}"; do echo "VirtualHost \"$h\"; ssl = { certificate = \"/certs/$h.crt\", key = \"/certs/$h.key\" }"; done
  echo 'modules_disabled = { "mam" }' # the last host has no archive
}

down() { docker rm -f "$name" >/dev/null 2>&1 || true; rm -rf "$dir"; }

up() {
  down; mkdir -p "$dir"; certs; config > "$dir/prosody.cfg.lua"
  docker run -d --name "$name" -p 127.0.0.1:15222:5222 -v "$dir/prosody.cfg.lua:/etc/prosody/prosody.cfg.lua:ro" -v "$dir/certs:/certs:ro" prosodyim/prosody:13.0 >/dev/null
  for _ in $(seq 50); do docker logs "$name" 2>&1 | grep -q "Activated service 'c2s'" && break; sleep 0.2; done
  for h in "${hosts[@]}"; do for u in ann bob cat dan eve fay gus hal ida; do docker exec -u prosody "$name" prosodyctl register $u "$h" "pw-$u" >/dev/null; done; done
}

case "${1:-}" in
  up) up ;;
  down) down ;;
  test) trap down EXIT; up; "$here/gradlew" -p "$here" :chat:testDebugUnitTest --tests '*ProsodyTest' -Pprosody="$dir" "${@:2}" ;;
  *) sed -n '2,7p' "$0"; exit 1 ;;
esac
