#!/bin/sh
# Starts Alertmanager with the ${...} values in alertmanager.yml filled in from the environment.
# Alertmanager reads no environment variables itself, and the mail server, sender, recipient and
# password belong to whoever runs it, not to the repository.
#
#   ALERT_EMAIL_TO           who gets the mail; a comma-separated list for several
#   ALERT_EMAIL_FROM         the sender
#   ALERT_SMTP_HOST          host:port of the mail server
#   ALERT_SMTP_USERNAME      login, if the server wants one
#   ALERT_SMTP_PASSWORD      its password
#   ALERT_SMTP_REQUIRE_TLS   true or false
#
# With no ALERT_SMTP_HOST, mail goes to Mailpit, the local inbox, without TLS. With one, TLS is
# required unless ALERT_SMTP_REQUIRE_TLS=false says otherwise: Alertmanager only upgrades to TLS
# when told it must, so a real server named without it would be sent the password in the clear.
#
# Usage: alertmanager-start.sh [alertmanager flags...]   or   alertmanager-start.sh render
# "render" prints the config it would start with, and stops. test-alertmanager.sh uses it.
set -eu

here=$(dirname "$0")

if [ -z "${ALERT_SMTP_HOST:-}" ]; then
  ALERT_SMTP_HOST=mailpit:1025
  ALERT_SMTP_REQUIRE_TLS=${ALERT_SMTP_REQUIRE_TLS:-false}
fi
ALERT_SMTP_REQUIRE_TLS=${ALERT_SMTP_REQUIRE_TLS:-true}
ALERT_EMAIL_FROM=${ALERT_EMAIL_FROM:-corebank-alerts@corebank.local}
ALERT_EMAIL_TO=${ALERT_EMAIL_TO:-oncall@corebank.local}
ALERT_SMTP_USERNAME=${ALERT_SMTP_USERNAME:-}
# The password goes to a file of its own, so no character in it can break the YAML.
ALERT_SMTP_PASSWORD_FILE=/tmp/alertmanager-smtp-password

fail() {
  echo "alertmanager-start.sh: $*" >&2
  exit 1
}

# Each value is pasted into the YAML as it is, so only characters that cannot end the quoted string
# or start a template are let through. Every address, host and login in ordinary use fits.
allow() {
  name=$1 value=$2 allowed=$3
  case "$value" in
    *[!$allowed]*) fail "$name has a character it may not contain: '$value' (allowed: $allowed)" ;;
  esac
}
allow ALERT_SMTP_HOST "$ALERT_SMTP_HOST" 'A-Za-z0-9.:-'
allow ALERT_EMAIL_FROM "$ALERT_EMAIL_FROM" 'A-Za-z0-9@._+=-'
allow ALERT_EMAIL_TO "$ALERT_EMAIL_TO" 'A-Za-z0-9@._+=,-'
allow ALERT_SMTP_USERNAME "$ALERT_SMTP_USERNAME" 'A-Za-z0-9@._+=-'
case "$ALERT_SMTP_REQUIRE_TLS" in
  true | false) ;;
  *) fail "ALERT_SMTP_REQUIRE_TLS must be true or false, not '$ALERT_SMTP_REQUIRE_TLS'" ;;
esac
case "$ALERT_SMTP_HOST" in
  *:[0-9]*) ;;
  *) fail "ALERT_SMTP_HOST must be host:port, not '$ALERT_SMTP_HOST'" ;;
esac
case "$ALERT_EMAIL_TO" in
  "" | ,* | *, | *,,*) fail "ALERT_EMAIL_TO has an empty address in it: '$ALERT_EMAIL_TO'" ;;
esac

config=$(sed \
  -e "s|\${ALERT_SMTP_HOST}|$ALERT_SMTP_HOST|g" \
  -e "s|\${ALERT_EMAIL_FROM}|$ALERT_EMAIL_FROM|g" \
  -e "s|\${ALERT_EMAIL_TO}|$ALERT_EMAIL_TO|g" \
  -e "s|\${ALERT_SMTP_USERNAME}|$ALERT_SMTP_USERNAME|g" \
  -e "s|\${ALERT_SMTP_PASSWORD_FILE}|$ALERT_SMTP_PASSWORD_FILE|g" \
  -e "s|\${ALERT_SMTP_REQUIRE_TLS}|$ALERT_SMTP_REQUIRE_TLS|g" \
  "$here/alertmanager.yml")

# A placeholder this script does not know would otherwise reach Alertmanager as literal text.
if printf '%s\n' "$config" | grep -v '^ *#' | grep -q '\${'; then
  fail "alertmanager.yml has a \${...} this script does not fill in: $(printf '%s\n' "$config" | grep -v '^ *#' | grep '\${')"
fi

if [ "${1:-}" = render ]; then
  printf '%s\n' "$config"
  exit 0
fi

(umask 077 && printf '%s' "${ALERT_SMTP_PASSWORD:-}" > "$ALERT_SMTP_PASSWORD_FILE")
printf '%s\n' "$config" > /tmp/alertmanager.yml
exec /bin/alertmanager --config.file=/tmp/alertmanager.yml "$@"
