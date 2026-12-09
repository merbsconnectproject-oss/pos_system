#!/usr/bin/env bash
# Rehearse an outlet enrollment on this computer without touching the real install.
#
# The Windows installer's outlet mode (packaging/windows/tools/onboard.ps1) is the
# only thing that reads a .radiance-setup file, and the Ubuntu package has no
# equivalent. This does the same steps against a throwaway database and a second
# JVM on another port, so the file can be proven before it goes to the branch:
#
#   1. check the file field by field, as Read-EnrollmentFile does;
#   2. start a fresh counter whose stub outlet carries the enrollment's code;
#   3. sign in with a throwaway account and POST /api/sync/config;
#   4. confirm staff arrived and the outlet adopted head office's id.
#
# The installed service on :8080 and its pos_system database are never touched.
#
# Usage: scripts/test-outlet-enrollment.sh <file.radiance-setup> [--validate-only]
#        [--jar PATH] [--port 8081] [--terminal-code 02] [--keep]
set -euo pipefail

ENROLLMENT=
VALIDATE_ONLY=false
KEEP=false
JAR="$(cd "$(dirname "$0")/.." && pwd)/target/pos-api-0.0.1-SNAPSHOT.jar"
PORT=8081
TERMINAL_CODE=02
TERMINAL_NAME="Enrollment test"
DB_NAME=pos_enroll_test
DB_USER=pos_enroll_test

while [[ $# -gt 0 ]]; do
  case $1 in
    --validate-only) VALIDATE_ONLY=true ;;
    --keep) KEEP=true ;;
    --jar) JAR=$2; shift ;;
    --port) PORT=$2; shift ;;
    --terminal-code) TERMINAL_CODE=$2; shift ;;
    -h|--help) sed -n 2,17p "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) [[ -z "$ENROLLMENT" ]] || { echo "Unexpected argument: $1" >&2; exit 2; }; ENROLLMENT=$1 ;;
  esac
  shift
done
[[ -n "$ENROLLMENT" ]] || { echo "Usage: $0 <file.radiance-setup> [--validate-only]" >&2; exit 2; }
command -v jq >/dev/null || { echo "jq is required: sudo apt install jq" >&2; exit 1; }

LOG=
fail() {
  echo "FAIL: $*" >&2
  # The API answers 500 with a generic sentence; the reason is only in the log.
  if [[ -n "$LOG" && -s "$LOG" ]]; then
    echo >&2
    echo "Errors from the test counter's log (full log kept at $LOG):" >&2
    grep -nE 'ERROR|Exception|Caused by' "$LOG" | tail -25 >&2 || true
  fi
  exit 1
}
ok() { echo "  ok  $*"; }

# --- 1. The file -------------------------------------------------------------
echo "Checking $ENROLLMENT"
[[ -f "$ENROLLMENT" ]] || fail "the enrollment file was not found."
jq -e . "$ENROLLMENT" >/dev/null 2>&1 || fail "not readable JSON. Produce it again from System Settings - Stores & Branches."

field() { jq -r "$1 // empty" "$ENROLLMENT"; }
for section in outlet cloudSync; do
  [[ "$(jq "has(\"$section\")" "$ENROLLMENT")" == true ]] || fail "the file is missing its $section section."
done
for name in id code name; do
  [[ -n "$(field ".outlet.$name")" ]] || fail "the file does not say the outlet's $name."
done
for name in endpoint bucket accessKeyId secretAccessKey encryptionKey; do
  [[ -n "$(field ".cloudSync.$name")" ]] || fail "the file does not carry the Cloud Sync $name."
done

OUTLET_ID=$(field .outlet.id)
OUTLET_CODE=$(field .outlet.code)
OUTLET_NAME=$(field .outlet.name)
ENDPOINT=$(field .cloudSync.endpoint)
SYNC_KEY=$(field .cloudSync.encryptionKey)

[[ "$ENDPOINT" =~ ^https:// ]] || fail "the Cloud Sync endpoint must use HTTPS."
[[ "$OUTLET_ID" =~ ^[0-9a-fA-F-]{36}$ ]] || fail "the outlet id is not a valid identifier."
# What onboard.ps1's Assert-Configuration then demands of the values it copies.
[[ "$OUTLET_CODE" =~ ^[A-Za-z0-9]{2,6}$ ]] || fail "outlet code '$OUTLET_CODE' must be 2-6 letters or numbers; the Windows installer rejects it."
[[ "$TERMINAL_CODE" =~ ^[A-Za-z0-9]{1,6}$ ]] || fail "terminal code must be 1-6 letters or numbers."
if [[ "$SYNC_KEY" =~ ^[0-9A-Fa-f]{64}$ ]]; then
  :
else
  python3 -I -c 'import base64,sys
if len(base64.b64decode(sys.argv[1], validate=True)) != 32: raise ValueError' "$SYNC_KEY" 2>/dev/null \
    || fail "the Cloud Sync encryption key is not a 256-bit hex or Base64 key."
fi

ok "outlet  $OUTLET_NAME ($OUTLET_CODE)  id $OUTLET_ID"
ok "bucket  $(field .cloudSync.bucket) at $ENDPOINT  prefix '$(field .cloudSync.prefix)'"
ok "business $(field .business.name)  · file version $(field .version), config version $(field .configVersion)"
echo "The enrollment file is valid."
$VALIDATE_ONLY && exit 0

# --- 2. A throwaway counter --------------------------------------------------
[[ -f "$JAR" ]] || fail "no application JAR at $JAR. Build it (./mvnw -DskipTests package) or pass --jar."
if curl -s -o /dev/null "http://127.0.0.1:$PORT"; then fail "port $PORT is already in use. Pass --port."; fi

WORK=$(mktemp -d -t radiance-enroll-XXXXXX)
LOG="$HOME/radiance-enroll-test.log"
COOKIES="$WORK/cookies"
DB_PASSWORD=$(openssl rand -hex 16)
SETUP_USER="enroll-$(openssl rand -hex 3)"
SETUP_PASSWORD=$(openssl rand -hex 16)
SETUP_PIN=$(printf '%06d' $((RANDOM * RANDOM % 1000000)))
JVM=

pg_admin() { sudo -u postgres psql -v ON_ERROR_STOP=1 -qtA "$@"; }
drop_database() {
  pg_admin -c "drop database if exists $DB_NAME with (force)" -c "drop role if exists $DB_USER" >/dev/null
}
cleanup() {
  [[ -n "$JVM" ]] && kill "$JVM" 2>/dev/null && wait "$JVM" 2>/dev/null || true
  drop_database || echo "Could not drop $DB_NAME; remove it with: sudo -u postgres dropdb $DB_NAME" >&2
  rm -rf "$WORK"
}

echo
echo "Creating throwaway database $DB_NAME (sudo is needed for the postgres account)"
drop_database
pg_admin -c "create role $DB_USER login password '$DB_PASSWORD'" \
         -c "create database $DB_NAME owner $DB_USER" >/dev/null
trap cleanup EXIT

echo "Starting a test counter on http://localhost:$PORT (log: $LOG)"
env -i PATH="$PATH" HOME="$HOME" \
  SPRING_PROFILES_ACTIVE=counter \
  JDBC_DATABASE_URL="jdbc:postgresql://127.0.0.1:5432/$DB_NAME" \
  DB_USERNAME="$DB_USER" DB_PASSWORD="$DB_PASSWORD" \
  PORT="$PORT" POS_BIND_ADDRESS=127.0.0.1 \
  SERVER_SERVLET_SESSION_COOKIE_NAME=POSENROLLTEST \
  OUTLET_CODE="$OUTLET_CODE" TERMINAL_CODE="$TERMINAL_CODE" \
  POS_BACKUP_ENABLED=false \
  POS_BACKUP_DIRECTORY="$WORK/backups" \
  CONSOLIDATOR_PUSH_INTERVAL=P3650D \
  POS_SYNC_ENCRYPTION_KEY="$SYNC_KEY" \
  POS_BACKUP_ENCRYPTION_KEY="$(openssl rand -base64 32)" \
  POS_BACKUP_OFFSITE_ENDPOINT="$ENDPOINT" \
  POS_BACKUP_OFFSITE_BUCKET="$(field .cloudSync.bucket)" \
  POS_BACKUP_OFFSITE_ACCESS_KEY_ID="$(field .cloudSync.accessKeyId)" \
  POS_BACKUP_OFFSITE_SECRET_ACCESS_KEY="$(field .cloudSync.secretAccessKey)" \
  POS_BACKUP_OFFSITE_REGION="$(jq -r '.cloudSync.region // "auto"' "$ENROLLMENT")" \
  POS_BACKUP_OFFSITE_PREFIX="$(field .cloudSync.prefix)" \
  POS_BOOTSTRAP_ADMIN_ENABLED=true \
  POS_BOOTSTRAP_BUSINESS_NAME="$(jq -r '.business.name // empty' "$ENROLLMENT" | sed 's/^$/Radiance POS/')" \
  POS_BOOTSTRAP_ADMIN_USERNAME="$SETUP_USER" \
  POS_BOOTSTRAP_ADMIN_NAME="Enrollment test" \
  POS_BOOTSTRAP_ADMIN_PASSWORD="$SETUP_PASSWORD" \
  POS_BOOTSTRAP_ADMIN_PIN="$SETUP_PIN" \
  POS_BOOTSTRAP_OUTLET_CODE="$OUTLET_CODE" \
  POS_BOOTSTRAP_OUTLET_NAME="$OUTLET_NAME" \
  POS_BOOTSTRAP_TERMINAL_CODE="$TERMINAL_CODE" \
  POS_BOOTSTRAP_TERMINAL_NAME="$TERMINAL_NAME" \
  java -jar "$JAR" >"$LOG" 2>&1 &
JVM=$!

for _ in $(seq 1 180); do
  kill -0 "$JVM" 2>/dev/null || { tail -40 "$LOG" >&2; fail "the test counter stopped while starting."; }
  curl -sf "http://127.0.0.1:$PORT/actuator/health" >/dev/null && break
  sleep 1
done
curl -sf "http://127.0.0.1:$PORT/actuator/health" >/dev/null || { tail -40 "$LOG" >&2; fail "the test counter did not become healthy."; }
ok "test counter is up"

# --- 3. The pull -------------------------------------------------------------
base="http://127.0.0.1:$PORT"
csrf=$(curl -sf -c "$COOKIES" -b "$COOKIES" "$base/api/auth/csrf")
header="$(jq -r .headerName <<<"$csrf"): $(jq -r .token <<<"$csrf")"
curl -sf -c "$COOKIES" -b "$COOKIES" -H "$header" -H 'Content-Type: application/json' \
  -d "$(jq -n --arg u "$SETUP_USER" --arg p "$SETUP_PASSWORD" '{identifier: $u, password: $p}')" \
  "$base/api/auth/sign-in" >/dev/null || fail "the throwaway account could not sign in. See $LOG"

echo "Pulling $OUTLET_CODE's configuration from Cloud Sync"
response=$(curl -s -w '\n%{http_code}' -c "$COOKIES" -b "$COOKIES" -H "$header" -X POST --max-time 180 "$base/api/sync/config")
status=${response##*$'\n'}
body=${response%$'\n'*}
if [[ "$status" != 2* ]]; then
  fail "Cloud Sync answered HTTP $status: $(jq -r '.message // .detail // .' <<<"$body" 2>/dev/null || echo "$body")"
fi

# --- 4. Proof ----------------------------------------------------------------
users=$(jq -r '.users // 0' <<<"$body")
products=$(jq -r '.products // 0' <<<"$body")
(( users > 0 )) || fail "the configuration arrived with no staff accounts, so nobody could sign in. Ask the owner to publish the outlet again."
ok "received $users staff and $products products"

adopted=$(PGPASSWORD="$DB_PASSWORD" psql -h 127.0.0.1 -U "$DB_USER" -d "$DB_NAME" -qtA \
  -c "select id from outlet where upper(code) = upper('$OUTLET_CODE')" 2>/dev/null || true)
if [[ "${adopted,,}" == "${OUTLET_ID,,}" ]]; then
  ok "outlet adopted head office's id $OUTLET_ID"
else
  fail "outlet $OUTLET_CODE has id '${adopted:-none}', expected $OUTLET_ID."
fi

PGPASSWORD="$DB_PASSWORD" psql -h 127.0.0.1 -U "$DB_USER" -d "$DB_NAME" -qtA \
  -c "update app_user set is_active = false where username = '$SETUP_USER'" >/dev/null
ok "disabled the temporary account $SETUP_USER"

echo
echo "PASS: this enrollment file sets up $OUTLET_NAME ($OUTLET_CODE)."
if $KEEP; then
  echo "Open http://localhost:$PORT and sign in as one of the outlet's real staff."
  read -r -p "Press Enter to stop the test counter and delete its database... " _
fi
