# 远程接口清单（0.8.1）

0.8.1 起，红果终端不再把上游路线只写死在 APK 里：**自建服务器按客户端版本下发已签名的接口清单**。日常的域名、路径、版本 profile、功能开关调整可在后台完成，不必发版；拉不到或校验失败时自动回退，保证应用仍能启动。

服务器端完整任务与验收见 [Codex 交接文档](codex-upstream-server-brief.md)；接口契约以该文档为准，本文说明客户端行为。
首版上线后的服务器端配合事项见 [Codex 追加清单](codex-upstream-server-followup.md)。

## 1. 数据流与三级保底

1. **服务器最新已验签配置**：`GET https://121.4.26.60:18768/terminal/upstream-config?app=<VERSION_CODE>&b=<0..99>`，成功后验签、按 `VERSION_CODE` 选 variant，得到 host/path/profile/开关覆盖。
2. **本地最后一次可用配置**：成功应用过的签名信封持久化；下次启动先验签并应用。它同样受 `expiresAt` 硬过期约束。
3. **APK 内置基线**：没有有效远程配置、验签失败、过期、无匹配 variant 或网络失败时使用。

启动时不等待网络：立即使用本地有效配置或内置基线；之后异步检查。冷启动和回到首页时检查，未超过 **6 小时 TTL** 不发请求，不轮询、不加常驻服务；播放中的当前流不会被配置刷新打断。

## 2. 签名与防重放

- 响应是签名信封：`{"schema":1,"keyId":"…","payload":"<base64 manifest>","signature":"<base64>"}`。
- 对 Base64 解码后的 `payload` 字节做 **ECDSA P-256 / SHA-256 / DER** 验签；`keyId` 对应 APK 内置公钥。
- 公钥构建参数：`HG_UPSTREAM_SIGNING_KEY_ID`、`HG_UPSTREAM_SIGNING_PUBLIC_KEY_B64`（SPKI 公钥 Base64；默认值在拿到服务器公钥后写入 `app/build.gradle.kts`）。私钥只保存在服务器，不进仓库、不进 APK。
- `generation` 全局递增，客户端持久化已接受的最大值；小于该值的清单直接拒绝。回滚必须由服务器发布**更大的 generation**，不能把旧的签名包重放回来。
- 清单 `expiresAt` 是硬过期时间；过期配置不能再用。`issuedAt/expiresAt` 最大有效期 30 天。
- 只允许 `*.fqnovel.com`、`*.snssdk.com` 的 host；路径不含前导斜杠、`..`、`//`、query/fragment。不接受可执行代码、脚本或任意 URL。
- **账号登录、收藏/历史同步的内部 host/path/profile 冻结**，不应用远程 profile；凭证不会发往远程配置指定的其他域名。

## 3. 清单格式（manifest，schema 1）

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
        "common": {"versionCode": "74532", "versionName": "7.4.5.32"},
        "search": {"versionCode": "72232", "versionName": "7.2.2.32"},
        "feed": {"versionCode": "73532", "versionName": "7.3.5.32"},
        "playback": {"versionCode": "74932", "versionName": "7.4.9.32"},
        "comments": {"versionCode": "74332", "versionName": "7.4.3.32"}
      },
      "disabled": []
    }
  ]
}
```

- `generation`：整数 ≥1；每次内容变化/回滚都必须递增；不复用。
- `revision`：人类可读版本标签；`[A-Za-z0-9._-]{1,64}`。
- `issuedAt` / `expiresAt`：Unix 秒；`issuedAt < expiresAt` 且间隔 ≤30 天；过期清单不生效。
- `variants`：1–8 个；`minVersionCode` / `maxVersionCode` 在 0..999999 且不重叠；`adapter` 目前只能是 `1`，客户端会忽略未知 adapter 的 variant。也支持不用 `variants`、在顶层直接写基础 `hosts/paths/profiles/disabled`。
- `hosts`：最多 20 组，每组 1–8 个 host，必须匹配 `*.fqnovel.com` 或 `*.snssdk.com`。
- `paths`：最多 64 条；key/value 为 host 相对路径，允许 `[A-Za-z0-9._~:/-]`，≤180 字符。
- `profiles`：当前支持 `common`、`search`、`feed`、`playback`、`comments`；`versionCode` 5–8 位数字，`versionName` 四段数字。客户端内置默认值：`common 74532/7.4.5.32`、`search 72232/7.2.2.32`、`feed 73532/7.3.5.32`、`playback 74932/7.4.9.32`、`comments 74332/7.4.3.32`。**官方当前仍是 7.4.9.32**。
- `disabled`：功能开关名，`[a-z][a-z0-9_.-]{0,48}`；当前已接入 `novel.related`、`novel.comments`、`video.related`、`video.comments`、`video.danmaku`。
- 信封正文 ≤30 KiB，manifest ≤24 KiB；额外未知字段会被忽略，服务端不应依赖客户端未知字段生效。

示例 seed 见 [upstream-server-seed.json](upstream-server-seed.json)（`issuedAt/expiresAt` 是示例时间，发布前必须更新）。

## 4. 已接入远程覆盖的内容

**Host 组**：`feed`、`related`、`search`、`comment`、`preload`、`register`、`playback_model`、`playback_video_model`、`video_tab`（默认顺序见 seed）。

**路径**：搜索、书城/推荐、分类榜单、详情、preload、multi-detail、目录、相关推荐、plan、小说正文、书评、听书、播放模型、`video_tab`、AI 搜剧等主要路径（完整 key 见 seed）。带动态 episodeId 的评论/弹幕列表只支持 host 组覆盖，不能按完整路径远程改写。

**版本 profile**：`common` 用于内容接口通用身份（详情/相关/小说/听书等）；`search` 用于视频与听书搜索；`feed` 用于推荐/分类；`playback` 用于播放模型、403 刷新；`comments` 用于评论/弹幕。账号固定使用内置 profile，不受远程配置影响。内容接口的 UA 随 `common` profile 更新；账号连接使用内置静态 UA 和冻结身份。

**功能开关**：`novel.related`、`novel.comments` 已接入 UI 隐藏与入口阻止；`video.related` 使详情相关推荐隐藏并不请求，`video.comments` 隐藏详情剧评入口及播放器评论入口，`video.danmaku` 隐藏播放器弹幕入口与「下载弹幕」选项并返回空弹幕窗口。服务端管理页已提供这 5 个开关；其余模块逐步补齐。

**尚未覆盖**：响应字段结构/schema、签名算法、播放选流策略、超时/缓存 TTL、线路优先级（host 数组顺序即优先级，可远程调）、账号登录、收藏与历史同步。任何 schema/签名变化仍需新 APK 的 Adapter 基线更新；见 [官方 APK 巡检](official-apk-watch.md)。

## 4.1 健康上报、灰度与提前刷新

- 上报地址：`POST https://121.4.26.60:18768/terminal/upstream-events`（可用 `HG_UPSTREAM_EVENTS_URL` 覆盖；空串关闭）。
- 仅当远程配置已生效（`generation > 0`）且用户没有关闭匿名统计时上报；不落盘、不重试、不阻塞请求。
- 事件包含 `module`、`route`、`host`、`ok`、`error`、`latencyMs`、`count`，批次带 `versionCode/versionName/bucket/generation/revision/clientHash`。
  - `clientHash` 是匿名安装标识派生的 16 位假名，只用于服务端独立样本/去重；原始 install id 不上报。
  - 不包含 URL、query、标题、剧集 ID、账号、Cookie、Token 或任何正文。
  - 上报主体在 `AppSourceClient.execute` 和 `MobilePlayback` 的 preload/video_model/video_tab 取流处；目前只能覆盖这些取得的 HTTP/空响应/网络失败，解析器在 200 后报出的 schema 错误尚未全部纳入。
- 匿名灰度桶：`bucket = SHA-256("hg-upstream-bucket-v1:" + installId) mod 100`，与服务端 `b` 参数一致。后端按稳定版/候选版比较健康数据；自动回滚默认关闭，需等真实样本积累后再开。
- **持续失败提前刷新**：60 秒内累计 3 次业务请求失败（AppSourceClient 或播放取流），触发一次强制清单检查；10 分钟冷却。即使 TTL 未到也只额外拉一次，不改变当前播放。

## 5. 发布与回滚

- 发布、灰度、回滚、暂停均在服务器管理后台完成；不再从 GitHub Pages 发布清单。
- 后台发布新 `generation` 并签名；只要客户端应看到的 payload 变化，就必须新 generation。**回滚同样发布新 generation**，不能下发低 generation 的旧包。
- 本地最后可用配置受 `expiresAt` 限制；服务端长期不可达时，过期后仍会回到 APK 内置基线。紧急回滚要及时发布修正 generation，因为离线设备最长 6 小时内仍可能用旧缓存（且不超过其 expiresAt）。
- 服务器端密钥与验收要求见 [Codex 交接文档](codex-upstream-server-brief.md)。

## 6. 本地验证

```powershell
# 全量单测
.\gradlew.bat :app:testDebugUnitTest

# 只跑签名/清单/灰度/客户端
.\gradlew.bat :app:testDebugUnitTest --tests "com.hongguo.watch.upstream.Upstream*" --tests "com.hongguo.watch.data.Upstream*"
```

- `UpstreamConfigEnvelopeTest`：ECDSA 验签、篡改、未知 key、大小限制。
- `UpstreamManifestTest`：schema、generation、过期、profiles、adapter、host/path 白名单、seed。
- `UpstreamRolloutTest`：匿名灰度桶与遥测假名。
- `UpstreamConfigClientTest`：`app/b` 查询、ETag/304、重定向/超大响应拒绝、无 Cookie。
- `UpstreamTelemetryTest` / `UpstreamFailureBurstTest`：事件模块路由、错误分类、失败突发/冷却。
- 本地构建可临时用 `HG_UPSTREAM_CONFIG_URL`、`HG_UPSTREAM_SIGNING_KEY_ID`、`HG_UPSTREAM_SIGNING_PUBLIC_KEY_B64` 指向测试服务；未配置公钥时所有远程清单验签失败，自动用内置基线。

## 7. 与 0.8.2 / 下一次官方发版

远程清单只解决“已支持协议内的变化”。官方发新 APK 后，仍要：

1. 用 [official-apk-watch](official-apk-watch.md) 对比接口、版本 profile、签名与字段变化；
2. 逐个模块更新兼容基线与解析器/签名实现；
3. 在新客户端里随 APK 发布新内置基线；老版本继续用旧基线或服务端为老 versionCode 提供的兼容配置；
4. 服务端按 versionCode 下发对应 variant，不把新协议强塞给旧客户端。
