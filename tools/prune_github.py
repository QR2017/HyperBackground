#!/usr/bin/env python3
"""一次性清理 GitHub Release 与 Actions 构建记录，只保留指定的正式版。

用法（由 cleanup.yml 调用）：
    GH_TOKEN=xxx REPO=owner/name KEEP_TAG=v1.4.8 KEEP_RUN=123 python3 tools/prune_github.py
"""
import json
import os
import sys
import urllib.error
import urllib.request

TOKEN = os.environ["GH_TOKEN"]
REPO = os.environ["REPO"]
KEEP_TAG = os.environ.get("KEEP_TAG", "")
KEEP_RUN = os.environ.get("KEEP_RUN", "")
SELF_RUN = os.environ.get("SELF_RUN", "")
API = f"https://api.github.com/repos/{REPO}"


def call(method, path, payload=None):
    data = json.dumps(payload).encode() if payload is not None else None
    headers = {
        "Authorization": f"Bearer {TOKEN}",
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "prune-script",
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


def main():
    # ---------- 1) Releases ----------
    print("=== 1) Releases ===")
    page = 1
    deleted_rel = kept_rel = 0
    while page <= 20:
        st, items = call("GET", f"/releases?per_page=100&page={page}")
        if st != 200 or not isinstance(items, list) or not items:
            break
        for r in items:
            tag, rid = r["tag_name"], r["id"]
            if tag == KEEP_TAG:
                print(f"保留 release {tag} (id={rid})")
                kept_rel += 1
                continue
            st2, _ = call("DELETE", f"/releases/{rid}")
            print(f"删除 release {tag} (id={rid}) -> {st2}")
            if st2 == 204:
                deleted_rel += 1
                st3, _ = call("DELETE", f"/git/refs/tags/{tag}")
                print(f"  删除 tag {tag} -> {st3}")
        page += 1

    # ---------- 2) Workflow runs ----------
    print("\n=== 2) Workflow runs ===")
    page = 1
    deleted_run = kept_run = 0
    while page <= 20:
        st, data = call("GET", f"/actions/runs?per_page=100&page={page}")
        if st != 200 or not isinstance(data, dict):
            break
        runs = data.get("workflow_runs") or []
        if not runs:
            break
        for r in runs:
            rid = str(r["id"])
            if rid in (KEEP_RUN, SELF_RUN):
                print(f"保留 run {rid} ({r['name']} {r['head_sha'][:7]})")
                kept_run += 1
                continue
            st2, _ = call("DELETE", f"/actions/runs/{rid}")
            print(f"删除 run {rid} ({r['name']} {r['head_sha'][:7]}) -> {st2}")
            if st2 == 204:
                deleted_run += 1
        page += 1

    # ---------- 3) 统计 ----------
    print("\n=== 3) 剩余 ===")
    st, rels = call("GET", "/releases?per_page=100")
    tags = [x["tag_name"] for x in rels] if isinstance(rels, list) else rels
    print(f"releases: {len(tags) if isinstance(tags, list) else '?'} {tags}")
    st, data = call("GET", "/actions/runs?per_page=1")
    print(f"runs 总数: {data.get('total_count') if isinstance(data, dict) else '?'}")
    print(f"\n本次删除 release {deleted_rel} 个、保留 {kept_rel} 个；"
          f"删除 run {deleted_run} 条、保留 {kept_run} 条。")

    # ---------- 4) 删除清理工作流自身 ----------
    # 关键：只要 workflow 文件还在默认分支，删掉 workflow 后 GitHub 会立刻重新注册它。
    # 所以顺序必须是「先删文件 → 再删 workflow」，否则工作流永远删不掉。
    print("\n=== 4) 删除清理工作流 ===")
    for path, msg in (
        (".github/workflows/cleanup.yml", "chore: 移除一次性清理工作流"),
        ("tools/prune_github.py", "chore: 移除一次性清理脚本"),
    ):
        st, info = call("GET", f"/contents/{path}?ref=main")
        if st != 200 or not isinstance(info, dict):
            print(f"  文件 {path} 不存在或读取失败 -> {st}")
            continue
        st2, body = call("DELETE", f"/contents/{path}", {
            "message": msg,
            "sha": info["sha"],
            "branch": "main",
        })
        print(f"  删除文件 {path} -> {st2}")

    st, data = call("GET", "/actions/workflows?per_page=100")
    wfs = data.get("workflows", []) if isinstance(data, dict) else []
    target = [w for w in wfs if w.get("path", "").endswith("cleanup.yml")]
    for w in target:
        st2, body = call("DELETE", f"/actions/workflows/{w['id']}")
        print(f"  删除 workflow {w['name']} (id={w['id']}) -> {st2}")
    if not target:
        print("  未找到 cleanup.yml 对应的工作流")
    return 0


if __name__ == "__main__":
    sys.exit(main())
