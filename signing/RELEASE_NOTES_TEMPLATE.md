# GitHub Release notes 模板（v0.5.1 风格）

发版时把下方 Markdown 贴到 Release 描述，替换 `X.Y.Z` / versionCode / 变更列表。
从 0.7.3（72）起，更新检查先比较标签，再用下方安装说明中的 `versionCode` 检查同标签热修复。请用最终 APK 清单里的十进制版本号替换 N，保留该行格式。热修复时同时更新通用包、校验文件和这一行的数字。内部版本号不能重复或回退。
**标题必须是：** `红果终端 vX.Y.Z`（不要用英文技术副标题）。

```markdown
## 更新内容
- （中文短句，用户可见变更）
- （不要写长篇英文技术说明）

## 安装包
- **通用包：** `hongguo-watch-X.Y.Z-universal.apk`（同时含 ARM64 + ARM32）

Android 7.0+ · versionCode N · 可使用同签名的旧版本覆盖安装
```

正式包使用 `./gradlew :app:assembleRelease` 构建，核对签名后运行
`./scripts/package-named-apks.sh release dist` 得到发行文件名。只发布 universal
（内含 `armeabi-v7a` + `arm64-v8a`），不再附带单独 arm32/arm64 分包。
通用包**不解决** Android 版本过低、未开「未知来源」、下载损坏、无线调试安装等问题。
参考历史 Release：`v0.5.1`。
