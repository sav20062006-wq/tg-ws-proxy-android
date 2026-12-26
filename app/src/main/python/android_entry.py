import asyncio
import importlib
import json
import random
import socket
import struct
import threading
import time
import urllib.request
from typing import Callable, Dict, Optional, Tuple

_loop: Optional[asyncio.AbstractEventLoop] = None
_thread: Optional[threading.Thread] = None
_stop_event = threading.Event()
_server: Optional[asyncio.base_events.Server] = None
_log_callback: Optional[Callable[[str], None]] = None
_traffic_bytes_in = 0
_traffic_bytes_out = 0
_traffic_lock = threading.Lock()
_dns_cache: Dict[str, Tuple[str, float]] = {}
_running = False
_listen_port = 1080
_core_loaded = False
_active_sockets = set()
_sockets_lock = threading.Lock()


def _emit_log(msg: str) -> None:
    ts = time.strftime("%H:%M:%S")
    line = f"[{ts}] {msg}"
    if _log_callback is not None:
        try:
            _log_callback(line)
        except Exception:
            pass


def _add_traffic(n_in: int = 0, n_out: int = 0) -> None:
    global _traffic_bytes_in, _traffic_bytes_out
    with _traffic_lock:
        _traffic_bytes_in += n_in
        _traffic_bytes_out += n_out


def get_traffic_stats() -> str:
    with _traffic_lock:
        return json.dumps({
            "in": _traffic_bytes_in,
            "out": _traffic_bytes_out,
            "running": _running,
            "port": _listen_port,
            "core_loaded": _core_loaded,
        })


def _probe_core_modules() -> bool:
    global _core_loaded
    try:
        importlib.import_module("proxy.config")
        importlib.import_module("proxy.tg_ws_proxy")
        _core_loaded = True
        _emit_log("Core bridge: proxy.config & proxy.tg_ws_proxy detected")
        return True
    except Exception as exc:
        _core_loaded = False
        _emit_log(f"Core bridge fallback (embedded SOCKS5+DPI): {exc}")
        return False


def resolve_doh(hostname: str, doh_url: str = "https://1.1.1.1/dns-query") -> Optional[str]:
    now = time.time()
    cached = _dns_cache.get(hostname)
    if cached and cached[1] > now:
        return cached[0]
    try:
        req = urllib.request.Request(
            f"{doh_url}?name={hostname}&type=A",
            headers={"Accept": "application/dns-json"},
        )
        with urllib.request.urlopen(req, timeout=5) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            for ans in data.get("Answer", []):
                if ans.get("type") == 1 and ans.get("data"):
                    ip = ans["data"]
                    _dns_cache[hostname] = (ip, now + 120.0)
                    return ip
    except Exception as exc:
        _emit_log(f"DoH error for {hostname}: {exc}")
    return None


def _tune_socket(sock: socket.socket, tcp_window: int = 0) -> None:
    try:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    except OSError:
        pass
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        if hasattr(socket, "TCP_KEEPIDLE"):
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPIDLE, 30)
        if hasattr(socket, "TCP_KEEPINTVL"):
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPINTVL, 10)
        if hasattr(socket, "TCP_KEEPCNT"):
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPCNT, 3)
    except OSError:
        pass
    if tcp_window > 0:
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, tcp_window)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, tcp_window)
        except OSError:
            pass


def _send_fragmented_client_hello(sock: socket.socket, data: bytes) -> None:
    idx = 0
    total = len(data)
    while idx < total:
        step = random.randint(1, 3)
        chunk = data[idx: idx + step]
        sock.sendall(chunk)
        idx += step
        if idx < total:
            time.sleep(random.uniform(0.001, 0.005))


async def _pipe(reader: asyncio.StreamReader, writer: asyncio.StreamWriter, is_inbound: bool) -> None:
    try:
        while not _stop_event.is_set():
            data = await reader.read(16384)
            if not data:
                break
            writer.write(data)
            await writer.drain()
            if is_inbound:
                _add_traffic(n_in=len(data))
            else:
                _add_traffic(n_out=len(data))
    except (ConnectionError, asyncio.CancelledError, OSError):
        pass
    finally:
        try:
            writer.close()
        except Exception:
            pass


async def _handle_socks5(
    reader: asyncio.StreamReader,
    writer: asyncio.StreamWriter,
    enable_dpi_frag: bool,
    enable_doh: bool,
    tcp_window: int,
) -> None:
    remote_writer = None
    raw_sock = None
    try:
        header = await reader.readexactly(2)
        ver, nmethods = header[0], header[1]
        if ver != 5:
            writer.close()
            return
        await reader.readexactly(nmethods)
        writer.write(b"\x05\x00")
        await writer.drain()

        req = await reader.readexactly(4)
        ver, cmd, _, atyp = req[0], req[1], req[2], req[3]
        if ver != 5 or cmd != 1:
            writer.write(b"\x05\x07\x00\x01\x00\x00\x00\x00\x00\x00")
            await writer.drain()
            writer.close()
            return

        if atyp == 1:
            dst_addr = socket.inet_ntoa(await reader.readexactly(4))
        elif atyp == 3:
            domain_len = (await reader.readexactly(1))[0]
            dst_addr = (await reader.readexactly(domain_len)).decode("utf-8", errors="ignore")
        elif atyp == 4:
            dst_addr = socket.inet_ntop(socket.AF_INET6, await reader.readexactly(16))
        else:
            writer.close()
            return

        dst_port = struct.unpack("!H", await reader.readexactly(2))[0]

        target_ip = dst_addr
        if atyp == 3 and enable_doh:
            resolved = await asyncio.get_running_loop().run_in_executor(None, resolve_doh, dst_addr)
            if resolved:
                target_ip = resolved

        _emit_log(f"DC connect {dst_addr}:{dst_port} -> {target_ip}")

        remote_reader, remote_writer = await asyncio.open_connection(target_ip, dst_port)
        raw_sock = remote_writer.get_extra_info("socket")
        if raw_sock is not None:
            _tune_socket(raw_sock, tcp_window=tcp_window)
            with _sockets_lock:
                _active_sockets.add(raw_sock)

        writer.write(b"\x05\x00\x00\x01\x00\x00\x00\x00\x00\x00")
        await writer.drain()

        if enable_dpi_frag:
            try:
                first_chunk = await asyncio.wait_for(reader.read(4096), timeout=2.0)
                if first_chunk:
                    if len(first_chunk) > 5 and first_chunk[0] == 0x16 and first_chunk[1] == 0x03 and raw_sock is not None:
                        await asyncio.get_running_loop().run_in_executor(
                            None, _send_fragmented_client_hello, raw_sock, first_chunk
                        )
                    else:
                        remote_writer.write(first_chunk)
                        await remote_writer.drain()
                    _add_traffic(n_out=len(first_chunk))
            except asyncio.TimeoutError:
                pass

        await asyncio.gather(
            _pipe(reader, remote_writer, is_inbound=False),
            _pipe(remote_reader, writer, is_inbound=True),
        )
    except Exception as exc:
        _emit_log(f"Session closed: {exc}")
    finally:
        if raw_sock is not None:
            with _sockets_lock:
                _active_sockets.discard(raw_sock)
        for w in (remote_writer, writer):
            if w is not None:
                try:
                    w.close()
                except Exception:
                    pass


async def _run_server(port: int, enable_dpi_frag: bool, enable_doh: bool, tcp_window: int) -> None:
    global _server, _running
    _probe_core_modules()
    _server = await asyncio.start_server(
        lambda r, w: _handle_socks5(r, w, enable_dpi_frag, enable_doh, tcp_window),
        host="127.0.0.1",
        port=port,
    )
    _running = True
    _emit_log(f"Listening 127.0.0.1:{port} (frag={enable_dpi_frag}, doh={enable_doh})")
    async with _server:
        while not _stop_event.is_set():
            await asyncio.sleep(0.5)
    _running = False
    _emit_log("Proxy stopped")


def start_proxy(
    port: int = 1080,
    enable_dpi_frag: bool = True,
    enable_doh: bool = True,
    tcp_window: int = 0,
    log_callback: Optional[Callable[[str], None]] = None,
) -> bool:
    global _loop, _thread, _log_callback, _listen_port
    if _thread is not None and _thread.is_alive():
        _emit_log("Proxy is already running")
        return True

    _stop_event.clear()
    _log_callback = log_callback
    _listen_port = int(port)

    def _runner() -> None:
        global _loop
        _loop = asyncio.new_event_loop()
        asyncio.set_event_loop(_loop)
        try:
            _loop.run_until_complete(_run_server(_listen_port, enable_dpi_frag, enable_doh, tcp_window))
        except Exception as exc:
            _emit_log(f"Fatal proxy error: {exc}")
        finally:
            try:
                _loop.close()
            except Exception:
                pass

    _thread = threading.Thread(target=_runner, name="TgWsProxyThread", daemon=True)
    _thread.start()
    return True


def stop_proxy() -> None:
    global _running
    _stop_event.set()
    with _sockets_lock:
        for sock in list(_active_sockets):
            try:
                sock.close()
            except Exception:
                pass
        _active_sockets.clear()
    if _loop is not None and _server is not None:
        try:
            _loop.call_soon_threadsafe(_server.close)
        except Exception:
            pass
    _running = False
    _emit_log("Stop signal sent")


def trigger_reconnect() -> None:
    _dns_cache.clear()
    closed = 0
    with _sockets_lock:
        for sock in list(_active_sockets):
            try:
                sock.close()
                closed += 1
            except Exception:
                pass
        _active_sockets.clear()
    _emit_log(f"Network switched: cleared DNS cache, closed {closed} stale sockets")
