#!/usr/bin/env bash
# Smoke test against a running deployment: version, card creation, approve, idempotent replay, reversal.
set -euo pipefail
BASE="${1:-http://localhost:30080}"; WANT_VERSION="${2:-}"
j() { python3 -c "import json,sys;print(json.load(sys.stdin)$1)"; }
post() { curl -fsS -X POST "$BASE$1" -H 'content-type: application/json' -d "${2:-{\}}"; }

VERSION=$(curl -fsS "$BASE/api/version" | j '["version"]')
echo "version: $VERSION"
[[ -z "$WANT_VERSION" || "$VERSION" == "$WANT_VERSION" ]] || { echo "expected version $WANT_VERSION"; exit 1; }

CARD=$(post /api/cards '{"holder":"Smoke Test","creditLimitCents":5000}' | j '["id"]')
KEY="smoke-$(date +%s)-$RANDOM"
BODY="{\"cardId\":\"$CARD\",\"idempotencyKey\":\"$KEY\",\"amountCents\":1200,\"merchant\":\"Cafe\",\"mcc\":\"5814\"}"
A1=$(post /api/authorizations "$BODY")
[[ $(echo "$A1" | j '["status"]') == APPROVED ]]
A2=$(post /api/authorizations "$BODY")
[[ $(echo "$A1" | j '["id"]') == $(echo "$A2" | j '["id"]') ]]
[[ $(curl -fsS "$BASE/api/cards/$CARD" | j '["availableCents"]') == 3800 ]]
post "/api/authorizations/$(echo "$A1" | j '["id"]')/reversal" >/dev/null
[[ $(curl -fsS "$BASE/api/cards/$CARD" | j '["availableCents"]') == 5000 ]]
echo "smoke test passed"
