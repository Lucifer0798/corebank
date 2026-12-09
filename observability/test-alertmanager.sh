#!/bin/sh
# Checks Alertmanager's config, inside the Alertmanager image so it is that version's amtool judging
# it. CI's Alert rules job runs it; locally, from the repository root:
#
#   docker run --rm -v "$PWD/observability:/etc/alertmanager:ro" --entrypoint sh prom/alertmanager:v0.35.1 /etc/alertmanager/test-alertmanager.sh
#
# 1. The config loads, as the start script renders it for Mailpit and for a real mail server.
# 2. The start script refuses values that would break the config, rather than starting without mail.
# 3. Every rule in alerts.yml reaches the receiver its severity names. A rule with a severity no
#    route knows, or none, would quietly land with the warnings; this says so instead.
set -eu

here=$(dirname "$0")
start="$here/alertmanager-start.sh"
config=/tmp/alertmanager-under-test.yml
failures=0

fail() {
  echo "FAIL: $*"
  failures=$((failures + 1))
}

echo "Config loads, for Mailpit and for a real mail server"
sh "$start" render > "$config"
amtool check-config "$config" > /dev/null || fail "the Mailpit config does not load"
grep -q "smtp_require_tls: false" "$config" || fail "Mailpit, which has no TLS, is not sent mail without it"

ALERT_SMTP_HOST=smtp.example.com:587 ALERT_SMTP_USERNAME=alerts ALERT_EMAIL_TO=a@example.com,b@example.com \
  sh "$start" render > "$config"
amtool check-config "$config" > /dev/null || fail "the real mail server's config does not load"
grep -q "smtp_require_tls: true" "$config" || fail "a real mail server does not require TLS by default"

echo "The start script refuses what would break the config"
refuses() {
  description=$1
  shift
  if env "$@" sh "$start" render > /dev/null 2>&1; then
    fail "the start script accepted $description"
  fi
}
refuses "a recipient with a quote in it" "ALERT_EMAIL_TO=a'@example.com"
refuses "a recipient with a template in it" 'ALERT_EMAIL_TO={{ x }}@example.com'
refuses "a host without a port" ALERT_SMTP_HOST=smtp.example.com
refuses "a TLS setting that is not true or false" ALERT_SMTP_REQUIRE_TLS=yes
refuses "an empty recipient list" ALERT_EMAIL_TO=,

echo "Every alert reaches the receiver its severity names"
sh "$start" render > "$config"
# The carriage return is for a Windows checkout, where Git may have given alerts.yml CRLF endings.
rules=$(awk '
  { sub(/\r$/, "") }
  /^ *- alert:/ { name = $3 }
  /^ *severity:/ && name != "" { print name, $2; name = "" }
' "$here/alerts.yml")
alerts=$(grep -c '^ *- alert:' "$here/alerts.yml")
routed=$(printf '%s\n' "$rules" | grep -c .)
[ "$alerts" -gt 0 ] || fail "found no alerts in alerts.yml"
[ "$routed" -eq "$alerts" ] || fail "$alerts alerts in alerts.yml, but only $routed have a severity"

printf '%s\n' "$rules" | {
  wrong=0
  # amtool reads standard input, and would swallow the rest of this list without the < /dev/null.
  while read -r name severity; do
    if amtool config routes test --config.file="$config" --verify.receivers="$severity" \
        alertname="$name" severity="$severity" < /dev/null > /dev/null; then
      echo "  $name ($severity) -> $severity"
    else
      echo "FAIL: $name ($severity) goes to $(amtool config routes test --config.file="$config" alertname="$name" severity="$severity" < /dev/null), not $severity"
      wrong=$((wrong + 1))
    fi
  done
  exit "$wrong"
} || failures=$((failures + 1))

if [ "$failures" -gt 0 ]; then
  echo "$failures check(s) failed"
  exit 1
fi
echo "All passed: $alerts alerts routed"
