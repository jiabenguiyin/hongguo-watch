# 红果终端下载页：部署与搜索收录

本目录是静态下载页源码，包含 index.html、icon.png、sitemap.xml 与远程接口清单 upstream-routes.json。GitHub Pages 已启用，项目官网：https://jiabenguiyin.github.io/hongguo-watch/ 。下载始终指向真实的 GitHub Releases 最新发布页，不固定版本号。

## GitHub Pages 部署（推荐，可选）

1. 进入仓库 Settings → Pages，Build and deployment 的 Source 选择 GitHub Actions。
2. 官网相关文件提交到 main 时自动部署；也可在 Actions 中选择 “Deploy project website”，手动运行 Run workflow（main）。
3. 确认部署成功，访问 Pages 实际分配的网址，检查 HTTP 200、移动端布局、图标和下载链接。
4. 将官网地址填入仓库 About 的 Website，然后在 Google Search Console 与 Bing Webmaster Tools 验证所有权，提交站点地图 https://jiabenguiyin.github.io/hongguo-watch/sitemap.xml 与首页 URL。

当前 canonical、og:url、结构化数据与 sitemap.xml 统一指向上述 GitHub Pages 地址。若以后迁移到其他域名，应同步更新这些地址。robots.txt 仅在主机根路径生效，项目子路径不单独放置无效的 robots.txt；直接向站长平台提交 sitemap。不要将开发文档、内部日志或未脱敏信息部署到下载站。工作流仅发布 index.html、icon.png、sitemap.xml 与远程接口清单 upstream-routes.json（后者用于客户端按版本热更新线路，见 [远程接口清单](../docs/upstream-routes.md)）。

## 仓库 About 与 Topics

建议 About 描述：

> 红果终端（hongguo-watch）｜红果短剧手表版，面向安卓手表和小屏设备的非官方开源客户端，支持圆屏方屏、离线下载、弹幕、分集评论与账号续播。

建议 Topics（在仓库 About 齿轮中保存）：

`hongguo`, `hongguo-watch`, `hongguo-terminal`, `android`, `android-watch`, `smartwatch`, `short-drama`, `video-player`, `kotlin`, `ijkplayer`, `ffmpeg`, `media3`

## 收录与维护

- 以“红果终端”为项目名称，“红果短剧手表版”为定位，英文仓库名 hongguo-watch 保持不变。
- 页面以真实功能、安装说明和常见问题覆盖搜索需求；保持一个稳定的下载入口。
- 更新已有社区资源页的项目地址与通用 APK 安装说明，不发布重复或误导性内容。
- 已配置 canonical、og:url 与 sitemap；在站长平台验证所有权并实际提交，不能以文件已存在代替收录验证。
- 记录“红果终端”“红果终端下载”“红果短剧手表版”“手表看红果短剧”的自然搜索收录与展示量。不要用机器人搜索点击、虚假 Star 或关键词堆砌。
- 镜像可用性随网络变化，不承诺永久可用或免 VPN；搜索收录与排名不保证。
