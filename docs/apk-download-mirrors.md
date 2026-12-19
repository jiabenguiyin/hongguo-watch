# APK 更新下载镜像

在「我的 → 设置 → 内置镜像源」或更新提示的「选源」打开镜像页面。测速完成后，应用会选中本次试下载最快的有效线路，也可以点列表手动指定。

## 测速用量

- 手动在未按流量计费的 Wi-Fi 测速时，官方源和每个镜像各读取最多 1 MB 的 APK 片段。17 条线路全部响应时，APK 片段合计最多约 17 MB。
- 移动流量或按流量计费的网络会先提示确认。整轮 APK 片段合计最多 1.25 MB，加上版本查询和连接开销，界面提示约 1.5 MB。正式下载安装包会另外消耗流量。
- 默认顺序的下载流程可在非计费网络做短测速。用户在计费网络上点下载时会跳过这一步。

测速只比较当前网络中的同一发行包片段。连接切换或镜像状态变化时，可重新测速。正式下载完成或复用缓存前会核对发布资产大小和可用的 SHA-256，失败会尝试下一线路。

## 下载顺序

| 模式 | 说明 |
| --- | --- |
| **默认顺序** | 大陆环境按下表尝试镜像，最后尝试 GitHub 官方。其他地区默认直连 GitHub。下载前短测速通过的线路可优先尝试。 |
| **测速或手动选源** | 优先使用选中的线路，失败后尝试其余内置镜像及 GitHub 官方。 |
| **仅 GitHub 官方** | 下载和检查版本均直连 GitHub。 |

以下是 APK 的默认镜像和备用顺序。

1. `gh.acmsz.top`
2. `ghfast.top`
3. `jiashu.1win.eu.org`
4. `777.z321.cc.cd`
5. `g.z321.cc.cd`
6. `gh.chjina.com`
7. `g.blfrp.cn`
8. `gh.idayer.com`
9. `cdn.akaere.online`
10. `gh.monlor.com`
11. `fastgit.cc`
12. `github.ikgy.top`
13. `git.669966.xyz`
14. `down.mxw.xx.kg`
15. `tvv.tw`
16. `gh.my-website.ccwu.cc`

镜像节点因网络环境和运营情况而有所波动。列表中的备用节点保留，用于不同网络下的回退。

## 检查版本

检查版本通过独立的 Releases API 线路。设置中选中的 APK 镜像不会改变检查版本的先后顺序。除了「仅 GitHub 官方」模式，应用按以下顺序尝试。

1. `gh-proxy.com`
2. `cdn.gh-proxy.com`
3. `gh.ddlc.top`
4. `gh.monlor.com`
5. 官方 `api.github.com`

`ghfast.top` 和 `jiashu.1win.eu.org` 仅用于 APK 下载。

## 浏览器手动下载

打开 [最新正式版](https://github.com/jiabenguiyin/hongguo-watch/releases/latest)，在 Assets 下找到以 `-universal.apk` 结尾的文件。需要用镜像时，复制该文件的下载链接，在最前面加上 `https://gh.acmsz.top/`。保留原链接中的 `https://` 和完整版本号。

从原发布页获取 `SHA256SUMS.txt`，核对 APK 的 SHA-256 后再安装。两者不一致时请删除下载文件，换源重试。

## 蓝奏云备用渠道

下个版本起，Release 文案提供蓝奏云分享链接时，更新弹窗会多一个「蓝奏云」按钮；
下载失败时也会提示「蓝奏云下载」和「重试」。点击会打开系统浏览器进入分享页，
由蓝奏云页面完成下载，不经过内置镜像。

发版时在 Release 正文「安装包」下加一行即可：

```markdown
- **蓝奏云**：https://www.ilanzou.com/s/xxxx
```

分享页有 JS 反爬和动态直链，应用不解析直链，只把链接交给浏览器；建议使用无提取码分享。
如必须设提取码，把 `提取码：xxxx` 写在链接行后 3 行内，应用会复制提取码并提示。
没有系统浏览器时，应用会尝试把链接复制到剪贴板。

蓝奏云下载完成后，仍请用 Release 的 `SHA256SUMS.txt` 核对 APK 的 SHA-256。
