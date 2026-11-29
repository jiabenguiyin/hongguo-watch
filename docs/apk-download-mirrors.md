# APK 更新下载镜像

国内访问 GitHub Releases 常不稳定。0.5.8 起应用内「检查更新 / 下载安装」支持 **内置镜像源**（设置页）。

## 行为

| 模式 | 说明 |
| --- | --- |
| **自动镜像**（默认） | APK 下载用前缀代理（默认节点 `ghfast.top`）；检查更新走独立 API 代理池 |
| **GitHub 官方** | 直连 `api.github.com` 与 Release Assets |

**区域：** 自动镜像下，若设备不像中国大陆（系统国家码非 `CN`，且时区也非 `Asia/Shanghai` 等大陆区），**APK 下载跳过 CN 镜像、只走 GitHub 官方**。检查更新 API 仍按其自身备用池，不受此限制。

大陆自动镜像下 **APK 下载** 仅使用 2026-11-29（北京时间）**上海**复测 **13/13 全轮通过** 的 9 个前缀（按中位速），最后回落官方 GitHub：

1. 选中节点（默认 `ghfast.top`）
2. `cdn.akaere.online`
3. `gh.monlor.com`
4. `fastgit.cc`
5. `github.ikgy.top`
6. `git.669966.xyz`
7. `down.mxw.xx.kg`
8. `tvv.tw`
9. `gh.my-website.ccwu.cc`
10. GitHub 官方

手动「调整镜像」目录与上表一致，**不含** meali / jiashu / 任何非 100% 源。下载完成与复用缓存前会核对发布资产 **size**（有 SHA-256 再核）；短包或不匹配则丢弃并试下一源。用户取消下载会立即停止，不再试下一个地址。

**发布 API**（检查更新）与 APK 池完全独立：忽略设置里选中的 APK 节点，**绝不使用** `gh.meali.top` / `jiashu.1win.eu.org`。自动模式下依次尝试：

1. `ghproxy.imciel.com`
2. `gh-proxy.com`
3. `cdn.gh-proxy.com`
4. `ghfast.top`
5. `gh.ddlc.top`
6. `gh.monlor.com`
7. 官方 `api.github.com`

## 设置

- **内置镜像源** → 切换「GitHub 官方」或「自动镜像」
- **调整镜像** → 从上海全过 9 源中选择节点

## 浏览器手动下载

也可把 Release Assets 链接改写成前缀形式，例如：

```text
https://github.com/jiabenguiyin/hongguo-watch/releases/download/v0.6.0/hongguo-watch-0.6.0-arm64-v8a.apk
→
https://ghfast.top/https://github.com/jiabenguiyin/hongguo-watch/releases/download/v0.6.0/hongguo-watch-0.6.0-arm64-v8a.apk
```

请只从本仓库 Releases 或可信前缀代理获取安装包；勿使用来源不明的第三方改包。
