#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
旅游宝 Wi-Fi 对讲机 —— 轻量公网中转服务器（纯 Python 3 标准库，零外部依赖）。

用途：
当两台设备超出近场 Wi-Fi / BLE 范围、但各自有互联网时，通过本服务按群组 (groupId + token)
实时中转语音帧、文字消息、位置心跳、ACK 回执与图片/视频/文件附件，实现「永不断线」。

启动方式：
    python3 tools/walkie_relay_server.py --host 0.0.0.0 --port 49830

接口：
    GET  /health
    POST /api/push                  JSON: {g, t, senderId, senderName, kind, payload, msgId, fileName, mime, targetIds}
    GET  /api/pull?g=...&t=...&node=...&since=<seq>
    POST /api/file?g=...&t=...&name=...
    GET  /api/file/<fileId>?g=...&t=...
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import threading
import time
import urllib.parse
import uuid
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

MAX_EVENTS_PER_ROOM = 600
MAX_FILE_BYTES = 100 * 1024 * 1024
FILE_DIR = Path(__file__).resolve().parent / ".walkie_relay_files"
FILE_DIR.mkdir(parents=True, exist_ok=True)

_rooms_lock = threading.Lock()
_rooms: dict[str, dict[str, Any]] = {}


def room_key(group_id: str, token: str) -> str:
    return hashlib.sha256(f"{group_id}:{token}".encode("utf-8")).hexdigest()[:24]


def get_room(group_id: str, token: str) -> dict[str, Any]:
    key = room_key(group_id, token)
    with _rooms_lock:
        room = _rooms.get(key)
        if room is None:
            room = {
                "seq": 0,
                "events": deque(maxlen=MAX_EVENTS_PER_ROOM),
                "latest_video": {},  # (senderId, roomId) -> 最新视频帧事件（O(1)覆盖，绝不遍历阻塞）
                "cond": threading.Condition(),
                "files": {},  # fileId -> (path, name)
            }
            _rooms[key] = room
        return room


class RelayHandler(BaseHTTPRequestHandler):
    server_version = "LvyoubaoWalkieRelay/1.0"

    def log_message(self, fmt: str, *args: Any) -> None:
        return  # 安静运行，避免大量心跳刷屏

    def _send_json(self, code: int, obj: Any) -> None:
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _query(self) -> dict[str, str]:
        parsed = urllib.parse.urlparse(self.path)
        return {k: v[0] for k, v in urllib.parse.parse_qs(parsed.query).items()}

    def do_GET(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        q = self._query()

        if path == "/health":
            with _rooms_lock:
                cnt = len(_rooms)
            self._send_json(200, {"ok": True, "rooms": cnt, "ts": int(time.time() * 1000)})
            return

        if path == "/api/pull":
            g = q.get("g", "").strip()
            t = q.get("t", "").strip()
            node = q.get("node", "").strip()
            since = int(q.get("since", "0") or "0")
            if not g or not t:
                self._send_json(400, {"ok": False, "error": "missing g or t"})
                return
            room = get_room(g, t)
            cond: threading.Condition = room["cond"]

            def collect_items() -> list[dict[str, Any]]:
                out = [e for e in room["events"] if e["seq"] > since and e.get("senderId") != node]
                # 视频帧独立 O(1) 槽位：每个发送者每次 pull 最多只返回 1 帧最新画面，公网零堆积
                latest_map = room.get("latest_video", {})
                for (sid, _rid), ve in list(latest_map.items()):
                    if sid != node and ve["seq"] > since:
                        out.append(ve)
                if len(out) > 1:
                    out.sort(key=lambda x: x["seq"])
                return out

            with cond:
                items = collect_items()
                if not items:
                    cond.wait(timeout=12.0)
                    items = collect_items()
                cur_seq = room["seq"]
            self._send_json(200, {"ok": True, "seq": cur_seq, "events": items})
            return

        if path.startswith("/api/file/"):
            file_id = path.removeprefix("/api/file/").strip()
            g = q.get("g", "").strip()
            t = q.get("t", "").strip()
            if not g or not t or not file_id:
                self._send_json(400, {"ok": False, "error": "missing params"})
                return
            room = get_room(g, t)
            info = room["files"].get(file_id)
            if not info:
                self._send_json(404, {"ok": False, "error": "file not found"})
                return
            fpath, fname = info
            if not fpath.exists():
                self._send_json(404, {"ok": False, "error": "file missing"})
                return
            size = fpath.stat().st_size
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(size))
            self.send_header("X-File-Name", urllib.parse.quote(fname))
            self.end_headers()
            with fpath.open("rb") as f:
                while True:
                    chunk = f.read(32768)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
            return

        self._send_json(404, {"ok": False, "error": "not found"})

    def do_POST(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        q = self._query()

        if path == "/api/push":
            length = int(self.headers.get("Content-Length", "0") or "0")
            if length <= 0 or length > 2 * 1024 * 1024:
                self._send_json(400, {"ok": False, "error": "bad length"})
                return
            raw = self.rfile.read(length)
            try:
                body = json.loads(raw.decode("utf-8"))
            except Exception:
                self._send_json(400, {"ok": False, "error": "invalid json"})
                return
            g = str(body.get("g", "")).strip()
            t = str(body.get("t", "")).strip()
            if not g or not t:
                self._send_json(400, {"ok": False, "error": "missing g or t"})
                return
            room = get_room(g, t)
            cond: threading.Condition = room["cond"]
            with cond:
                room["seq"] += 1
                seq = room["seq"]
                event = {**body, "seq": seq, "serverTs": int(time.time() * 1000)}
                if body.get("kind") == "video_frame":
                    # O(1) 最新帧覆盖：彻底消除全量遍历复制队列导致的锁争抢与延迟尖峰
                    sid = str(body.get("senderId", ""))
                    rid = str(body.get("roomId", ""))
                    room["latest_video"][(sid, rid)] = event
                else:
                    room["events"].append(event)
                cond.notify_all()
            self._send_json(200, {"ok": True, "seq": seq})
            return

        if path == "/api/file":
            g = q.get("g", "").strip()
            t = q.get("t", "").strip()
            name = os.path.basename(urllib.parse.unquote(q.get("name", "file.bin"))) or "file.bin"
            length = int(self.headers.get("Content-Length", "0") or "0")
            if not g or not t or length <= 0 or length > MAX_FILE_BYTES:
                self._send_json(400, {"ok": False, "error": "invalid upload"})
                return
            file_id = uuid.uuid4().hex
            fpath = FILE_DIR / f"{file_id}_{name}"
            remain = length
            with fpath.open("wb") as out:
                while remain > 0:
                    chunk = self.rfile.read(min(32768, remain))
                    if not chunk:
                        break
                    out.write(chunk)
                    remain -= len(chunk)
            if remain != 0:
                fpath.unlink(missing_ok=True)
                self._send_json(400, {"ok": False, "error": "incomplete upload"})
                return
            room = get_room(g, t)
            room["files"][file_id] = (fpath, name)
            self._send_json(200, {"ok": True, "fileId": file_id, "size": length})
            return

        self._send_json(404, {"ok": False, "error": "not found"})


def main() -> None:
    parser = argparse.ArgumentParser(description="旅游宝 Wi-Fi 对讲机公网中转服务器")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=49830)
    args = parser.parse_args()
    srv = ThreadingHTTPServer((args.host, args.port), RelayHandler)
    print(f"[walkie-relay] 已启动 http://{args.host}:{args.port} （纯标准库零依赖）", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
