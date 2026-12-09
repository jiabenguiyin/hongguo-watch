# APK 更新下载镜像

国内访问 GitHub Releases 常不稳定。0.5.8 起应用内「检查更新 / 下载安装」支持 **内置镜像源**（设置页）。0.6.x 起大陆「自动镜像」会 **本机测速选优**（思路对齐 [git.hiwiki.org 选择镜像源](https://git.hiwiki.org/zh-CN/mirrors)）。

## 行为

| 模式 | 说明 |
| --- | --- |
| **自动镜像**（默认） | 大陆：下载前对本机探测全过源，按吞吐选最优并短时缓存；检查更新走独立 API 代理池 |
| **手动指定** | 钉选某一全过源优先，其余仍可回退 |
| **GitHub 官方** | 直连 `api.github.com` 与 Release Assets |

**区域：** 自动镜像下，若设备不像中国大陆（系统国家码非 `CN`，且时区也非 `Asia/Shanghai` 等大陆区），**APK 下载跳过 CN 镜像、只走 GitHub 官方**。检查更新 API 仍按其自身备用池，不受此限制。

### 大陆 APK 目录（上海复测全过 · 已剔除 `ghfast.top`）

1. `cdn.akaere.online`
2. `gh.monlor.com`
3. `fastgit.cc`
4. `github.ikgy.top`
5. `git.669966.xyz`
6. `down.mxw.xx.kg`
7. `tvv.tw`
8. `gh.my-website.ccwu.cc`
9. GitHub 官方（兜底）

自动选优会在上述前 8 个节点上做延迟 + Range 小段吞吐探测，按本机结果排序；测速缓存约 30 分钟。测速全失败时回落静态目录顺序 + 官方。

手动「调整镜像 / 手动指定」目录与上表一致，**不含** meali / jiashu / 已废的 ghfast / 任何非 100% 源。下载完成与复用缓存前会核对发布资产 **size**（有 SHA-256 再核）；短包或不匹配则丢弃并试下一源。用户取消下载会立即停止，不再试下一个地址。

**发布 API**（检查更新）与 APK 池完全独立：忽略设置里选中的 APK 节点，**绝不使用** `gh.meali.top` / `jiashu.1win.eu.org` / `ghfast.top`。自动模式下依次尝试：

1. `ghproxy.imciel.com`
2. `gh-proxy.com`
3. `cdn.gh-proxy.com`
4. `gh.ddlc.top`
5. `gh.monlor.com`
6. 官方 `api.github.com`

## 设置

- **内置镜像源** → 「GitHub 官方」或「自动镜像」（测速选优）
- **手动指定** → 从可用全过源中钉选节点（仍保留故障转移）

## 浏览器手动下载

也可把 Release Assets 链接改写成前缀形式，例如：

```text
https://github.com/jiabenguiyin/hongguo-watch/releases/download/v0.6.5/hongguo-watch-0.6.5-universal.apk
→
https://cdn.akaere.online/https://github.com/jiabenguiyin/hongguo-watch/releases/download/v0.6.5/hongguo-watch-0.6.5-universal.apk
```

请只从本仓库 Releases 或可信前缀代理获取安装包；勿使用来源不明的第三方改包。
