# MetaSec 试验性嵌入说明

本仓库 **debug / 试验** 构建可包含从官方 `com.phoenix.read` **7.4.9.32** 抽出的
`libmetasec_ml.so`（arm64-v8a）及 `assets/metasec/license.b64`。

| 项 | 说明 |
| --- | --- |
| 许可 | 该 `.so` 为**闭源专有**二进制，**不是** GPL；嵌入仅为验证真签能否在手表包内加载 |
| 开关 | 设置 → **实验性** →「MetaSec 真签」；**默认关闭**；失败回落 Medusa V5 |
| 播放代理 | 同属实验性设置，默认关（空地址） |
| ABI | 7.4.9.32 样本仅有 arm64；armeabi-v7a 无此库 |
| 已知阻塞 | 包名/`com.phoenix.read`、签名证书、设备指纹采集；JVM 单测无法加载 |
| 发行 | **不要**把开启 MetaSec 的包当作正式 Release 公开发布，直至分发策略另定 |

抽取脚本：`proxy/scripts/metasec-extract.sh`。代理侧 unidbg 路径仍是合规旁路选项。
