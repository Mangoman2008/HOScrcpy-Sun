#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""hos_cast_bridge.py —— 华为官方投屏扩展 libscreen_casting.z.so 链路桥接（技术验证版）。

本文件为 clean-room 原创实现：仅依据「行为规格」编写（uitest start-daemon 启动扩展、
hdc fport 转发管理、ScrcpyService gRPC 流、本机 TCP 帧广播、失败重启与退出条件），
未抓取、未复制任何现成仓库的代码结构、变量名或注释。

设计要点（全部可注入、可测）：
  * hdc_runner(args) -> (rc, out)   所有设备命令的唯一出口；
  * grpc_stub_factory(channel)      gRPC stub 构造口；真实 grpc 仅在默认实现函数体内
    import，测试环境（无 grpc 库）走注入路径，永远不会触发；
  * sleeper(seconds)                退避睡眠（测试注入记录器，不真 sleep）；
  * clock() / logger                时间源与日志。

帧协议（本机 127.0.0.1:18180，两端都是自己人，格式自定）：
    [u32 BE 载荷长度 N][N 字节 H.264 裸流]
新客户端接入回放最近 60 帧（保 SPS/PPS）；无客户端时丢帧计数每 300 条记一次日志。
"""

from __future__ import annotations

import argparse
import collections
import logging
import os
import socket
import struct
import subprocess
import sys
import threading
import time
from dataclasses import dataclass, field
from typing import Optional

# ---------------------------------------------------------------------------
# 规格常量
# ---------------------------------------------------------------------------

SO_BASENAME = "libscreen_casting.z.so"
DEVICE_SO_PATH = "/data/local/tmp/" + SO_BASENAME

# 设备端服务启动命令（<remotePort> 由参数代入；其余逐字来自行为规格）
START_DAEMON_TEMPLATE = (
    "/system/bin/uitest start-daemon singleness"
    " --extension-name libscreen_casting.z.so"
    " -scale 1 -frameRate 60 -bitRate 31457280"
    " -p {remote_port}"
    " -screenId 0 -encodeType 0 -iFrameInterval 2000 -repeatInterval 33"
)

# 运行检测：有输出 = 在跑
PS_PROBE_COMMAND = "ps -ef | grep libscreen_casting.z.so | grep -v grep"
SO_LS_COMMAND = "ls " + DEVICE_SO_PATH

# so 缺失时的指引原文（错误信息必须包含）
MISSING_SO_GUIDANCE = "先用 DevEco Testing 投屏一次"

DEFAULT_LOCAL_PORT = 9510
DEFAULT_REMOTE_PORT = 8710
DEFAULT_SOCKET_NAME = "scrcpy_grpc_socket"

DEFAULT_TCP_HOST = "127.0.0.1"
DEFAULT_TCP_PORT = 18180
REPLAY_FRAME_LIMIT = 60
DROP_LOG_EVERY = 300

# onStart 失败的指数退避序列与总尝试上限（首次 + 4 次重试 = 5 次）
ONSTART_BACKOFF_SECONDS = (2, 4, 8, 16)
MAX_ONSTART_ATTEMPTS = 5
# 连续失败达到该阈值 → 强制重启设备端服务并重建转发
RESTART_AFTER_CONSECUTIVE_FAILURES = 2

EXIT_IDLE = "idle"
EXIT_PARENT_GONE = "parent_gone"
EXIT_STOPPED = "stopped"

# 退出码/状态
STATUS_COMPLETED = "completed"
STATUS_GAVE_UP = "gave_up"
STATUS_STOPPED = "stopped"


# ---------------------------------------------------------------------------
# 异常与数据类型
# ---------------------------------------------------------------------------

class DeviceSetupError(RuntimeError):
    """设备端前置条件不满足（例如 so 缺失）。"""


class ForwardSetupError(RuntimeError):
    """hdc fport 转发建立失败。"""


class StreamInterrupted(Exception):
    """gRPC 流中断（测试脚本与真实错误统一走这条失败路径）。"""


class PayloadNotFound(RuntimeError):
    """一条流响应里找不到 H.264 载荷。"""


@dataclass(frozen=True)
class ForwardEntry:
    """fport ls 解析出的一条转发记录。"""

    local: str          # 例如 tcp:9510
    remote: Optional[str]  # 例如 localabstract:scrcpy_grpc_socket 或 tcp:8710
    owner: Optional[str]   # 创建者 serial（解析不到时为 None）


@dataclass
class StreamOutcome:
    """run_stream_loop 的结果。"""

    status: str
    attempts: int
    frames: int
    last_error: Optional[str] = None


# ---------------------------------------------------------------------------
# 默认实现（真实设备路径；测试从不调用）
# ---------------------------------------------------------------------------

def _default_hdc_runner(args):
    """默认 hdc 执行器：拼上 hdc 可执行文件后交给 subprocess。"""
    completed = subprocess.run(
        ["hdc", *[str(a) for a in args]],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=60,
    )
    out = (completed.stdout or "") + (completed.stderr or "")
    return completed.returncode, out


def _open_channel(host, port):
    """打开到本机转发端口的明文 gRPC channel（真实 grpc 在此函数体内 import）。"""
    import grpc  # 真实依赖仅出现在默认实现函数体内

    return grpc.insecure_channel(f"{host}:{port}")


class _RawScrcpyAdapter:
    """把零参调用契约映射到 DevEco Testing 生成的 pb2 stub。

    请求消息用 protobuf 的 Empty 填充：proto3 请求字段全部可选，空字节序列化
    后可被目标请求消息正确解析。具体请求/响应字段以真机 checklist 为准
    （见 FEASIBILITY.md）。
    """

    def __init__(self, raw_stub, empty_message):
        self._raw = raw_stub
        self._empty = empty_message

    def onStop(self):
        return self._raw.onStop(self._empty)

    def onStart(self):
        # 无超时的服务端流
        return self._raw.onStart(self._empty)

    def onRequestIDRFrame(self):
        return self._raw.onRequestIDRFrame(self._empty)


def _default_stub_factory(channel):
    """构造真实的 ScrcpyService stub（仅默认路径执行；测试不触发）。"""
    import importlib

    import grpc  # noqa: F401  确保 grpcio 已安装后才继续
    from google.protobuf import empty_pb2

    pb2_grpc = importlib.import_module(
        "devicetest.controllers.tools.recorder.proto_pb2_grpc"
    )
    raw = pb2_grpc.ScrcpyServiceStub(channel)
    return _RawScrcpyAdapter(raw, empty_pb2.Empty())


# ---------------------------------------------------------------------------
# H.264 载荷提取（候选路径探测，真机字段以 checklist 确认为准）
# ---------------------------------------------------------------------------

_PAYLOAD_ATTRS = (
    "h264", "h264Data", "h264_data", "payload", "data",
    "frame", "buffer", "content", "bytes", "chunk",
)
_PAYLOAD_SUBS = ("val_bytes", "val", "data", "bytes")
_MAPPING_KEYS = ("h264", "data", "payload", "frame", "chunk")


def _as_bytes(value):
    if isinstance(value, (bytes, bytearray, memoryview)):
        return bytes(value)
    return None


def _extract_payload(response):
    """从一条流响应中取出 H.264 裸流载荷。

    依次尝试：响应本身是 bytes → 字典键 → 顶层属性 → 属性的内层属性
    （如 payload["data"] 这类映射/嵌套结构）。找不到抛 PayloadNotFound。
    """
    direct = _as_bytes(response)
    if direct is not None:
        return direct

    if isinstance(response, dict):
        for key in _MAPPING_KEYS:
            if key in response:
                try:
                    return _extract_payload(response[key])
                except PayloadNotFound:
                    continue

    for name in _PAYLOAD_ATTRS:
        value = getattr(response, name, None)
        if value is None:
            continue
        direct = _as_bytes(value)
        if direct is not None:
            return direct
        if isinstance(value, dict):
            for key in _MAPPING_KEYS:
                if key in value:
                    try:
                        return _extract_payload(value[key])
                    except PayloadNotFound:
                        continue
        for sub in _PAYLOAD_SUBS:
            inner = getattr(value, sub, None)
            direct = _as_bytes(inner)
            if direct is not None:
                return direct

    # protobuf 风格的 map 字段：response.payload["data"]
    payload_map = getattr(response, "payload", None)
    if payload_map is not None:
        for key in _MAPPING_KEYS:
            try:
                item = payload_map[key]
            except Exception:
                continue
            try:
                return _extract_payload(item)
            except PayloadNotFound:
                continue

    raise PayloadNotFound(f"stream response carries no H.264 payload: {type(response).__name__}")


# ---------------------------------------------------------------------------
# 本机帧广播中心
# ---------------------------------------------------------------------------

class FrameHub:
    """127.0.0.1 上的 TCP 广播：帧格式 [u32BE N][N 字节载荷]。

    * publish()：追加到环形缓冲（最近 60 帧）并广播给已连接客户端；
      没有客户端时只入缓冲并累计丢帧计数，每 300 条记一次日志。
    * 新客户端接入：先回放缓冲里的全部（≤60）帧，再登记为在线客户端。

    回调约定：on_first_client / on_client_change 不得反调本对象的其它方法。
    """

    def __init__(
        self,
        host=DEFAULT_TCP_HOST,
        port=DEFAULT_TCP_PORT,
        replay_limit=REPLAY_FRAME_LIMIT,
        drop_log_every=DROP_LOG_EVERY,
        logger=None,
        send_timeout=5.0,
    ):
        self.host = host
        self.port = port
        self.replay_limit = replay_limit
        self.drop_log_every = drop_log_every
        self.logger = logger or logging.getLogger("hos_cast_bridge.hub")
        self.send_timeout = send_timeout

        self._buffer = collections.deque(maxlen=replay_limit)
        self._clients = {}
        self._lock = threading.Lock()
        self._server = None
        self._accept_thread = None
        self._stopping = threading.Event()
        self._first_client_fired = False

        self.dropped_frames = 0
        self.on_first_client = None
        self.on_client_change = None

    # -- 生命周期 --------------------------------------------------------

    def start(self):
        if self._server is not None:
            return
        self._stopping.clear()
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind((self.host, self.port))
        server.listen(8)
        server.settimeout(0.2)
        self._server = server
        self._accept_thread = threading.Thread(
            target=self._accept_loop, name="cast-accept", daemon=True
        )
        self._accept_thread.start()

    def stop(self):
        self._stopping.set()
        server, self._server = self._server, None
        if server is not None:
            try:
                server.close()
            except OSError:
                pass
        with self._lock:
            socks = list(self._clients)
            self._clients.clear()
        for sock in socks:
            try:
                sock.close()
            except OSError:
                pass
        thread = self._accept_thread
        self._accept_thread = None
        if thread is not None and thread.is_alive():
            thread.join(timeout=1.0)

    # -- 状态 ------------------------------------------------------------

    @property
    def client_count(self):
        with self._lock:
            return len(self._clients)

    def buffered_frame_count(self):
        with self._lock:
            return len(self._buffer)

    # -- 数据面 ----------------------------------------------------------

    def publish(self, payload):
        """把一条 H.264 载荷包装成帧，入缓冲并广播。"""
        frame = struct.pack(">I", len(payload)) + bytes(payload)
        with self._lock:
            self._buffer.append(frame)
            if not self._clients:
                self.dropped_frames += 1
                if self.drop_log_every and self.dropped_frames % self.drop_log_every == 0:
                    self.logger.info(
                        "cast bridge: no TCP client, dropped %d frames so far",
                        self.dropped_frames,
                    )
                return
            dead = []
            for sock in list(self._clients):
                try:
                    sock.sendall(frame)
                except Exception:
                    dead.append(sock)
            for sock in dead:
                self._clients.pop(sock, None)
                try:
                    sock.close()
                except OSError:
                    pass
            if dead:
                self._notify_change()

    # -- 内部 ------------------------------------------------------------

    def _accept_loop(self):
        server = self._server
        while not self._stopping.is_set() and server is not None:
            try:
                conn, _addr = server.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            self._register(conn)

    def _register(self, conn):
        try:
            conn.settimeout(self.send_timeout)
        except OSError:
            pass
        with self._lock:
            # 先回放再登记，保证回放与实时帧不重不漏
            for frame in list(self._buffer):
                try:
                    conn.sendall(frame)
                except Exception:
                    try:
                        conn.close()
                    except OSError:
                        pass
                    return
            self._clients[conn] = True
            fire_first = not self._first_client_fired
            if fire_first:
                self._first_client_fired = True
            count = len(self._clients)
        self._notify_change(count)
        if fire_first and self.on_first_client is not None:
            try:
                self.on_first_client()
            except Exception as exc:  # IDR 请求失败不致命
                self.logger.warning("cast bridge: onRequestIDRFrame failed: %s", exc)

    def _notify_change(self, count=None):
        if self.on_client_change is None:
            return
        if count is None:
            with self._lock:
                count = len(self._clients)
        try:
            self.on_client_change(count)
        except Exception as exc:
            self.logger.warning("cast bridge: client-change hook failed: %s", exc)


# ---------------------------------------------------------------------------
# 进程存活判断
# ---------------------------------------------------------------------------

def pid_is_running(pid):
    """判断本机进程是否存活。

    Windows 下用 OpenProcess 查询退出码，避免 os.kill(pid, 0) 在 Windows 上
    会走 TerminateProcess 的误杀风险。
    """
    if pid is None:
        return True
    try:
        pid = int(pid)
    except (TypeError, ValueError):
        return False
    if pid <= 0:
        return False
    if os.name == "nt":
        import ctypes

        k32 = ctypes.windll.kernel32
        k32.OpenProcess.argtypes = (ctypes.c_uint32, ctypes.c_int, ctypes.c_uint32)
        k32.OpenProcess.restype = ctypes.c_void_p
        k32.GetExitCodeProcess.argtypes = (ctypes.c_void_p, ctypes.POINTER(ctypes.c_ulong))
        k32.GetExitCodeProcess.restype = ctypes.c_int
        k32.CloseHandle.argtypes = (ctypes.c_void_p,)
        k32.CloseHandle.restype = ctypes.c_int

        handle = k32.OpenProcess(0x1000, False, pid)  # PROCESS_QUERY_LIMITED_INFORMATION
        if not handle:
            return False
        try:
            code = ctypes.c_ulong(0)
            if not k32.GetExitCodeProcess(handle, ctypes.byref(code)):
                return False
            return code.value == 259  # STILL_ACTIVE
        finally:
            k32.CloseHandle(handle)
    try:
        os.kill(pid, 0)
    except OSError:
        return False
    return True


# ---------------------------------------------------------------------------
# 命令拼装
# ---------------------------------------------------------------------------

def build_start_command(remote_port=DEFAULT_REMOTE_PORT):
    """按规格拼出设备端服务启动命令（shell 单串）。"""
    return START_DAEMON_TEMPLATE.format(remote_port=int(remote_port))


def _parse_ps_pid(ps_output):
    """从 `ps -ef` 输出里取第一列 PID（UID PID ... 布局）。"""
    for line in (ps_output or "").splitlines():
        tokens = line.split()
        if len(tokens) >= 2 and tokens[1].isdigit():
            return int(tokens[1])
    return None


# ---------------------------------------------------------------------------
# 桥接主体
# ---------------------------------------------------------------------------

class CastBridge:
    """libscreen_casting.z.so 链路：设备服务 → fport 转发 → gRPC 流 → 本机广播。"""

    def __init__(
        self,
        hdc_runner=None,
        grpc_stub_factory=None,
        channel=None,
        sleeper=None,
        clock=None,
        logger=None,
        serial=None,
        parent_pid=None,
        idle_timeout=0.0,
        local_port=DEFAULT_LOCAL_PORT,
        remote_port=DEFAULT_REMOTE_PORT,
        socket_name=DEFAULT_SOCKET_NAME,
        tcp_host=DEFAULT_TCP_HOST,
        tcp_port=DEFAULT_TCP_PORT,
        replay_limit=REPLAY_FRAME_LIMIT,
        drop_log_every=DROP_LOG_EVERY,
        backoff=ONSTART_BACKOFF_SECONDS,
        max_attempts=MAX_ONSTART_ATTEMPTS,
    ):
        # --- 注入点 ---
        self.hdc_runner = hdc_runner if hdc_runner is not None else _default_hdc_runner
        self.grpc_stub_factory = grpc_stub_factory
        self.channel = channel
        self.sleep = sleeper if sleeper is not None else time.sleep
        self.clock = clock if clock is not None else time.monotonic
        self.logger = logger if logger is not None else logging.getLogger("hos_cast_bridge")

        # --- 配置 ---
        self.serial = serial
        self.parent_pid = os.getppid() if parent_pid is None else parent_pid
        self.idle_timeout = float(idle_timeout or 0.0)
        self.local_port = int(local_port)
        self.remote_port = int(remote_port)
        self.socket_name = socket_name
        self.tcp_host = tcp_host
        self.tcp_port = int(tcp_port)
        self.backoff = tuple(backoff)
        self.max_attempts = int(max_attempts)

        # --- 运行状态 ---
        self.stub = None
        self.forward_remote = None          # 当前生效的转发目标
        self.last_client_activity = self.clock()
        self._idr_requested = False
        self._serial_queried = False

        self.hub = FrameHub(
            host=tcp_host,
            port=self.tcp_port,
            replay_limit=replay_limit,
            drop_log_every=drop_log_every,
            logger=self.logger,
        )
        self.hub.on_first_client = self.request_idr_frame
        self.hub.on_client_change = self._on_client_change

    # -- hdc 出口 --------------------------------------------------------

    def _hdc(self, args):
        return self.hdc_runner([str(a) for a in args])

    # -- 设备端服务管理 --------------------------------------------------

    def probe_service_running(self):
        """ps 探测：有输出 = 在跑。"""
        _rc, out = self._hdc(["shell", PS_PROBE_COMMAND])
        return bool((out or "").strip())

    def ensure_service_running(self):
        """服务没跑则校验 so 存在后启动；已在跑则什么都不做。

        返回值 True = 本次发出了启动命令。
        """
        if self.probe_service_running():
            return False
        rc, out = self._hdc(["shell", SO_LS_COMMAND])
        # so 存在 ⇔ ls 成功(rc=0) 且输出里出现该路径；ls 失败消息本身常带路径，
        # 所以 rc 与输出两个条件都要看。
        if rc != 0 or DEVICE_SO_PATH not in (out or ""):
            raise DeviceSetupError(
                f"设备上找不到 {DEVICE_SO_PATH}（ls 输出：{(out or '').strip() or '<empty>'}）。"
                f"请{MISSING_SO_GUIDANCE}，该扩展才会落到 /data/local/tmp。"
            )
        self._hdc(["shell", build_start_command(self.remote_port)])
        return True

    def restart_device_service(self):
        """连续失败达到阈值后的强制重启：杀进程 → 重新 start-daemon → 重建转发。"""
        self.logger.warning(
            "cast bridge: consecutive stream failures >= %d, forcing device service restart",
            RESTART_AFTER_CONSECUTIVE_FAILURES,
        )
        _rc, out = self._hdc(["shell", PS_PROBE_COMMAND])
        pid = _parse_ps_pid(out)
        if pid is not None:
            self._hdc(["shell", f"kill -9 {pid}"])
        self._hdc(["shell", build_start_command(self.remote_port)])
        return self.rebuild_forward()

    # -- 转发管理 --------------------------------------------------------

    @property
    def local_target(self):
        return f"tcp:{self.local_port}"

    @property
    def desired_remote(self):
        return f"localabstract:{self.socket_name}"

    @property
    def fallback_remote(self):
        return f"tcp:{self.remote_port}"

    def probe_forward(self):
        """解析 fport ls：返回本 local 端口对应的转发条目，没有则 None。"""
        rc, out = self._hdc(["fport", "ls"])
        if rc != 0:
            return None
        needle = self.local_target
        for line in (out or "").splitlines():
            tokens = line.split()
            if needle not in tokens:
                continue
            idx = tokens.index(needle)
            remote = None
            arrows = {"-->", "->", "=>", ":", "|"}
            for tok in tokens[idx + 1:]:
                if tok in arrows:
                    continue
                remote = tok
                break
            owner = None
            for tok in tokens:
                low = tok.lower()
                if low.startswith("owner:"):
                    owner = tok.split(":", 1)[1]
                elif low.startswith("owner="):
                    owner = tok.split("=", 1)[1]
            return ForwardEntry(local=needle, remote=remote, owner=owner)
        return None

    def _owner_is_self(self, entry):
        if entry.owner is None:
            # 解析不到 owner 时按本端转发处理（保守复用，避免误杀他人）
            return True
        serial = self.serial
        if serial is None and not self._serial_queried:
            serial = self._query_serial()
        return entry.owner == serial

    def _query_serial(self):
        self._serial_queried = True
        rc, out = self._hdc(["list", "targets"])
        if rc == 0:
            for line in (out or "").splitlines():
                text = line.strip()
                if text:
                    self.serial = text
                    break
        return self.serial

    def _add_forward(self, remote):
        rc, _out = self._hdc(["fport", self.local_target, remote])
        return rc == 0

    def ensure_forward(self):
        """建立/复用本机到设备的转发。

        返回 "reused" | "created" | "fallback"：
          * 无转发 → 建 localabstract（首选）；
          * 建失败 → 回退 tcp:<remotePort>；
          * 已有同目标且 owner 是本 serial → 复用（不 rm）；
          * owner 是别人 → 先 fport rm 再建。
        """
        desired = self.desired_remote
        existing = self.probe_forward()
        if (
            existing is not None
            and existing.remote == desired
            and self._owner_is_self(existing)
        ):
            self.forward_remote = desired
            return "reused"
        if existing is not None:
            self._hdc(["fport", "rm", self.local_target])
        if self._add_forward(desired):
            self.forward_remote = desired
            return "created"
        if self._add_forward(self.fallback_remote):
            self.forward_remote = self.fallback_remote
            return "fallback"
        raise ForwardSetupError(
            f"hdc fport 失败：{self.local_target} -> {desired} 与回退 "
            f"{self.local_target} -> {self.fallback_remote} 均未建立"
        )

    def rebuild_forward(self):
        """强制重启后的转发重建：先 rm（尽力而为），再 localabstract → tcp 顺序重建。"""
        self._hdc(["fport", "rm", self.local_target])
        if self._add_forward(self.desired_remote):
            self.forward_remote = self.desired_remote
            return True
        if self._add_forward(self.fallback_remote):
            self.forward_remote = self.fallback_remote
            return True
        self.logger.warning("cast bridge: forward rebuild failed for both targets")
        return False

    # -- gRPC -----------------------------------------------------------

    def _build_stub(self):
        if self.grpc_stub_factory is not None:
            # 注入路径：channel 可以是 None（Fake 不需要真 channel）
            return self.grpc_stub_factory(self.channel)
        channel = self.channel
        if channel is None:
            channel = _open_channel(DEFAULT_TCP_HOST, self.local_port)
        return _default_stub_factory(channel)

    def _get_stub(self):
        if self.stub is None:
            self.stub = self._build_stub()
        return self.stub

    def request_idr_frame(self):
        """首个客户端接入时请求一次 IDR；恰好只调一次。"""
        if self._idr_requested:
            return False
        self._idr_requested = True
        try:
            self._get_stub().onRequestIDRFrame()
        except Exception as exc:
            self.logger.warning("cast bridge: onRequestIDRFrame failed: %s", exc)
        return True

    def _on_client_change(self, _count):
        self.last_client_activity = self.clock()

    def publish(self, payload):
        self.hub.publish(payload)

    # -- 流循环（退避 + 重启策略） ---------------------------------------

    def run_stream_loop(self, stop_event=None):
        """onStop 清场 → onStart 无超时流 → 逐条取 H.264 载荷广播。

        失败处理：指数退避重试（最多 max_attempts 次，退避 backoff 序列）；
        连续失败 >= RESTART_AFTER_CONSECUTIVE_FAILURES → 强制重启设备服务并重建转发。
        """
        attempts = 0
        consecutive_failures = 0
        frames = 0
        last_error = None
        stub = self._get_stub()

        while True:
            attempts += 1
            try:
                try:
                    stub.onStop()  # 清场，失败无害
                except Exception as exc:
                    self.logger.debug("cast bridge: onStop ignored: %s", exc)
                stream = stub.onStart()
                for response in stream:
                    payload = _extract_payload(response)
                    self.publish(payload)
                    frames += 1
                    if stop_event is not None and stop_event.is_set():
                        return StreamOutcome(STATUS_STOPPED, attempts, frames)
                return StreamOutcome(STATUS_COMPLETED, attempts, frames)
            except Exception as exc:
                last_error = exc
                consecutive_failures += 1
                if consecutive_failures >= RESTART_AFTER_CONSECUTIVE_FAILURES:
                    self.restart_device_service()
                    consecutive_failures = 0
                if attempts >= self.max_attempts:
                    return StreamOutcome(
                        STATUS_GAVE_UP, attempts, frames, repr(last_error)
                    )
                delay = self.backoff[min(attempts - 1, len(self.backoff) - 1)]
                self.sleep(float(delay))

    # -- 退出条件 --------------------------------------------------------

    def parent_alive(self):
        return pid_is_running(self.parent_pid)

    def check_exit(self, now=None):
        """返回退出原因（idle / parent_gone）或 None。"""
        if not self.parent_alive():
            return EXIT_PARENT_GONE
        if self.idle_timeout > 0 and self.hub.client_count == 0:
            current = self.clock() if now is None else now
            if current - self.last_client_activity >= self.idle_timeout:
                return EXIT_IDLE
        return None

    def watch_exit(self, poll_interval=0.02, timeout=None, abort=None):
        """循环监看退出条件，命中即返回原因（timeout 时返回 "timeout"）。"""
        deadline = None if timeout is None else self.clock() + timeout
        while True:
            if abort is not None and abort.is_set():
                return EXIT_STOPPED
            reason = self.check_exit()
            if reason is not None:
                return reason
            if deadline is not None and self.clock() >= deadline:
                return "timeout"
            time.sleep(poll_interval)

    # -- 组装 ------------------------------------------------------------

    def startup(self, skip_device_setup=False):
        """设备侧准备（可跳过）→ 建 stub → 起本机广播服务。"""
        if not skip_device_setup:
            self.ensure_service_running()
            self.ensure_forward()
        self._get_stub()
        self.hub.start()
        return self

    def run(self, skip_device_setup=False):
        """完整执行一次：startup → 流循环 → 收尾停广播。"""
        self.startup(skip_device_setup=skip_device_setup)
        try:
            return self.run_stream_loop()
        finally:
            self.hub.stop()

    def serve(self, skip_device_setup=False, poll_interval=0.02):
        """主循环：边收流边监看退出条件，返回 (outcome, exit_reason)。"""
        self.startup(skip_device_setup=skip_device_setup)
        stop_event = threading.Event()
        reason_box = {"value": None}

        def _watch():
            reason_box["value"] = self.watch_exit(
                poll_interval=poll_interval, abort=stop_event
            )
            stop_event.set()

        watcher = threading.Thread(target=_watch, name="cast-exit-watch", daemon=True)
        watcher.start()
        try:
            outcome = self.run_stream_loop(stop_event=stop_event)
        finally:
            stop_event.set()
            self.hub.stop()
        return outcome, reason_box["value"]


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def build_arg_parser():
    parser = argparse.ArgumentParser(
        description="华为官方投屏扩展 libscreen_casting.z.so 链路桥接（技术验证版）"
    )
    parser.add_argument(
        "--skip-device-setup",
        action="store_true",
        help="跳过设备端 so 检查/启动与 hdc fport（转发已手工建好时使用）",
    )
    parser.add_argument("--local-port", type=int, default=DEFAULT_LOCAL_PORT)
    parser.add_argument("--remote-port", type=int, default=DEFAULT_REMOTE_PORT)
    parser.add_argument("--socket-name", default=DEFAULT_SOCKET_NAME)
    parser.add_argument("--tcp-port", type=int, default=DEFAULT_TCP_PORT)
    parser.add_argument(
        "--idle-timeout",
        type=float,
        default=0.0,
        help="无客户端空闲多少秒后退出（0=不启用）",
    )
    return parser


def main(argv=None):
    args = build_arg_parser().parse_args(argv)
    bridge = CastBridge(
        local_port=args.local_port,
        remote_port=args.remote_port,
        socket_name=args.socket_name,
        tcp_port=args.tcp_port,
        idle_timeout=args.idle_timeout,
    )
    outcome = bridge.run(skip_device_setup=args.skip_device_setup)
    print(
        f"stream outcome: status={outcome.status} attempts={outcome.attempts} "
        f"frames={outcome.frames}"
    )
    if outcome.last_error:
        print(f"last error: {outcome.last_error}")
    return 0 if outcome.status == STATUS_COMPLETED else 2


if __name__ == "__main__":
    sys.exit(main())
