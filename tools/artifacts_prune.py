#!/usr/bin/env python3
"""清掉除正式版构建之外的全部 Actions 产物与构建记录，最后删除自身工作流。

由 cleanup2.yml 调用，环境变量：GH_TOKEN / REPO / KEEP_RUN / SELF_RUN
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
        "User-Agent": "prune2",
    }
    if data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(API + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            body = r.read().decode() or "{}"
            return r.status, json.loads(body) if body.strip().startswith(("{", "[")) else body
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()[:200]


def prune_artifacts():
    print("=== 1) 构建产物 ===")
    deleted = kept = 0
    for _ in range(30):
        st, data = call("GET", "/actions/artifacts?per_page=100")
        if st != 200 or not isinstance(data, dict):
            print(f"  读取失败 -> {st} {data}")
            break
        arts = data.get("artifacts") or []
        if not arts:
            break
        progressed = False
        for a in arts:
            rid = str((a.get("workflow_run") or {}).get("id") or "")
            if rid and rid == KEEP_RUN:
                print(f"  保留 {a['name']} (id={a['id']} run={rid})")
                kept += 1
                continue
            st2, _ = call("DELETE", f"/actions/artifacts/{a['id']}")
            print(f"  删除 {a['name']} (id={a['id']} run={rid or '无主'}) -> {st2}")
            if st2 == 204:
                deleted += 1
                progressed = True
        if not progressed:
            break
    print(f"  产物：删除 {deleted}，保留 {kept}")


def prune_runs():
    print("\n=== 2) 构建记录 ===")
    deleted = kept = 0
    for _ in range(30):
        st, data = call("GET", "/actions/runs?per_page=100")
        if st != 200 or not isinstance(data, dict):
            print(f"  读取失败 -> {st} {data}")
            break
        runs = data.get("workflow_runs") or []
        if not runs:
            break
        progressed = False
        for r in runs:
            rid = str(r["id"])
            if rid in (KEEP_RUN, SELF_RUN):
                print(f"  保留 run {rid} ({r['name']} {r['head_sha'][:7]})")
                kept += 1
                continue
            st2, _ = call("DELETE", f"/actions/runs/{rid}")
            print(f"  删除 run {rid} ({r['name']} {r['head_sha'][:7]}) -> {st2}")
            if st2 == 204:
                deleted += 1
                progressed = True
        if not progressed:
            break
    print(f"  记录：删除 {deleted}，保留 {kept}")


def self_destruct():
    print("\n=== 3) 删除本次清理工作流 ===")
    # 必须先删 workflow 文件，否则删掉 workflow 后 GitHub 会立刻按文件重新注册。
    for path, msg in (
        (".github/workflows/cleanup2.yml", "chore: 移除二次清理工作流"),
        ("tools/artifacts_prune.py", "chore: 移除二次清理脚本"),
    ):
        st, info = call("GET", f"/contents/{path}?ref=main")
        if st != 200 or not isinstance(info, dict):
            print(f"  文件 {path} 不存在 -> {st}")
            continue
        st2, body = call("DELETE", f"/contents/{path}", {
            "message": msg, "sha": info["sha"], "branch": "main",
        })
        print(f"  删除文件 {path} -> {st2} {body if st2 not in (200,) else ''}")

    st, data = call("GET", "/actions/workflows?per_page=100")
    wfs = data.get("workflows", []) if isinstance(data, dict) else []
    for w in wfs:
        if w.get("path", "").endswith("cleanup2.yml"):
            st2, _ = call("DELETE", f"/actions/workflows/{w['id']}")
            print(f"  删除 workflow {w['name']} (id={w['id']}) -> {st2}")


def main():
    prune_artifacts()
    prune_runs()
    self_destruct()
    print("\n=== 4) 收尾统计 ===")
    st, d = call("GET", "/releases?per_page=100")
    print("  releases:", [r["tag_name"] for r in d] if isinstance(d, list) else st)
    st, d = call("GET", "/actions/artifacts?per_page=1")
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
