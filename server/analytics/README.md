# 红果终端 · 匿名在线人数与日活 / 月活面板（0.7.1+）

纯 Python 3 标准库 + SQLite（零第三方依赖），默认监听本机 `127.0.0.1:18770`，通过 Nginx 复用现有端口：

- 客户端心跳写入：`POST http://<你的服务器>:18766/terminal/heartbeat`（与诊断上传共用 18766，不影响 `/terminal/upload/diagnostics`）
- 实时统计面板（HTTPS + 30 天持久化 Cookie 自动登录 / 兼容 Basic Auth）：`https://<你的服务器>:18768/analytics/`（支持近 7/14/30/90 天筛选、5 分钟后台自动采样与「星期 × 小时」群体在线热力图、满 3 个完整自然日后自动推荐低峰更新时段）
- 只读 JSON 接口（HTTPS + Cookie 或 Basic Auth）：`GET https://<你的服务器>:18768/analytics/api/stats?days=30&online_minutes=5`（含 `activity` 时段统计）
- 登录与退出入口：`/auth/login`（支持 30 天免密保持登录，覆盖 `/` 与 `/analytics/`）与 `/auth/logout`

## 采集范围（严格匿名）

手表端仅在前台活跃时上报（退后台立刻停止，零后台唤醒）：

- `install_id`：本机随机生成的匿名安装标识（复用 `diag_install_id`）
- `version` / `version_code`：应用版本（如 `0.7.1` / `68`）
- `shape`：屏幕形态（`round` 圆屏 / `rect` 方屏）
- `sdk` / `abi`：Android API 版本与主 ABI
- `model`：设备品牌与型号（如 `CD_Watch_A`、`Xiaomi Watch S3`）

**不采集**红果账号、手机号、Cookie、Token、剧名或观看历史。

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
python -m unittest discover -s server/analytics -p test_app.py
```
