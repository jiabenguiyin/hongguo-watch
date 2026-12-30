<div align="center">

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="红果终端 Logo" width="112" height="112" />

# 红果终端 · 红果短剧手表版（hongguo-watch）

**为安卓手表打造的红果客户端 · 追剧、阅读、听书**

[![Release](https://img.shields.io/github/v/release/jiabenguiyin/hongguo-watch?label=Release&color=E85D4C)](https://github.com/jiabenguiyin/hongguo-watch/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/jiabenguiyin/hongguo-watch/total?label=Downloads)](https://github.com/jiabenguiyin/hongguo-watch/releases)
[![Android](https://img.shields.io/badge/Android-7.0%2B-3DDC84)](#设备要求)
[![License](https://img.shields.io/badge/License-GPL--3.0-blue)](LICENSE)

红果终端（hongguo-watch）是一款为安卓手表和小屏 Android 设备设计的开源非官方红果客户端，适配圆屏和方屏。你可以在手腕上追短剧、看漫剧、读小说、听有声书，还能用 AI 根据剧情找剧。视频支持 5 档清晰度、离线弹幕和 DLNA 投屏，小说和有声书支持整本缓存。登录红果账号后，可同步收藏和观看进度，在手机与手表之间接着看。<br>
Hongguo Watch is an unofficial, open-source client for Android watches and small screens. Watch short dramas and animated series, read novels, or listen to audiobooks on round and square displays. It supports offline downloads, AI-assisted search, DLNA casting, and cross-device playback sync.

**[项目官网](https://jiabenguiyin.github.io/hongguo-watch/)** · **[下载最新版 APK](https://github.com/jiabenguiyin/hongguo-watch/releases/latest)** · [新手安装](docs/install.md) · [离线下载与播放](docs/video-cache.md) · [更新记录](https://github.com/jiabenguiyin/hongguo-watch/releases) · [问题反馈](https://github.com/jiabenguiyin/hongguo-watch/issues/new/choose)

</div>

---

## 手表界面预览

以下为 **0.8.0** 正式安装包的模拟器截图。方屏为 410 × 502，圆屏为 410 × 410，点击图片可查看原图。

| 屏幕 | 首页推荐 | 内容详情 | 视频播放 |
| :---: | :---: | :---: | :---: |
| **方屏** | <a href="docs/images/preview-home.png"><img src="docs/images/preview-home.png" alt="方屏 · 首页推荐" width="202" /></a> | <a href="docs/images/preview-detail.png"><img src="docs/images/preview-detail.png" alt="方屏 · 内容详情" width="202" /></a> | <a href="docs/images/preview-player.png"><img src="docs/images/preview-player.png" alt="方屏 · 视频播放" width="202" /></a> |
| **圆屏** | <a href="docs/images/preview-round.png"><img src="docs/images/preview-round.png" alt="圆屏 · 首页推荐" width="202" /></a> | <a href="docs/images/preview-round-detail.png"><img src="docs/images/preview-round-detail.png" alt="圆屏 · 内容详情" width="202" /></a> | <a href="docs/images/preview-round-player.png"><img src="docs/images/preview-round-player.png" alt="圆屏 · 视频播放" width="202" /></a> |

| 屏幕 | 小说书城 | 听书推荐 | 设置 |
| :---: | :---: | :---: | :---: |
| **方屏** | <a href="docs/images/preview-novel.png"><img src="docs/images/preview-novel.png" alt="方屏 · 小说书城" width="202" /></a> | <a href="docs/images/preview-audio.png"><img src="docs/images/preview-audio.png" alt="方屏 · 听书推荐" width="202" /></a> | <a href="docs/images/preview-settings.png"><img src="docs/images/preview-settings.png" alt="方屏 · 设置" width="202" /></a> |
| **圆屏** | <a href="docs/images/preview-round-novel.png"><img src="docs/images/preview-round-novel.png" alt="圆屏 · 小说书城" width="202" /></a> | <a href="docs/images/preview-round-audio.png"><img src="docs/images/preview-round-audio.png" alt="圆屏 · 听书推荐" width="202" /></a> | <a href="docs/images/preview-round-settings.png"><img src="docs/images/preview-round-settings.png" alt="圆屏 · 设置" width="202" /></a> |

## 手表看红果短剧：功能亮点

| 小屏追剧 | 播放体验 |
| --- | --- |
| 推荐、[红果榜单](docs/rankings.md)、分类、搜索（支持网格 / 列表实时切换） | Media3 / IJK + FFmpeg 双内核，**ByteVC2 软解支持 ARM64 和 ARM32** |
| 详情页展示官方评分、整剧剧评、分集选择、自动下一集 | **360p / 480p / 540p / 720p / 1080p 五档清晰度**、软解/硬解选择、双击播停 |
| 库（收藏 / 观看历史 / 离线下载）、断点续播、单行左滑与长按多选删除 | 适应/铺满/拉伸、双指缩放与放大后拖动、横竖屏、防误触锁定、圆屏精简播放器 |
| 条件满足时自动接续下一季，也可设置播完本集暂停 | 0.75–3 倍速、长按临时加速、进度 / 亮度 / 音量手势 |
| 圆屏与大圆角方屏适配、纯黑 OLED 深色界面 | 应用内检查更新、[16 个镜像与 GitHub 官方源测速选优](docs/apk-download-mirrors.md)、诊断反馈 |
| 「我的」红果账号：扫码 / 手机号登录 | 查看云端观看历史与收藏，删除历史可同步官方云端，支持续播与收藏夹管理 |
| 分集 / 分段 / 全季离线下载，可按剧停止下载、续播和更新弹幕 | 在线和离线弹幕、分集图文评论、定时暂停与每日时长限制 |
| 自动适配圆屏和方屏，可调界面缩放、字体大小及安全边距 | 首页、库、我的统一圆角底栏，休息和睡眠提醒可单独设置 |
| **听书频道**：推荐 / 最近 / 离线 / 题材分类与搜索，有声书详情、音色、倍速、定时关闭、后台播放与离线缓存 | **AI 搜剧**：描述剧情找短剧 / 漫剧，流式剧单与推荐理由；失败可重试或回退普通搜索 |
| **分类筛选**：真人剧 / 漫剧 / AI 剧按画风、题材、年代等维度筛选 | **离线缓存位置**：默认内部存储 / 扩展目录 / 外置内存卡 / 自定义路径，支持迁移已有缓存 |

## 常用操作

- **小果 AI**　在「我的 → 小果 AI」找剧、查看最近在看和预约，或在播放器「更多」里问当前剧集的剧情和人物。云端对话受限时，回答记录仅保存在本机。详见[看剧偏好与小果 AI](docs/install.md#看剧偏好与小果-ai)。
- **从漫剧读原著**　在「内容详情 → 原著与相关」点击带「原著小说」标记的书，打开目录或继续阅读。只展示红果明确关联的原著，书名可能与漫剧不同。
- **小说和书架**　首页点「小说」进入书城。「我的 → 电子书」可导入 TXT 或未加密的文字版 EPUB，支持同一 Wi-Fi 扫码传书。阅读菜单可开启「点击全屏翻页」，开启后长按正文打开菜单。详见[手表阅读指南](docs/reading.md)。

- **默认画面比例**　「我的 → 设置 → 播放与弹幕 → 默认画面比例」可选适应、铺满或拉伸。适应保留完整画面，铺满等比裁边，拉伸可能变形。播放中临时调整会随本次切集保留，退出播放器再打开时使用设置中的默认值。
- **投屏（开发版）**　手表或手机与电视连接同一 Wi-Fi，打开电视的 DLNA 接收功能。视频出画后点「更多 → 投屏」，选中电视。投屏后可按 Home、点遥控器顶部的向下箭头或切换到其他应用，电视继续播放并按顺序换集。点应用图标或系统媒体通知返回遥控器。「回到手表」在本机续播，「结束投屏」停止传输。详见[后台播放与设备要求](docs/compatibility.md#dlna-投屏)。
- **提前加载下一集**　开发版可在「我的 → 设置 → 预加载下一集」调整[在线预读](docs/video-cache.md#在线预加载下一集)。默认在 Wi-Fi 下预读，首次使用流量会询问，不占用离线库。
- **支持开发**　「我的 → 设置 → 关于 → 支持开发」提供微信赞赏和爱发电。支持完全自愿，所有功能免费。两种码均由手表本地显示，应用不处理付款，也不绑定红果账号。
- **调整显示**　在「我的 → 设置 → 显示设置」调节界面大小、文字和边距。方屏的上下边距可选「自动」「满屏」或「防误触」，也能用滑杆微调。
- **听书**　首页点「听书」浏览有声书推荐、最近收听、离线内容和题材分类，也可搜索书名或主播。播放页支持章节选择、音色、倍速、±15 秒、定时关闭和听书书签；退出页面后可在通知栏控制后台播放。详情页可缓存当前章、后 10 / 30 章或清除本书缓存。
- **AI 搜剧**　在「搜索」点「AI搜剧」，直接描述剧情、角色或设定，应用会生成推荐剧单与推荐理由；结果不理想可换关键词重试，或切回普通搜索。
- **分类筛选**　在「分类」点「筛选」，按分类支持的画风、题材、年代、排序等维度组合筛选；筛选芯片会显示已选数量。
- **更换离线缓存位置**　在「我的 → 设置 → 离线缓存位置」可切到内置扩展目录、外置内存卡应用目录或自定义路径，并选择是否迁移已有的离线视频和弹幕；详见[离线缓存位置](docs/video-cache.md#更换离线缓存位置)。
- **搜索历史**　搜索页会记住最近 10 条本机搜索词；在搜索发现页点关键词可再次搜索，长按单项删除，点「清空」全部清除。只存本机，不上传账号。
- **书架查找与排序**　书架右上角放大镜可按书名、作者筛选；搜索行里的排序按钮在「最近 / 书名 / 已缓存」之间切换，「已缓存」只显示有离线章节的书。
- **阅读统计**　书架顶部显示今日已读和连续阅读天数，点开可看近 7 天、累计时长；只统计本机阅读页前台时长，不上传账号，可在面板中清空。
- **相关推荐**　在小说详情或阅读菜单点「相关推荐」进入推荐页，最多 5 本；游客也可用，官方不返回时先按同作者、再按公开书城推荐池兜底。页面跟随全局列表/海报模式：列表模式走行布局，海报模式圆屏/窄屏 2 列、矩形屏 3 列。
- **书评/章评摘要**　小说详情「书评摘要」、阅读菜单「书评/章评」只读展示官方热评/章评摘要（各最多 3 条）；游客也可读，不提供发布/点赞，不弹登录。
- **全局列表 / 海报模式**　设置里的列表模式也覆盖小说书城、相关推荐、听书频道和听书/小说搜索：列表模式走带封面行，海报模式圆屏/窄屏 2 列、矩形屏 3 列；圆屏首页仍保留原有的强制列表。
- **听书书签**　播放页点「书签」可记下当前章节和时间点，点书签直接跳回；只存本机，每本书最多 20 个，可清空本书书签。
- **调整进度**　在播放画面左右滑动，或点屏后拖动进度条。收起控件后，圆屏下沿显示进度短弧，方屏横条避开两侧圆角。锁定后先点屏解锁，再返回上一级。
- **断网看剧**　在详情页点「下载」，需要弹幕就选「含弹幕」。在「库 → 离线 → 下载列表」可看进度、暂停或重试。出门前到「库 → 离线」确认分集已下载完成。已有视频也可以联网后单独[补下弹幕](docs/video-cache.md#补下或更新弹幕)。
- **定时暂停**　在播放器点「更多 → 定时关闭」，可选播完本集暂停，或在 15 分钟、30 分钟后暂停。
- **长按加速**　低于 2 倍时长按画面加速到 2 倍，正在用 2 倍时加速到 3 倍，松手恢复。已经是 3 倍时保持原速。

## 红果账号与本机记录

在「我的 → 红果账号」中可通过扫码或手机号登录。部分账号仍需用手机红果 App 扫码确认。登录后可同步观看历史与收藏，从云端历史续播，也可查看和管理云端收藏夹。详见[账号与同步](docs/account-sync.md)。

在「我的 → 设置 → 看剧偏好」选择喜欢的主题、角色和时代。登录后可同步到红果账号，游客的选择保存在本机。播放时打开「更多」即可收藏整部剧，点「倍速」可设置默认播放速度。

## 红果终端下载：安卓手表 APK 安装

打开 [最新正式发布页](https://github.com/jiabenguiyin/hongguo-watch/releases/latest)，下载 **`hongguo-watch-*-universal.apk`**（同时含 `armeabi-v7a` + `arm64-v8a`，无需区分架构）。

首次安装可用手机传到手表，详见 [QQ、互传、蓝牙与 ADB 安装教程](docs/install.md)。升级时可在「我的 → 设置 → 检查更新」下载，也可手动覆盖安装。本分支的版本号为 **0.8.3**，正式构建内部版本 **91**，测试构建为 **0.8.3-dev（90）**。已发布版本以 Releases 为准。

0.4.4 起的同证书安装包通常可覆盖升级。遇到签名冲突先查看 [安装指南](docs/install.md)，卸载会清除本地数据。当前测试发行签名的私钥公开，请只从本仓库 Releases 下载；详见 [安全说明](SECURITY.md)。

## 设备要求

- Android 7.0（API 24）或以上，支持 ARM32 / ARM64。
- 面向可以侧载 APK 的安卓手表及小屏设备；非独立 Wear OS 专用应用。
- 0.7.9 的自动模式在 Android 10 及以上手表优先使用系统播放器。旧版系统和有黑屏兼容问题的机型保留 IJK 软解。在线和离线使用同一套选择逻辑，手动选项仍然有效。
- 默认清晰度上限 480p，播放器与设置均可手动选择 **360p / 480p / 540p / 720p / 1080p**。从 0.7.3 起，原生 ARM64 支持最高 720p 的 ByteVC2 软解。ARM32 优先使用普通编码，缺少可用档时尝试最高 480p 的 ByteVC2，优先选择负载较低的档位。
- 不保证全部机型、封闭式手表系统或视频编码均可兼容。极低内存设备可能启动闪退；Android 4 等旧系统不在本仓正式版本支持范围内。

## 常见问题与交流

### 红果终端更新卡在 0% 怎么办？

在「我的 → 设置 → 检查更新」中检查新版；国内网络下载不畅可尝试设置中的内置镜像源。更新说明提供蓝奏云链接时，点「下载安装」会优先在 App 内通过蓝奏云自动下载，失败回退镜像；弹窗里的「蓝奏云」和失败面板的「蓝奏云下载」仍可打开浏览器备用；仍失败时从项目发布渠道获取完整 APK 后手动安装。

### 安装后打不开或闪退怎么办？

确认系统为 Android 7.0+、设备支持 ARM APK，并检查剩余存储和运行内存。先重新下载完整安装包；部分设备需要卸载旧版本才能安装，卸载会清除本地历史、收藏、设置及离线内容。仍闪退请提供设备型号、系统版本、运行内存和软件版本。

有声无画、卡顿、封面异常？先查看 [常见问题](docs/install.md#常见问题)，再按 [兼容性测试指南](docs/compatibility.md) 提交设备与播放信息。项目交流群：QQ群 1130845653。

诊断日志保存在本机，点「我的 → 设置 → 上传诊断日志」并确认后才会发送。从 0.7.3 起，诊断日志默认通过 HTTPS 上传，失败时保留未确认的日志，不自动转发到公开网站。应用仅在前台自动发送活跃统计心跳。0.7.3 起，应用通过 HTTPS 发送应用专用摘要用于设备去重，并附带屏幕像素、系统 DPI、刷新率和内存分档、芯片型号及系统类型用于适配统计。不发送原始 Android ID。启动公告单独匿名读取。详见 [诊断与隐私](docs/compatibility.md#诊断与隐私)。

## 开发

[![Android CI](https://github.com/jiabenguiyin/hongguo-watch/actions/workflows/android-ci.yml/badge.svg?branch=main)](https://github.com/jiabenguiyin/hongguo-watch/actions/workflows/android-ci.yml)

Kotlin · ViewBinding · RecyclerView · Media3 · IJKPlayer / FFmpeg · OkHttp · Coil · Room · DataStore

```sh
git clone https://github.com/jiabenguiyin/hongguo-watch.git
cd hongguo-watch
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

环境：JDK 17、Android SDK 34、Gradle 8.7（Wrapper）。Windows 使用 `gradlew.bat`。

0.7.3 起，Debug 包的版本名带 `-dev`，同版本正式包可触发升级提示。发行包使用 `:app:assembleRelease` 构建。

[参与开发](CONTRIBUTING.md) · [签名与发布](signing/README.md) · [CI 构建记录](https://github.com/jiabenguiyin/hongguo-watch/actions)

上游线路/接口的远程清单与按版本热更新方式见 [远程接口清单](docs/upstream-routes.md)。

## 开源与声明

本项目为独立开源项目，与红果短剧官方无隶属或授权关系。内容版权及商标归相应权利人所有，请遵守内容授权与平台条款。上游接口可能变化，不保证片源永久可用。

本机不提供后台连播或常驻保活。用户主动投屏时，手表通过局域网传输当前视频，投屏结束后关闭服务。跨季连播仅在同标题、连续季号、唯一可播候选成立时执行，只预取相关季元数据。

本仓采用 [GPL-3.0](LICENSE) 许可，第三方组件保留各自许可。来源及归因：[hongguoTV](third_party/hongguoTV-NOTICE.md)、[IJKPlayer](third_party/IJKPLAYER-NOTICE.md)、[ByteVC2 解码库](third_party/LIBREMPEG-BVC2-NOTICE.md)、[其他上游说明](third_party/SIGNING_V5.md)。另参考 [hongguo-drama](https://github.com/jackotom/hongguo-drama) 和 [Media3](https://github.com/androidx/media)。

## Star History

<a href="https://www.star-history.com/?repos=jiabenguiyin%2Fhongguo-watch&amp;type=date">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=jiabenguiyin%2Fhongguo-watch&amp;type=date&amp;theme=dark">
    <img alt="红果终端的 GitHub Star 趋势" src="https://api.star-history.com/chart?repos=jiabenguiyin%2Fhongguo-watch&amp;type=date">
  </picture>
</a>
