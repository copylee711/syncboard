"""End-to-end checks of the relay over real sockets: python -m unittest -v test_relay"""

import asyncio
import json
import os
import struct
import tempfile
import unittest

os.environ.setdefault("RELAY_STATE", os.path.join(tempfile.mkdtemp(), "usage.json"))
import relay  # noqa: E402

USERS = {"tok-alice-pc": "alice", "tok-alice-phone": "alice", "tok-bob": "bob"}


async def fake_introspect(token):
    if token in USERS:
        return 200, {"user": {"id": USERS[token], "name": USERS[token]}, "admin": False}
    return 401, {"detail": "登录已失效"}


async def http(port, method, path, token=None, upgrade=False, body=None):
    reader, writer = await asyncio.open_connection("127.0.0.1", port)
    data = json.dumps(body).encode() if body is not None else b""
    head = f"{method} {path} HTTP/1.1\r\nHost: relay\r\nContent-Length: {len(data)}\r\n"
    if token:
        head += f"Authorization: Bearer {token}\r\n"
    if upgrade:
        head += "Connection: Upgrade\r\nUpgrade: syncboard-relay\r\n"
    writer.write(head.encode() + b"\r\n" + data)
    await writer.drain()
    status_head = await reader.readuntil(b"\r\n\r\n")
    status = int(status_head.split(b" ")[1])
    return status, reader, writer


async def read_frame(reader):
    (n,) = struct.unpack(">I", await reader.readexactly(4))
    return json.loads(await reader.readexactly(n))


class RelayTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.relay = relay.Relay(introspect=fake_introspect)
        self.server = await asyncio.start_server(relay.Server(self.relay).handle, "127.0.0.1", 0)
        self.port = self.server.sockets[0].getsockname()[1]

    async def asyncTearDown(self):
        self.server.close()

    async def test_splices_phone_to_pc(self):
        status, ctl_r, ctl_w = await http(self.port, "GET", "/v1/listen?pc=pc1", "tok-alice-pc", True)
        self.assertEqual(status, 101)

        async def pc_side():
            frame = await read_frame(ctl_r)
            self.assertEqual(frame["t"], "incoming")
            st, r, w = await http(self.port, "GET", f"/v1/accept?conn={frame['conn']}", "tok-alice-pc", True)
            self.assertEqual(st, 101)
            w.write(await r.readexactly(5) + b" back")
            await w.drain()
            return r, w

        pc = asyncio.create_task(pc_side())
        status, r, w = await http(self.port, "GET", "/v1/connect?pc=pc1", "tok-alice-phone", True)
        self.assertEqual(status, 101)
        w.write(b"hello")
        await w.drain()
        self.assertEqual(await r.readexactly(10), b"hello back")
        pr, pw = await pc
        w.close()
        self.assertEqual(await pr.read(), b"")
        self.assertGreaterEqual(self.relay.used("alice"), 15)
        ctl_w.close()

    async def test_other_account_and_offline_pc_are_refused(self):
        status, _, ctl_w = await http(self.port, "GET", "/v1/listen?pc=pc1", "tok-alice-pc", True)
        self.assertEqual(status, 101)
        status, _, w = await http(self.port, "GET", "/v1/connect?pc=pc1", "tok-bob", True)
        self.assertEqual(status, 404)
        status, _, _ = await http(self.port, "GET", "/v1/connect?pc=pc2", "tok-alice-phone", True)
        self.assertEqual(status, 404)
        status, _, _ = await http(self.port, "GET", "/v1/connect?pc=pc1", "bad-token", True)
        self.assertEqual(status, 401)
        status, _, _ = await http(self.port, "GET", "/v1/connect?pc=pc1", "tok-alice-phone")
        self.assertEqual(status, 400)
        # An accept for a connection nobody asked for.
        status, _, _ = await http(self.port, "GET", "/v1/accept?conn=nope", "tok-alice-pc", True)
        self.assertEqual(status, 404)
        ctl_w.close()

    async def test_pc_that_never_accepts_times_out(self):
        relay.ACCEPT_WAIT = 0.3
        try:
            status, ctl_r, ctl_w = await http(self.port, "GET", "/v1/listen?pc=pc1", "tok-alice-pc", True)
            status, _, _ = await http(self.port, "GET", "/v1/connect?pc=pc1", "tok-alice-phone", True)
            self.assertEqual(status, 504)
            self.assertEqual(self.relay.waiting, {})
            ctl_w.close()
        finally:
            relay.ACCEPT_WAIT = 15

    async def test_quota(self):
        status, ctl_r, ctl_w = await http(self.port, "GET", "/v1/listen?pc=pc1", "tok-alice-pc", True)
        self.relay.add_usage("alice", relay.DAILY_BYTES)
        status, _, _ = await http(self.port, "GET", "/v1/connect?pc=pc1", "tok-alice-phone", True)
        self.assertEqual(status, 429)
        ctl_w.close()

    async def test_newer_listen_replaces_older(self):
        _, r1, _ = await http(self.port, "GET", "/v1/listen?pc=pc1", "tok-alice-pc", True)
        _, _, w2 = await http(self.port, "GET", "/v1/listen?pc=pc1", "tok-alice-pc", True)
        self.assertEqual(await r1.read(), b"")
        self.assertEqual(len(self.relay.listeners), 1)
        w2.close()


if __name__ == "__main__":
    unittest.main()
