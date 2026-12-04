#!/usr/bin/env python3
"""Latency benchmark for a running Runtime backend.

Usage:
  python3 bench.py --url http://localhost:8081 --runs 5 --concurrency 4
"""
import argparse
import json
import statistics
import time
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor

PROGRAMS = {
    "python": ('n = int(input())\nprint("py", n * 2)', "#"),
    "javascript": ('const n = Number(require("fs").readFileSync(0, "utf8"));\nconsole.log("js", n * 2);', "//"),
    "c": ('#include <stdio.h>\nint main(){int n;scanf("%d",&n);printf("c %d\\n",n*2);return 0;}', "//"),
    "cpp": ('#include <iostream>\nint main(){int n;std::cin>>n;std::cout<<"cpp "<<n*2<<"\\n";}', "//"),
    "java": ('import java.util.*;\npublic class Main{public static void main(String[] a){'
             'Scanner s=new Scanner(System.in);System.out.println("java "+s.nextInt()*2);}}', "//"),
}
STDIN = "21"


class Client:
    def __init__(self, base):
        self.base = base.rstrip("/")
        self.token = self._call("POST", "/api/auth/guest")["token"]

    def _call(self, method, path, body=None):
        req = urllib.request.Request(
            self.base + path,
            method=method,
            data=json.dumps(body).encode() if body is not None else None,
            headers={"Content-Type": "application/json",
                     **({"Authorization": "Bearer " + self.token} if getattr(self, "token", None) else {})},
        )
        with urllib.request.urlopen(req, timeout=120) as resp:
            return json.loads(resp.read())

    def run(self, language, code):
        start = time.perf_counter()
        job = self._call("POST", "/api/execute", {"code": code, "language": language, "stdin": STDIN})["data"]
        while True:
            res = self._call("GET", "/api/result/" + job)
            if res["message"] not in ("QUEUED", "RUNNING"):
                break
            time.sleep(0.05)
        elapsed = time.perf_counter() - start
        payload = json.loads(res["data"]) if res.get("data") else {}
        data = payload.get("data") or {}
        ok = payload.get("success") and str(data.get("stdout", "")).strip().endswith("42")
        return elapsed, bool(ok)


def pct(values, p):
    if not values:
        return float("nan")
    values = sorted(values)
    k = max(0, min(len(values) - 1, round(p / 100 * (len(values) - 1))))
    return values[k]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://localhost:8081")
    ap.add_argument("--runs", type=int, default=5, help="uncached runs per language")
    ap.add_argument("--concurrency", type=int, default=4, help="simultaneous uncached Python runs (0 to skip)")
    ap.add_argument("--languages", default=",".join(PROGRAMS))
    args = ap.parse_args()

    client = Client(args.url)
    print(f"{'language':<11}{'uncached p50':>13}{'p95':>8}{'cached p50':>12}{'failures':>10}")
    for lang in args.languages.split(","):
        code, comment = PROGRAMS[lang]
        uncached, failures = [], 0
        for _ in range(args.runs):
            t, ok = client.run(lang, f"{code}\n{comment} {uuid.uuid4().hex}\n")
            uncached.append(t)
            failures += not ok
        fixed = f"{code}\n{comment} bench-cached\n"
        client.run(lang, fixed)
        cached = []
        for _ in range(3):
            t, ok = client.run(lang, fixed)
            cached.append(t)
            failures += not ok
        print(f"{lang:<11}{pct(uncached, 50):>12.2f}s{pct(uncached, 95):>7.2f}s"
              f"{pct(cached, 50) * 1000:>10.0f}ms{failures:>10}")

    if args.concurrency > 0:
        code, comment = PROGRAMS["python"]
        start = time.perf_counter()
        with ThreadPoolExecutor(args.concurrency) as pool:
            results = list(pool.map(lambda _: client.run("python", f"{code}\n{comment} {uuid.uuid4().hex}\n"),
                                    range(args.concurrency)))
        wall = time.perf_counter() - start
        times = [t for t, _ in results]
        bad = sum(not ok for _, ok in results)
        print(f"\n{args.concurrency} simultaneous Python runs: wall {wall:.2f}s, "
              f"fastest {min(times):.2f}s, slowest {max(times):.2f}s, failures {bad}")


if __name__ == "__main__":
    main()
