#!/usr/bin/env python3
"""SyncBoard online relay (relay.copylee.cn). Standard library only.

Paired devices that can't reach each other on the LAN meet here. The relay never sees their
content: it splices two byte streams that already carry the end-to-end encrypted session
(protocol §3), after checking that both ends are signed in to the same copylee.cn account.

Every request is plain HTTP/1.1 behind Caddy (TLS ends there). The streaming endpoints answer
``101 Switching Protocols`` (``Upgrade: syncboard-relay``) and become raw byte streams:

* ``GET /v1/listen?pc=<pcId>`` — the PC's control stream. The relay writes plain frames
  (u32 length + JSON): ``{"t":"incoming","conn":<id>}`` and ``{"t":"ping"}``; the PC answers
  pings with ``{"t":"pong"}``.
* ``GET /v1/connect?pc=<pcId>`` — a phone asks for that PC; once the PC accepts, the stream is
  spliced to the PC's accept stream.
* ``GET /v1/accept?conn=<id>`` — the PC's half of an ``incoming`` connection.

Login (device-code flow, confirmed in the browser on copylee.cn) goes through the relay so the
apps never hold the client secret: ``POST /v1/login/start``, ``POST /v1/login/poll``,
``POST /v1/logout``, ``GET /v1/me``. Authenticated requests send ``Authorization: Bearer``.
"""

import asyncio
import datetime
import hashlib
import json
import logging
import os
import secrets
import signal
import struct
import time
import urllib.error
import urllib.request
from urllib.parse import parse_qs, urlsplit

log = logging.getLogger("relay")


def env_int(name, default):
    return int(os.environ.get(name, default))


HOST = os.environ.get("RELAY_HOST", "127.0.0.1")
PORT = env_int("RELAY_PORT", 18090)
HOMEPAGE = os.environ.get("HOMEPAGE_URL", "https://copylee.cn").rstrip("/")
SECRET = os.environ.get("SYNCBOARD_CLIENT_SECRET", "")
STATE_FILE = os.environ.get("RELAY_STATE", "/var/lib/syncboard-relay/usage.json")
# Abuse guards, not service tiers: an ordinary user never meets them.
DAILY_BYTES = env_int("RELAY_DAILY_MB", 20 * 1024) * 1024 * 1024
MAX_LISTENERS = env_int("RELAY_MAX_LISTENERS", 8)
MAX_PIPES = env_int("RELAY_MAX_PIPES", 24)
MAX_CONNECTIONS = env_int("RELAY_MAX_CONNECTIONS", 2000)
LOGIN_PER_IP = env_int("RELAY_LOGIN_PER_IP", 20)

ACCEPT_WAIT = 15
PING_EVERY = 30
CONTROL_IDLE = 90
PIPE_IDLE = 300
RECHECK_EVERY = 600
CACHE_FRESH = 300
CACHE_STALE = 6 * 3600
MAX_HEAD = 8192
MAX_BODY = 4096
ID_CHARS = set("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_")


class HttpError(Exception):
    def __init__(self, status, detail):
        super().__init__(detail)
        self.status, self.detail = status, detail


REASONS = {200: "OK", 202: "Accepted", 400: "Bad Request", 401: "Unauthorized", 403: "Forbidden",
           404: "Not Found", 405: "Method Not Allowed", 409: "Conflict", 410: "Gone",
           413: "Payload Too Large", 429: "Too Many Requests", 502: "Bad Gateway",
           503: "Service Unavailable", 504: "Gateway Timeout"}


# —— homepage (copylee.cn) ——

def homepage_call(path, body):
    """POST to the homepage's SyncBoard client API. Returns (status, json)."""
    req = urllib.request.Request(HOMEPAGE + "/api/syncboard" + path, data=json.dumps(body).encode(),
                                 method="POST", headers={"Content-Type": "application/json",
                                                         "X-Syncboard-Client-Secret": SECRET,
                                                         "User-Agent": "syncboard-relay"})
    try:
        with urllib.request.urlopen(req, timeout=10) as res:
            return res.status, json.loads(res.read() or b"{}")
    except urllib.error.HTTPError as e:
        try:
            value = json.loads(e.read() or b"{}")
        except ValueError:
            value = {}
        return e.code, value


async def homepage(path, body):
    try:
        return await asyncio.to_thread(homepage_call, path, body)
    except Exception as e:  # noqa: BLE001 - network trouble of any kind
        log.warning("homepage %s: %s", path, e)
        return 503, {"detail": "账户服务暂时不可用，请稍后重试"}


# —— state ——

class Relay:
    def __init__(self, introspect=None):
        self.introspect_fn = introspect or (lambda token: homepage("/introspect", {"token": token}))
        self.cache = {}            # token hash -> (identity, checked_at)
        self.listeners = {}        # (user, pc) -> Listener
        self.waiting = {}          # conn id -> Pending
        self.pipes = {}            # user -> count
        self.usage = {"day": "", "bytes": {}}
        self.logins = {}           # ip -> [timestamps]
        self.connections = 0
        self.load_usage()

    # usage is kept per UTC day and survives restarts
    def today(self):
        return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d")

    def load_usage(self):
        try:
            with open(STATE_FILE, encoding="utf-8") as f:
                value = json.load(f)
            if value.get("day") == self.today():
                self.usage = value
        except (OSError, ValueError):
            pass

    def save_usage(self):
        try:
            tmp = STATE_FILE + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(self.usage, f)
            os.replace(tmp, STATE_FILE)
        except OSError as e:
            log.warning("save usage: %s", e)

    def used(self, user):
        if self.usage["day"] != self.today():
            self.usage = {"day": self.today(), "bytes": {}}
        return self.usage["bytes"].get(user, 0)

    def add_usage(self, user, n):
        self.used(user)
        self.usage["bytes"][user] = self.usage["bytes"].get(user, 0) + n

    def over_quota(self, ident):
        return not ident.get("admin") and self.used(ident["user"]["id"]) >= DAILY_BYTES

    async def identify(self, token):
        if not token or len(token) > 200:
            raise HttpError(401, "请先登录")
        key = hashlib.sha256(token.encode()).hexdigest()
        cached = self.cache.get(key)
        now = time.time()
        if cached and now - cached[1] < CACHE_FRESH:
            return cached[0]
        status, value = await self.introspect_fn(token)
        if status == 200:
            if len(self.cache) > 10000:
                self.cache.clear()
            self.cache[key] = (value, now)
            return value
        if status in (401, 403):
            self.cache.pop(key, None)
            raise HttpError(401, value.get("detail") or "登录已失效，请重新登录")
        # The account service is down: keep serving devices it vouched for recently.
        if cached and now - cached[1] < CACHE_STALE:
            return cached[0]
        raise HttpError(503, "账户服务暂时不可用，请稍后重试")

    def login_allowed(self, ip):
        now = time.time()
        stamps = [t for t in self.logins.get(ip, []) if now - t < 600]
        if len(stamps) >= LOGIN_PER_IP:
            self.logins[ip] = stamps
            return False
        stamps.append(now)
        self.logins[ip] = stamps
        if len(self.logins) > 5000:
            self.logins = {k: v for k, v in self.logins.items() if v and now - v[-1] < 600}
        return True


class Listener:
    def __init__(self, writer, user, pc):
        self.writer, self.user, self.pc = writer, user, pc
        self.lock = asyncio.Lock()
        self.closed = asyncio.Event()

    async def send(self, value):
        data = json.dumps(value).encode()
        async with self.lock:
            self.writer.write(struct.pack(">I", len(data)) + data)
            await self.writer.drain()


class Pending:
    def __init__(self, user, pc):
        self.user, self.pc = user, pc
        self.future = asyncio.get_running_loop().create_future()


# —— HTTP ——

class Request:
    def __init__(self, method, target, headers, body):
        parts = urlsplit(target)
        self.method, self.path, self.headers, self.body = method, parts.path, headers, body
        self.query = {k: v[0] for k, v in parse_qs(parts.query).items()}

    @property
    def token(self):
        auth = self.headers.get("authorization", "")
        return auth[7:].strip() if auth.lower().startswith("bearer ") else ""

    @property
    def ip(self):
        return self.headers.get("x-real-ip", "")

    @property
    def upgrade(self):
        return self.headers.get("upgrade", "").lower() == "syncboard-relay"

    def json(self):
        try:
            value = json.loads(self.body or b"{}")
        except ValueError:
            raise HttpError(400, "请求格式错误") from None
        if not isinstance(value, dict):
            raise HttpError(400, "请求格式错误")
        return value


async def read_request(reader):
    head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 15)
    if len(head) > MAX_HEAD:
        raise HttpError(413, "请求头过大")
    lines = head.decode("latin-1").split("\r\n")
    try:
        method, target, _ = lines[0].split(" ", 2)
    except ValueError:
        raise HttpError(400, "请求格式错误") from None
    headers = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    length = int(headers.get("content-length", "0") or 0)
    if length > MAX_BODY:
        raise HttpError(413, "请求过大")
    body = await asyncio.wait_for(reader.readexactly(length), 15) if length else b""
    return Request(method, target, headers, body)


async def respond(writer, status, value):
    body = json.dumps(value, ensure_ascii=False).encode()
    writer.write((f"HTTP/1.1 {status} {REASONS.get(status, 'Status')}\r\n"
                  "Content-Type: application/json; charset=utf-8\r\n"
                  f"Content-Length: {len(body)}\r\nCache-Control: no-store\r\n"
                  "Connection: close\r\n\r\n").encode() + body)
    await writer.drain()


async def switch(writer):
    writer.write(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: syncboard-relay\r\n"
                 b"Connection: Upgrade\r\n\r\n")
    await writer.drain()


def valid_id(value, name):
    if not value or len(value) > 64 or not set(value) <= ID_CHARS:
        raise HttpError(400, f"{name} 无效")
    return value


def close(writer):
    try:
        writer.close()
    except Exception:  # noqa: BLE001
        pass


# —— handlers ——

class Server:
    def __init__(self, relay):
        self.relay = relay

    async def handle(self, reader, writer):
        r = self.relay
        r.connections += 1
        try:
            if r.connections > MAX_CONNECTIONS:
                raise HttpError(503, "中继繁忙，请稍后重试")
            req = await read_request(reader)
            await self.route(req, reader, writer)
        except HttpError as e:
            try:
                await respond(writer, e.status, {"detail": e.detail})
            except Exception:  # noqa: BLE001
                pass
        except (asyncio.TimeoutError, asyncio.IncompleteReadError, asyncio.LimitOverrunError,
                ConnectionError):
            pass
        except Exception:  # noqa: BLE001
            log.exception("request failed")
        finally:
            r.connections -= 1
            close(writer)

    async def route(self, req, reader, writer):
        key = (req.method, req.path)
        if key == ("GET", "/healthz"):
            return await respond(writer, 200, {"ok": True, "listeners": len(self.relay.listeners),
                                               "pipes": sum(self.relay.pipes.values())})
        if key == ("POST", "/v1/login/start"):
            return await self.login_start(req, writer)
        if key == ("POST", "/v1/login/poll"):
            body = req.json()
            code = str(body.get("device_code", ""))[:128]
            status, value = await homepage("/link/poll", {"device_code": code})
            return await respond(writer, status, value)
        if key == ("POST", "/v1/logout"):
            if req.token:
                await homepage("/revoke", {"token": req.token})
                self.relay.cache.pop(hashlib.sha256(req.token.encode()).hexdigest(), None)
            return await respond(writer, 200, {"ok": True})
        if key == ("GET", "/v1/me"):
            ident = await self.relay.identify(req.token)
            used = self.relay.used(ident["user"]["id"])
            return await respond(writer, 200, {"user": ident["user"], "device": ident.get("device"),
                                               "used_today": used,
                                               "daily_limit": None if ident.get("admin") else DAILY_BYTES})
        if req.method == "GET" and req.path in ("/v1/listen", "/v1/connect", "/v1/accept"):
            if not req.upgrade:
                raise HttpError(400, "需要 Upgrade: syncboard-relay")
            ident = await self.relay.identify(req.token)
            if req.path == "/v1/listen":
                return await self.listen(req, reader, writer, ident)
            if req.path == "/v1/connect":
                return await self.connect(req, reader, writer, ident)
            return await self.accept(req, reader, writer, ident)
        raise HttpError(404, "没有这个接口")

    async def login_start(self, req, writer):
        if not self.relay.login_allowed(req.ip):
            raise HttpError(429, "登录请求过多，请稍后再试")
        body = req.json()
        name = str(body.get("name", "")).strip()[:60] or "SyncBoard"
        platform = body.get("platform") if body.get("platform") in ("windows", "android") else "windows"
        status, value = await homepage("/link/start", {"name": name, "platform": platform})
        await respond(writer, status, value)

    async def listen(self, req, reader, writer, ident):
        r = self.relay
        user = ident["user"]["id"]
        pc = valid_id(req.query.get("pc"), "pc")
        key = (user, pc)
        old = r.listeners.get(key)
        if not old and sum(1 for u, _ in r.listeners if u == user) >= MAX_LISTENERS:
            raise HttpError(429, "这个账户在线的电脑太多了")
        await switch(writer)
        me = Listener(writer, user, pc)
        r.listeners[key] = me
        if old:
            old.closed.set()
            close(old.writer)
        log.info("listen user=%s pc=%s", user[:8], pc[:8])
        token = req.token

        async def pinger():
            last_check = time.time()
            try:
                while True:
                    await asyncio.sleep(PING_EVERY)
                    await me.send({"t": "ping"})
                    if time.time() - last_check > RECHECK_EVERY:
                        last_check = time.time()
                        await r.identify(token)
            except (HttpError, ConnectionError):
                # Signed out, revoked or gone: end the control stream; the PC reconnects
                # (and learns why from the next listen request).
                close(writer)

        task = asyncio.create_task(pinger())
        try:
            while not me.closed.is_set():
                head = await asyncio.wait_for(reader.readexactly(4), CONTROL_IDLE)
                (n,) = struct.unpack(">I", head)
                if n > MAX_BODY:
                    break
                await asyncio.wait_for(reader.readexactly(n), 15)
        except (asyncio.TimeoutError, asyncio.IncompleteReadError, ConnectionError):
            pass
        finally:
            task.cancel()
            if r.listeners.get(key) is me:
                del r.listeners[key]
            log.info("listen closed user=%s pc=%s", user[:8], pc[:8])

    async def connect(self, req, reader, writer, ident):
        r = self.relay
        user = ident["user"]["id"]
        pc = valid_id(req.query.get("pc"), "pc")
        listener = r.listeners.get((user, pc))
        if not listener:
            raise HttpError(404, "这台电脑没有在线（需要电脑端也登录同一个账户并开启在线中继）")
        if r.over_quota(ident):
            raise HttpError(429, "今天的中继流量已用完，明天自动恢复")
        if r.pipes.get(user, 0) >= MAX_PIPES:
            raise HttpError(429, "同时连接太多了")
        conn = secrets.token_urlsafe(18)
        pending = Pending(user, pc)
        r.waiting[conn] = pending
        try:
            await listener.send({"t": "incoming", "conn": conn})
            other = await asyncio.wait_for(asyncio.shield(pending.future), ACCEPT_WAIT)
        except (asyncio.TimeoutError, ConnectionError):
            if pending.future.done():
                # The PC accepted just as we gave up: release its half.
                pending.future.result()[2].set_result(None)
            else:
                pending.future.cancel()
            raise HttpError(504, "电脑没有响应") from None
        finally:
            r.waiting.pop(conn, None)
        o_reader, o_writer, done = other
        try:
            await switch(writer)
            await self.pipe(ident, reader, writer, o_reader, o_writer)
        finally:
            done.set_result(None)

    async def accept(self, req, reader, writer, ident):
        r = self.relay
        conn = req.query.get("conn", "")
        pending = r.waiting.get(conn)
        if not pending or pending.user != ident["user"]["id"] or pending.future.done():
            raise HttpError(404, "连接已失效")
        await switch(writer)
        done = asyncio.get_running_loop().create_future()
        pending.future.set_result((reader, writer, done))
        # The phone's handler runs the splice; keep this connection open until it ends.
        await done

    async def pipe(self, ident, a_reader, a_writer, b_reader, b_writer):
        r = self.relay
        user = ident["user"]["id"]
        limited = not ident.get("admin")
        r.pipes[user] = r.pipes.get(user, 0) + 1

        async def copy(src, dst):
            while True:
                data = await asyncio.wait_for(src.read(65536), PIPE_IDLE)
                if not data:
                    break
                r.add_usage(user, len(data))
                if limited and r.used(user) > DAILY_BYTES:
                    break
                dst.write(data)
                await dst.drain()

        tasks = [asyncio.create_task(copy(a_reader, b_writer)), asyncio.create_task(copy(b_reader, a_writer))]
        try:
            await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        finally:
            for t in tasks:
                t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            close(a_writer)
            close(b_writer)
            r.pipes[user] -= 1
            if not r.pipes[user]:
                del r.pipes[user]


async def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    if len(SECRET) < 32:
        raise SystemExit("SYNCBOARD_CLIENT_SECRET is not set")
    relay = Relay()
    server = await asyncio.start_server(Server(relay).handle, HOST, PORT, limit=MAX_HEAD * 2)
    log.info("relay on %s:%s", HOST, PORT)
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGTERM, signal.SIGINT):
        loop.add_signal_handler(sig, stop.set)

    async def saver():
        while True:
            await asyncio.sleep(60)
            relay.save_usage()

    task = asyncio.create_task(saver())
    async with server:
        await stop.wait()
    task.cancel()
    relay.save_usage()


if __name__ == "__main__":
    asyncio.run(main())
