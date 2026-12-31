#!/usr/bin/env bash
# Start a throwaway Jenkins controller in Docker, run the cardflow pipeline against this repo's
# committed main branch, and print the result. Usage: scripts/jenkins-local.sh [deploy]
set -euo pipefail
cd "$(dirname "$0")/.."
DEPLOY=false; [[ "${1:-}" == "deploy" ]] && DEPLOY=true
PASS="$(openssl rand -hex 16)"
docker build -q -t cardflow-jenkins ci/jenkins >/dev/null
docker rm -f cardflow-jenkins >/dev/null 2>&1 || true
docker run -d --name cardflow-jenkins -p 8085:8080 \
  -e JENKINS_ADMIN_PASSWORD="$PASS" \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -v "$PWD":/repo:ro \
  cardflow-jenkins >/dev/null
# Join the kind network so the pipeline can reach the cluster API and NodePort by container name.
docker network connect kind cardflow-jenkins 2>/dev/null || true
docker exec cardflow-jenkins sh -c 'mkdir -p /root/.kube && kind get kubeconfig --internal --name cardflow > /root/.kube/config' || true
docker exec cardflow-jenkins sh -c 'cp /root/.kube/config /var/jenkins_home/kubeconfig' || true

J="http://localhost:8085"; AUTH="admin:$PASS"
echo "waiting for Jenkins..."
until curl -fsS -u "$AUTH" "$J/job/cardflow/api/json" >/dev/null 2>&1; do sleep 3; done
curl -fsS -u "$AUTH" -X POST "$J/job/cardflow/buildWithParameters?DEPLOY=$DEPLOY"
until curl -fsS -u "$AUTH" "$J/job/cardflow/1/api/json" 2>/dev/null | grep -q '"building":false'; do sleep 5; done
curl -fsS -u "$AUTH" "$J/job/cardflow/1/consoleText" > results/jenkins-console.txt
RESULT=$(curl -fsS -u "$AUTH" "$J/job/cardflow/1/api/json" | python3 -c 'import json,sys;print(json.load(sys.stdin)["result"])')
curl -fsS -u "$AUTH" "$J/job/cardflow/1/testReport/api/json" | python3 -c 'import json,sys;d=json.load(sys.stdin);print("tests passed:",d["passCount"],"failed:",d["failCount"],"skipped:",d["skipCount"])' || true
echo "pipeline result: $RESULT (console log in results/jenkins-console.txt)"
[[ "${KEEP:-}" == "1" ]] || docker rm -f cardflow-jenkins >/dev/null
[[ "$RESULT" == "SUCCESS" ]]
