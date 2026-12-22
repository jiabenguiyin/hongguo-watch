# 参与开发

欢迎提交小屏适配、播放器兼容性、性能优化和文档改进。

## 提交流程

1. 先通过 Issue 描述问题、复现步骤、机型和版本。
2. 从 main 创建独立分支，尽量让一个 PR 只解决一个目标。
3. 修改播放器之前保留 IJK 与 Media3 两种内核，避免破坏已经通过实机验证的路径。
4. 本地使用 JDK 17、Android SDK 34 执行：

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
# 可选：发行文件名（仅 universal）
./scripts/package-named-apks.sh debug dist
```

5. PR 写清变更原因、测试范围、未验证事项、是否影响升级兼容性。

播放器相关 PR 应附首帧、切集、倍速、横竖屏或实际涉及的回归测试；模拟器只能作为补充。参见 [实机测试指南](docs/compatibility.md)。

定时巡检和自建线路配置见[上游接口巡检](docs/upstream-contract.md)。

上游改域名/路径时，优先更新[远程接口清单](docs/upstream-routes.md)，按 app 版本热切换，不必等发版。

## 发布与合规

- 版本号与 versionCode 一起维护；普通文档 PR 不需要增版本号。
- 保留上游作者归因与 GPL / 第三方许可证要求。新增原生二进制时应记录来源、版本、对应源码与构建方式。
- 不提交正式签名私钥、账户凭据或未脱敏日志。
- 不把签名、播放器或片源协议更改混入无关 PR。
- 当前发行签名存在公开私钥风险；迁移前应提供用户通知和数据迁移方案。
