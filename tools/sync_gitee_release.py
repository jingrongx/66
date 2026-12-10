#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 GitHub Release 的 APK 同步到 Gitee Releases（纯本机执行，令牌不进 CI）。

用法：
    python tools/sync_gitee_release.py                # 同步 GitHub 最新 Release
    python tools/sync_gitee_release.py v0.9.112       # 指定版本
    python tools/sync_gitee_release.py --force        # 本地 APK 已存在也重新下载

流程：GitHub 发版 -> 本机下载 APK -> 上传 Gitee Release -> 输出 Gitee 下载链接。

Gitee 令牌只从本机文件读取（默认 D:\\code\\.key，可用 GITEE_TOKEN_FILE 覆盖），
第一行注释、第二行令牌；不会写入仓库或 GitHub Actions。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import mimetypes
import os
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any

GITHUB_REPO = os.environ.get("GITHUB_RELEASE_REPO", "jingrongx/66")
GITEE_REPO = os.environ.get("GITEE_RELEASE_REPO", "xujingrong/66-releases")
GITEE_API = f"https://gitee.com/api/v5/repos/{GITEE_REPO}"
DEFAULT_TOKEN_FILE = r"D:\code\.key"
DEFAULT_APK_DIR = Path(__file__).resolve().parent.parent / "build_dist"

# Gitee 在国内直连最快，显式绕过系统代理；GitHub 下载交给 gh CLI 沿用本机代理
_direct_opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def log(msg: str) -> None:
    print(f"[同步] {msg}", flush=True)


def read_token(token_file: Path) -> str:
    if not token_file.exists():
        raise RuntimeError(f"Gitee 令牌文件不存在：{token_file}")
    for line in token_file.read_text(encoding="utf-8-sig").splitlines():
        line = line.strip()
        if line and not line.startswith("#"):
            return line
    raise RuntimeError(f"Gitee 令牌文件里没有有效令牌：{token_file}")


def gh_json(args: list[str]) -> dict[str, Any]:
    """调用 gh CLI 取 GitHub Release 元数据。"""
    cmd = ["gh", "release", "view", *args, "--repo", GITHUB_REPO, "--json",
           "tagName,name,body,assets,publishedAt"]
    log("读取 GitHub Release 信息（gh CLI 走本机代理）")
    result = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8")
    if result.returncode != 0:
        raise RuntimeError(f"gh release view 失败：{result.stderr.strip()[:300]}")
    return json.loads(result.stdout)


def sha256_of(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def ensure_local_apk(tag: str, asset_name: str, expected_size: int,
                     expected_sha: str, apk_dir: Path, force: bool) -> Path:
    apk_dir.mkdir(parents=True, exist_ok=True)
    local = apk_dir / asset_name
    if not force and local.exists() and local.stat().st_size == expected_size:
        if not expected_sha or sha256_of(local) == expected_sha:
            log(f"本地 APK 已存在且校验通过：{local}")
            return local
        log("本地 APK 大小一致但哈希不符，重新下载")
    log(f"从 GitHub 下载 APK 到本机：{asset_name}（{expected_size / 1048576:.1f} MB）")
    cmd = ["gh", "release", "download", tag, "--repo", GITHUB_REPO,
           "--pattern", asset_name, "--dir", str(apk_dir), "--clobber"]
    result = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8")
    if result.returncode != 0:
        raise RuntimeError(f"gh release download 失败：{result.stderr.strip()[:300]}")
    if not local.exists():
        raise RuntimeError(f"下载后没有找到 APK：{local}")
    if local.stat().st_size != expected_size:
        raise RuntimeError(f"APK 大小不符：{local.stat().st_size} != {expected_size}")
    if expected_sha:
        actual = sha256_of(local)
        if actual != expected_sha:
            raise RuntimeError(f"APK 哈希不符：{actual} != {expected_sha}")
    log("本地 APK 校验通过")
    return local


def api_json(method: str, path: str, token: str,
             payload: dict[str, Any] | None = None) -> Any:
    url = GITEE_API + path
    data = None
    headers = {"User-Agent": "lvyoubao-release-sync"}
    if method in ("GET", "DELETE"):
        sep = "&" if "?" in url else "?"
        url += sep + urllib.parse.urlencode({"access_token": token})
    elif payload is not None:
        body = dict(payload)
        body["access_token"] = token
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with _direct_opener.open(req, timeout=60) as resp:
            text = resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", "replace")[:300]
        raise RuntimeError(f"Gitee API {method} {path} 失败：HTTP {e.code} {detail}") from None
    except urllib.error.URLError as e:
        raise RuntimeError(f"Gitee API {method} {path} 连接失败：{e.reason}") from None
    if not text.strip():
        return {}
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        raise RuntimeError(f"Gitee API 返回非 JSON：{text[:200]}") from None


def upload_attachment(release_id: int, apk: Path, token: str) -> dict[str, Any]:
    boundary = "----lvyoubao" + uuid.uuid4().hex
    ctype = mimetypes.guess_type(apk.name)[0] or "application/vnd.android.package-archive"
    parts: list[bytes] = []

    def field(name: str, value: str) -> None:
        parts.extend([
            f"--{boundary}\r\n".encode("ascii"),
            f'Content-Disposition: form-data; name="{name}"\r\n\r\n'.encode("ascii"),
            value.encode("utf-8"),
            b"\r\n",
        ])

    field("access_token", token)
    parts.extend([
        f"--{boundary}\r\n".encode("ascii"),
        f'Content-Disposition: form-data; name="file"; filename="{apk.name}"\r\n'.encode("ascii"),
        f"Content-Type: {ctype}\r\n\r\n".encode("ascii"),
    ])
    with apk.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            parts.append(chunk)
    parts.extend([b"\r\n", f"--{boundary}--\r\n".encode("ascii")])
    body = b"".join(parts)

    url = f"{GITEE_API}/releases/{release_id}/attach_files"
    req = urllib.request.Request(
        url,
        data=body,
        headers={
            "Content-Type": f"multipart/form-data; boundary={boundary}",
            "User-Agent": "lvyoubao-release-sync",
            "Content-Length": str(len(body)),
        },
        method="POST",
    )
    log(f"上传 APK 到 Gitee（{len(body) / 1048576:.1f} MB，直连不走代理）")
    try:
        with _direct_opener.open(req, timeout=600) as resp:
            text = resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", "replace")[:400]
        raise RuntimeError(f"Gitee 上传失败：HTTP {e.code} {detail}") from None
    except urllib.error.URLError as e:
        raise RuntimeError(f"Gitee 上传连接失败：{e.reason}") from None
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        raise RuntimeError(f"Gitee 上传返回非 JSON：{text[:300]}") from None


def attachment_items(data: Any) -> list[dict[str, Any]]:
    if isinstance(data, list):
        return [x for x in data if isinstance(x, dict)]
    if isinstance(data, dict):
        for key in ("data", "attachments", "attach_files", "items"):
            value = data.get(key)
            if isinstance(value, list):
                return [x for x in value if isinstance(x, dict)]
    return []


def sync(tag_arg: str | None, token_file: Path, apk_dir: Path, force: bool) -> None:
    token = read_token(token_file)
    release = gh_json([tag_arg] if tag_arg else [])
    tag = release.get("tagName") or ""
    if not tag:
        raise RuntimeError("GitHub Release 缺少 tagName")
    body = release.get("body") or ""
    title = release.get("name") or f"旅游宝 {tag}"

    assets = release.get("assets") or []
    apk_assets = [a for a in assets if str(a.get("name", "")).lower().endswith(".apk")]
    if not apk_assets:
        raise RuntimeError(f"GitHub Release {tag} 没有 APK 附件")
    asset = apk_assets[0]
    name = asset["name"]
    size = int(asset.get("size") or 0)
    digest = str(asset.get("digest") or "")
    expected_sha = digest.split(":", 1)[1] if digest.startswith("sha256:") else ""

    apk = ensure_local_apk(tag, name, size, expected_sha, apk_dir, force)

    # 同 tag 复用已有 Release；否则新建（Gitee 会用默认分支自动建 tag）
    path = f"/releases/tags/{urllib.parse.quote(tag)}"
    existing = {}
    try:
        existing = api_json("GET", path, token)
    except RuntimeError as e:
        if "HTTP 404" not in str(e):
            raise
    release_id = existing.get("id") if isinstance(existing, dict) else None
    if release_id:
        log(f"Gitee 已有 {tag}（ID={release_id}），更新说明")
        api_json("PATCH", f"/releases/{release_id}", token,
                 {"tag_name": tag, "name": title, "body": body,
                  "draft": False, "prerelease": False})
    else:
        log(f"Gitee 上创建 {tag}")
        created = api_json("POST", "/releases", token, {
            "tag_name": tag,
            "target_commitish": os.environ.get("GITEE_DEFAULT_BRANCH", "master"),
            "name": title,
            "body": body,
            "draft": False,
            "prerelease": False,
        })
        release_id = created.get("id") if isinstance(created, dict) else None
    if not release_id:
        raise RuntimeError("Gitee Release ID 获取失败")

    # 清掉同名旧附件，保证 Release 里只有一个 APK、客户端不会选错
    try:
        attachments = api_json("GET", f"/releases/{release_id}/attach_files?page=1&per_page=100", token)
    except RuntimeError:
        attachments = []
    for item in attachment_items(attachments):
        if item.get("name") == name and item.get("id"):
            log(f"删除 Gitee 旧附件 ID={item['id']}")
            try:
                api_json("DELETE", f"/releases/{release_id}/attach_files/{item['id']}", token)
            except RuntimeError as e:
                log(f"旧附件删除失败，忽略：{e}")

    uploaded = upload_attachment(int(release_id), apk, token)

    # 回读 Release 资产，拿正式下载链接
    final = {}
    try:
        final = api_json("GET", path, token)
    except RuntimeError as e:
        log(f"回读 Release 失败：{e}")
    download_url = ""
    for item in attachment_items(final.get("assets")) if isinstance(final, dict) else []:
        if item.get("name") == name or str(item.get("browser_download_url", "")).lower().endswith(".apk"):
            download_url = item.get("browser_download_url") or ""
            break
    if not download_url:
        download_url = uploaded.get("browser_download_url") or ""

    link_file = apk_dir / "gitee_latest_download_url.txt"
    link_file.write_text(download_url + "\n", encoding="utf-8")
    log("=" * 60)
    log(f"Gitee Release：https://gitee.com/{GITEE_REPO}/releases/tag/{tag}")
    log(f"APK 下载链接：{download_url or '（未返回，请到 Release 页面查看）'}")
    log(f"链接已写入：{link_file}")
    log("=" * 60)


def main() -> int:
    parser = argparse.ArgumentParser(description="GitHub Release 同步到 Gitee（本机执行）")
    parser.add_argument("tag", nargs="?", default=None, help="GitHub Release 标签，默认最新")
    parser.add_argument("--token-file", default=os.environ.get("GITEE_TOKEN_FILE", DEFAULT_TOKEN_FILE),
                        help=f"Gitee 令牌文件（默认 {DEFAULT_TOKEN_FILE}）")
    parser.add_argument("--dir", default=str(DEFAULT_APK_DIR), help="本地 APK 存放目录")
    parser.add_argument("--force", action="store_true", help="忽略本地已有 APK，强制重新下载")
    args = parser.parse_args()

    try:
        sync(args.tag, Path(args.token_file).expanduser(), Path(args.dir).expanduser(), args.force)
    except Exception as e:  # noqa: BLE001 - 命令行工具，统一转成中文错误
        print(f"[同步] 失败：{e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
