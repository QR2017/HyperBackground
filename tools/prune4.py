#!/usr/bin/env python3
"""最终收尾：删除历史清理工作流/脚本文件与其 run 记录，最后删除自身。

环境变量：GH_TOKEN / REPO / KEEP_RUN / SELF_RUN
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


def call(method, path, payload=None):
    data = json.dumps(payload).encode() if payload is not None else None
    headers = {
        "Authorization": f"Bearer {TOKEN}",
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "prune4",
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
        return
    st2, body = call("DELETE", f"/contents/{path}", {
        "message": msg, "sha": info["sha"], "branch": "main",
    })
    print(f"  删除文件 {path} -> {st2} {body if st2 != 200 else ''}")


def main():
    print(f"KEEP_RUN={KEEP_RUN} SELF_RUN={SELF_RUN}")

    # 1) 先删历史清理工作流的文件，避免删 workflow 后被自动重注册
    print("\n=== 1) 删除历史清理文件 ===")
    delete_file(".github/workflows/cleanup3.yml", "chore: 移除清理工作流")
    delete_file("tools/prune3.py", "chore: 移除清理脚本")
    delete_file(".github/workflows/cleanup.yml", "chore: 移除清理工作流")
    delete_file("tools/prune_github.py", "chore: 移除清理脚本")
    delete_file(".github/workflows/cleanup2.yml", "chore: 移除清理工作流")
    delete_file("tools/artifacts_prune.py", "chore: 移除清理脚本")

    # 2) 删除历史清理 run
    print("\n=== 2) 删除历史清理 run ===")
    st, data = call("GET", "/actions/runs?per_page=100")
    runs = (data.get("workflow_runs") or []) if isinstance(data, dict) else []
    for r in runs:
        rid = str(r["id"])
        if rid in (KEEP_RUN, SELF_RUN):
            print(f"  保留 run {rid} ({r['name']})")
            continue
        st2, body = call("DELETE", f"/actions/runs/{rid}")
        print(f"  删除 run {rid} ({r['name']}) -> {st2} {body if st2 != 204 else ''}")

    # 3) 删除历史清理 workflow（此时文件已删，不会重注册）
    print("\n=== 3) 删除历史清理 workflow ===")
    st, data = call("GET", "/actions/workflows?per_page=100")
    wfs = (data.get("workflows") or []) if isinstance(data, dict) else []
    for w in wfs:
        p = w.get("path", "")
        if p.endswith("build.yml"):
            print(f"  保留 {w['name']}")
            continue
        st2, _ = call("DELETE", f"/actions/workflows/{w['id']}")
        print(f"  删除 workflow {w['name']} ({p}) -> {st2}")

    # 4) 删除自身文件，然后删除自身 workflow（连带清空本次 run 记录）
    print("\n=== 4) 自毁 ===")
    delete_file(".github/workflows/cleanup4.yml", "chore: 移除清理工作流")
    delete_file("tools/prune4.py", "chore: 移除清理脚本")

    st, data = call("GET", "/actions/workflows?per_page=100")
    wfs = (data.get("workflows") or []) if isinstance(data, dict) else []
    for w in wfs:
        if (w.get("path") or "").endswith("build.yml"):
            continue
        st2, body = call("DELETE", f"/actions/workflows/{w['id']}")
        print(f"  删除自身 workflow {w['name']} -> {st2} {body if st2 not in (204,) else ''}")

    # 5) 复核
    print("\n=== 5) 复核 ===")
    st, d = call("GET", "/releases?per_page=100")
    print("  releases:", [r["tag_name"] for r in d] if isinstance(d, list) else st)
    st, d = call("GET", "/actions/artifacts?per_page=100")
    print("  artifacts:", d.get("total_count") if isinstance(d, dict) else st)
    st, d = call("GET", "/actions/runs?per_page=100")
    if isinstance(d, dict):
        print("  runs:", d.get("total_count"), [(r["id"], r["name"]) for r in d.get("workflow_runs", [])])
    st, d = call("GET", "/actions/workflows?per_page=100")
    if isinstance(d, dict):
        print("  workflows:", [(w["name"], w["path"]) for w in d.get("workflows", [])])
    return 0


if __name__ == "__main__":
    sys.exit(main())
