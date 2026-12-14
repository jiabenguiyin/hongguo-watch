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
- `hardware` 为可选对象，0.7.3 开发版通过原有前台心跳发送。旧版和无此字段的客户端保持兼容。

心跳不包含原始 Android ID、IMEI、MAC、红果账号、手机号、Cookie、Token、剧名或观看历史。摘要可以关联多次安装，不能证明设备或用户身份。新版仅使用 HTTPS 上报，限制数据库与备份访问，避免记录请求正文。详见 [诊断与隐私](../../docs/compatibility.md#诊断与隐私)。

## 硬件分布

| 字段 | 含义 |
| --- | --- |
| `width_px`、`height_px` | 当前显示模式的实际像素，成对校验。与应用窗口宽高、应用内缩放无关 |
| `density_dpi` | 当前系统逻辑密度，保留用户修改的系统 DPI |
| `refresh` | 屏幕刷新率就近取整后分为 ≤30、31–49、50–60、61–89、90–119、≥120 Hz |
| `ram_total` | 内核可访问总内存，按 512 MiB、1、2、3、4、6、8 GiB 分档 |
| `ram_available` | 前台取样时可用内存，按 128、256、512 MiB、1、2、4 GiB 分档 |
| `cpu_model` | SoC 型号。系统未提供时，仅接受可以辨认的旧版芯片型号，忽略通用板名 |
| `device_type` | Android UI 类型。普通模式不代表一定是手机 |

内存区间边界归入较高一档。服务端只接受约定的内存和刷新率分档，忽略无效字段和未知键。客户端在同一进程内每小时最多采样一次。失败重试复用待发样本，不增加请求频率。

`device_hardware` 按安装标识和指标名保留最新值。基础心跳先提交，硬件写入独立进行。硬件读取异常时管理页会提示不可用，原有统计仍可查询。旧程序忽略新表，可直接回退代码，保留新表和产生的活跃记录。

管理接口的 `hardware` 返回所选自然日内的活跃设备数、提供过硬件信息的设备数和七个维度的聚合结果。按现有设备键逐项取最近一次有效上报，部分上报不会清空其他字段。每项显示上报和缺失的设备数，按已上报设备计算比例。每项返回前 12 个值，其余合计。接口不返回设备标识或单台设备的明细。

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
cp server/analytics/app.py server/analytics/console_ui.py server/analytics/dashboard_ui.py server/analytics/hardware_stats.py /opt/hongguo-analytics/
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
