# HYMVP — 双本地 Android 字幕播放器

纯本地/局域网/媒体服务器播放器，支持实时语音识别字幕、离线翻译、三种字幕显示模式、Jellyfin 影视墙与 SMB 浏览。界面参考 mpv-android；模型权重不随 APK 分发，通过独立离线模型包导入。

## 三个产物

| Flavor | 应用 | 识别 | 翻译 | 备注 |
|---|---|---|---|---|
| `hymt` | HY 字幕播放器（`com.hymvp.player`） | SenseVoice / Parakeet CPU | Hy-MT3-1.8B（Hexagon 或 CPU） | 模型包独立 |
| `voxnexus` | VoxTrans 骁龙版（`com.hymvp.vox`） | SenseVoice / Parakeet CPU / Parakeet QNN | VoxNexus-MT-0.6B（CPU） | QNN 仅 HTP v75 |
| `voxdim` | VoxTrans 天玑版（`com.hymvp.vox`） | SenseVoice / Parakeet CPU | VoxNexus-MT-0.6B（CPU） | 无 QNN 运行库，共用 Vox 模型包 |

当前版本见 `app/build.gradle`（三 flavor 必须同步）。

## 快速开始

```powershell
# 构建三版 APK（自动 16 KB 对齐、debug key 签名）
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\build-and-sign.ps1

# 仅在模型文件变化时重建两个模型包（ZIP_STORED）
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\build-model-packs.ps1
```

脚本通过 `JAVA_HOME`、`GRADLE_USER_HOME`、`ANDROID_HOME` 或 `ANDROID_SDK_ROOT` 定位构建环境，未设置时可使用脚本内的本机默认路径。产物在 `dist/`。

## 开发规则（必须遵守）

- 只改必要范围；不动已修复的 0.3.8 漏字幕、0.3.9 字幕样式、0.4.0 三模式、0.5.x 句级字幕/拖动安全行为。
- UI 不显示说话人标签，声纹只用于内部正确断句。
- 低频配置（模型、目标语言）放设置页；播放页只保留翻译开关。
- 模型优先复用 `resources/models/`，不重复下载。
- 所有验证只用 `resources/test/` 或项目合成媒体，禁止读取/调用真实 Jellyfin、SMB、应用偏好或私人媒体。
- 升级版本需同步三 flavor 的 `versionCode`/`versionName`，校验 APK 并更新测试文档；设备在线时推送到 `/sdcard/Download`。

## 文档

- [开发文档](docs/DEVELOPMENT.md)：架构、字幕管线、并发/内存约束、构建发布与排查。
- [模型与内存清单](docs/MODELS_AND_MEMORY.md)：模型量化、体积、整机内存预算与最低内存要求。
- [运行时测试矩阵](docs/RUNTIME_TEST_MATRIX.md)：历代实测数据、故障注入与待验证项。