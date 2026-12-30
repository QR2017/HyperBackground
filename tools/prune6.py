#!/usr/bin/env python3
"""收尾：清掉除正式版构建外的全部 run，然后删除自身工作流（连带自身 run）。

环境变量：GH_TOKEN / REPO / KEEP_RUN / SELF_RUN
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request

TOKEN = os.environ["GH_TOKEN"]
REPO = os.environ["REPO"]
KEEP_RUN = os.environ.get("KEEP_RUN", "")
SELF_RUN = os.environ.get("SELF_RUN", "")
API = f"https://api.github.com/repos/{REPO}"


def call(method, path, payload=None):
    data = json.dumps(payload).encode() if payload is not None else None
    headers = {
        "Authorization": f"Bearer {TOKEN}",
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "prune6",
    }
    if data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(API + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            body = r.read().decode() or "{}"
            return r.status, json.loads(body) if body.strip().startswith(("{", "[")) else body
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()[:300]


def delete_file(path, msg):
    st, info = call("GET", f"/contents/{path}?ref=main")
    if st != 200 or not isinstance(info, dict):
        print(f"  文件 {path} 不存在 -> {st}")
        return False
    st2, body = call("DELETE", f"/contents/{path}", {
        "message": msg, "sha": info["sha"], "branch": "main",
    })
    print(f"  删除文件 {path} -> {st2} {body if st2 != 200 else ''}")
    return st2 == 200


def main():
    print(f"KEEP_RUN={KEEP_RUN} SELF_RUN={SELF_RUN}")

    print("\n=== 1) 删除非正式版 run（含孤儿）===")
    for _ in range(10):
        st, data = call("GET", "/actions/runs?per_page=100")
        runs = (data.get("workflow_runs") or []) if isinstance(data, dict) else []
        pending = [r for r in runs if str(r["id"]) not in (KEEP_RUN, SELF_RUN)]
        if not pending:
            break
        for r in pending:
            st2, body = call("DELETE", f"/actions/runs/{r['id']}")
            print(f"  删除 run {r['id']} ({r['name']} {r['head_sha'][:7]}) -> {st2} "
                  f"{body if st2 != 204 else ''}")
        time.sleep(3)

    print("\n=== 2) 删除自身文件 ===")
    delete_file(".github/workflows/cleanup6.yml", "chore: 移除收尾工作流")
    delete_file("tools/prune6.py", "chore: 移除收尾脚本")

    print("\n=== 3) 删除自身工作流（期望连带自身 run）===")
    st, data = call("GET", "/actions/workflows?per_page=100")
    wfs = (data.get("workflows") or []) if isinstance(data, dict) else []
    for w in wfs:
        p = w.get("path") or ""
        if p.endswith("build.yml"):
            print(f"  保留 {w['name']}")
            continue
        st2, body = call("DELETE", f"/actions/workflows/{w['id']}")
        print(f"  删除 workflow {w['name']} ({p}) -> {st2} {body if st2 != 204 else ''}")

    print("\n=== 4) 复核 ===")
    st, d = call("GET", "/releases?per_page=100")
    print("  releases:", [r["tag_name"] for r in d] if isinstance(d, list) else st)
    st, d = call("GET", "/actions/artifacts?per_page=100")
    print("  artifacts:", d.get("total_count") if isinstance(d, dict) else st)
    st, d = call("GET", "/actions/runs?per_page=100")
    if isinstance(d, dict):
        print("  runs:", d.get("total_count"),
              [(r["id"], r["name"]) for r in d.get("workflow_runs", [])])
    st, d = call("GET", "/actions/workflows?per_page=100")
    if isinstance(d, dict):
        print("  workflows:", [(w["name"], w["path"]) for w in d.get("workflows", [])])
    return 0


if __name__ == "__main__":
    sys.exit(main())
