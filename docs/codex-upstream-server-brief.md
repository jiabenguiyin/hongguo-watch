# 交给 Codex：红果终端「远程接口管理系统」服务器端任务清单

> 客户端分支：`feature/0.8.1-bookshelf`（0.8.1）。服务器：`https://121.4.26.60:18768`。
> 本文是服务器端交付契约；客户端由红果终端团队同步改成「从本服务器拉取 + 验签 + 三级保底」。
> **不要修改现有公告、统计、心跳、诊断、账号同步、Nginx 登录逻辑；不要改客户端代码。**
> 官方当前基线仍是 `7.4.9.32`，目前没有 `7.5.9.32`。请先完整读完本文再动手。

## 0. 一句话任务

在现有 HTTPS 站点上新增三个入口：**匿名读取已签名接口清单**、**匿名上报接口健康事件**、**登录后可用的接口管理后台**；支持按客户端 versionCode 匹配、模块化配置、灰度、手动回滚、健康看板、最低样本量自动回滚；签名私钥只留在服务器。

## 1. 交付清单（Checklist）

- [ ] 新服务独立部署，不破坏现有 `/terminal/notice`、`/terminal/heartbeat`、`/analytics/`、`/analytics/notices/`、`/terminal/upload/diagnostics` 等已有路由和进程。
- [ ] `GET /terminal/upstream-config`：HTTPS、匿名、只读、无 Cookie；返回带 ECDSA P-256 签名的清单；支持 ETag / 304；无配置返回 404；不重定向。
- [ ] `POST /terminal/upstream-events`：匿名接收接口健康事件；严格字段白名单、大小限制、限频；不记录任何用户内容或原始标识。
- [ ] `/analytics/upstream/`：挂在现有诊断中心下的管理页面，复用现有登录；编辑、校验、发布、灰度、回滚、历史、diff、健康看板、操作记录、自动回滚配置。
- [ ] 生成并保管签名私钥（不进入仓库、不出现在网页响应/日志里）；把 **public key PEM + keyId** 交给客户端团队（只需公开 key）。
- [ ] 已发布配置使用客户端 seed（见 `docs/upstream-server-seed.json`，把时间改成实际发布时间）；至少一条有效版本。
- [ ] 按第 7 节返回交付物与验收结果。

## 2. 客户端如何使用（先理解，便于对齐契约）

1. 冷启动先读本地最后可用清单；没有则用 APK 内置基线；**不等待网络**。
2. 在前台异步 `GET /terminal/upstream-config?app=<versionCode>&b=<0-99>`；成功后验签、解析、按 `versionCode` 选 variant，再应用。
3. 6 小时 TTL；成功结果持久化；失败/离线继续使用本地最后可用配置，但超过 `expiresAt` 必须回退 APK 内置基线。
4. 严格用 `generation` 防重放：`generation` 小于本机已接受最大值的清单直接拒绝（回滚也必须由服务器发布**更高 generation**）。
5. 客户端公开 key 由客户端团队内置（首版公钥 `hg-upstream-2026-12` 已回传并内置）；客户端只接受本契约签名的 JSON，旧的 GitHub Pages 未签名清单路径已移除。Codex 按本文件实现即可。首版上线后的追加配合项见 [codex-upstream-server-followup.md](codex-upstream-server-followup.md)。

## 3. 公开接口 A：读取接口清单

### 请求

```
GET /terminal/upstream-config?app=87&b=42
Accept: application/json
If-None-Match: "..."        # 可选
```

- `app`：客户端 `VERSION_CODE`，可选（用于日志/健康归因；不要据此改变 payload 内容）。
- `b`：灰度桶 0..99，可选，缺省 0；非法值返回 400。
- 无认证、无 Cookie、无 CORS 通配；禁止重定向；只支持 GET。
- 客户端会带 `app` 与 `b`；不要要求登录或设备标识。

### 200 响应

```json
{
  "schema": 1,
  "keyId": "hg-upstream-2026-12",
  "payload": "<base64(UTF-8 manifest JSON bytes)>",
  "signature": "<base64(DER ECDSA P-256 SHA-256 signature over decoded payload bytes)>"
}
```

- `schema`：信封版本，当前固定 `1`。
- `keyId`：`[A-Za-z0-9._-]{1,64}`；客户端按 keyId 选择内置公钥。
- `payload`：标准 Base64（带填充）；解码后的字节就是 `docs/upstream-server-seed.json` 那样结构的 manifest JSON；UTF-8，无 BOM。
- `signature`：标准 Base64；对 **Base64 解码后的 payload 字节** 做 ECDSA P-256 + SHA-256，输出 DER 编码（OpenSSL/Java `SHA256withECDSA` 默认格式）。
- 响应头：
  - `Content-Type: application/json; charset=utf-8`
  - `Cache-Control: no-cache`
  - `ETag: "<strong-etag>"`（必须随返回的 payload 变化；建议 `"g<generation>-<sha256前16位>"`）
  - `X-Content-Type-Options: nosniff`
- 整个响应正文 **≤ 30 KiB**；manifest 明文建议 **≤ 24 KiB**。超限的发布在校验阶段拒绝。
- `After-签名` 验证示例（Codex 自测必须跑）：

```bash
curl -sS -D headers.txt 'https://121.4.26.60:18768/terminal/upstream-config?app=87&b=0' -o envelope.json
python3 - <<'PY'
import base64, json
d = json.load(open('envelope.json', encoding='utf-8'))
open('payload.bin','wb').write(base64.b64decode(d['payload']))
open('sig.bin','wb').write(base64.b64decode(d['signature']))
PY
openssl dgst -sha256 -verify signing-public.pem -signature sig.bin payload.bin
# 期望 Verified OK
```

### 304 / 404 / 其他

- `If-None-Match` 与当前选择到的 ETag 相同 → `304`，无正文，保留 ETag。客户端据此刷新本地拉取时间。
- 没有任何有效配置（或全部过期）→ `404`，正文可 `{"error":"no_config"}`；客户端回退本地/内置。
- 参数非法 → `400` JSON；方法错误 → `405`；限流 → `429`。禁止返回 HTML 错误页或 3xx。
- 服务不得下发已过期 payload（`expiresAt <= now` 视为无配置）。
- `ETag` 可以带 `app`/bucket 维度，但同一客户端发 `If-None-Match` 时必须稳定；最简单是按所选 payload 的内容哈希。
- 不要把签名私钥、稳定版/候选版/灰度百分比等内部状态放进公开响应。

## 4. 签名与密钥

- 算法固定：**ECDSA P-256 / SHA-256 / DER**（Android 7+ `SHA256withECDSA` 可验证）。不要用 Ed25519 或 RSA。
- 在服务器生成密钥对（例如 `openssl ecparam -name prime256v1 -genkey -noout`）；建议路径：
  - 私钥：`/etc/hongguo-upstream/signing-key.pem`，权限 `0600`，属主仅服务账号/签名权限用户；
  - 公钥：`/etc/hongguo-upstream/signing-public.pem`。
- **私钥绝不进入仓库、网页、日志、诊断接口或 API 响应**；管理页面不得显示私钥或提供下载。
- 客户端会在下个构建内置你返回的公钥 PEM；请选择 `keyId`（例如 `hg-upstream-2026-12`）并在交付结果中明确。
- 后续可支持多 key：`keyId` 轮换时旧公钥至少保留一个发布周期；第一版一个 key 即可。
- 发布/灰度变更/回滚如果改变客户端应看到的 payload，必须产生**新 `generation` 并重新签名**。自动回滚也由服务端自动完成签名。
- 建议签名前用 OpenSSL 自测；签名实现可调用 `openssl dgst -sha256 -sign` 或已有的 `cryptography`，但必须确保结果与上面的验证命令一致。

## 5. Manifest（payload）格式

字段定义以 `docs/upstream-server-seed.json` 为准。校验规则至少包括：

```json
{
  "schema": 1,
  "generation": 12,
  "revision": "2026-12-22.1",
  "issuedAt": 1797936249,
  "expiresAt": 1798541049,
  "variants": [
    {
      "minVersionCode": 0,
      "maxVersionCode": 999999,
      "adapter": 1,
      "hosts": {"feed": ["api5-normal-sinfonlinea.fqnovel.com"]},
      "paths": {"reading/bookapi/search/tab/v": "reading/bookapi/search/tab/v"},
      "profiles": {
        "search": {"versionCode": "72232", "versionName": "7.2.2.32"},
        "feed": {"versionCode": "73532", "versionName": "7.3.5.32"},
        "playback": {"versionCode": "74932", "versionName": "7.4.9.32"},
        "comments": {"versionCode": "74332", "versionName": "7.4.3.32"},
        "common": {"versionCode": "74532", "versionName": "7.4.5.32"}
      },
      "disabled": []
    }
  ]
}
```

- `schema`：必须 `1`。
- `generation`：整数 ≥1，**全局严格递增**；每次发布/内容变化/回滚使用新值；永不复用。客户端拒收比本地最大值小的值。
- `revision`：人类可读版本标签（如 `2026-12-22.1`），`[A-Za-z0-9._-]{1,64}`，同一 generation 只对应一个 revision；建议唯一。
- `issuedAt` / `expiresAt`：Unix 秒；必须 `issuedAt < expiresAt` 且 `expiresAt - issuedAt <= 30 天`；当前时间超过 `expiresAt` 不得下发。发布前请按实际时间生成；到期前由后台提醒或自动续签新 generation（保持内容不变）。
- `variants`：最多 8 个；每个必须包含 `minVersionCode`/`maxVersionCode`（0..999999），区间不可重叠；覆盖当前已知的客户端 versionCode（0.8.1 release 为 87；debug 为 86；保守用 0..999999）。
  - `adapter`：当前固定 `1`；客户端不认识的 adapter 会忽略该 variant。不要发大于 1 的值。
  - `hosts`：最多 20 组；组名 `[a-z][a-z0-9_]{0,32}`；每组 1..8 个 host；host 为不含协议/端口的 DNS 名，必须匹配 `*.fqnovel.com` 或 `*.snssdk.com`（仅这两个后缀）；小写。未知组无副作用，但不要发给客户端不支持的组。
  - `paths`：最多 64 条；key/value 均是不含前导斜杠的 host 相对路径，允许 `[A-Za-z0-9._~:/-]`，禁止 `//`、`..`、`?`、`#`；每条 ≤180 字符。路径类动态 key（含 episodeId）不在此覆盖，见 `docs/upstream-routes.md`。
  - `profiles`：当前只支持 `common`、`search`、`feed`、`playback`、`comments` 五个 key；每项 `versionCode` 为 5 位数字字符串，`versionName` 为 `\d+\.\d+\.\d+\.\d+`。未知 key 不要发。
  - `disabled`：最多 32 个客户端功能开关名，`[a-z][a-z0-9_.-]{0,48}`。当前已知：`novel.related`、`novel.comments`；短剧开关随客户端后续补齐。后台可按模块展示并允许添加（服务端只需校验格式）。
- 可选顶层 `hosts` / `paths` / `profiles` / `disabled`（基础值）和 `variants` 合并的规则与旧版相同：variant 同名 key 覆盖基础值；无 variants 时基础值应用到所有版本。有 variants 但无匹配版本时整份清单不生效（客户端回退）。
- 额外字段客户端会忽略；但服务端应拒绝未知顶层字段，避免误以为生效。
- `docs/upstream-server-seed.json` 是当前合法 seed（含当前 host 池、路径、profiles），可直接作为第一条配置；发布时用实际 `issuedAt`/`expiresAt` 替换。
- 版本 profiles 的默认值当前写死在客户端：`common=74532/7.4.5.32`、`search=72232/7.2.2.32`、`feed=73532/7.3.5.32`、`playback=74932/7.4.9.32`、`comments=74332/7.4.3.32`。**官方仍是 7.4.9.32，不要改成 7.5.x**。
- 签名后 **不要** 改动 payload 字节；`generation` 与签名必须对应；服务端不得先签名后重排 JSON。

## 6. 公开接口 B：接口健康事件上报

### 请求

```
POST /terminal/upstream-events
Content-Type: application/json
```

```json
{
  "schema": 1,
  "versionCode": 87,
  "versionName": "0.8.1",
  "clientHash": "9f3a1c0b2d4e5f60",
  "bucket": 42,
  "generation": 12,
  "revision": "2026-12-22.1",
  "events": [
    {
      "module": "playback",
      "route": "video_tab",
      "host": "api5-normal-sinfonlineb.fqnovel.com",
      "ok": false,
      "error": "timeout",
      "latencyMs": 1200,
      "count": 1
    }
  ]
}
```

- 匿名、无认证、无 Cookie；不跟随重定向。
- `versionCode` int；`versionName` 短字符串；`clientHash` 可选 16 位小写 hex（客户端由匿名安装标识派生；**不要接收或记录原始 install_id**）；`bucket` 0..99；`generation` 正整数；`revision` 同 manifest；`events` 1..50 条。
- `module` 建议为第 8 节模块 ID；`route` 为客户端稳定路由名（`[a-z][a-z0-9_.-]{0,40}`）；`host` 可选合法 DNS；`ok` bool；`error` 仅白名单：`none,timeout,network,http_4xx,http_5xx,rate_limit,empty,schema,auth,cancelled,other`；`ok=true` 时必须 `error=none`；`latencyMs` 0..120000；`count` 1..100。
- **严禁**出现 URL、query、标题、剧集 ID、账号、Cookie、Token、请求/响应正文；服务端同样不要在日志里记录这些字段或请求体。
- 限制：body ≤ 32 KiB（建议 16 KiB）；每 IP 限频（例如 60 次/分钟，超限 429）；校验失败 400；成功 `204`（或 `202 {"ok":true}`）。
- 保留策略：建议原始事件仅用于聚合，超过 7 天删除/只留聚合；后台不提供单条事件明细。
- 用途：按 `generation`、`module`、`route`、bucket、时间窗聚合成功率/耗时/样本数；与灰度/自动回滚/健康看板对应。
- 客户端侧上报可能晚一版接入；服务端必须先实现并支持无事件的情况。

## 7. 管理后台与发布控制

### 路径与认证

- 页面：`https://121.4.26.60:18768/analytics/upstream/`；必须在现有诊断中心/控制台导航里有入口。
- 复用现有登录保护（Nginx `auth_request` / 覆盖写入 `X-HG-Admin` 的既有模式，`server/notices` 是参考实现）；**不要新造密码体系，不要信任客户端直传的 `X-HG-Admin`**。
- 管理 POST 必须有 CSRF/同源校验（参考 notices 的 `X-HG-CSRF` + `Sec-Fetch-Site`）；无通配 CORS；不暴露给未登录用户。
- 页面/CSS/JS 全部本地，不引外部 CDN；admin 操作记录身份（取 Nginx 注入的管理员标识）与时间、动作、generation/revision、摘要/差异。不要把完整私钥或敏感数据写进审计。

### 必需功能

- **模块视图**：按模块（见第 8 节）展示/编辑对应配置；未拥有的字段置灰。共享 host 组必须提示「修改会影响哪些模块」。
- **编辑内容**：host 池顺序/增删、路径覆盖、profiles（versionCode/versionName）、`disabled` 功能开关、按版本范围 variants。
- **校验/测试**：保存前校验 schema/大小/域名白名单/路径/区间/overlap/generation/expiresAt；显示错误；提供「签名自检」和「立即测试」按钮；可选的只读上游探测（不得使用用户 Cookie/Token/账号，不得发写请求）。开发设备实测仍由客户端团队负责。
- **发布**：编辑生成草稿；支持预览差异；发布产生新 `generation` + 新签名；保存历史、操作记录、时间、管理员身份。发布前必须校验。
- **灰度**：支持稳定版 + 候选版；设置 0/5/25/50/100% 或自定义 0..100；按 `b` 选候选/稳定；建议支持 5→25→100 的人工推进（自动推进可选）；页面显示各桶/阶段。**任何降低灰度或回滚操作必须生成新 generation 的稳定版本；不能让已收到高 generation 的客户端再收到低 generation**。
- **暂停线路 / 回滚**：能停用/启用某模块（或禁用某条线路），能一键回滚到上一版可用配置；回滚也是新 generation，不删除历史、不删除坏版本，保留证据。回滚要同时影响稳定版与灰度用户。
- **历史与 diff**：列出所有已发布 generation/revision；网页对比关键字段（hosts/paths/profiles/disabled/variants）；可把历史版本恢复为新 generation。
- **操作记录**：谁、何时、何种操作、发布前后 generation/revision、结果。
- **健康看板**：按模块/route/host/generation 统计窗口（例如 5 分钟、1 小时、24 小时）：样本数、成功率、平均耗时、p50/p95（如可）、状态（🟢🟡🔴）、当前 bucket 分布；显示候选 vs 稳定对比；低样本明确标注「样本不足」。数据来自 `/terminal/upstream-events`；可辅以服务端定时只读探测（可选、独立展示，不能伪装成客户端成功率）。
- **自动回滚**：可开关；默认建议保守。必须设最低样本量、观察窗口、相对稳定版恶化阈值、冷却时间；无足够样本或灰度刚发布不触发。触发后：停止候选、发布基于上一稳定版内容的新 generation、写审计与看板提示。建议默认参数：候选发布 ≥5 分钟、滚动 15 分钟内 ≥50 次 attempts 且 ≥10 个不同 clientHash、候选失败率 ≥25% 且比稳定版高 ≥15 个百分点（或出现 ≥10 次 `schema/empty` 且失败率 ≥20%）；参数可在后台调整。只允许回滚到最近已验证稳定版本。
- **到期管理**：显示 `expiresAt` 倒计时/警告；到期前自动续签（新 generation、新 issuedAt/expiresAt，保持内容）或至少显著提醒；过期配置不得下发。
- **密码安全**：私钥只由服务端签名模块读取；后台页面/API 不返回私钥；管理页面任何公开响应不泄露状态/审计。

## 8. 模块与配置归属（后台分组用）

当前客户端仍需按模块逐步补齐 key；服务端**只需按此做 UI 分组和共享提示**，不要自己发明 key 语义。完整 key 列表、默认值以 seed 与 `docs/upstream-routes.md` 为准。

| Module ID | 名称 | 当前主要配置（分组参考） |
| --- | --- | --- |
| `home_feed` | 首页推荐 | host `feed`；`reading/bookapi/bookmall/tab/v1/`（feed 场景） |
| `search` | 搜索 | host `search`；`reading/bookapi/search/tab/v`；profile `search` |
| `category_rank` | 分类与榜单 | host `feed`；`reading/distribution/category/landpage/v/`；`reading/bookapi/bookmall/cell/change/v1/`、`reading/bookapi/bookmall/cell/change/v` |
| `series_detail` | 剧集详情 | host `feed`/`related`/`preload`；`novel/player/video_detail/v1/`、`novel/player/multi_video_detail/preload/v1`、`reading/bookapi/multi-detail/v`、`.../v1/`、`reading/bookapi/directory/all_items/v`、`.../v/`、`reading/bookapi/detail/related_book/v1/`、`reading/bookapi/plan/v:version/` |
| `playback` | 播放取流 | host `playback_model`/`playback_video_model`/`video_tab`/`preload`；`novel/player/multi_video_model/preload/v1`、`novel/player/multi_video_model/v1`、`reading/bookapi/video_tab/multi_video_model/v1/`、`reading/bookapi/video_tab/video_model/v1/`；profile `playback` |
| `offline_download` | 离线下载 | 无独立接口；继承 `playback` 配置（UI 提示） |
| `comments_reviews` | 评论与剧评 | host `comment`/`feed`/`related`；`reading/ugc/novel_comment/book/v1/`、`.../item/v1/`；profile `comments`；动态评论列表只支持 host 组 |
| `danmaku` | 弹幕 | host `comment`；动态评论列表 host；profile `comments` |
| `account_login` | 账号登录 | **冻结：不接受远程 host/path/profile，后台只读展示** |
| `favorites_history_sync` | 收藏与历史同步 | **冻结：不接受远程 host/path/profile，后台只读展示** |
| `reservations` | 新剧预约 | 第一版不自管线路；只读/后续补齐 |
| `novel_reading` | 小说阅读 | host `feed`/`related`；`reading/bookapi/bookmall/tab/v1/`（书城）、搜索、目录、related_book、`reading/reader/full/v`、`reading/bookapi/plan/v:version/`；profile `common`/`search`/`feed` |
| `audiobook` | 听书 | host `feed`/`search`；`reading/bookapi/bookmall/tab/v1/`、搜索、`reading/bookapi/audio/detail/`、`reading/bookapi/audio/toneinfo/`、`reading/bookapi/directory/all_items/v`、`reading/reader/audio/playinfo/`、`reading/bookapi/audio/playurl/`；profile `common`/`search` |
| `device_register` | 设备注册（共享） | host `register`；`reading/crypt/registerkey`（所有模块共用，修改需强提示） |
| `ai_search` | AI 搜剧 | host `feed`；`reading/ai_answer_card_stream/v` |

说明：

- `feed`、`related`、`preload`、`search` 等 host 组当前为多模块共享；后台改共享组时必须提示影响范围。第一版不要求拆成每模块独立 host 池，但模块内的 path/profile/flag 必须可独立编辑、独立保存。
- `account_login` 与 `favorites_history_sync` 的 host/path/profile 必须**冻结**：后台不可编辑，接口也不接受针对它们下发的远程改动。允许以后只增加功能开关（需客户端先支持）。
- **账号 Cookie/Token 绝不能发往远程配置指定的新域名**。远程配置仅用于匿名只读内容接口。
- 健康事件 `module` 使用上表 Module ID。

## 9. 部署建议与约束

- 建议独立服务/独立用户，目录例如 `/opt/hongguo-upstream`、`/var/lib/hongguo-upstream`；仅监听本机（Unix socket 或 127.0.0.1 高位端口），由 Nginx 终止 TLS。
- 复用现有 Nginx 站点 `https://121.4.26.60:18768`；仅新增精确路由：
  - `/terminal/upstream-config`（GET，匿名）
  - `/terminal/upstream-events`（POST，匿名，限体/限频）
  - `/analytics/upstream/`（现有登录保护 + `X-HG-Admin` 注入）
- 修改 Nginx 前备份当前配置；`nginx -t` 通过后再 reload；只重启新服务，不重启/不影响 analytics、notices、account-sync。
- 证书复用现有 HTTPS；HTTP 不提供配置；公开接口不重定向。
- 状态/版本历史/审计/事件建议 SQLite 或原子 JSON；写入原子替换；备份与回滚说明；状态目录不在 web 根下；权限 750/600。
- 日志：记录动作、generation、revision、管理员、聚合统计；**不记录签名私钥、token、Cookie、原始事件正文/请求体**。
- 公开接口返回统一 JSON 错误（400/404/405/429/500），不返回 HTML；限制请求体/头大小；超时合理。
- 若实现 `docs/` 或其他文件，不要修改客户端代码；`website/upstream-routes.json` 旧 Pages 清单将废弃，不要继续用它。

## 10. 验收清单（请把结果带回）

- [ ] `curl` 获取 `/terminal/upstream-config?app=87&b=0` 返回 200，`payload` 解码合法，`openssl dgst -sha256 -verify signing-public.pem -signature sig.bin payload.bin` 输出 `Verified OK`。
- [ ] 同一 `If-None-Match` 返回 304；更换 generation/内容后 ETag 改变；无配置或过期返回 404。
- [ ] `b=0` 与 `b=90` 在灰度 5% 时可拿到不同 revision（候选/稳定），且各自签名有效；回滚后所有桶拿到新 generation 的稳定版本，没有 generation 倒退。
- [ ] `POST /terminal/upstream-events` 合法样例返回 2xx；非法字段/超大 body 返回 400/413；超频返回 429；无原始 install_id 被接收/记录。
- [ ] 管理页未登录 → 401/跳登录；登录后可见；无通配 CORS；POST 有 CSRF/同源校验；发布/灰度/回滚/历史/diff/审计/健康/自动回滚参数均可操作。
- [ ] 自动回滚：构造候选低样本/低失败率不触发；满足最低样本+阈值时自动停止候选、生成新 generation、写审计、看板提示；参数可调/可关闭。
- [ ] 现有 `/terminal/notice`、`/terminal/heartbeat`、`/analytics/`、`/analytics/notices/`、`/terminal/upload/diagnostics` 仍正常；Nginx 配置已备份，`nginx -t` 通过。
- [ ] 返回给客户端团队：`keyId`、公钥 PEM（SPKI）、生产 bootstrap generation/revision、公开接口实测样例（可脱敏）、管理 URL、部署/备份/回滚说明。

## 11. 需要你回给客户端团队的内容

1. `keyId` 和 **公钥 PEM**（只要公钥！不要把私钥放进聊天/仓库）。
2. 服务上线后的 `GET /terminal/upstream-config?app=87&b=0` 响应摘要/ETag（不用发完整私钥或管理员 Cookie）。
3. 管理后台 URL、访问方式、Nginx 路由实际改动摘要。
4. 第 10 节验收结果；任何与本契约不一致之处请先写明。
5. 是否已按 `docs/upstream-server-seed.json` 发布第一条有效配置；有效期到何时。

## 12. 明确不做 / 禁止

- 不修改客户端代码、不修改官方接口地址/凭据、不接入围观/H2Read 等第三方内容源。
- 不远程下发代码/DEX/SO/JS/表达式；配置只允许本文件声明的数据字段。
- 不禁用/绕过管理登录；不把管理 API 公共暴露；不记录用户账号、Cookie、Token、观看历史、原始 install_id。
- 不保证「空 200」自动恢复：空响应/解析失败由客户端按 schema 失败处理；服务端只需如实聚合。
- 不要求在本期实现官方 APK 巡检（客户端团队负责）；本期官方最新仍是 `7.4.9.32`。

---

**可直接复制给 Codex 的开场：**

> 请在 `121.4.26.60:18768` 的现有服务上完成红果终端远程接口管理系统服务器端，完整契约与验收清单见仓库 `docs/codex-upstream-server-brief.md`（当前分支 `feature/0.8.1-bookshelf`）。只做服务器端，不修改客户端；不要影响现有 notice/analytics/heartbeat/diagnostics 路由。先读文档、备份 Nginx 和现有服务，按第 10 节逐项验收，并把 `keyId`、公钥 PEM、接口样例、后台地址和验收结果带回。官方基线仍是 7.4.9.32。
