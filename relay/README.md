# SyncBoard 在线中继

`relay.py` 是 `relay.copylee.cn` 的服务端：只用 Python 标准库，转发两端已经端到端加密的会话字节流，
并经主站（copylee.cn）校验两端登录的是同一个账户。协议见 [docs/protocol.md §13](../docs/protocol.md)。

## 部署拓扑

```
App ──TLS──▶ gz Caddy (relay.copylee.cn, 仅 DNS 不经 ESA)
              └─ reverse_proxy 127.0.0.1:18082 ──SSH 反向隧道──▶ xa 127.0.0.1:18090 relay.py
relay.py ──HTTPS──▶ https://copylee.cn/api/syncboard/*（X-Syncboard-Client-Secret）
```

xa 在 NAT 后面，只有 SSH 端口对外，所以入口放在 gz，和 Parallax 一样经反向隧道到 xa。
中继的流量因此也经过 gz 的带宽；以后 xa 有了端口映射，可以把 DNS 指向 xa 并在 xa 上终结 TLS。

| 位置 | 文件 |
| --- | --- |
| xa | `/opt/syncboard-relay/relay.py`，`/etc/syncboard-relay/relay.env`（root 0600：`SYNCBOARD_CLIENT_SECRET`、`HOMEPAGE_URL`），`syncboard-relay.service`（DynamicUser，状态在 `/var/lib/syncboard-relay/usage.json`） |
| xa | `relay-tunnel.service`，用户 `relay-tunnel`，密钥 `/var/lib/relay-tunnel/id_ed25519`，known_hosts 复制自 agent-tunnel |
| gz | 用户 `relay-tunnel`：`authorized_keys` 为 `restrict,port-forwarding,permitlisten="127.0.0.1:18082",command="/bin/false"`；`/etc/ssh/sshd_config.d/61-relay-tunnel.conf` 只允许 `PermitListen 127.0.0.1:18082` |
| gz | `/etc/caddy/relay.caddy`（本目录 `relay.caddy`），由主 Caddyfile import；日志 `/var/log/caddy/relay.log` 须属 caddy |
| gz | `/etc/copylee/backend.env` 的 `COPYLEE_SYNCBOARD_CLIENT_SECRET`，与 xa 的 `SYNCBOARD_CLIENT_SECRET` 相同 |

监控：ops 仓库 `monitors.yaml` 的 `syncboard-relay`、`xa-relay-tunnel`。

## 更新

```bash
scp -P 27126 relay/relay.py root@<xa>:/opt/syncboard-relay/relay.py
ssh xa systemctl restart syncboard-relay
```

重启会断开正在中继的会话，两端几秒内自动重连（电脑重连 listen，手机重新 connect）。

## 限额

不设人工审批，登录了 copylee.cn 的账户都能用。中继本身几乎不占 CPU 和内存（每条连接两个协程），
真正的成本是带宽，所以只有防滥用的自动上限，可用环境变量调整：

| 变量 | 默认 | 含义 |
| --- | --- | --- |
| `RELAY_DAILY_MB` | 20480 | 每账户每天（UTC）中继流量，管理员不限 |
| `RELAY_MAX_LISTENERS` | 8 | 每账户同时在线的电脑 |
| `RELAY_MAX_PIPES` | 24 | 每账户同时中继的会话 |
| `RELAY_MAX_CONNECTIONS` | 2000 | 全局连接数 |
| `RELAY_LOGIN_PER_IP` | 20 | 每 IP 每 10 分钟发起登录次数 |

要禁止某个账户，在主站后台停用它或让它的设备退出登录即可，中继 5 分钟内（长连接 10 分钟内）生效。

## 测试

```bash
cd relay && python -m unittest -v test_relay
```
