# cardflow

A card transaction authorization API in **Kotlin / Spring Boot**, deployed to **Kubernetes** with **Terraform**
and built by a **Jenkins** pipeline (plus GitHub Actions). It approves or declines purchases against a card's
available credit, holds the money, and releases holds on reversal. Concurrent and retried requests are handled
safely, and an experiment measures how many client requests fail while the service is redeployed.

Everything runs locally: a three-node [kind](https://kind.sigs.k8s.io/) cluster stands in for a real one.
Nothing here is deployed to a cloud account.

## What it does

| Endpoint | Role | Purpose |
|---|---|---|
| `POST /api/authorizations` | merchant | Approve or decline a purchase; approved amounts are held against the card |
| `POST /api/cards`, `GET /api/cards/{id}` | issuer | Open a card with a credit limit; read its available balance |
| `POST /api/cards/{id}/freeze` / `unfreeze` | issuer | Block or unblock a card |
| `GET /api/cards/{id}/authorizations` | issuer | Authorization history, newest first |
| `GET /api/authorizations/{id}`, `POST …/{id}/reversal` | issuer | Look up an authorization; release its hold (idempotent) |
| `GET /api/version`, `/actuator/health/{liveness,readiness}` | public | Version and Kubernetes probes |

Decline reasons, in precedence order: `CARD_FROZEN`, `BLOCKED_MERCHANT_CATEGORY` (MCC 7995 by default),
`VELOCITY_LIMIT` (more than 5 approvals per card in 60 s), `INSUFFICIENT_CREDIT`.

**Correctness under concurrency.** Each authorization locks its card row (`SELECT … FOR UPDATE`) before reading
the balance, counting recent approvals and checking the idempotency key, so all decisions for one card are
serialized. A client that retries with the same `idempotencyKey` gets the original result (HTTP 200 instead of
201) and no second hold; reusing a key for a different request is a 409. Reversal takes the same locks in the
same order, so the two cannot deadlock.

**Authentication.** Callers send an API key in `X-Api-Key`. The merchant key can only submit authorizations;
the issuer key manages cards and reversals; every other path is denied. Keys are compared in constant time,
an unset key never matches, and Terraform generates both keys (and the database password) into Kubernetes
Secrets, so no credentials live in the repository.

## Results

### Tests

22 tests run with `./mvnw test`, against a real PostgreSQL 17 started by Testcontainers:

- 7 unit tests for the decision rules (boundaries and precedence);
- 12 API tests through MockMvc: approvals, declines, idempotent replay, key reuse, freeze, velocity limit,
  reversal, validation, 404s, probes, and the role checks (401 without a key, 403 for the wrong role);
- 3 concurrency tests: **300 simultaneous $10 purchases on a $1,000 card approve exactly 100** and leave the
  balance at $0.00; **50 simultaneous retries of one idempotency key create one authorization and one hold**;
  40 simultaneous reversals release the hold once.

### Redeploying without dropping requests

`scripts/rollout_experiment.py` sends a steady 100 authorizations per second to the Service (a new TCP
connection per request, no client retries), runs `kubectl rollout restart` on the 3-replica Deployment, waits
for the rollout to finish plus 5 s, and counts every request that did not get a 2xx. Each configuration is
applied with Terraform variables and run 3 times; raw numbers are in
[`results/rollout_experiment.json`](results/rollout_experiment.json).

| Configuration (3 rollouts each) | Requests | Failed | Failure rate |
|---|---:|---:|---:|
| Minimal: no probes, no preStop, immediate shutdown | 2,965 | 792 | 26.7% |
| + readiness/startup probes, `maxUnavailable: 0` | 6,339 | 167 | 2.6% |
| + 5 s preStop delay | 7,174 | 0 | 0% |
| + graceful shutdown (final configuration) | 7,387 | 0 | 0% |

(The minimal configuration sends fewer requests in total because its rollout finishes in about 2 s instead of
about 14 s.)

Without probes, Kubernetes sends traffic to pods whose JVM has not started yet and removes all old pods at once.
Readiness and startup probes with `maxUnavailable: 0` fix startup, but a terminating pod still receives new
connections for a moment after it gets SIGTERM, because endpoint removal reaches kube-proxy asynchronously.
A 5 s `preStop` delay keeps the old pod serving until it has left the endpoints, which removed the remaining
failures. Graceful shutdown made no further measurable difference in this test (requests take milliseconds);
it is kept so that slower in-flight requests finish instead of being cut off.

## Infrastructure

- **Terraform** (`infra/terraform`, Kubernetes provider): namespace, generated Secrets, PostgreSQL StatefulSet
  with a persistent volume, the API Deployment (probes, preStop hook, rolling-update strategy, topology spread
  across nodes, resource requests/limits), a NodePort Service and a PodDisruptionBudget. The rollout-safety
  settings are variables, which is how the experiment switches between configurations.
- **Docker**: multi-stage build, JRE-only runtime image running as a non-root user.
- **Jenkins** (`Jenkinsfile`): tests (with JUnit reporting) → image build → `terraform fmt`/`validate` →
  optional deploy, which loads the image into kind, applies a separate `cardflow-ci` stack with Terraform and
  checks the new version is serving. `scripts/jenkins-local.sh` starts a Jenkins controller in Docker
  (configured as code, bound to localhost, random admin password per run, build history and the CI stack's
  Terraform state kept in a Docker volume) and runs the pipeline on the committed `main` branch;
  [`results/jenkins-console.txt`](results/jenkins-console.txt) is the log of a passing run with deploy.
- **GitHub Actions** (`.github/workflows/ci.yml`): tests, Terraform checks, and an end-to-end job that creates
  a kind cluster, deploys with Terraform and runs `scripts/smoke.sh`.

## Run it

Requires Docker, kind, kubectl, Terraform and Java 21.

```bash
docker build -t cardflow-api:v1 api
kind create cluster --config infra/kind-config.yaml
kind load docker-image cardflow-api:v1 --name cardflow
terraform -chdir=infra/terraform init && terraform -chdir=infra/terraform apply
scripts/smoke.sh http://localhost:30080          # reads the API keys from the cluster Secret

(cd api && ./mvnw test)                           # tests (needs Docker for Testcontainers)
scripts/rollout_experiment.py --trials 3          # about 15 minutes
scripts/jenkins-local.sh deploy                   # Jenkins pipeline, including the kind deploy
```

Example calls (keys from `kubectl -n cardflow get secret cardflow-api-keys -o jsonpath='{.data.issuer}' | base64 -d`):

```bash
curl -X POST localhost:30080/api/cards -H "X-Api-Key: $ISSUER" -H 'content-type: application/json' \
  -d '{"holder":"Ada Lovelace","creditLimitCents":50000}'
curl -X POST localhost:30080/api/authorizations -H "X-Api-Key: $MERCHANT" -H 'content-type: application/json' \
  -d '{"cardId":"<id>","idempotencyKey":"order-1001","amountCents":1299,"merchant":"Corner Market","mcc":"5411"}'
```

## Limitations

- A local kind cluster on one machine, not a managed cloud cluster; the experiment measures Kubernetes rollout
  behavior, not production network conditions.
- One PostgreSQL replica with no backups or failover.
- Two static API keys stand in for real merchant and issuer identity (OAuth2/mTLS, per-merchant scoping).
- Authorizations only: no capture, settlement, disputes or fraud scoring.

## AI assistance disclosure

Built with help from Claude (Anthropic) via Claude Code; I reviewed, tested and verified the code and results.
Commits carry a `Co-Authored-By` trailer.

## License

MIT
