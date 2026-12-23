# 给 Codex 的 0.8.1 客户端接入后追加事项

> 更新：Codex 已补充 `video.related` / `video.comments` / `video.danmaku` 后台开关、续签到 generation 2
> （revision `20261222.2`，到期 2027-01-05）并优化健康看板。以下保留为对接记录；自动回滚仍待真实样本后开启。

服务器端首版已上线（`keyId=hg-upstream-2026-12`、production `generation=1`、`revision=2026-12-22.1`）。
客户端已完成接入：内置公钥验签、自建服务器地址、ETag/304、匿名灰度桶、健康事件上报、
过期/离线/验签失败三级保底、`generation` 严格防重放。以下是服务器/后台侧还需要配合的少量事项。

## 1. 请把新增的三个客户端开关加到管理后台

客户端 0.8.1 已实现以下 `disabled` 开关（数据层降级）；服务端清单的 `disabled` 字段已能接收任意
`[a-z][a-z0-9_.-]{0,48}` 名称，但管理页目前只有 `novel.related` / `novel.comments` 的可视化暂停项。
请在「模块配置 / 功能开关」中补上：

| 开关 | 模块 | 客户端行为 |
| --- | --- | --- |
| `video.related` | `series_detail`（短剧相关推荐） | `fetchRelated` 直接返回空列表；详情页相关推荐隐藏 |
| `video.comments` | `comments_reviews` | 分集评论/整剧剧评返回空页，不再请求上游 |
| `video.danmaku` | `danmaku` | 弹幕窗口返回空，不再请求上游 |

- 只需后台可编辑并写入 manifest 的 `disabled` 数组；客户端已按名称读取。不需要改公开接口。
- 仍保持 `novel.related` / `novel.comments` 原行为不变。
- 可以保留按模块的「共享 host 组影响提示」。视频评论主机/路径的既有冻结约束不要放宽。

## 2. 到期续签

- 生产当前已续签到 generation 2（`expiresAt` 2027-01-05 19:32:50，+08）；**到期前请在后台续签**，并保持 `generation` 递增。
- 客户端对本地缓存严格按 `expiresAt` 过期；若服务器返回 404 或过期配置，会退回 APK 内置基线。
- 续签请生成新 generation；只改 `issuedAt/expiresAt` 也要重新签名。不要复用旧 generation。
- 续签后建议在健康/审计里确认有客户端拉到新 generation。当前没有无人值守续签，到期前 48 小时提醒已足够。

## 3. 健康上报与自动回滚

客户端 0.8.1 已开始上报匿名事件：

- 路径 `POST /terminal/upstream-events`；按现网 0.8.1 包（debug 为 versionCode 86、release 87）发送。
- 批次字段：`schema/versionCode/versionName/bucket/generation/revision/clientHash/events`；
  `versionName` 为 `0.8.1`（debug 的 `-dev` 已去掉）；`clientHash` 为 16 位小写 hex；
  没有 install id 时省略；`bucket` 0..99。
- 事件字段：`module/route/host/ok/error/latencyMs/count`。
  - `module` 当前可能值：`home_feed`、`search`、`category_rank`、`series_detail`、`playback`、`comments_reviews`、`novel_reading`、`audiobook`、`ai_search`、`device_register`、`other`。
  - `route` 是稳定短名（如 `search`、`video_detail`、`directory`、`video_model`、`preload`、`video_tab`、`audio_playurl` 等），后台聚合展示可直接用。
  - `error` 使用已约定枚举：`none,timeout,network,http_4xx,http_5xx,rate_limit,empty,schema,auth,cancelled,other`。
- 目前客户端只在已应用远程配置（`generation > 0`）且用户未关闭匿名统计时上报；不落盘、不重试、不阻塞业务。
- 覆盖点：`AppSourceClient.execute`（多数内容接口）与 `MobilePlayback` 的 preload/video_model/video_tab 取流；200 后解析器报出的 schema 错误尚未全部纳入。看板请把「无事件」与「0 失败」区分开，低样本不要触发回滚。
- 自动回滚默认关闭；建议先观察真实事件 24–48 小时、确认候选/稳定样本足够后再开启。开启时保证：
  - 仅比较当前候选桶事件（`bucket < rollout`）与稳定桶；
  - 候选需要 ≥ 当前配置的最低样本/独立 `clientHash`；无 `clientHash` 的旧版本事件不计独立样本；
  - 回滚必须生成更高 `generation` 的稳定内容；不要把某桶切回较低 generation；
  - 自动回滚/恢复写入审计并能在健康页看到。

## 4. 客户端已确认的协议细节（供核对）

- 客户端严格按 `schema=1` 信封、`keyId`、`payload` 原始字节 ECDSA 验签；对解码后的 payload 解析；
  `payload ≤ 24 KiB`（服务端 22500 字节限制兼容），信封 `≤ 30 KiB`。
- 客户端发送 `GET /terminal/upstream-config?app=<versionCode>&b=<bucket>`，带 `If-None-Match`；
  接受 200/304，404/非 JSON/重定向/超大都回退上一份有效配置或内置基线。
- 客户端会拒绝 `generation` 小于本地最大值、或**相同 generation 但 payload 内容不同**的配置；
  因此任何内容改动、灰度变化、回滚都必须有新 generation。
- 客户端用 `bucket = SHA-256("hg-upstream-bucket-v1:" + installId) mod 100`；`clientHash` 使用另一域分隔哈希，
  不发送原始 install id。服务端只需信任查询参数 `b` 做选择。
- 客户端已内置公钥并默认指向 `https://121.4.26.60:18768/terminal/upstream-config`；
  默认 `https://121.4.26.60:18768/terminal/upstream-events`。旧 GitHub Pages 清单已从仓库移除。
- 未在本次远程化范围：账号登录/收藏同步 host/path/profile（保持冻结）；请求超时/缓存 TTL 的远程调整（后续再补）。

## 5. 需要回归确认

- [ ] 管理页能看到并暂停/恢复 `video.related`、`video.comments`、`video.danmaku`。
- [ ] 生成一个新 generation（如仅续签或暂停某开关），客户端能验签并应用；相同 generation 改内容会被拒绝。
- [ ] 事件字段能入聚合：包含 `clientHash` 的批次能计入独立样本；`module/route` 展示不出现大量 `other`。
- [ ] 续签/回滚后 `generation` 严格递增，没有某桶回退。
- [ ] 原有路由/服务仍正常（公告、统计、心跳、诊断）。
