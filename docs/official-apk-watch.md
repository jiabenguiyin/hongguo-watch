# 官方 APK 接口基线静态巡检（official-apk-watch）

`scripts/official-apk-watch.py` 是 0.8.1 起的**独立、离线**工具：官方每次发新 APK（例如
`7.5.x`）时，用一份新的官方 APK / zip 归档 / 已解包目录与
[`scripts/official-apk-baseline.json`](../scripts/official-apk-baseline.json) 对比，快速列出
host、接口路径、版本 profile、签名线索、响应字段和关键类名的变化，辅助 0.8.2 / 下一版客户端更新底层基线。

它是远程接口清单的「双保险」：

- 远程接口清单（[远程接口清单](upstream-routes.md)）可以在不发版的情况下修 host / path / profile / 开关；
- **schema、签名算法、播放/解析协议的变化无法靠远程清单修复**，必须看新 APK 并更新客户端；本工具负责尽早把差异摆出来；
- 本工具只是**静态巡检**：不安装或运行 APK、不反编译、不联网、不请求官方业务接口、不绕过授权、
  不自动改任何客户端代码；默认只读，只有显式 `--update-baseline` 才会写基线 JSON。

静态字符串线索**不等于**协议可用或 schema 已确认。最终结论必须经过实机播放/阅读与契约测试。

## 1. 快速开始

在仓库根目录（或任意目录；脚本按自身位置寻找默认基线）执行，Windows PowerShell / Linux 均可：

```powershell
# 只读对比，stdout 为中文摘要；--json 写完整报告（确定性、UTF-8、无时间戳）
python scripts/official-apk-watch.py 'D:\apk\hongguo-official-7.5.0.32.apk' --json report.json

# 也可以传 zip 归档、原始 DEX、文本样本，或已解包目录（jadx/apktool 输出）
python scripts/official-apk-watch.py .\decoded-dir\ --json report.json

# 只有确认要接受新基线时才写回 JSON（默认只读；写入前有包名/版本/证据检查）
python scripts/official-apk-watch.py 'D:\apk\hongguo-official-7.5.0.32.apk' --update-baseline
python scripts/official-apk-watch.py 'D:\apk\hongguo-official-7.5.0.32.apk' --update-baseline --set-profile playback=7.5.0.32

# 不带目标：只打印当前基线摘要
python scripts/official-apk-watch.py

# 离线回归（38 个 unittest，全部合成夹具，不需要真实 APK）
python -m unittest scripts/test_official_apk_watch.py -v
python -m unittest discover -s scripts -p "test_official_apk_watch.py" -v
```

Linux 下把 `python` 换成 `python3` 即可；只依赖 Python 3 标准库。脚本启动时把 stdout / stderr 设为
UTF-8（Windows PowerShell 7 可直接显示中文；重定向到文件时也是 UTF-8）。

退出码：`0` 成功；`1` 只读比较发现差异且显式加了 `--fail-on-change`；`2` 输入/基线/参数错误或
更新被安全守卫拒绝（错误信息在 stderr，不打印 traceback）。

## 2. 基线 JSON 里有什么

当前基线对应 **0.8.1 客户端内置的官方 7.4.9.32（versionCode 74932）** 约定：

| 字段 | 当前值 / 说明 |
| --- | --- |
| `officialVersionName` / `versionCode` | `7.4.9.32` / `74932` |
| `package` | `com.phoenix.read` |
| `profiles` | `common=74532/7.4.5.32`、`search=72232/7.2.2.32`、`feed=73532/7.3.5.32`、`playback=74932/7.4.9.32`、`comments=74332/7.4.3.32`（与 [seed](upstream-server-seed.json) 及客户端默认值一致） |
| `profileWatch` | 静态 diff 使用的观察集合（codes / versionNames / pairs）；初始等于当前 5 个 profile |
| `hostGroups` | 与 seed 相同的 9 个 host 组（feed/related/search/comment/preload/register/playback_model/playback_video_model/video_tab） |
| `hosts` | 11 个已知 host：`api5-normal-{sinfonlinea,sinfonlineb,sinfonlinec,hl,lf,lq}.fqnovel.com`、`reading.snssdk.com`、`log5-applog-lf.fqnovel.com`、`is.snssdk.com`、`novel.snssdk.com`、`vas-lf-x.snssdk.com` |
| `endpoints` | 69 条主要接口（seed 的路径 + 当前客户端实际用到的播放、评论、书架、账号、passport 等路径）；规范化为无首尾斜杠 |
| `signature` | `headers`: `x-gorgon/x-argus/x-ladon/x-medusa/x-helios/x-khronos`；`tokens`: `Argus/Gorgon/Helios/Khronos/Ladon/Medusa/MetaSec/Signer/Simon`；`artifacts`: `libmetasec_ml.so` |
| `classHints` | 7.4.9.32 研究记录中的请求/协议类线索：`GetVideoModelRequest`、`GetVideoBizParam`、`UgcApi_novelCommentDigg`、`DiggRequest` |
| `responseFields` | 37 个响应字段关注项：`video_data/video_detail/video_model/video_model_data/video_list/book_data/book_list/series_*/episode_cnt/followed_cnt/play_url/...` |
| `pathRoots` | 扫描的路径根：`reading`、`novel`、`passport`、`service` |
| `sources` / `notes` | 基线依据的仓库文件引用与维护约束 |

**重要：这是一份「关注清单」，不是官方 APK 的完整字符串清单。** 官方 7.4.9.32 的原始 APK 未随仓库
归档（2026-12-22 在本机可找到同版本号的修改版/预装样本，SHA-256 与既有官方归档记录不一致，因此未拿它
覆盖基线），所以：

- `sha256` 初始为 `null`、`sha256Scope` 为 `unavailable`；由真实官方 APK 更新后会自动写入；
- 首次对完整官方 APK 运行，会出现大量「新增」host / endpoint / 字段候选和若干「消失」项——这是因为
  官方 APK 里本来就有比关注清单多得多的字符串，**不是**一次发版就改了上千处；
- 确认接受后运行一次 `--update-baseline`，新基线的 `hosts/endpoints/signature/...` 会替换为完整扫描结果，
  之后发版对比才有干净的 delta；但请先 review，并保持 `sources` / `notes` / 私有信息约束。

基线不写任何账号、Cookie、设备标识、密钥、签名私钥、抓包凭据；更新后请 `git diff` 复核。

## 3. 输入与静态提取方式

- **APK / zip**：用 `zipfile` 读取；`AndroidManifest.xml` 支持二进制 AXML（脚本内置轻量解析器）与普通 XML，
  读取 `package`、`android:versionName`、`android:versionCode`；不会校验 APK 签名证书/来源，来源需自行确认并记录 SHA-256。
- **DEX**：扫描所有 `*.dex` 的字符串表（`string_ids` → MUTF-8 字符串），不执行、不反编译、不分析控制流。
  `classes.dex`、`classes2.dex`… 都扫；单个 DEX ≤256 MiB、最多 128 个。
- **资源与文本**：扫描打包的文本类文件（`.json/.xml/.txt/.properties/.js/.html/.smali/.java/.kt/...`，
  每文件 ≤4 MiB、合计 ≤128 MiB），覆盖 assets 配置、jadx/apktool 源码字符串；不解析 `resources.arsc`、`resources.arsc` 之外资源、图片、`.so` 内容。
- **已解包目录**：递归扫描目录（跳过 `.git` 与符号链接）；读取 `AndroidManifest.xml` / `res/AndroidManifest.xml`
  （或 `apktool.yml` 的 `versionInfo` / `package` 回退）、`*.dex` 与文本源码；目录内容 SHA-256 为
  **tree SHA-256**（按相对路径排序的「路径 + 大小 + 文件哈希」摘要），不是 APK 文件哈希。
- **原始 DEX / 文本**：可作样本扫描，但没有 `AndroidManifest.xml` 时不能得到 APK 元信息，`--update-baseline` 会拒绝。
- **拆分 APK**：未实现自动合并（base + split）；请传入完整合并 APK，或把完整 `AndroidManifest.xml` 与
  `classes*.dex` 放到一个目录后传入。
- **上限是保守的**：`--max-endpoints`（默认 4000）、`--max-hosts`（500）、`--max-field-candidates`（600）
  可调；超限会截断并警告，且 `--update-baseline` 会拒绝写入被截断的结果。

### 3.1 提取与筛选规则（为什么不是「所有字符串」）

- **host**：`*.fqnovel.com` / `*.snssdk.com`（含子域，统一小写）。
- **endpoint**：只保留「像 HTTP 接口」的路径，过滤 DEX 里的类名/页面路由：
  - 版本段 `v` / `v1` / `v2` / `v:version` / `v{version}`，或核心模块段
    `bookapi / player / commentapi / reader / crypt / distribution / user / ugc`，或
    `novel/<数字>/...`；`passport/*` 保留；`service/<数字>/...` 保留；拒绝大写段、单字母噪声段、`.html` 等；
  - 末尾斜杠、查询串、首斜杠会被规范化；`/reading/...`、`/novel/...` 等路径都一样。
  - 这套规则用于压低 7.4.9.32 同族 APK 中大量 `novel/base/cn/...` 类名、`novel/a` 页面路由噪声；
    它仍可能漏掉/误收少量路径，所以端点差异只用于人工排查线索。
- **版本 profile**：在字符串中找 5–8 位 `7…32` 数字串（如 `74532`/`74932`）及四段 `7.x.y.32` 版式
  （如 `7.4.9.32`；由四段数字推导 versionCode）。注意：官方 APK 里部分 profile 常量是请求时动态拼的，
  不一定以明文出现；**扫描没看到不等于常量已废弃**，例如 7.3.9.32 真包只出现 `73932` 等少数值。
- **签名线索**：`signature.headers` 的全部 6 个 header 会检查（大小写不敏感）；`tokens` 按
  `Argus/Gorgon/Helios/Khronos/Ladon/Medusa/MetaSec/Signer/Simon`（`Signer` 做成词边界，避免 `Designer` 误报）；
  `artifacts` 按文件名收集（命中 `metasec/gorgon/argus/ladon/medusa/helios/khronos/signer/signature` 的
  `.so` 等，例如 `libmetasec_ml.so`）。DEX 里 header 名可能被混淆/动态生成/在 `.so` 中，
  因此「header 消失」不证明签名协议变了；它只是提示去实机抓包复核。
- **响应字段**：`responseFields` 是关注名单的出现情况（DEX 字符串要求**整串等于**字段名，避免
  `/novel/player/video_model/v1` 被误当成 `video_model` 响应字段；文本源码/JSON 用边界匹配）。
- **响应字段候选（未确认，`responseFieldCandidates`）**：只做启发式提示，不进入确认的 schema 判断：
  命名必须形如 snake_case，并且满足以下之一：沿用基线字段的「前缀族 + 常见响应后缀」（如
  `video_*_list`、`book_*_url`），或包含足够长的基线字段作前缀/后缀（如 `new_video_data`、
  `video_detail_v2`）。注意 `aweme_data` 这类基线没有的家族不会自动出现；候选数也受上限限制。
  候选不是确认字段，不要仅凭它改解析器。
- **类线索**：`GetVideoModelRequest` / `GetVideoBizParam` / `UgcApi_novelCommentDigg` / `DiggRequest`
  等关键类名字符串出现情况。

## 4. 报告字段

`--json` 输出（按 key 排序、2 空格缩进、UTF-8、LF，无时间戳；同一输入与参数可逐字节复现；
比较模式不嵌入绝对路径，更新模式只在 `update.baselinePath` 记录基线路径）：

```jsonc
{
  "schemaVersion": 1,
  "tool": "official-apk-watch",
  "toolVersion": "1.0.0",
  "mode": "compare",                    // compare | update-baseline | baseline-only
  "disclaimer": "……只做离线静态巡检……",
  "baseline": { /* 本次比较所使用的完整基线（更新模式下为更新前） */ },
  "input": { "kind": "apk", "name": "...", "sizeBytes": 0, "sha256": "…", "sha256Scope": "file", "memberCount": 0 },
  "apk": { "versionName": "7.5.0.32", "versionCode": 75032, "package": "com.phoenix.read",
           "sha256": "…", "sha256Scope": "file", "metadataSource": "AndroidManifest.xml", "metadataStatus": "ok" },
  "extraction": {
    "coverage": "dex+text",             // dex+text | dex-only | text-only | metadata-only
    "dex": { "files": [{"name": "classes.dex", "bytes": 0, "strings": 0}], "totalBytes": 0, "totalStrings": 0 },
    "text": { "files": 0, "bytes": 0 },
    "manifest": { "source": "AndroidManifest.xml", "format": "binary-axml", "stringsScanned": 0 },
    "limits": { /* 实际生效的预算与上限 */ },
    "totals": { "hosts": 0, "endpoints": 0, "fieldCandidates": 0 },
    "truncated": { "hosts": false, "endpoints": false, "responseFieldCandidates": false },
    "warnings": ["……"]
  },
  "observed": { "hosts": [], "endpoints": [],
                "profiles": {"codes": [], "versionNames": [], "pairs": []},
                "signature": {"headers": [], "tokens": [], "artifacts": []},
                "classHints": [], "responseFields": [], "responseFieldCandidates": [] },
  "diff": {
    "changed": true,
    "version": { "baselineVersionName": "7.4.9.32", "targetVersionName": "7.5.0.32",
                 "baselineVersionCode": 74932, "targetVersionCode": 75032,
                 "changed": true, "level": "minor", "direction": "newer" },
    "package": { "baseline": "com.phoenix.read", "target": "com.phoenix.read", "changed": false },
    "added":   { "hosts": [], "endpoints": [], "profiles": {"codes": [], "versionNames": [], "pairs": []},
                 "signature": {"headers": [], "tokens": [], "artifacts": []},
                 "classHints": [], "responseFields": [], "responseFieldCandidates": [] },
    "removed": { /* 同结构 */ },
    "counts": { "added": { /* 各子类计数 */ }, "removed": { /* 同 */ } },
    "totalAdded": 0, "totalRemoved": 0,
    "namedProfiles": [{"name": "playback", "versionCode": "74932", "versionName": "7.4.9.32", "presentInTarget": false}],
    "staleNamedProfiles": ["playback"],
    "officialVersionInNamedProfiles": false
  },
  "update": { "requested": false, "applied": false }
}
```

- 差异按 `added` / `removed` 的 host / endpoint / profile(code、versionName、pair) / signature(header、token、artifact) /
  classHints / responseFields / responseFieldCandidates 分类；`counts` 给出计数。
- 仅版本名/版本码变化时 `totalAdded/Removed` 可为 0，但 `diff.changed` 仍为 true；包名变化也单独标出。
- 更新模式 `update` 还会有 `beforeSha256`、`afterSha256`、`baselinePath`、`profileOverrides`，
  报告另带 `baselineAfterUpdate`；默认只读时 `update.requested=false` 且不写基线。
- `namedProfiles` 显示基线 5 个命名 profile 是否仍在目标 profile 候选里；`staleNamedProfiles` 列出没有看到的命名 profile。
  `profiles`（命名常量）不随自动扫描乱改，见下。

### 输出示例（stdout 摘要，节选）

```text
官方红果 APK 静态巡检（只读对比）
目标: hongguo-official-7.5.0.32.apk（apk，… bytes，SHA-256 4a274905485d0d98…）
APK: com.phoenix.read  7.5.0.32（versionCode 75032）[元信息 ok，来源 AndroidManifest.xml]
基线: com.phoenix.read  7.4.9.32（versionCode 74932）
提取: coverage=dex+text；DEX 30 个 / 字符串 1657970 条；文本 335 个 / 6749634 bytes；manifest=AndroidManifest.xml（binary-axml）
版本: 7.4.9.32 -> 7.5.0.32（minor，versionCode 74932 -> 75032，较新）
差异: 新增 … 项，消失 … 项；相对基线存在变化
  [新增]
  hosts（…）: …
  endpoints（…）: …
  profile code（…）: …
  profile versionName（…）: …
  签名 header（…）: …
  签名 token（…）: …
  响应字段候选（未确认）（…）: …
  [消失]
  …
提示: 命名 profiles 尚未包含目标官方版本 7.5.0.32/75032，确认后可用 --update-baseline --set-profile playback=7.5.0.32 更新
提示: 仅静态字符串线索；不等于协议可用或 schema 已确认。必须再做实机与契约测试。本工具未联网、未改业务代码。
JSON 报告: report.json
```

（上面的数字用 `…` 占位，避免把一次示例当成真实发版结论；真实摘要会给出计数与每类前 20 项，完整列表在 JSON。）

## 5. 更新模式：`--update-baseline`

默认**只读**；只有同时给出待检目标和 `--update-baseline` 才写回 `--baseline`（默认
`scripts/official-apk-baseline.json`）。写回是原子的（临时文件 + `os.replace`）。

写入前检查（任一不满足即退出 2，不修改基线）：

1. 目标必须有完整 APK 元信息 `versionName` / `versionCode` / `package`（文本、仅 manifest、DEX 单独文件都不行）；
2. 必须有可用的静态扫描内容（DEX 字符串或文本），且没有被输出上限截断；
3. 目标 `package` 与基线不一致需 `--force`；
4. 目标 `versionCode` 低于基线，或**同版本但内容不同**，需 `--force`（避免把旧版/重新打包样本误当新基线）；
5. 目标与基线完全一致时是幂等 no-op（不写文件）；
6. `--set-profile NAME=VERSIONNAME`（或 `NAME=CODE:VERSIONNAME`）必须指向扫描里观察到的新 profile，
   否则需 `--force`；只接受已有 profile 名（common/search/feed/playback/comments）。

写回内容：

- `officialVersionName`、`versionCode`、`package`、`sha256`/`sha256Scope` 更新；
- `hosts`、`endpoints`、`profileWatch`、`signature`、`classHints`、`responseFields`、
  `responseFieldCandidates` **替换为本次扫描结果**（完整基线的含义是「上次确认的整包扫描观察」）；
- `profiles`（命名常量）、`hostGroups`、`sources`、`notes` **保留**；确认了新 profile 后用
  `--set-profile playback=7.5.0.32` 这类显式参数改；
- `lastUpdate` 记录本次确认的来源版本/SHA/扫描规模（无时间戳，保持确定性）；
- `sha256` 改为真实 APK 哈希（目录输入则是 tree SHA-256，`sha256Scope=directory-tree`）。

示例（先看后更）：

```powershell
python scripts/official-apk-watch.py .\hongguo-official-7.5.0.32.apk --json review-7.5.0.32.json
# 人工 review + 实机/契约验证后：
python scripts/official-apk-watch.py .\hongguo-official-7.5.0.32.apk `
  --update-baseline --set-profile playback=7.5.0.32 --json update-7.5.0.32.json
git diff -- scripts/official-apk-baseline.json
# 再用新基线跑一次只读对比，应无 added/removed（命名 profile 若还有旧的，会列在 staleNamedProfiles）
python scripts/official-apk-watch.py .\hongguo-official-7.5.0.32.apk --fail-on-change
```

**为什么 `profiles` 不自动改？** 官方 APK 的静态字符串/Manifest 不能可靠判断某个新 `7.x.y.32` 属于
`common` 还是 `comments`；自动猜会让客户端发错身份头。`profileWatch` 会跟随扫描（保证 diff 干净），
命名 `profiles` 只在人工确认后用 `--set-profile` 改。需要变更的 profile 没出现在扫描里（例如常量在别处）
时，先人工确认，再 `--force` 显式写入。

**不要**把 `--force` 当作日常开关；它只用于已人工确认的「同版本重设基线 / 更换观察对象 / 回冲」等场景。
不要用 `--update-baseline` 更新来源不明的包；工具不验证 APK 证书。

## 6. 与 0.8.2 / 下一版客户端基线更新的配合

建议按以下顺序做，工具只负责第 1、4 步的静态线索，**不会改任何客户端代码**：

1. **拿到并确认新 APK**：记录来源、文件名、字节数、SHA-256；不要下载来源不明的「官方包」，
   不要在本机运行未知样本。先运行只读对比（`--json` 保存报告）。
2. **按差异优先级逐项判断**（都要结合旧版实测/契约，不能只看字符串）：
   - `signature.headers/tokens/artifacts`：先判断是字符串被混淆/动态生成，还是签名栈真变了；用实机抓包核对
     `x-gorgon/x-argus/x-ladon/x-medusa/x-helios/x-khronos`、`libmetasec_ml.so` 等；必要时看 `Signer.kt` /
     `V5Constants.kt` / `MetaSecPlayback.kt`。
   - `hosts`：新 host 是官方 API 池扩容还是 CDN/日志/埋点；更新 `UpstreamEndpoints.kt` / host 组 seed / 白名单；
     未确认的 host 不要进远程可下发池。
   - `profiles`：确认各接口该用哪个 versionCode/versionName；`playback` 通常跟随官方最新，其余不能想当然；
     再改 `AppSourceClient.kt` 默认值和 seed / 远程清单。
   - `endpoints`：重点看 `novel/player/*`、`reading/bookapi/*`、评论/弹幕、搜索/详情/目录等主路径；
     对照 `AppSourceClient.kt`、`MobilePlayback.kt`、`UpstreamEndpoints.kt` 和 `docs/upstream-routes.md`。
   - `responseFields` / `responseFieldCandidates`：候选必须用真实响应或契约测试确认后，才改解析器
     （`VideoDetailParser.kt`、`PlaybackModels.kt`、`AppSourceClient.kt` 等）；**不要**只凭候选改 schema。
   - `classHints`：`GetVideoModelRequest` / `GetVideoBizParam` 等请求模型类线索；类名变化提示请求侧可能改了。
3. **实机 / 契约验证**：单元测试、`Live*Probe` 或等价实测、播放取流/搜索/详情/评论/阅读主链路、抓包确认
   header 与响应字段；再 `.\gradlew.bat :app:testDebugUnitTest`。静态命中不等于协议可用，静态没命中也不等于失效。
4. **更新两个基线**（由人确认、单独提交）：
   - `scripts/official-apk-baseline.json`：`--update-baseline`（+ 确认过的 `--set-profile`）；review diff；
   - 客户端内置 profile/host/path/schema 基线 + `docs/upstream-server-seed.json`（服务端另行发布）：
     与第 2 步确认的结论保持一致。**远程清单只改 host/path/profile/开关，schema/签名永远要靠客户端新版本**。
5. **发布 0.8.2 / 下一版**：新客户端带新内置基线；老客户端继续用旧基线或服务端按 versionCode 下发的旧 variant，
   不要把新协议强塞给旧客户端。服务端发布新的 `generation` 并签名；回滚也发更大 generation。
6. **记录**：在 `lastUpdate` / 发布说明里写明样本 SHA-256、确认人、核对结论。基线里不写抓包 Cookie、设备 ID、token。

`--fail-on-change` 适合 CI/本地门禁：只读且有差异时退出 1（与 `--update-baseline` 互斥）；它只表示「相对
基线有字符串差异」，不是「协议坏了」。若新 APK 没有变化，基线一致时退出 0。

## 7. 自测记录（2026-12-22，离线）

**合成夹具 + 仓库基线回归（必需，可重复）**

```text
python -m unittest scripts/test_official_apk_watch.py -v
Ran 38 tests ... OK        # 本机约 8–10 秒；discover 方式同样通过
```

覆盖：二进制 AXML（UTF-8 与 UTF-16 string pool）与普通 XML 元信息、DEX 字符串表/MUTF-8、
SHA-256（文件与目录 tree）、路径/host/profile 提取与噪声过滤、签名 token/header/artifact 与 `Designer` 误报边界、
响应字段与候选启发式、diff 八个分类与版本级别/方向、只读不写、`--fail-on-change`、目录/jadx 源码/apktool.yml/text 输入、
缺失/损坏 APK/ZIP/DEX/基线错误、截断告警、更新幂等与安全守卫（降级、同版本、包名、缺元信息、无证据、无效 `--set-profile`）、
更新往返与 `--set-profile`、输出确定性（同参数/不同 cwd 逐字节一致、无时间戳、无绝对路径）、
仓库基线必需字段/与 seed 一致/与 `UpstreamEndpoints.kt` `AppSourceClient.kt` host 一致/来源文件存在。

**真实 APK 冒烟（本机已有，不依赖网络，不是单测前提）**

- 找到本机旧官方样本 `apk-audit-novelread.apk`：`com.phoenix.read` **7.3.9.32（73932）**，
  145,240,577 bytes，SHA-256 `27f53a2c1aee8da6a98d91416c802514572ea240f78bc39c83ea2a0296b2ef12`。
  实际运行 8–10 秒：24 个 DEX / 1,350,213 条字符串、311 个文本文件、77 hosts、1,172 endpoints、
  538 字段候选、全部 4 个 classHints 命中、36/37 个响应字段（仅 `final_score_v2` 未见）、
  `libmetasec_ml.so` 命中；`version` 判为较旧（7.4.9.32 → 7.3.9.32，minor）；退出 0。未更新基线。
- 本机另有同版本号 `preinstalled-compare.apk`（`com.phoenix.read` 7.4.9.32/74932，291,382,029 bytes，
  SHA-256 `7d41aa4e29221a1b853640e2bae6fe6f6ae9591d866795fd327d3719f3b09433`）：系本地预装/修改版样本，
  与既有官方 7.4.9.32 归档哈希记录不一致，**未当作官方基线、未用于更新**；只用于冒烟（30 DEX / 1,657,970 字符串、
  1,213 endpoints、572 候选，约 10 秒，退出 0）。它提醒我们：**只看 versionName/versionCode 不够，必须核对 SHA-256/来源**。
- 提醒：`tmp/hg-079-dec20/00_样本和结论说明.md` 记录过用户提供的 **7.5.2.32（75232）** 样本
  （SHA-256 `4a274905485d0d9846e421b0629ce4790ac189842238ece5597b795087e572a6`，305,538,153 bytes），
  但其 APK 不在本次可读归档中，且记录明确说不能当作已核实来源的官方发布包。**本次没有改基线**；
  后续若拿到该包，请按第 6 节流程核对来源并跑本工具。0.8.1 客户端内置基线仍以仓库约定
  `7.4.9.32` 为准，是否升级到新版本由负责人确认。

**已知限制**

- 只读 DEX 字符串表 / Manifest / 文本：不做反编译、控制流、资源表、native `.so` 字符串、加密/混淆还原、
  运行时抓包；split APK 需先合并。DEX 字符串缺失可能是混淆/动态拼接/加密，不代表协议变化；出现也不代表有效。
- endpoint/host 过滤与字段候选是启发式；首次全量对比不是「变更清单」而是「待研判线索 + 历史覆盖差异」。
- 不验证 APK 签名证书/官方来源；不自动改 app/server/docs seed；不联网；不绕过任何授权或访问限制。
- 目录输入的 SHA-256 是 tree hash，不等同于 APK 文件 SHA-256；jadx 重命名/格式变化也会改变 tree hash。
- 上限/截断：扫描结果超限会明确 warning；更新会拒绝截断基线。大 APK 文本超预算时优先保证 DEX 扫描。
- 本工具不是合规审查、安全扫描或官方发布证明；对外发布/分发前请遵守仓库许可、第三方声明与当地法律。

## 五组兼容性测试与静态证据

要核对 0.8.2 内置的 7.5.1.32 内容接口配置，请使用 `--baseline scripts/official-apk-baseline-75132-qa.json`。未指定基线时仍使用较早的参考版本。两个基线都覆盖当前项目的 69 条路径。若报告提示字段截断，可加 `--max-field-candidates 2000`。

JSON 报告中，`observed.rpcMethods` 和 `observed.rpcSources` 分别记录方法及所在 DEX，`endpointCoverage` 列出每条关注路径的匹配类型。仅识别可定位的 DEX 方法字符串；普通资源文本不能升级为方法声明。带版本或场景占位符的路径属于候选，不能据此自动改写版本、请求或生产配置。
