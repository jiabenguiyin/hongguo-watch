# 红果终端 · 匿名在线人数与日活 / 月活面板（0.7.1+）

纯 Python 3 标准库 + SQLite（零第三方依赖），默认监听本机 `127.0.0.1:18770`，通过 Nginx 复用现有端口：

- 新客户端通过 `POST https://<你的服务器>:18768/terminal/heartbeat` 写入，旧版保留原有 18766 入口。仅精确匹配的心跳路径接受 POST，管理页面及只读接口仍需认证。
- 实时统计面板（HTTPS + 30 天持久化 Cookie 自动登录 / 兼容 Basic Auth）：`https://<你的服务器>:18768/analytics/`（支持近 7/14/30/90 天筛选、5 分钟后台自动采样与「星期 × 小时」群体在线热力图、满 3 个完整自然日后自动推荐低峰更新时段）
- 只读 JSON 接口（HTTPS + Cookie 或 Basic Auth）：`GET https://<你的服务器>:18768/analytics/api/stats?days=30&online_minutes=5`（含 `activity` 时段统计）
- 登录与退出入口：`/auth/login`（支持 30 天免密保持登录，覆盖 `/` 与 `/analytics/`）与 `/auth/logout`

## 采集范围与隐私

手表端仅在前台活跃时上报（退后台立刻停止，零后台唤醒）：

- `install_id` 为随机安装标识，与手动诊断共用 `diag_install_id`
- `analytics_device_id` 为 0.7.3 开发版的可选应用专用摘要，格式为 `v1:` 加 64 位小写十六进制 SHA-256
- `version` / `version_code`：应用版本（如 `0.7.1` / `68`）
- `shape`：屏幕形态（`round` 圆屏 / `rect` 方屏）
- `sdk` / `abi`：Android API 版本与主 ABI
- `model`：设备品牌与型号（如 `CD_Watch_A`、`Xiaomi Watch S3`）

心跳不包含原始 Android ID、IMEI、MAC、红果账号、手机号、Cookie、Token、剧名或观看历史。摘要可以关联多次安装，不能证明设备或用户身份。新版仅使用 HTTPS 上报，限制数据库与备份访问，避免记录请求正文。详见 [诊断与隐私](../../docs/compatibility.md#诊断与隐私)。

## 设备去重与兼容性

- 保留 `devices`、`daily_active` 和 `online_samples`。启动时以事务幂等创建 `analytics_links` 和索引。每次心跳的安装记录、关联和日活写入同一事务，数据库写入异常时整体回滚并返回 503。
- 0.7.1 和 0.7.2 继续发送原有字段。缺少或无效的摘要不创建关联，也不删除已有的关联。每个安装保留首次有效绑定。相同安装 ID 收到不同有效摘要时先标记冲突，再以安装 ID 和新摘要派生内部记录，单独写入机型和活跃历史。旧数据不追溯猜测归属。重复上报复用该记录，再次重装仍按摘要去重。
- `linked_installs` 只统计客户端的关联安装 ID，排除内部拆分记录。`identity_conflicts` 按发生冲突的安装 ID 去重。接口不返回标识明细。
- 查询按设备摘要去重，未关联的安装独立计数。按 UTC+8 计算日活、含今天的近 7 天、本自然月至今天、近 30 天及每日趋势。每台设备只在最早出现日计新增，分布按最近活跃的安装信息计算。兼容字段 `total_installs` 表示去重后的累计设备数。在线窗口默认 5 分钟。
- 新关联会追溯可匹配的日活和新增。旧的 5 分钟在线快照只有合计数，保留原值，后续采样按新口径去重。未建立关联就卸载的旧记录不按机型、IP 或时间推断合并。

## 数据备份和回滚

1. 升级前保存当前统计服务代码。用 SQLite 在线备份 API（Python 的 `Connection.backup`）生成独立快照，切换前再做一次。WAL 模式下单独复制主库可能遗漏已提交的数据。备份目录仅管理员可读，保存校验和并验证副本 `PRAGMA integrity_check` 为 `ok`。
2. 在副本上重复启动迁移，核对原始表行数和升级前的统计字段，演练旧版写入与再次升级。上线后检查健康状态、旧版心跳和采样。不要向生产库写入模拟设备。
3. 如需回退，优先恢复上一个版本的统计服务代码，只重启统计服务并复核健康与写入。保留新表及上线后的数据。旧版会暂时按安装计数，再次升级后可重新利用已有关联。
4. 仅在数据库受损时停写并保全当前数据库及 WAL、SHM。将已验证的备份恢复到独立目录，核对完整性、权限及快照后新增记录的补回方案，再切换数据库。不要直接覆盖运行中的数据库或混用不同时间点的 WAL。

## 服务器部署（本机反代模式，推荐）

```bash
useradd --system --no-create-home --shell /usr/sbin/nologin hongguo-analytics
mkdir -p /opt/hongguo-analytics /var/lib/hongguo-analytics
cp server/analytics/app.py /opt/hongguo-analytics/app.py
chown -R hongguo-analytics:hongguo-analytics /var/lib/hongguo-analytics
chmod 750 /var/lib/hongguo-analytics
```

配合 systemd 启动（仅监听 `127.0.0.1:18770`，由 Nginx 负责 HTTPS 与 Basic Auth）：

```ini
[Unit]
Description=HongguoWatch anonymous analytics dashboard
After=network-online.target

[Service]
Type=simple
User=hongguo-analytics
Group=hongguo-analytics
ExecStart=/usr/bin/python3 -B /opt/hongguo-analytics/app.py --database /var/lib/hongguo-analytics/analytics.sqlite3 --listen 127.0.0.1 --port 18770 --trust-proxy-auth
Restart=on-failure
RestartSec=3
NoNewPrivileges=yes
ProtectSystem=strict
ReadWritePaths=/var/lib/hongguo-analytics
ProtectHome=yes
PrivateTmp=yes
PrivateDevices=yes
ProtectKernelTunables=yes
ProtectKernelModules=yes
ProtectControlGroups=yes
RestrictSUIDSGID=yes
CapabilityBoundingSet=
RestrictAddressFamilies=AF_INET AF_UNIX
MemoryMax=128M
TasksMax=16

[Install]
WantedBy=multi-user.target
```

独立运行（不经 Nginx）时请省略 `--trust-proxy-auth` 并设置环境变量 `ANALYTICS_USER` / `ANALYTICS_PASSWORD`。

## 本机自测

```bash
python -m unittest discover -s server/analytics -p "test*.py"
```
