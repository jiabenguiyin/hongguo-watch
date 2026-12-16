# 上游接口巡检

在 GitHub [Actions](https://github.com/jiabenguiyin/hongguo-watch/actions/workflows/upstream-contract.yml) 打开 **Upstream contract**，可用 **Run workflow** 手动执行。定时任务每天在 UTC 00:17（UTC+8 08:17）触发。巡检代码合并到主分支后会立即触发一次。涉及巡检的 PR 用本地样例跑离线回归。

在线任务会查看 openhongguo 公开契约 CI 最近一次已结束的定时运行。超过 48 小时、失败或取消时，参考项会标红。每条已配置的线路分别显示结果。任一检查失败会让在线任务失败。

## 配置要巡检的线路

在仓库 **Settings → Secrets and variables → Actions** 新建名为 `HONGGUO_CONTRACT_TARGETS` 的仓库 Secret，值为 JSON 数组，每次最多检查四条线路。每个对象对应一条有权测试的线路，可以填已有的服务地址。自建播放代理提供健康和取流接口，搜索和详情需要另有可访问的接口。

| 字段 | 说明 |
| --- | --- |
| `name` | 必填，巡检摘要里的线路名称，例如 `primary` 或 `backup`。限小写字母开头，后面可跟小写字母、数字、短横线或下划线，最长 24 字符。 |
| `base_url` | 必填，HTTPS 源站地址，例如 `https://relay.example`，只填协议、主机和可选端口。 |
| `token` | 可选，Bearer 令牌只发给配置的源站。 |
| `health` | 可选，默认 `false`。设为 `true` 时检查 `GET /health`。 |
| `episode_id` | 可选，填写字符串。配置后巡检会用该分集检查取流。 |
| `search_path`、`detail_path` | 可选，成对填写同一源站的绝对路径，例如 `/search` 和 `/detail`。启用时同时填写 `query`、`series_id` 和 `episode_id`。 |
| `query`、`series_id` | 要搜索的剧名或关键词，以及预期命中的剧集 ID。 |
| `media_hosts` | 可选，允许读取的 HTTPS 媒体主机名数组。写完整主机名，例如 `media.example`。配置后从取流结果中选择首个符合条件的地址。 |

如果暂时没有部署线路，可留空 Secret。任务仍会检查公开参考 CI，摘要会单独显示部署线路未配置。

已有自建播放代理时，可以先按下面的格式检查健康和取流。将示例地址和分集 ID 换成实测可用的值，服务启用认证时在同一对象添加 `token`。

```json
[
  {
    "name": "primary",
    "base_url": "https://relay.example",
    "health": true,
    "episode_id": "123456789"
  }
]
```

## 每一步检查什么

| 阶段 | 通过条件 |
| --- | --- |
| 健康 | `GET /health` 返回 `ok: true` 及 `service: "hongguo-playback-proxy"`。 |
| 搜索 | `GET <search_path>?query=…` 返回 `{"items":[{"id":"…","title":"…"}]}`，其中包含预期的 `series_id`。 |
| 详情与分集 | `GET <detail_path>?series_id=…` 返回 `{"id":"…","episodes":[{"id":"…","number":1}]}`。剧集 ID 必须一致，指定分集必须存在且集号为正数。 |
| 取流 | `GET /v1/stream?episode_id=…&quality=auto` 返回对应分集、未过期的响应以及至少一个 HTTPS 播放地址。响应格式见[客户端解析逻辑](../app/src/main/java/com/hongguo/watch/upstream/PlaybackProxyClient.kt)。 |
| 媒体 | 从允许的主机对首个候选地址发出 `Range: bytes=0-1023` 请求，检查媒体可读。媒体请求独立发送，拒绝重定向。 |

从工作流执行记录的 **Summary** 查看结果。命令也会把经过脱敏的摘要写到标准输出，GitHub Actions 会将这一摘要写入 `GITHUB_STEP_SUMMARY`。

## 在本机运行

把配置 JSON 从仓库外加载到当前终端的 `HONGGUO_CONTRACT_TARGETS` 环境变量，再在仓库根目录运行巡检。只跑离线回归时，直接执行第二条命令。

```sh
python scripts/upstream_contract.py
python -m unittest discover -s scripts -p test_upstream_contract.py
```
