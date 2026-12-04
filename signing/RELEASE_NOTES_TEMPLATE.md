# GitHub Release notes 模板（v0.5.1 风格）

发版时把下方 Markdown 贴到 Release 描述，替换 `X.Y.Z` / versionCode / 变更列表。
**标题必须是：** `红果终端 vX.Y.Z`（不要用英文技术副标题）。

```markdown
## 更新内容
- （中文短句，用户可见变更）
- （不要写长篇英文技术说明）

## 安装包
- **推荐（通用）：** `hongguo-watch-X.Y.Z-universal.apk`（同时含 ARM64 + ARM32，不知道架构就下这个）
- 可选更小：`hongguo-watch-X.Y.Z-arm64-v8a.apk` / `hongguo-watch-X.Y.Z-armeabi-v7a.apk`

Android 7.0+ · versionCode N · 可使用同签名的旧版本覆盖安装
```

说明：构建用 `./gradlew :app:assembleDebug`（仓库 `signing/debug.keystore`），再跑
`./scripts/package-named-apks.sh debug dist` 得到发行文件名。通用包已打包 `armeabi-v7a` + `arm64-v8a`，
**不解决** Android 版本过低、未开「未知来源」、下载损坏、无线调试安装等问题。参考历史 Release：`v0.5.1`。
