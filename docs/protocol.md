# SyncBoard protocol v1

Two peers: the **PC** (listens) and the **phone** (connects). Everything goes over one TCP
connection to port `53317`. UDP `53317` is used only for LAN discovery.

All integers are big-endian. `b64` is standard base64 with padding; `b64url` is URL-safe
base64 without padding.

## 1. Plain frames (before encryption)

```
u32 len | len bytes of UTF-8 JSON
```

`len` ≤ 64 KiB. The first frame on a connection decides its purpose: `pair` or `hello`.

## 2. Pairing

Purpose: agree on a 32-byte pre-shared key (`psk`) and remember each other's device id.
After pairing the connection is closed; the phone reconnects with a session (§3).

```
C → S  {"t":"pair","v":1,"mode":"qr"|"code","id":..,"name":..,"platform":"android",
        "pub":b64(P-256 uncompressed, 65 B),"nonce":b64(32 B)}
S → C  {"t":"pair","v":1,"id":..,"name":..,"platform":"windows","pub":..,"nonce":..}
```

* `shared` = ECDH(P-256) x-coordinate, 32 bytes.
* `th` = SHA-256(pubC ‖ pubS ‖ nonceC ‖ nonceS).

**QR mode.** The PC shows a QR code with
`syncboard://pair?v=1&h=<ip>,<ip>&p=53317&id=<pcId>&n=<name>&t=<b64url token, 32 B>`.
The token is single-use and expires after 5 minutes.

```
C → S  {"t":"pair_proof","mac":b64(HMAC-SHA256(token, "client" ‖ th))}
S → C  {"t":"pair_ok","mac":b64(HMAC-SHA256(token, "server" ‖ th))}   or {"t":"pair_rejected"}
```

The phone verifies the server MAC; that proves it is talking to the PC that showed the QR code.
`psk` = HKDF-SHA256(ikm = shared ‖ token, salt = th, info = "syncboard/v1/psk", 32).

**Code mode** (manual IP / discovery). Both sides show
`code` = (u32 of SHA-256("syncboard/v1/code" ‖ th)[0..4]) mod 1 000 000, as 6 digits.
The user accepts on the PC (timeout 120 s):

```
S → C  {"t":"pair_ok"}   or {"t":"pair_rejected"}
```

`psk` = HKDF-SHA256(ikm = shared, salt = th, info = "syncboard/v1/psk", 32).

## 3. Session

```
C → S  {"t":"hello","v":1,"id":<phoneId>,"nonce":b64(32 B)}
S → C  {"t":"hello","v":1,"id":<pcId>,"nonce":b64(32 B)}  or {"t":"error","code":"unknown_device"}
```

`k` = HKDF-SHA256(ikm = psk, salt = nonceC ‖ nonceS, info = "syncboard/v1/session", 64).
`k[0..32]` encrypts C→S and `k[32..64]` encrypts S→C.

From here on every record is:

```
u32 len | AES-256-GCM ciphertext+tag (len bytes, ≤ 1 MiB + 16)
```

The nonce is 4 zero bytes followed by a u64 per-direction counter that starts at 0. There is
no AAD. A failed decryption closes the connection.

Each plaintext is a message:

```
u32 hlen | hlen bytes JSON header | body bytes (rest)
```

The first message in each direction is `{"t":"auth","name":..,"platform":..}`. Successfully
decrypting it proves the peer knows `psk`. Each side sends its `auth` right after deriving the
keys, without waiting for the other's, so both sides always receive one.

**Stale pairings.** Nothing new goes on the wire for these; each side detects them on its own,
so older peers interoperate (they just keep retrying as before):

- The phone checks the `id` in the PC's `hello` against the PC id it paired with. A different
  id means another PC, or the same PC after its config was reset, now answers at that
  address. If no known address or LAN discovery (§5) reaches the right id, the phone treats it
  like `unknown_device` and asks the user to pair again.
- If the peer's `auth` record fails AES-GCM authentication (as opposed to a closed or timed-out
  connection), the two sides hold different `psk`s for each other: one of them was re-paired
  without the other. The PC reports a `keyMismatch` for that phone, the phone shows the PC as
  needing re-pairing, and it retries only every 60 s. Pairing again (§2) replaces the psk on
  both sides.

## 4. Messages

| `t` | header fields | body | notes |
|---|---|---|---|
| `ping` / `pong` | — | — | ping every 30 s; drop the connection after 90 s of silence |
| `clip.text` | `id`, `hash` | UTF-8 text | ≤ 1 MiB |
| `clip.image` | `id`, `hash`, `mime`, `size` | — | followed by `chunk`s, then `end` |
| `file.offer` | `id`, `name`, `size`, `dir`? | — | `dir`: a phone folder chosen in the PC's file manager (§8) |
| `file.accept` / `file.reject` / `file.cancel` | `id` | — | |
| `chunk` | `id`, `seq` | ≤ 256 KiB | belongs to a `clip.image` or accepted `file.offer` |
| `end` | `id`, `sha256` (hex) | — | receiver verifies |
| `service.stop` | — | — | PC → phone: the daemon exits (user turned the phone service off) |
| `unpaired` | — | — | either way: the sender removed the other side, which deletes it too and closes the connection |

* `id` is a random 16-hex-char string.
* `hash` is the hex SHA-256 of the content: UTF-8 text or image bytes.
* Images are always sent as PNG, up to 20 MiB.
* File senders stream `chunk`s only after `file.accept`. Received files are stored in the
  platform's `Download/SyncBoard` folder.

### Echo suppression

When a peer writes remote content into its own clipboard, it records that content's hash, plus
the clipboard sequence number on Windows. The next local clipboard change is not sent if it
matches either one. Received `id`s are de-duplicated with a small LRU.

## 5. Discovery (UDP 53317)

```
phone → broadcast  {"t":"discover","v":1,"id":<phoneId>}
PC → phone (unicast) {"t":"here","v":1,"id":<pcId>,"name":..,"port":53317}
```

The phone uses replies both to list PCs for code pairing and to refresh the address of an
already paired PC.

## 6. Wake after reboot

Without root, the phone daemon dies when the phone reboots. If the app holds
WRITE_SECURE_SETTINGS (granted over adb during setup), it turns wireless debugging on at boot
and tells the PC its adb port with a single plain frame on TCP 53317:

```
{"t":"adb_wake","v":1,"id":<phoneId>,"port":<adb tls port>,"ts":<unix seconds>,
 "mac":b64(HMAC-SHA256(psk, "wake" ‖ port ‖ ts))}
```

`port` and `ts` are written as decimal strings inside the MAC. The PC accepts `ts` within
±300 s, runs `adb connect <phone ip>:<port>` with the key it already paired, and starts the
daemon. It answers with one plain frame before closing: `{"t":"wake_ok"}`, or
`{"t":"wake_rejected","code":"unknown_device"|"bad_request"}`. `unknown_device` means the PC
removed this phone; the app drops that PC from its cached wake list. Older PCs close without
answering, which the app treats as `wake_ok`.

## 7. The pairing QR

The PC's 添加手机 step shows one QR in Android's wireless-debugging format:

```
WIFI:T:ADB;S:sb-<ip1>-<ip2>...-<random>;P:<token>;;
```

`<ipN>` are the PC's IPv4 addresses as 8 lowercase hex digits (at most four); `<token>` is a
fresh QR pairing token (base64url, as `t` in §2, valid for 5 minutes). The same code serves
both ways in:

- **Phone service not running.** Android's wireless-debugging scanner (使用二维码配对设备) uses
  `S` as the pairing service name and `P` as the password. The PC finds the phone's
  `_adb-tls-pairing._tcp` service named `S`, runs `adb pair` and `adb connect`, and starts the
  daemon with a fresh `syncboard://pair` URI (§2).
- **Phone service running.** The SyncBoard app's scanner reads the hosts from `S` and the token
  from `P`, and pairs as with `syncboard://pair?h=<hosts>&p=53317&t=<token>`.

On networks that drop multicast between devices, the PC never sees the phone's mDNS. While the
user scans, the app watches its own phone's `_adb-tls-pairing._tcp` services; on one named
`sb-...` it decodes the hosts and sends one plain frame to TCP 53317:

```
{"t":"adb_pair","v":1,"name":<S>,"pair_port":<port>,"connect_port":<adb tls port>|null}
```

The PC answers `{"t":"ok"}` and, if `name` is the QR it is showing, pairs with
`<sender ip>:<pair_port>` using its own password. The frame carries no secret: adb pairing still
needs the password from the QR.

## 8. File manager

The PC browses and changes the phone's shared storage over the session (§3). Requests:

```
PC → phone  {"t":"fs","rid":<id>,"op":<op>, ...args}
phone → PC  {"t":"fs.res","rid":<id>,"ok":true, ...}   body: op-specific
            {"t":"fs.res","rid":<id>,"ok":false,"error":<message for the user>}
```

The phone only accepts paths under `/storage` (and `/sdcard`), after resolving `..` and symlinks.
Phones without this section never answer; the PC gives up after a few seconds.

| `op` | args | reply |
|---|---|---|
| `roots` | — | `home`, `volumes`: `[{name, path, total, free}]` |
| `list` | `path`, `offset` | body: JSON `[{n, d, s, m}]` (name, is folder, size or item count, mtime ms); `next` when more pages remain |
| `walk` | `path`, `offset` | body: JSON `[{p, d, s}]`, every file and folder below `path` (relative paths), paged like `list` |
| `mkdir` | `path` | |
| `rename` | `path`, `to` | |
| `delete` | `paths` | recursive, permanent |
| `copy` / `move` | `paths`, `dir` | names that exist get ` (n)` appended |
| `thumb` | `path`, `px` | body: JPEG preview of an image or video |
| `pull` | `path` | see below |

**Pull** (phone → PC): the reply is `{"t":"fs.res","rid","ok":true,"size","name"}` followed by `chunk`s
and an `end` with the same id as `rid` (as in §4). Either side stops it with `file.cancel`; the
phone confirms a PC's cancel with its own `file.cancel`.

**Push** (PC → phone): a `file.offer` with `dir` set. The phone accepts it whatever its
自动接收文件 setting is (the user chose the folder on the PC) and stores it there under a free name.

### 8.1 The other way: a device browses the PC

File-manager apps that pair like a phone (TwinFile) send the same `fs` requests to the PC.
They add `"app":"twinfile"` to their `pair` frame (§2); the PC stores it with the peer and then
sends them no clipboard, doesn't try adb on them and hides the phone controls. Older PCs ignore
the field.

The PC answers only while 允许已配对设备浏览这台电脑的文件 is on (off by default); otherwise
every request gets `ok:false` with an explanation, and uploads get `file.reject`.

Paths are the PC's native absolute paths (`C:\Users\a`). UNC paths (`\\server\x`), device paths
(`\\?\`, `\\.\`) and `..` are refused.

| `op` | args | reply |
|---|---|---|
| `roots` | — | `home`, `volumes`: `[{name, path, total, free, kind}]`, `kind` = `drive` or `place` (Desktop, Downloads…) |
| `list` | `path`, `offset` | body: JSON `[{n, d, s, m, h}]`; `s` is 0 for folders, `h` = hidden/system; sorted by name; `next` as in §8 |
| `walk` | `path`, `offset` | as in §8 |
| `stat` | `path` | `e`: `{n, d, s, m, h}`, or `null` when the path doesn't exist |
| `mkdir` | `path` | |
| `create` | `path` | new empty file; fails if the name is taken |
| `rename` | `path`, `to` | `to` is a full path; fails if it exists (a case-only change is fine) |
| `delete` | `paths` | to the Recycle Bin; drive roots are refused |
| `copy` / `move` | `paths`, `dir` | names that exist get ` (n)` appended |
| `setmtime` | `path`, `m` (ms) | |
| `thumb` | `path`, `px` | body: JPEG from Explorer's thumbnail handlers; `ok:false` for files that only have an icon |
| `pull` | `path` | `fs.res` with `size`, `name`, `m`, then `chunk`s and `end` with `id` = `rid`. The device stops it with `file.cancel`; the PC confirms with its own `file.cancel` |

**Upload** (device → PC folder): `file.offer` with `dir` and optionally `mtime` (ms). The PC
accepts into `dir` under a free name, or rejects with `file.reject` + `error`. After a good
`end` it answers `{"t":"file.done","id","path"}` (where the file landed); after a hash mismatch
`{"t":"file.failed","id","error"}`. Uploads without `dir` keep their old meaning (§4).

## 9. Phone controls

The same request format as §8, with these ops (no body):

| `op` | args | reply |
|---|---|---|
| `status` | — | `model`, `android`, `battery` (0–100), `charging`, `full`, `temp` (°C), `storageTotal`, `storageFree` |
| `ring` | `stop`? | starts (or stops) a loud tone on the alarm stream for up to 60 s, alarm volume restored after |
| `media` | `action`: `playPause`, `next`, `previous`, `volumeUp`, `volumeDown`, `mute`, `lock` | volume actions reply `volume`, `max` (media stream) |
| `open` | `url` (http/https) | opens it on the phone |

Phone → PC, no reply:

| `t` | fields | |
|---|---|---|
| `open.url` | `url` | open an http(s) link in the PC's browser (share sheet 在电脑上打开) |

## 10. Text messages

The phone daemon (shell holds `READ_SMS`) checks the newest SMS inbox id every 3 s (Android 16
refuses content observers from the daemon) and, per the phone's settings, sends one of:

| `t` | fields | when |
|---|---|---|
| `sms.code` | `code`, `source`?, `ts` | 短信验证码同步 (default on): a new message that carries a verification code. Only the code and the sender's 【签名】 leave the phone |
| `sms.new` | `from`, `body` (≤ 4000 chars), `code`?, `source`?, `ts` | 新短信在电脑上提醒 (default off): every new message |

Messages older than 10 minutes when seen (restored backups) are skipped. The PC copies `code`
to its clipboard and shows a Windows notification, each per its own settings.

5G messages (RCS) are not in the SMS database; with 手机通知同步 on, the messaging app's
notification stands in for them (a code becomes `sms.code`; other text becomes `sms.new` when
新短信在电脑上提醒 is on and the inbox didn't have it within 5 s).

## 11. Phone notifications

With 手机通知同步 on, the daemon grants the app's `NotificationListenerService` notification
access (`cmd notification allow_listener`); the listener hands each new notification to the daemon
over the local IPC socket, and the daemon sends:

| `t` | fields | |
|---|---|---|
| `notif` | `pkg`, `app` (label), `title`, `text` (≤ 2000 chars), `ts` | shown as a Windows notification |

Ongoing, foreground-service and group-summary notifications, and updates that change nothing,
are skipped.

## 12. Other apps on the phone (TwinFile)

Not part of the wire protocol: the phone service's local port (127.0.0.1:53318, frames are
u32 length + JSON) also serves apps the user approved, so they can use its PC sessions and its
shell-user rights without pairing again.

- **Approval.** The app starts `app.syncboard.action.AUTHORIZE_CLIENT` for a result. SyncBoard
  reads the caller from `getCallingPackage()`, asks the user, and tells the daemon
  `{"cmd":"authorizeClient","pkg","uid"}`. The daemon keeps `pkg → uid` in its config and
  accepts a connection when its uid (from `/proc/net/tcp`) still belongs to that package.
  Revoked in 设置 → 已授权的应用 (`revokeClient`).
- **Unapproved callers** get `{"event":"denied"}` and the connection closes.
- **Requests** (one per connection; raw data travels as u32 length + bytes, length 0 ends a stream):

| Request | Reply |
|---|---|
| `{"cmd":"hello"}` | `{"event":"hello","version"}` |
| `{"cmd":"pcs"}` | `{"pcs":[{id,name}]}`, PCs with a live session |
| `{"cmd":"pcFs","pc","req":{op,…},"timeout"}` | the PC's `fs.res` header, then u32 + body (§8.1) |
| `{"cmd":"pcPull","pc","path"}` | `{"ok","size"}`, chunks, empty chunk, `{"ok","error"}` after the hash check |
| `{"cmd":"pcPush","pc","dir","name","size","mtime"}` | `{"ok"}` once the PC accepts; the app sends chunks and an empty one; `{"ok","error"}` after `file.done`/`file.failed` |
| `{"cmd":"exec","argv":[…],"stdin"}` | `{"ok"}`, stdin chunks from the app when asked, stdout chunks, empty chunk, `{"exit","err"}` |

The PC still decides about browsing (`allow_remote_browse`, §8.1).

## 13. Online relay (relay.copylee.cn)

When a phone can't reach its PC on the LAN, both can meet at `relay.copylee.cn`. The relay only
splices two byte streams; the session on them is the ordinary one (§3), so it carries ciphertext
it can't read or change. Pairing (§2), wake (§6) and the adb helpers stay LAN-only.

Both sides sign in to the same copylee.cn account. Requests are HTTP/1.1 over TLS (no ALPN: the
streams use `Upgrade`, which HTTP/2 doesn't have) with `Authorization: Bearer <token>`.

**Login** (device code, confirmed in a browser):

| Request | Reply |
|---|---|
| `POST /v1/login/start` `{name, platform}` | `{device_code, user_code, url, expires_in, interval}`; the app opens `url` (`https://copylee.cn/account?device=<user_code>`) |
| `POST /v1/login/poll` `{device_code}` | 202 `{pending}` until the user allows it, then 200 `{token, user:{id,name,email}}`; 403 denied, 410 expired |
| `POST /v1/logout` (bearer) | revokes the token |
| `GET /v1/me` (bearer) | `{user, device, used_today, daily_limit}` |

Tokens last until the user signs the device out in 账户设置 → SyncBoard 设备, changes the password,
or the account is disabled. A refused token is answered with 401; the app then asks to sign in again.

**Streams.** Each is `GET` with `Connection: Upgrade` and `Upgrade: syncboard-relay`; `101` makes
the connection a raw byte stream, anything else is a JSON `{detail}` error.

- PC: `GET /v1/listen?pc=<pcId>` while signed in and 在线中继 is on. The relay writes plain frames
  (§1): `{"t":"incoming","conn"}` and `{"t":"ping"}` every 30 s, answered with `{"t":"pong"}`. A
  newer `listen` for the same PC replaces the older one.
- Phone: `GET /v1/connect?pc=<pcId>` after the LAN (known addresses, then discovery) fails. 404 =
  the PC isn't listening under this account (retry after 30 s), 429 = a limit, 504 = the PC didn't accept.
- PC, on `incoming`: `GET /v1/accept?conn=<id>`; after its `101` the relay answers the phone's
  `101` and joins the two. The phone then runs §3 from `hello` as usual.

While relayed, the phone checks the LAN every 45 s and drops the relay as soon as the PC answers
there, so the connection goes back to direct. The PC shows the phone's address as `中继`.

Limits per account (abuse guards): 20 GiB a day of relayed traffic, 8 listening PCs, 24 relayed
sessions at once. Administrators have no daily limit.
