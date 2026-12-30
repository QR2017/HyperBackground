#!/usr/bin/env python3
"""只删构建产物与残留 run，不删除自身，便于事后读日志。

环境变量：GH_TOKEN / REPO / KEEP_RUN
"""
import json
import os
import sys
import urllib.error
import urllib.request

TOKEN = os.environ["GH_TOKEN"]
REPO = os.environ["REPO"]
KEEP_RUN = os.environ.get("KEEP_RUN", "")
SELF_RUN = os.environ.get("SELF_RUN", "")
API = f"https://api.github.com/repos/{REPO}"


def call(method, path):
    headers = {
        "Authorization": f"Bearer {TOKEN}",
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "prune3",
    }
    req = urllib.request.Request(API + path, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            body = r.read().decode() or "{}"
            return r.status, json.loads(body) if body.strip().startswith(("{", "[")) else body
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()[:300]


def main():
    print(f"KEEP_RUN={KEEP_RUN} SELF_RUN={SELF_RUN}")

    print("\n=== 构建产物 ===")
    st, data = call("GET", "/actions/artifacts?per_page=100")
    print("list status:", st)
    arts = (data.get("artifacts") or []) if isinstance(data, dict) else []
    print("count:", len(arts))
    for a in arts:
        rid = str((a.get("workflow_run") or {}).get("id") or "")
        keep = bool(rid) and rid == KEEP_RUN
        line = f"{a['id']} {a['name']} run={rid or '无主'} expired={a.get('expired')}"
        if keep:
            print("  保留", line)
            continue
        st2, body = call("DELETE", f"/actions/artifacts/{a['id']}")
        print(f"  删除 {line} -> {st2} {body if st2 not in (204,) else ''}")

    print("\n=== 残留 run ===")
    st, data = call("GET", "/actions/runs?per_page=100")
    runs = (data.get("workflow_runs") or []) if isinstance(data, dict) else []
    print("status:", st, "count:", len(runs))
    for r in runs:
        rid = str(r["id"])
        if rid in (KEEP_RUN, SELF_RUN):
            print(f"  保留 run {rid} ({r['name']})")
            continue
        st2, body = call("DELETE", f"/actions/runs/{rid}")
        print(f"  删除 run {rid} ({r['name']} {r['head_sha'][:7]}) -> {st2} "
              f"{body if st2 not in (204,) else ''}")

    print("\n=== 复核 ===")
    st, d = call("GET", "/actions/artifacts?per_page=100")
    print("artifacts:", d.get("total_count") if isinstance(d, dict) else st)
    if isinstance(d, dict):
        for a in d.get("artifacts") or []:
            print("  ", a["name"])
    st, d = call("GET", "/actions/runs?per_page=100")
    print("runs:", d.get("total_count") if isinstance(d, dict) else st)
    if isinstance(d, dict):
        for r in d.get("workflow_runs") or []:
            print("  ", r["id"], r["name"])
    return 0


if __name__ == "__main__":
    sys.exit(main())
