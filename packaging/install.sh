#!/usr/bin/env bash
#
# Installs (or upgrades to) the release this script ships with, on Amazon Linux 2023.
# Run as root from the extracted distribution directory:
#
#   sudo ./install.sh
#
# Inputs (environment variables):
#   AUTH_TOKEN_FROM_STDIN=true  read the shared Log Forwarding token from stdin and write it to
#                               /etc/aemaacs-loki-adaptor/adaptor.env (required on first install;
#                               on later installs it replaces the stored token)
#   INSTALL_APACHE_VHOST=true   also render and install the Apache vhost from
#                               apache/loki-adaptor-vhost.conf.template (config-tested, with
#                               automatic restore on failure). Then also required:
#     APACHE_SERVER_NAME        public host name (the logForwarding.yaml url host)
#     APACHE_SSL_CERT_FILE      certificate file covering that host name
#     APACHE_SSL_KEY_FILE       private key file
#     APACHE_VHOST_FILE         optional target, default /etc/httpd/conf.d/zz-aemaacs-loki-adaptor.conf
#   HEALTH_TIMEOUT_SECONDS=60   how long to wait for the new version to report healthy
#
# The script is idempotent. If the new version does not become healthy, it switches back
# to the previous release and exits non-zero.

set -euo pipefail

APP=aemaacs-loki-adaptor
JAR=aemaacs-logforwarding-loki-adaptor.jar
SVC_USER=aemaacs-loki
BASE=/opt/$APP
ETC=/etc/$APP
VAR=/var/lib/$APP
VHOST_TEMPLATE=apache/loki-adaptor-vhost.conf.template
VHOST_DST=${APACHE_VHOST_FILE:-/etc/httpd/conf.d/zz-aemaacs-loki-adaptor.conf}
HEALTH_TIMEOUT_SECONDS=${HEALTH_TIMEOUT_SECONDS:-60}

HERE=$(cd "$(dirname "$0")" && pwd)
VERSION=$(tr -d '[:space:]' < "$HERE/VERSION")
REL=$BASE/releases/$VERSION

log()  { echo "[install] $*"; }
fail() { echo "[install] ERROR: $*" >&2; exit 1; }

[ "$(id -u)" -eq 0 ] || fail "must run as root"
[ -f "$HERE/$JAR" ] || fail "$JAR not found next to install.sh"
if [ "${INSTALL_APACHE_VHOST:-false}" = "true" ]; then
    for v in APACHE_SERVER_NAME APACHE_SSL_CERT_FILE APACHE_SSL_KEY_FILE; do
        [ -n "${!v:-}" ] || fail "INSTALL_APACHE_VHOST=true requires $v"
    done
    for v in APACHE_SERVER_NAME APACHE_SSL_CERT_FILE APACHE_SSL_KEY_FILE APACHE_VHOST_FILE; do
        case "${!v:-}" in *"|"*|*" "*) fail "$v must not contain '|' or spaces" ;; esac
    done
    [ -f "$APACHE_SSL_CERT_FILE" ] || fail "APACHE_SSL_CERT_FILE not found: $APACHE_SSL_CERT_FILE"
    [ -f "$APACHE_SSL_KEY_FILE" ]  || fail "APACHE_SSL_KEY_FILE not found: $APACHE_SSL_KEY_FILE"
fi

# Read the token first, before anything else touches stdin.
AUTH_TOKEN=""
if [ "${AUTH_TOKEN_FROM_STDIN:-false}" = "true" ]; then
    IFS= read -r AUTH_TOKEN || true
    [ -n "$AUTH_TOKEN" ] || fail "AUTH_TOKEN_FROM_STDIN=true but no token was provided on stdin"
fi

log "Installing $APP $VERSION"

# --- Java ---------------------------------------------------------------------------------------
java_major() {
    java -version 2>&1 | awk -F'"' '/version/ {print $2}' | awk -F. '{print ($1 == "1") ? $2 : $1}'
}
if ! command -v java >/dev/null 2>&1 || [ "$(java_major)" -lt 11 ]; then
    log "Installing Amazon Corretto 21 (headless)"
    dnf -y -q install java-21-amazon-corretto-headless
fi
log "Java: $(java -version 2>&1 | head -1)"

# --- Service user and directories -------------------------------------------------------------
if ! id -u "$SVC_USER" >/dev/null 2>&1; then
    log "Creating system user $SVC_USER"
    useradd --system --no-create-home --home-dir "$VAR" --shell /sbin/nologin "$SVC_USER"
fi
install -d -m 755 "$BASE" "$BASE/releases"
install -d -m 750 -o "$SVC_USER" -g "$SVC_USER" "$VAR" "$VAR/capture"
install -d -m 750 -o root -g "$SVC_USER" "$ETC"

# --- Configuration (never overwrite the live file) ----------------------------------------------
install -m 640 -o root -g "$SVC_USER" "$HERE/config/adaptor.properties" "$ETC/adaptor.properties.default"
if [ ! -f "$ETC/adaptor.properties" ]; then
    log "First install: creating $ETC/adaptor.properties"
    install -m 640 -o root -g "$SVC_USER" "$HERE/config/adaptor.properties" "$ETC/adaptor.properties"
fi

if [ -n "$AUTH_TOKEN" ]; then
    log "Writing auth token to $ETC/adaptor.env"
    tmp=$(mktemp "$ETC/.adaptor.env.XXXXXX")
    if [ -f "$ETC/adaptor.env" ]; then
        grep -v '^AEMAACS_LOKI_AUTH_TOKENS=' "$ETC/adaptor.env" > "$tmp" || true
    fi
    printf 'AEMAACS_LOKI_AUTH_TOKENS=%s\n' "$AUTH_TOKEN" >> "$tmp"
    chown root:"$SVC_USER" "$tmp"
    chmod 640 "$tmp"
    mv -f "$tmp" "$ETC/adaptor.env"
fi
[ -f "$ETC/adaptor.env" ] || fail "$ETC/adaptor.env is missing: provide the token (AUTH_TOKEN_FROM_STDIN=true) on first install"

# --- Release files and switch -------------------------------------------------------------------
rm -rf "$REL.tmp"
install -d -m 755 "$REL.tmp"
install -m 644 "$HERE/$JAR" "$HERE/VERSION" "$REL.tmp/"
rm -rf "$REL"
mv "$REL.tmp" "$REL"

# Only a real symlink counts as a previous release (readlink -f also resolves missing paths).
PREVIOUS=""
if [ -L "$BASE/current" ]; then
    PREVIOUS=$(readlink -f "$BASE/current")
fi
ln -sfn "$REL" "$BASE/current"
log "Switched $BASE/current -> $REL (previous: ${PREVIOUS:-none})"

install -m 644 "$HERE/systemd/$APP.service" "/etc/systemd/system/$APP.service"
systemctl daemon-reload
systemctl enable "$APP" >/dev/null 2>&1
systemctl restart "$APP"

# --- Health check, with rollback ----------------------------------------------------------------
PORT=$(awk -F= '/^[[:space:]]*server\.port[[:space:]]*=/ {gsub(/[[:space:]]/, "", $2); print $2}' "$ETC/adaptor.properties" | tail -1)
PORT=${PORT:-8687}
healthy=false
for _ in $(seq 1 "$HEALTH_TIMEOUT_SECONDS"); do
    if body=$(curl -fsS --max-time 2 "http://127.0.0.1:$PORT/health" 2>/dev/null) \
        && echo "$body" | grep -q "\"version\":\"$VERSION\""; then
        healthy=true
        break
    fi
    sleep 1
done

if [ "$healthy" != "true" ]; then
    echo "[install] New version did not become healthy. Recent service log:" >&2
    journalctl -u "$APP" -n 40 --no-pager >&2 || true
    if [ -n "$PREVIOUS" ] && [ -d "$PREVIOUS" ] && [ "$PREVIOUS" != "$REL" ]; then
        log "Rolling back to $PREVIOUS"
        ln -sfn "$PREVIOUS" "$BASE/current"
        systemctl restart "$APP"
    fi
    fail "deployment of $VERSION failed"
fi
log "Healthy: $body"

# --- Apache vhost (optional) --------------------------------------------------------------------
if [ "${INSTALL_APACHE_VHOST:-false}" = "true" ]; then
    RENDERED=$(mktemp)
    sed -e "s|@SERVER_NAME@|$APACHE_SERVER_NAME|g" \
        -e "s|@SSL_CERT_FILE@|$APACHE_SSL_CERT_FILE|g" \
        -e "s|@SSL_KEY_FILE@|$APACHE_SSL_KEY_FILE|g" \
        -e "s|@ADAPTOR_PORT@|$PORT|g" \
        "$HERE/$VHOST_TEMPLATE" > "$RENDERED"
    if [ -f "$VHOST_DST" ] && cmp -s "$RENDERED" "$VHOST_DST"; then
        log "Apache vhost unchanged ($VHOST_DST)"
    else
        backup=""
        if [ -f "$VHOST_DST" ]; then
            backup="/root/$(basename "$VHOST_DST").bak-$(date +%Y%m%d%H%M%S)"
            cp -p "$VHOST_DST" "$backup"
            log "Backed up existing vhost to $backup"
        fi
        install -m 644 -o root -g root "$RENDERED" "$VHOST_DST"
        if apachectl configtest >/dev/null 2>&1; then
            systemctl reload httpd
            log "Apache vhost for $APACHE_SERVER_NAME installed as $VHOST_DST and httpd reloaded"
        else
            apachectl configtest || true
            if [ -n "$backup" ]; then cp -p "$backup" "$VHOST_DST"; else rm -f "$VHOST_DST"; fi
            rm -f "$RENDERED"
            fail "Apache config test failed; vhost change reverted (httpd was not reloaded)"
        fi
    fi
    rm -f "$RENDERED"
fi

# --- Keep the five most recent releases ---------------------------------------------------------
current_target=$(readlink -f "$BASE/current")
ls -1dt "$BASE"/releases/*/ 2>/dev/null | sed 's:/$::' | tail -n +6 | while read -r old; do
    [ "$old" = "$current_target" ] || { log "Removing old release $old"; rm -rf "$old"; }
done

log "Done: $APP $VERSION is running"
