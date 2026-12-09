#!/usr/bin/env python3
"""RunPilot GitHub 同步器：建仓 / 首次上传 / 后续增量更新，全部走 api.github.com。

用法：
    # 首次上传或手动全量同步
    python tools/upload_to_github.py --name runpilot

    # 以后每次改完代码：自动 commit + 更新线上仓库
    python tools/upload_to_github.py --sync --message "v3.12 修复 XXX"

Token 读取优先级：
    1. 环境变量 GITHUB_TOKEN / GH_TOKEN
    2. signing/github_token.env 中的 GITHUB_TOKEN=...（已 gitignore）
    3. 交互式输入（不回显）

Token 权限：
    经典 token：repo
    细粒度 token：Contents=read/write，Metadata=read，Administration=read/write
"""
import argparse
import base64
import json
import os
import subprocess
import sys
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed

API = "https://api.github.com"
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO_INFO = os.path.join(ROOT, "github_repo.json")
TOKEN_FILE = os.path.join(ROOT, "signing", "github_token.env")


def api(method, path, token, payload=None, timeout=90):
    headers = {
        "Accept": "application/vnd.github+json",
        "Authorization": "Bearer " + token,
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "RunPilot-Sync",
    }
    data = None
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(API + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8", "replace")
            return json.loads(body) if body else {}
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", "replace")[:1200]
        raise RuntimeError("%s %s -> HTTP %s: %s" % (method, path, e.code, detail)) from e


def read_token():
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    if token:
        return token.strip()
    if os.path.isfile(TOKEN_FILE):
        with open(TOKEN_FILE, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if line.startswith("GITHUB_TOKEN="):
                    return line.split("=", 1)[1].strip()
    import getpass
    return getpass.getpass("GitHub Personal Access Token（输入不显示）: ").strip()


def git(*args):
    return subprocess.check_output(["git", "-C", ROOT] + list(args), cwd=ROOT).decode("utf-8", "replace")


def local_commit(message):
    git("add", "-A")
    status = git("status", "--porcelain")
    if not status.strip():
        print("本地无改动，跳过 commit")
        return
    git("commit", "-q", "-m", message)
    print("本地提交：%s" % git("log", "-1", "--oneline").strip())


def tracked_files():
    out = subprocess.check_output(
        ["git", "-C", ROOT, "ls-files", "--stage", "-z"], cwd=ROOT
    )
    files = []
    for rec in out.decode("utf-8").split("\0"):
        if not rec:
            continue
        meta, path = rec.split("\t", 1)
        files.append((path, meta.split(" ", 1)[0]))
    return files


def make_blob(job):
    owner, repo, token, rel, mode = job
    with open(os.path.join(ROOT, rel), "rb") as f:
        raw = f.read()
    blob = api(
        "POST",
        "/repos/%s/%s/git/blobs" % (owner, repo),
        token,
        {"content": base64.b64encode(raw).decode("ascii"), "encoding": "base64"},
    )
    return rel, mode, blob["sha"], len(raw)


def existing_main(owner, repo, token):
    try:
        ref = api("GET", "/repos/%s/%s/git/ref/heads/main" % (owner, repo), token)
    except RuntimeError:
        return None, None
    commit_sha = ref["object"]["sha"]
    commit = api("GET", "/repos/%s/%s/git/commits/%s" % (owner, repo, commit_sha), token)
    return commit_sha, commit["tree"]["sha"]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--name", default=None, help="仓库名（默认读 github_repo.json 或 runpilot）")
    ap.add_argument("--description", default="步道智跑 RunPilot · 安卓原生模拟位置与轨迹配速控制工具（学习用途）")
    ap.add_argument("--private", action="store_true", help="创建私有仓库（默认公开）")
    ap.add_argument("--sync", action="store_true", help="先本地 commit，再同步到 GitHub")
    ap.add_argument("--replace", action="store_true", help="全量替换：线上与本地完全一致（会删除本地已不存在的文件）")
    ap.add_argument("--message", default="Update RunPilot", help="提交信息")
    ap.add_argument("--workers", type=int, default=8)
    ns = ap.parse_args()

    name = ns.name
    if not name and os.path.isfile(REPO_INFO):
        name = json.load(open(REPO_INFO, "r", encoding="utf-8")).get("repo")
    name = name or "runpilot"

    token = read_token()
    if not token:
        raise SystemExit("未提供 GitHub Token")

    if ns.sync:
        local_commit(ns.message)

    user = api("GET", "/user", token)
    owner = user["login"]
    print("账号：%s，仓库：%s/%s" % (owner, owner, name))

    try:
        api("GET", "/repos/%s/%s" % (owner, name), token)
        print("仓库已存在，执行增量更新")
    except RuntimeError as e:
        if "HTTP 404" not in str(e):
            raise
        api("POST", "/user/repos", token, {
            "name": name,
            "description": ns.description,
            "private": ns.private,
            "has_issues": True,
            "has_wiki": False,
            "auto_init": False,
        })
        print("已创建公开仓库：%s/%s" % (owner, name))

    parent_sha, base_tree_sha = existing_main(owner, name, token)
    files = tracked_files()
    print("上传文件：%d 个" % len(files))

    jobs = [(owner, name, token, rel, mode) for rel, mode in files]
    tree = []
    total = 0
    with ThreadPoolExecutor(max_workers=ns.workers) as pool:
        futures = [pool.submit(make_blob, job) for job in jobs]
        for i, fut in enumerate(as_completed(futures), 1):
            rel, mode, sha, size = fut.result()
            tree.append({
                "path": rel,
                "mode": "100755" if mode == "100755" else "100644",
                "type": "blob",
                "sha": sha,
            })
            total += size
            if i % 30 == 0 or i == len(futures):
                print("  已上传 blob %d/%d" % (i, len(futures)))

    tree_payload = {"tree": tree}
    # 默认增量：保留线上已有文件；--replace：全量替换，删除本地已不存在的文件。
    # 用 --replace 可清掉误传的临时文件，保证「线上 == 本地」。
    if base_tree_sha and not ns.replace:
        tree_payload["base_tree"] = base_tree_sha
    elif ns.replace:
        print("全量替换模式：线上将只保留这 %d 个文件" % len(tree))
    created_tree = api("POST", "/repos/%s/%s/git/trees" % (owner, name), token, tree_payload)

    commit_payload = {
        "message": ns.message,
        "tree": created_tree["sha"],
        "parents": [parent_sha] if parent_sha else [],
    }
    commit = api("POST", "/repos/%s/%s/git/commits" % (owner, name), token, commit_payload)

    ref_path = "/repos/%s/%s/git/refs" % (owner, name)
    if parent_sha:
        api("PATCH", ref_path + "/heads/main", token, {"sha": commit["sha"], "force": True})
    else:
        api("POST", ref_path, token, {"ref": "refs/heads/main", "sha": commit["sha"]})

    with open(REPO_INFO, "w", encoding="utf-8") as f:
        json.dump({"repo": name, "owner": owner, "branch": "main"}, f, ensure_ascii=False, indent=2)

    print("同步完成：%d 个文件，%.2f MiB" % (len(tree), total / 1024 / 1024))
    print("仓库地址：https://github.com/%s/%s" % (owner, name))
    return 0


if __name__ == "__main__":
    sys.exit(main())
