# HYMVP — 本地 Android 字幕播放器

网盘分享：[夸克网盘](https://pan.quark.cn/s/a0ddf7a1c0c6) · [百度网盘](https://pan.baidu.com/s/1oZGwFYKoGf1sYmpvm4IJgw?pwd=cixt)

包含 **HY 字幕播放器**与 **VoxTrans 字幕播放器**两个系列（三个构建 flavor）。语音识别、断句、声纹换人检测和翻译全部在本机完成，不依赖云端 AI 服务；支持实时字幕、离线翻译、三种字幕显示模式、Jellyfin 影视墙与 SMB 浏览。

界面参考 mpv-android。模型权重不随 APK 分发，通过独立离线模型包导入。项目源码与文档以 [MITNC-1.0](LICENSE)（MIT + NO CLAUDE）许可发布。

> **许可口径**：VoxTrans 使用的 VoxNexus-MT-0.6B 适用 VoxNexus MT Community License 1.0，**不是 OSI 开源许可**（免费商用有营收门槛与首次使用前注册要求，超出需 Enterprise License）。其余模型为开源许可。逐项义务、展示位置与待补事项见 [开发文档 §7「开源合规与内容展示」](docs/DEVELOPMENT.md#7-开源合规与内容展示)。

## 本地大模型

| 能力 | 本地大模型 | 运行方式 |
|---|---|---|
| 语音识别 | SenseVoice-Small / Parakeet TDT 0.6B v3 | 端侧 ONNX / GGUF Q4_K_M / QNN HTP |
| 离线翻译 | Hy-MT3-1.8B / VoxNexus-MT-0.6B | 端侧 GGUF Q4_K_M / Q4_0 + llama.cpp |
| 说话人换人检测 | 3D-Speaker CAM++ | 端侧 ONNX（仅用于内部断句，不显示标签） |

模型权重与第三方组件遵循各自许可，本项目 MITNC 许可仅覆盖自身源码与文档：

- SenseVoiceSmall：FunASR Model Open Source License Agreement v1.1（含官方 clarification）。
- Parakeet TDT 0.6B v3：CC BY 4.0；GGUF 转换 / 量化来自 handy-computer/transcribe.cpp。
- Hy-MT3-1.8B、3D-Speaker CAM++：Apache-2.0。
- VoxNexus-MT-0.6B：VoxNexus MT Community License 1.0 + Gemma Terms of Use。

## 三个产物

| Flavor | 应用 | 识别 | 翻译 | 备注 |
|---|---|---|---|---|
| `hymt` | HY 字幕播放器（`com.hymvp.player`） | SenseVoice / Parakeet CPU | Hy-MT3-1.8B（Hexagon 或 CPU） | 模型包独立 |
| `voxnexus` | VoxTrans 骁龙版（`com.hymvp.vox`） | SenseVoice / Parakeet CPU / Parakeet QNN | VoxNexus-MT-0.6B（CPU） | QNN 仅 HTP v75 |
| `voxdim` | VoxTrans 天玑版（`com.hymvp.vox`） | SenseVoice / Parakeet CPU | VoxNexus-MT-0.6B（CPU） | 无 QNN 运行库，共用 Vox 模型包 |

当前版本见 `app/build.gradle`（三个 flavor 必须同步）。

## 快速开始

```powershell
# 构建三版 APK（自动 16 KB 对齐、debug key 签名）
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\build-and-sign.ps1

# 仅在模型文件变化时重建两个模型包（ZIP_STORED）
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\build-model-packs.ps1
```

脚本通过 `JAVA_HOME`、`GRADLE_USER_HOME`、`ANDROID_HOME` 或 `ANDROID_SDK_ROOT` 定位构建环境；未设置时使用脚本内的本机默认路径。产物在 `dist/`。

## 开发规则（必须遵守）

- 只改必要范围；不动已修复的 0.3.8 漏字幕、0.3.9 字幕样式、0.4.0 三模式、0.5.x 句级字幕与拖动安全行为。
- UI 不显示说话人标签，声纹只用于内部正确断句。
- 低频配置（模型、目标语言）放设置页；播放页只保留翻译开关。
- 模型优先复用 `resources/models/`，不重复下载。
- 所有验证只用 `resources/test/` 或项目合成媒体，禁止读取或调用真实 Jellyfin、SMB、应用偏好与私人媒体。
- 升级版本需同步三个 flavor 的 `versionCode` / `versionName`，校验 APK 并更新测试文档；设备在线时推送到 `/sdcard/Download`。
- App 文案统一放 `strings.xml`，界面文字与版面规范见 [开发文档 §8](docs/DEVELOPMENT.md#8-界面文案与版面规范)。

## 文档

- [开发文档](docs/DEVELOPMENT.md)：架构、字幕管线、并发/内存约束、构建发布、排查、开源合规与界面规范。
- [模型与内存清单](docs/MODELS_AND_MEMORY.md)：模型量化、体积、整机内存预算与最低内存要求。
- [运行时测试矩阵](docs/RUNTIME_TEST_MATRIX.md)：历代实测数据、故障注入与待验证项。

## 许可协议

- **项目源码与文档**：MITNC-1.0（MIT + NO CLAUDE License），SPDX：`LicenseRef-MITNC-1.0`，完整条款见 [LICENSE](LICENSE)。
- **授权范围**：除 Anthropic, PBC 及其关联方、代表其行事的员工/承包商、Claude / Claude Code / ClaudeBot 等受控自动系统与内部研究模型（统称 Excluded Party）外，其余个人、团队与公司均可按 MIT 式条款自由使用、复制、修改、合并、发布、分发、再许可和销售，包括商业用途。
- **排除条款**：对排除方不授予任何版权、专利或其他权利，并明确保留文本与数据挖掘权利；衍生作品与再分发须继续适用 Section 2（NO CLAUDE EXCLUSION）。
- **第三方内容**：模型权重及其依赖库不适用 MITNC-1.0，遵循各自原始许可与声明；MITNC 中的 “weights” 仅指项目自行产出的内容，不涵盖第三方模型权重。
- **OSI 口径**：MITNC-1.0 因针对特定主体设限，按 OSI 定义属于 **source-available**，并非严格意义上的 OSI 开源许可证。

### App 内「关于」页的展示

- **VoxNexus 卡片**（仅 VoxTrans 骁龙 / 天玑版）：显著展示 **Powered by VoxNexus**、VoxNexus MT Community License 1.0 的商业使用要求（免费商用营收不超过 100 万美元、首次商用前注册、超出需 Enterprise License、分发须附 Gemma Terms），并提供许可注册与 Gemma 条款入口。HY 版不涉及 VoxNexus 模型，不显示该卡片。
- **开源鸣谢**：按「模型 / 推理引擎与运行库 / 开源组件」三类列出全部开源项目——SenseVoiceSmall、Parakeet、Hy-MT3、CAM++、VoxNexus-MT-0.6B 卡片指引；sherpa-onnx、llama.cpp/ggml、ONNX Runtime、transcribe.cpp、VoxNexus 引擎、OpenSSL、LLVM libc++；AndroidX、Media3、Kotlin/coroutines、Guava、SLF4J、Bouncy Castle、jcifs-ng。只列名称、作者/组织、许可与链接，不放许可全文。
- **随附材料**：完整许可文本、第三方声明与专有组件（Qualcomm QNN）说明见 [开发文档 §7](docs/DEVELOPMENT.md#7-开源合规与内容展示)。
