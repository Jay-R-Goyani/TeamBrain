#!/usr/bin/env python3
"""Load and latency test against a running TeamBrain (local dev stack by default).

Signs in N demo users (password grant through the local-only teambrain-dev client), then runs each
scenario with a fixed number of requests at a fixed concurrency, spreading requests over the users
so per-user rate limits aren't what's measured. Prints a Markdown table: requests, concurrency,
errors, 429s, throughput and latency percentiles.

    python3 evals/load/load_test.py --password "$TEAMBRAIN_DEMO_PASSWORD" [--answers]

Standard library only. Never point it at production: it uses the development password client.
"""

import argparse
import json
import random
import statistics
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

QUERIES = ["leave policy", "parental leave", "travel allowance", "expense claims", "Kafka consumer lag",
           "reporting pipeline delay", "checkout outage", "Redis cache", "Project Atlas design", "onboarding checklist",
           "laptop policy", "Keycloak", "Airflow DAG", "payroll calendar", "incident runbook", "Spring Boot service",
           "customer data platform", "notification service", "PostgreSQL connection pool", "security review"]
TOPICS = ["Kafka", "Redis", "Airflow", "Keycloak", "Kubernetes", "Elasticsearch", "PostgreSQL", "Spring Boot"]


def token(auth, client, user, password):
    data = urllib.parse.urlencode({"grant_type": "password", "client_id": client, "username": user,
                                   "password": password}).encode()
    with urllib.request.urlopen(f"{auth}/protocol/openid-connect/token", data, timeout=20) as r:
        return json.load(r)["access_token"]


def users(api, tokens_needed, auth, client, password):
    # the demo company's people, from the generated dataset
    with open("kayzen/generated/kayzen-technology/users.json") as f:
        emails = [u["email"] for u in json.load(f)]
    random.Random(7).shuffle(emails)
    out = []
    for e in emails:
        try:
            out.append(token(auth, client, e, password))
        except urllib.error.HTTPError:
            continue
        if len(out) == tokens_needed:
            break
    return out


def call(method, url, tok, body=None, stream=False):
    req = urllib.request.Request(url, method=method, headers={"Authorization": f"Bearer {tok}",
                                                              "Content-Type": "application/json"},
                                 data=json.dumps(body).encode() if body is not None else None)
    start = time.perf_counter()
    first = None
    try:
        with urllib.request.urlopen(req, timeout=300) as r:
            if stream:
                # time to the first server-sent event, then read to the end
                r.readline()
                first = time.perf_counter() - start
            r.read()
            return r.status, time.perf_counter() - start, first
    except urllib.error.HTTPError as e:
        e.read()
        return e.code, time.perf_counter() - start, first
    except Exception:
        return 0, time.perf_counter() - start, first


def pct(values, p):
    if not values:
        return float("nan")
    s = sorted(values)
    k = max(0, min(len(s) - 1, int(round(p / 100 * (len(s) - 1)))))
    return s[k]


def run(name, n, concurrency, make, toks, stream=False):
    lock = threading.Lock()
    results = []
    counter = iter(range(n))

    def worker():
        while True:
            with lock:
                i = next(counter, None)
            if i is None:
                return
            method, url, body = make(i)
            results.append(call(method, url, toks[i % len(toks)], body, stream))

    started = time.perf_counter()
    with ThreadPoolExecutor(concurrency) as pool:
        for _ in range(concurrency):
            pool.submit(worker)
    wall = time.perf_counter() - started
    ok = [r for r in results if 200 <= r[0] < 300]
    lat = [r[1] * 1000 for r in ok]
    firsts = [r[2] * 1000 for r in ok if r[2] is not None]
    limited = sum(1 for r in results if r[0] == 429)
    errors = sum(1 for r in results if not (200 <= r[0] < 300) and r[0] != 429)
    row = {"scenario": name, "requests": n, "concurrency": concurrency, "errors": errors, "rate_limited": limited,
           "rps": round(len(ok) / wall, 1), "p50": round(pct(lat, 50)), "p95": round(pct(lat, 95)),
           "p99": round(pct(lat, 99)), "max": round(max(lat)) if lat else None,
           "first_event_p50": round(pct(firsts, 50)) if firsts else None,
           "first_event_p95": round(pct(firsts, 95)) if firsts else None}
    print(json.dumps(row), flush=True)
    return row


def plain_scenarios(api, toks):
    q = lambda i: urllib.parse.quote(QUERIES[i % len(QUERIES)])
    t = lambda i: urllib.parse.quote(TOPICS[i % len(TOPICS)])
    # every query new: no query-embedding cache hits
    uq = lambda i: urllib.parse.quote(f"{QUERIES[i % len(QUERIES)]} {TOPICS[(i // len(QUERIES)) % len(TOPICS)]} {i}")
    search = lambda f: (lambda i: ("GET", f"{api}/api/v1/search?q={f(i)}&size=10", None))
    run("warm-up", 60, 4, search(q), toks)
    return [
        run("me (auth + identity)", 400, 1, lambda i: ("GET", f"{api}/api/v1/me", None), toks),
        run("me (auth + identity)", 2000, 25, lambda i: ("GET", f"{api}/api/v1/me", None), toks),
        run("search", 200, 1, search(q), toks),
        run("search", 1000, 10, search(q), toks),
        run("search", 1500, 25, search(q), toks),
        run("search, unique queries", 1000, 10, search(uq), toks),
        run("search, unique queries", 1500, 25, search(uq), toks),
        run("search suggest", 500, 10, lambda i: ("GET", f"{api}/api/v1/search/suggest?q={q(i)[:4]}", None), toks),
        run("graph entity search", 500, 10, lambda i: ("GET", f"{api}/api/v1/graph/entities?q={t(i)}", None), toks),
        run("expert finder", 300, 10, lambda i: ("GET", f"{api}/api/v1/experts?q=Who%20knows%20{t(i)}%3F", None), toks),
        run("conversation list", 500, 10, lambda i: ("GET", f"{api}/api/v1/conversations", None), toks),
    ]


def answer_scenarios(api, toks):
    ask = lambda i: ("POST", f"{api}/api/v1/answers/stream",
                     {"question": f"What do our documents say about {QUERIES[i % len(QUERIES)]}?"})
    agent = lambda i: ("POST", f"{api}/api/v1/agent/tasks/stream",
                       {"request": "Investigate why the reporting pipeline is delayed and identify the people who can help."})
    return [
        run("answer (streamed, LLM)", 6, 1, ask, toks, stream=True),
        run("answer (streamed, LLM)", 12, 4, ask, toks, stream=True),
        run("agent investigation (LLM)", 3, 1, agent, toks, stream=True),
    ]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--api", default="http://127.0.0.1:8080")
    ap.add_argument("--auth", default="http://localhost:18080/realms/teambrain")
    ap.add_argument("--client", default="teambrain-dev")
    ap.add_argument("--password", required=True)
    ap.add_argument("--users", type=int, default=30)
    ap.add_argument("--answers", action="store_true", help="also measure answers and agent runs (uses the LLM)")
    ap.add_argument("--only-answers", action="store_true", help="only the LLM scenarios")
    a = ap.parse_args()
    toks = users(a.api, a.users, a.auth, a.client, a.password)
    print(f"signed in {len(toks)} users", flush=True)
    rows = []
    if not a.only_answers:
        rows += plain_scenarios(a.api, toks)
    if a.answers or a.only_answers:
        rows += answer_scenarios(a.api, toks)
    print()
    print("| Scenario | Requests | Concurrency | Errors | 429 | req/s | p50 ms | p95 ms | p99 ms | max ms | first event p50/p95 ms |")
    print("|-|-|-|-|-|-|-|-|-|-|-|")
    for r in rows:
        fe = f"{r['first_event_p50']}/{r['first_event_p95']}" if r["first_event_p50"] is not None else "-"
        print(f"| {r['scenario']} | {r['requests']} | {r['concurrency']} | {r['errors']} | {r['rate_limited']} | {r['rps']} | "
              f"{r['p50']} | {r['p95']} | {r['p99']} | {r['max']} | {fe} |")


if __name__ == "__main__":
    main()
