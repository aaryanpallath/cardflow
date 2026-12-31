#!/usr/bin/env bash
# Smoke test against a running deployment: version, card creation, approve, idempotent replay, reversal.
set -euo pipefail
# API keys come from the environment, or from the cluster Secret that Terraform generated.
BASE="${1:-http://localhost:30080}"; WANT_VERSION="${2:-}"; NS="${NAMESPACE:-cardflow}"
key() { kubectl -n "$NS" get secret cardflow-api-keys -o "jsonpath={.data.$1}" | base64 -d; }
ISSUER_API_KEY="${ISSUER_API_KEY:-$(key issuer)}"; MERCHANT_API_KEY="${MERCHANT_API_KEY:-$(key merchant)}"
j() { python3 -c "import json,sys;print(json.load(sys.stdin)$1)"; }
post() { curl -fsS -X POST "$BASE$1" -H 'content-type: application/json' -H "X-Api-Key: $3" -d "$2"; }
get() { curl -fsS "$BASE$1" -H "X-Api-Key: $ISSUER_API_KEY"; }

VERSION=$(curl -fsS "$BASE/api/version" | j '["version"]')
echo "version: $VERSION"
[[ -z "$WANT_VERSION" || "$VERSION" == "$WANT_VERSION" ]] || { echo "expected version $WANT_VERSION"; exit 1; }

[[ $(curl -s -o /dev/null -w '%{http_code}' -X POST "$BASE/api/cards" -H 'content-type: application/json' -d '{}') == 401 ]]
CARD=$(post /api/cards '{"holder":"Smoke Test","creditLimitCents":5000}' "$ISSUER_API_KEY" | j '["id"]')
KEY="smoke-$(date +%s)-$RANDOM"
BODY="{\"cardId\":\"$CARD\",\"idempotencyKey\":\"$KEY\",\"amountCents\":1200,\"merchant\":\"Cafe\",\"mcc\":\"5814\"}"
A1=$(post /api/authorizations "$BODY" "$MERCHANT_API_KEY")
[[ $(echo "$A1" | j '["status"]') == APPROVED ]]
A2=$(post /api/authorizations "$BODY" "$MERCHANT_API_KEY")
[[ $(echo "$A1" | j '["id"]') == $(echo "$A2" | j '["id"]') ]]
[[ $(get "/api/cards/$CARD" | j '["availableCents"]') == 3800 ]]
post "/api/authorizations/$(echo "$A1" | j '["id"]')/reversal" '{}' "$ISSUER_API_KEY" >/dev/null
[[ $(get "/api/cards/$CARD" | j '["availableCents"]') == 5000 ]]
echo "smoke test passed"
