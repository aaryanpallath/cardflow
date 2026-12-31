#!/usr/bin/env python3
"""Measure failed client requests during a rolling restart under steady load.

For each Deployment configuration, the script applies it with Terraform, then for each trial:
starts a constant-rate load of POST /api/authorizations (a new TCP connection per request, no
client retries), triggers `kubectl rollout restart`, waits for the rollout to finish, keeps the
load running 5 more seconds and counts every request that did not get a 2xx response.

Standard library only. Usage:
    scripts/rollout_experiment.py --trials 3 --rate 100
"""
from __future__ import annotations

import argparse
import base64
import json
import random
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TF_DIR = ROOT / "infra" / "terraform"

CONFIGS = [
    ("minimal (no probes, no preStop, immediate shutdown)",
     dict(readiness_probe="false", prestop_delay_seconds="0", graceful_shutdown="false")),
    ("+ readiness/startup probes, maxUnavailable=0",
     dict(readiness_probe="true", prestop_delay_seconds="0", graceful_shutdown="false")),
    ("+ 5 s preStop delay",
     dict(readiness_probe="true", prestop_delay_seconds="5", graceful_shutdown="false")),
    ("+ graceful shutdown (final config)",
     dict(readiness_probe="true", prestop_delay_seconds="5", graceful_shutdown="true")),
]


KEYS: dict[str, str] = {}


def load_keys() -> None:
    """Read the API keys Terraform generated from the cluster Secret."""
    for role in ("issuer", "merchant"):
        out = subprocess.run(["kubectl", "--context", "kind-cardflow", "-n", "cardflow", "get", "secret",
                              "cardflow-api-keys", "-o", f"jsonpath={{.data.{role}}}"],
                             check=True, capture_output=True, text=True).stdout
        KEYS[role] = base64.b64decode(out).decode()


def http(method: str, url: str, body: dict | None = None, timeout: float = 5.0,
         role: str | None = None) -> tuple[int, bytes]:
    data = json.dumps(body).encode() if body is not None else None
    headers = {"Content-Type": "application/json", "Connection": "close"}
    if role:
        headers["X-Api-Key"] = KEYS[role]
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()


def kubectl(*args: str) -> None:
    subprocess.run(["kubectl", "--context", "kind-cardflow", "-n", "cardflow", *args],
                   check=True, capture_output=True, text=True)


def apply_config(flags: dict[str, str]) -> None:
    cmd = ["terraform", "apply", "-auto-approve", "-input=false"]
    cmd += [f"-var={k}={v}" for k, v in flags.items()]
    subprocess.run(cmd, cwd=TF_DIR, check=True, capture_output=True, text=True)


def wait_healthy(base: str, seconds: float = 120) -> None:
    deadline = time.time() + seconds
    ok = 0
    while time.time() < deadline:
        try:
            if http("GET", f"{base}/api/version", timeout=2)[0] == 200:
                ok += 1
                if ok >= 20:
                    return
                continue
        except OSError:
            pass
        ok = 0
        time.sleep(0.5)
    raise RuntimeError("API did not become healthy")


def create_cards(base: str, n: int) -> list[str]:
    ids = []
    for i in range(n):
        status, body = http("POST", f"{base}/api/cards", {"holder": f"load-{i}", "creditLimitCents": 100_000_000},
                            role="issuer")
        if status != 201:
            raise RuntimeError(f"card create failed: {status} {body[:200]!r}")
        ids.append(json.loads(body)["id"])
    return ids


def run_trial(base: str, cards: list[str], rate: float, workers: int) -> dict:
    outcomes: Counter[str] = Counter()
    latencies: list[float] = []
    lock = threading.Lock()
    stop = threading.Event()
    interval = workers / rate  # each worker sends one request per interval -> `rate` req/s overall

    def worker(offset: float) -> None:
        next_at = time.monotonic() + offset
        while not stop.is_set():
            now = time.monotonic()
            if now < next_at:
                time.sleep(next_at - now)
            next_at += interval
            body = {"cardId": random.choice(cards), "idempotencyKey": str(uuid.uuid4()),
                    "amountCents": random.randint(100, 5000), "merchant": "Load Test", "mcc": "5411"}
            t0 = time.monotonic()
            try:
                status, _ = http("POST", f"{base}/api/authorizations", body, role="merchant")
                key = "ok" if 200 <= status < 300 else f"http_{status}"
            except (urllib.error.URLError, ConnectionError, TimeoutError, OSError) as e:
                reason = getattr(e, "reason", e)
                key = f"error_{type(reason).__name__}"
            elapsed = time.monotonic() - t0
            with lock:
                outcomes[key] += 1
                if key == "ok":
                    latencies.append(elapsed)

    threads = [threading.Thread(target=worker, args=(i * interval / workers,), daemon=True) for i in range(workers)]
    for t in threads:
        t.start()
    time.sleep(5)  # steady state before the rollout
    t_roll = time.monotonic()
    kubectl("rollout", "restart", "deployment/cardflow-api")
    kubectl("rollout", "status", "deployment/cardflow-api", "--timeout=300s")
    rollout_s = time.monotonic() - t_roll
    time.sleep(5)  # catch failures from pods that are still terminating
    stop.set()
    for t in threads:
        t.join(timeout=10)

    total = sum(outcomes.values())
    failed = total - outcomes["ok"]
    latencies.sort()
    p99 = latencies[int(0.99 * (len(latencies) - 1))] if latencies else None
    return {"total": total, "failed": failed, "failure_pct": round(100 * failed / total, 3) if total else None,
            "rollout_seconds": round(rollout_s, 1), "p99_ms": round(p99 * 1000, 1) if p99 else None,
            "outcomes": dict(outcomes)}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://localhost:30080")
    ap.add_argument("--trials", type=int, default=3)
    ap.add_argument("--rate", type=float, default=100.0)
    ap.add_argument("--workers", type=int, default=32)
    ap.add_argument("--out", default=str(ROOT / "results" / "rollout_experiment.json"))
    args = ap.parse_args()
    random.seed(7)

    results = []
    for name, flags in CONFIGS:
        print(f"== {name}", flush=True)
        apply_config(flags)
        load_keys()
        wait_healthy(args.base)
        cards = create_cards(args.base, 200)
        for trial in range(1, args.trials + 1):
            wait_healthy(args.base)
            r = run_trial(args.base, cards, args.rate, args.workers)
            r.update(config=name, flags=flags, trial=trial)
            results.append(r)
            print(f"   trial {trial}: {r['failed']}/{r['total']} failed ({r['failure_pct']}%), "
                  f"rollout {r['rollout_seconds']} s, p99 {r['p99_ms']} ms, {r['outcomes']}", flush=True)

    apply_config(CONFIGS[-1][1])  # leave the cluster on the final config
    Path(args.out).write_text(json.dumps({"rate_per_s": args.rate, "workers": args.workers,
                                          "trials": args.trials, "results": results}, indent=2) + "\n")

    print("\n| Configuration | Requests | Failed | Failure rate |\n|---|---:|---:|---:|")
    for name, _ in CONFIGS:
        rs = [r for r in results if r["config"] == name]
        tot = sum(r["total"] for r in rs)
        fail = sum(r["failed"] for r in rs)
        print(f"| {name} | {tot:,} | {fail:,} | {100 * fail / tot:.2f}% |")
    return 0


if __name__ == "__main__":
    sys.exit(main())
