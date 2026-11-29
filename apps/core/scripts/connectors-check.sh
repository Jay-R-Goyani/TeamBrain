#!/usr/bin/env bash
# PASS/FAIL per connector of a running app: enabled, authorized, last sync succeeded.
# Needs the app (make app-run) and Keycloak. Override with APP_URL / TENANT.

set -u

here="$(cd "$(dirname "$0")" && pwd)"
url="${APP_URL:-http://127.0.0.1:${SERVER_PORT:-8080}}"
tenant="${TENANT:-kayzen}"

token="$("$here/admin-token.sh")" || exit 1
body="$(curl -s -m 10 -w '\n%{http_code}' -H "Authorization: Bearer $token" "$url/api/v1/admin/connectors?tenant=$tenant")"
status="${body##*$'\n'}"
if [ "$status" != "200" ]; then
  echo "  [FAIL] admin API at $url returned ${status:-no response} (is the app running?)"
  echo; echo "RESULT: FAIL"; exit 1
fi
printf '%s' "${body%$'\n'*}" | python3 -c '
import json, sys
failures = 0
connectors = json.load(sys.stdin)
if not connectors:
    print("  [FAIL] no connectors registered for this tenant")
    failures += 1
for c in connectors:
    s, docs = c["sync"], c["documents"]
    problems = []
    if not c["enabled"]:
        problems.append("disabled")
    if c["authState"] not in ("not_required", "authorized"):
        problems.append("auth " + c["authState"])
    if c["missingSecrets"]:
        problems.append("missing secrets " + ",".join(c["missingSecrets"]))
    if s["status"] != "succeeded":
        problems.append("last sync " + str(s["status"]) + (": " + s["lastError"] if s.get("lastError") else ""))
    label = "%-16s %s" % (c["type"], c["name"])
    info = "live=%d quarantined=%d last_success=%s" % (docs["live"], docs["quarantined"], s.get("lastSuccessAt"))
    if problems:
        failures += 1
        print("  [FAIL] " + label + "  " + "; ".join(problems))
    else:
        print("  [PASS] " + label + "  " + info)
print()
print("RESULT: PASS (all connectors healthy)" if failures == 0 else "RESULT: FAIL (%d connector(s) need attention)" % failures)
sys.exit(1 if failures else 0)
'
