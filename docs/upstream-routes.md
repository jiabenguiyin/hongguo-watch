# 远程接口清单（按 app 版本热更新线路）

目标：上游改域名、改接口路径或某个能力先不可用时，不必等发版。客户端按自己的 `VERSION_CODE` 读取服务端发布的清单，覆盖 host 池、host 相对路径和功能开关；清单缺失、过期、非法或网络失败时，自动回退到编译进 APK 的默认值。

> 它只解决「接口地址/线路怎么变」。**响应字段结构变了**仍需更新客户端 Adapter；这时可先用下方的 `disabled` 开关把受影响能力隐藏，让其它功能照常工作。

## 发布位置与拉取时机

- 清单地址：`https://jiabenguiyin.github.io/hongguo-watch/upstream-routes.json`
  - 源文件是仓库里的 [`website/upstream-routes.json`](../website/upstream-routes.json)，由现有 Pages 工作流和网站一起发布。
  - 自定义构建可用环境变量 `HG_UPSTREAM_CONFIG_URL` 指向自有 HTTPS 地址；设为空字符串则关闭远程清单，只用内置默认值。
- 客户端冷启动时异步 `GET` 一次，回到首页时也会检查；未超过 6 小时 TTL 不发请求，不轮询；成功结果缓存 6 小时。
- 只做匿名、只读请求；不带 Cookie、账号、设备标识；不跟随重定向；响应上限 32 KiB。
- 版本切换（升级 app）后如果缓存的清单没有匹配当前版本的 variant，会在下次冷启动重新拉取。
- 拉取失败、超时、HTTP 非 200、JSON 非法、`schema` 不认识、host/path 未通过校验时，**保留上次有效缓存**；从未成功过则使用内置默认值。

## 清单格式（schema 1）

```json
{
  "schema": 1,
  "revision": "2026-12-22.1",
  "variants": [
    {
      "minVersionCode": 0,
      "maxVersionCode": 999999,
      "hosts": {
        "feed": ["api5-normal-sinfonlinea.fqnovel.com", "api5-normal-hl.fqnovel.com"]
      },
      "paths": {
        "reading/bookapi/search/tab/v": "reading/bookapi/search/tab/v"
      },
      "disabled": []
    }
  ]
}
```

- `revision`：仅用于运维/日志区分，`[A-Za-z0-9._-]`，1–64 字符；每次改动建议递增。
- `variants`：按 `VERSION_CODE` 命中的区间；区间不允许重叠，最多 8 个。`minVersionCode` / `maxVersionCode` 必须在 `0..999999`。
  - 有 `variants` 时，找不到匹配区间整份清单不生效（回退内置）。
  - 也可不写 `variants`，改为在顶层直接写 `hosts` / `paths` / `disabled`（作为所有版本的基础值）。顶层基础值和命中 variant 的覆盖项按 key 合并：variant 同名 key 优先，`disabled` 取并集。
  - 要「整体回滚到内置默认」又不想删文件，可发布一个所有区间都为空的 variant（如只写 `minVersionCode` / `maxVersionCode`）。
- `expiresAt`（可选，Unix 秒）：当前时间超过它，整份清单失效。`issuedAt` 同上限约束；若同时存在要求 `expiresAt >= issuedAt`。
- 不认识的顶层/对象字段会被忽略；任何校验失败整份清单作废，不会只应用一半。

### 可以覆盖的 host 组

每个组最多 8 个 host，必须是不含协议、端口、路径的 DNS 名，且只允许 `*.fqnovel.com` / `*.snssdk.com`。不写则用调用方的内置默认列表。

| 组 | 用途 | 内置默认（顺序即优先级） |
| --- | --- | --- |
| `feed` | 推荐、分类、听书/小说目录与 UGC 等主要请求 | a → hl → lf → b |
| `related` | 相关推荐、同 IP 季表 | c → hl → lf → b |
| `search` | 视频/听书搜索 | a |
| `comment` | 分集评论、整剧评论、弹幕列表 | b |
| `preload` | 详情 preload（另作旧版 `video_tab` 回退主机） | b |
| `register` | 设备注册 | log5-applog-lf.fqnovel.com |
| `playback_model` | 播放取流模型 POST 主机池 | a → b → hl → lf |
| `playback_video_model` | 播放 `video_tab` 模型主机池 | a → c |
| `video_tab` | `video_tab` 取流主机 | b |

> 自建播放代理（在设置里配置）以及带 `PROXY_*` 环境变量的自建构建，仍然优先使用各自配置；远程清单只覆盖内置默认值。

### 可以覆盖的路径

key 与 value 都是**不含前导斜杠的 host 相对路径**，只允许字母数字和 `._~:/-`，不能有 `//`、`..`，最长 180 字符；最多 64 条。未列出的路径沿用客户端内置值。

以下为当前已接入远程覆盖的 key（部分动态路径只在代码中拼出默认值，见括号说明）：

| 分类 | 路径 key |
| --- | --- |
| 搜索 / 书城 / 推荐 | `reading/bookapi/search/tab/v`、`reading/bookapi/bookmall/tab/v1/`、`reading/bookapi/detail/related_book/v1/`、`reading/bookapi/plan/v:version/` |
| 小说目录 / 章节 / 书评 | `reading/bookapi/directory/all_items/v`、`reading/bookapi/directory/all_items/v/`、`reading/reader/full/v`、`reading/ugc/novel_comment/book/v1/`、`reading/ugc/novel_comment/item/v1/`；其余 `novelCatalogRequest` / `novelUgcRequest` 传入的路径也按「`reading/bookapi/` 或 `reading/ugc/` + 传入路径」作为 key，具体以代码中传入的默认路径为准 |
| 详情 / 播放 | `novel/player/video_detail/v1/`、`novel/player/multi_video_detail/preload/v1`、`novel/player/multi_video_model/preload/v1`、`novel/player/multi_video_model/v1`、`reading/bookapi/multi-detail/v`、`reading/bookapi/multi-detail/v1/`、`reading/bookapi/video_tab/multi_video_model/v1/`、`reading/bookapi/video_tab/video_model/v1/`、`reading/reader/audio/playinfo/`、`reading/bookapi/audio/playurl/`、`reading/bookapi/audio/detail/`、`reading/bookapi/audio/toneinfo/` |
| 设备 / 其它 | `reading/crypt/registerkey`、`reading/ai_answer_card_stream/v`、`reading/distribution/category/landpage/v/` |

没有列入上表的路径（例如带 `episodeId` 的评论列表 `/novel/commentapi/comment/list/{id}/v1/`、带动态参数的路径、账号云接口、RedfruitCloudLibrary 的其它接口）目前只支持 host 组覆盖，或仍是内置写死路径。不要凭猜测写入不存在的 key：不会报错，但也不会生效。

### 功能开关 `disabled`

数组里的名字会让对应的 UI 入口隐藏/提前返回：

| 开关 | 效果 |
| --- | --- |
| `novel.related` | 隐藏小说相关推荐入口，并阻止跳转 |
| `novel.comments` | 隐藏书评/章评入口，并阻止跳转 |

接口改动但短期无法修时，先把对应开关加入清单，能快速止损；恢复后移除即可。

## 发布 / 回滚步骤

1. 编辑 [`website/upstream-routes.json`](../website/upstream-routes.json)，修改 `revision`。
2. 本地校验：`.\gradlew.bat :app:testDebugUnitTest --tests "com.hongguo.watch.upstream.UpstreamManifestTest"`（`shippedWebsiteManifestIsValidAndCoversCurrentVersion` 会解析仓库里的实际文件）。
3. 提交并推送到 `main`；`Deploy project website` 工作流会把 `upstream-routes.json` 一起发布到 Pages。
4. 客户端在下次冷启动或回到首页（且缓存超过 6 小时）时拉取并应用；新版本 app 如果缓存清单里没有匹配 variant，会立即重拉。
5. 回滚：改回上一版 JSON 并递增 `revision`，或使用空 variant。紧急情况下仓库回滚后，已缓存坏清单的客户端最长 6 小时内仍会使用旧清单——所以发现坏配置时应尽快发布修正版，而不是只 revert。

## 边界与后续

- 不能远程改变响应 schema、签名算法、公共 query 版本 profile（`72232` / `74532` 等）、播放选流策略或账号写路径。
- 远程清单是**运维加速器**，不是替代契约测试和错误分类：后续仍需补 `RouteError` / `RouteHealth` / fixture 回归，让 host 失败、限流、鉴权、解析失败有不同处理，而不是无差别轮询。
- 新增可远程覆盖的路径/host 组时，要在代码里通过 `UpstreamRoutes.path(...)` / `UpstreamRoutes.hosts(...)` 接入，并更新本文件和 `website/upstream-routes.json`。
