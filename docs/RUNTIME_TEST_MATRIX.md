# HYMVP 运行场景、故障与冲突实测矩阵

- 版本：**0.6.3 (versionCode 35)**（文档、代码注释、App 文案与版面优化；沿用 0.6.2 全量开源合规审查与关于页开源鸣谢、0.6.1 关于页与 VoxNexus 许可要求、0.6.0 字幕语种连续性/噪声抑制与 SRT 逻辑整理）
- 日期：2026-12-25
- 设备：Lenovo TB710FU（SM8650Q，骁龙 Hexagon HTP v75，Android 16，MemTotal 7,762,528 kB，应用可见 6 个 CPU 核心，3200×2000 横屏）；天玑设备 测试机（MediaTek MT6991，Android 17，1280×2772，520 dpi）
- 测试媒体：`english_test.wav`（15.011 s 英文语音，VoxNexus-MT-0.6B 译成简体中文）、`hymvp_zh_test.mp4`（16.36 s 中文语音，Hy-MT3-1.8B Hexagon 译成英语）
- 说明：0.2.x–0.3.3 数据为 TB710FU 真机实测；0.3.4 额外补充天玑 测试机 真机验证（见 1.1）。

**导航**：§1 按版本由旧到新记录 0.3.0–0.6.4 的逐版验证（最新见 [1.24](#124-064-天玑设备推送安装与新版关于页真机验证2026-12-25)）；§2 性能基线；§3 故障注入与自愈；§5 HTP 冲突防护；§6 未覆盖项与下轮建议；§7 原始日志。

## 1. 0.3.0–0.3.3 内置模型与首启准备实测

| 项目 | 实测结果 |
|---|---|
| 0.3.3 打包拆分 | HY 不变：SenseVoice 内置，Parakeet CPU / Hy-MT3 手动导入；Vox 骁龙版：SenseVoice + Parakeet CPU + VoxNexus + QNN 四件套 + `libQnn*.so`；Vox 天玑版：SenseVoice + Parakeet CPU + VoxNexus，不含 QNN 四件套与 `libQnn*.so` |
| 0.3.3 APK 体积 | HY 349,908,659 B（约 350 MB）；Vox 骁龙版 1,869,405,884 B（约 1.87 GB）；Vox 天玑版 1,155,271,652 B（约 1.16 GB：0.3.3 骁龙版减去 QNN 四件套约 624 MB 与 QNN 运行库约 86 MB，并包含 Parakeet CPU 485 MB；比 1.38 GB 的估算更小） |
| 0.3.3 APK SHA256 | HY：`1DDAFFAC1C1CF35481DDFF7FA0B9C37F5341D9D0266440E97809BACA4FE4B943`；Vox 骁龙版：`24EA8E806B71F8A5B768559389E54D2507562F62A688013D4E406D40F761B463`；Vox 天玑版：`A7FBBFE057C24B03C3B5D904AF3319AE7A7E3ADEB46C1D09DC5F7194BC98A348` |
| 0.3.3 签名安装 | TB710FU 保留数据升级：HY 约 14.2 s、Vox 骁龙版约 67.9 s、Vox 天玑版约 42.3 s |
| 0.3.3 骁龙版 Parakeet 自动补齐 | 移走 `files/parakeet` 后启动：provisioning 0.60→1.30 s（约 0.7 s）补齐 485 MB；VoxNexus 约 0.76 s、SenseVoice 约 0.61 s、Parakeet NPU 约 0.83 s 预热完成（QNN 上下文已存在） |
| 0.3.3 天玑版跨装模拟（TB710FU） | 在已装骁龙版的 TB710FU 上覆盖安装天玑版：启动清理旧 `files/parakeet_qnn`；`asr.engine` 从 `parakeet_qnn` 自动复位为 `auto`；设置页仅显示“自动选择 / SenseVoice-Small / Parakeet v3”，无 NPU 选项；版本行显示 `版本 0.3.3 · 14 · 天玑版`；仅预热 SenseVoice（约 2.29 s 冷启）与 VoxNexus（约 2.60 s），未启动 QNN |
| 0.3.3 恢复骁龙版 + 首次 QNN 上下文 | 天玑版覆盖装回骁龙版：provisioning 1.18 s 重新补齐 QNN 四件套（624 MB）；设置 `asr.engine=parakeet_qnn` 后首次预热约 12.3 s（重新生成 `encoder.bin`/`decoder.bin`/`joiner.bin`），生成完毕 QNN 正常；设置页显示 `版本 0.3.3 · 14 · 骁龙版`、NPU 已就绪 |
| 0.3.3 HY 升级回归 | 覆盖安装后 SenseVoice 约 2.34 s、Hexagon Hy-MT3 约 4.80 s（进程启动起算）；期间 Vox 收到 HTP guard 广播并释放 ASR session |
| 0.3.2 内置范围（双 flavor 共用） | SenseVoice-Small（`model.int8.onnx` + `tokens.txt`）；Parakeet v3 CPU 改为**可选导入**，不再打包进 APK |
| 0.3.2 Vox 额外内置 | VoxNexus-MT-0.6B-Q4_0、Parakeet NPU 四件套（`libencoder.so` / `libdecoder.so` / `libjoiner.so` / `tokens.txt`）；QNN 保持内置以保证骁龙零配置可用 |
| 0.3.2 HY 手动导入 | Hy-MT3-1.8B-Q4_K_M.gguf（1,348,432,160 B，不入 APK）；Parakeet v3 CPU 可选导入（欧洲语言） |
| 0.3.2 APK 体积 | HY 349,912,755 B（约 350 MB，0.3.1 为 835 MB）；Vox 1,383,984,726 B（约 1.38 GB，0.3.1 为 1.87 GB） |
| 0.3.2 签名安装 | HY 约 13 s、Vox 约 53 s（流式安装 TB710FU，保留数据升级） |
| 0.3.2 APK SHA256 | HY：`49E25F12C18FF24DBE7E65E5D33538B2ADE3B78531802E940290D71ACB603A1D`；Vox：`9E51194FB0480B16DB429935C624C1A2AE021C1CE57F689F73EE969DFC2BA5C4` |
| 0.3.2 升级启动回归 | 双 App 均无 provisioning：Vox 约 3.2 s 完成 QNN 预热（VoxNexus 约 1.1 s）；HY SenseVoice 约 1.75 s、Hexagon Hy-MT3 约 3.77 s |
| 0.3.2 Parakeet 缺失界面验证 | 临时移走 Vox 的 `files/parakeet` 后：`Parakeet v3 · 未导入` 单选项禁用不可选；`Parakeet v3 · NPU 已就绪` 正常；出现“导入 Parakeet v3”按钮，QNN 导入按钮隐藏；文案显示“SenseVoice、VoxNexus 与骁龙 NPU 已内置；Parakeet 可选导入”。已恢复原目录 |
| 0.3.0 / 0.3.1 历史对照 | 0.3.0 起曾将 SenseVoice、Parakeet CPU（双 flavor）、VoxNexus 与 QNN 四件套全部内置；0.3.0 版本体积 HY 835,338,009 B / Vox 1,869,409,980 B |
| Vox 保留数据升级（0.3.0） | 首次启动跳过 provisioning，直接加载已有模型；ASR 约 1.7 s、VoxNexus 约 1.2 s 完成预热 |
| Vox 模拟首启（0.3.0：移走 `files/asr`、`files/parakeet` 与 VoxNexus gguf） | provisioning 1.09 GB 约 1.4 s 完成（11.418→12.781），随后 VoxNexus CPU 与 Parakeet QNN 均预热成功，旧目录自动清理 |
| HY 保留数据升级（0.3.1） | 无 provisioning；进程启动后 SenseVoice-Small（threads=4）约 1.66 s，Hexagon Hy-MT3 约 3.74 s 预热完成 |
| Vox 保留数据升级（0.3.1） | 无 provisioning；VoxNexus 约 1.06 s 预热完成，Parakeet NPU 缓存上下文预热在进程启动约 2.76 s 完成 |
| 0.3.1 APK SHA256 | HY：`573803A8F01C7427C14764EE805DE2649507D83A68B06B5EA6162031C2298070`；Vox：`9EA3184A1422FF02E9D2CA8FA40571715487AE43D3358A95FDEC74F4B3374E1A` |

模型文件采用 `androidResources.noCompress`（`so/onnx/gguf/txt`），APK 内直接通过 `AssetManager.openFd` 拷贝，避免二次解压。

## 1.1 0.3.4 精简 APK 与外置模型包实测

0.3.4 将全部模型移出 APK，改为每个 App 对应一个离线模型包，通过“加载模型包”一键导入；Parakeet CPU 同时包含在 HY 包与 VoxTrans 包中，Parakeet QNN 只合并进 VoxTrans 完整包，并在 `model-pack.json` 中为四个 QNN 文件标记 `requires: "snapdragon-htp-v75"`，不匹配设备导入时自动跳过。

| 项目 | 实测 / 产物 |
|---|---|
| 0.3.4 APK 体积 | HY `110,345,752 B`（约 110 MB，SHA256 `ae5c249114487f925df1a72df621525144475f7620f738bbf90d97000aade2ef`）；Vox 骁龙版 `157,228,041 B`（约 157 MB，`872aacda63ba17e282a7070fd18bc458cb575570f1a4a638eda5204c8103f399`）；Vox 天玑版 `67,426,953 B`（约 67 MB，`a5b5008a14a22da4c9091635da0c0daa0fe52d888f9f437bf8824240736f47fa`） |
| APK 内容 | 三版 APK 的 `assets/` 均为空，不再打包任何模型权重；Vox 骁龙版仅额外保留 QNN 运行库（`libQnn*.so` / `libsherpa-onnx-jni.so` 等），模型体积不再双份占用 |
| 模型包（仅两个） | HY：`HYSubtitlePlayer-0.3.4-modelpack.zip`，`2,073,408,869 B`，SHA256 `13468af534498cd184e8476754b75f711e0905d5f9deeba0774863f50f2c80e4`（SenseVoice + Parakeet CPU + Hy-MT3-1.8B）；VoxTrans：`VoxTransPlayer-0.3.4-modelpack.zip`，`1,712,137,837 B`，SHA256 `4dfea99a940ec6501a0f61bacaa70a8c2ed6e5e67dcfbb3a87262b844229674c`（SenseVoice + Parakeet CPU + VoxNexus + Parakeet QNN 四件套） |
| 模型包结构 | ZIP_STORED 存储；首项 `model-pack.json`（`format=1`、`packId`、`name`、`version`、`files[path,size,sha256,requires?]`）；Vox 包四个 `parakeet_qnn/*` 条目的 `requires` 均为 `snapdragon-htp-v75`，顶层 `notes` 注明该条件仅骁龙 HTP v75（SM8650 / SM8635 / SM7675）生效、不匹配设备跳过；`dist/model-packs-0.3.4.sha256` 为两包清单 |
| 0.3.4 保留数据升级 | TB710FU 上 HY 与 Vox 骁龙版覆盖安装后直接复用原有 `files/asr`、`files/parakeet`、`files/models`、`files/parakeet_qnn`，无 provisioning、无需重新导入；启动日志显示 VoxNexus CPU / SenseVoice / QNN 与 HY SenseVoice / Hexagon Hy-MT3 均正常预热 |
| 导入校验与替换 | `ModelStore.importModelPack` 要求首项为 `model-pack.json`，校验 `packId` 与当前 App 一致（HY=`hymt`，Vox 两 flavor 统一为 `voxtrans`）、清单完整、文件大小、SHA-256、ELF/GGUF 文件头、可用空间（含 QNN 上下文预留约 700 MB）；文件先写 `.importing`，全部通过后原子替换，失败不破坏旧模型；导入成功后删除 QNN 上下文缓存并提示可删除压缩包 |
| Vox 骁龙版整包导入（TB710FU，模拟新装移走模型目录） | 文件选择器选取 `VoxTransPlayer-0.3.4-modelpack.zip` 后导入成功：解压 8 个文件（SenseVoice、Parakeet CPU、VoxNexus、QNN 四件套），导入后自动预热 VoxNexus CPU 与 SenseVoice（约 4 s 内完成），`files/parakeet_qnn` 四件套就绪，导入文件与备份逐字节一致 |
| Vox 天玑版同一包导入（TB710FU 安装 `voxdim` 0.3.4 模拟） | 同一份 `VoxTransPlayer-0.3.4-modelpack.zip` 在 `voxdim` 上导入成功：仅解压 4 个 CPU 文件（SenseVoice、Parakeet CPU、VoxNexus），自动跳过 4 个 `snapdragon-htp-v75` QNN 文件，`files/parakeet_qnn` 不存在；启动后 VoxNexus CPU / SenseVoice 正常预热，导入文件与备份逐字节一致 |
| Vox 天玑版跨装清理与回退 | 在已装骁龙版（含 `files/parakeet_qnn` 与 `asr.engine=parakeet_qnn`）的 TB710FU 上覆盖安装天玑版 0.3.4：启动清理遗留 `files/parakeet_qnn`，`asr.engine` 自动复位 `auto`，设置页无 NPU 选项；装回骁龙版并导入统一包后 QNN 四件套恢复，`asr.engine` 恢复 `parakeet_qnn` |
| HY 模型包整包导入（TB710FU，模拟新装移走模型目录） | 文件选择器选取 `HYSubtitlePlayer-0.3.4-modelpack.zip` 后导入成功：解压 4 个文件（SenseVoice、Parakeet CPU、Hy-MT3-1.8B），启动日志 `ASR warm-up done: SenseVoice-Small threads=4` 与 `MT warm-up done: Hexagon NPU target=en`，导入文件与备份逐字节一致 |
| 缺失提示与引导 | 未导入模型包时首页横幅按当前 App 列出缺失项（HY：SenseVoice、Parakeet v3、Hy-MT3-1.8B Q4_K_M；Vox 骁龙匹配 HTP v75：另含 Parakeet NPU；Vox 天玑：不列 Parakeet NPU），点击横幅或“字幕与翻译”直接打开文件选择器；导入完成后横幅消失并自动预热 |
| 天玑真机升级安装（测试机，Android 17） | HY 与 Vox 天玑版 0.3.4（versionCode 15）覆盖安装原 0.2.1 成功：Vox 保留私有模型无需重新导入，启动即预热 `Parakeet v3 threads=4` 与 `VoxNexus CPU target=zh`；HY 原私有目录无模型，首页正确提示缺 SenseVoice、Parakeet v3、Hy-MT3-1.8B Q4_K_M |
| 天玑真机 Vox 整包导入（模拟新装移走 asr/parakeet/models） | 缺失横幅仅列 SenseVoice、Parakeet v3、VoxNexus-MT（不含 Parakeet NPU）；经系统文件选择器导入 `VoxTransPlayer-0.3.4-modelpack.zip` 成功：解压 4 个 CPU 文件，4 个 `snapdragon-htp-v75` QNN 文件自动跳过，`files/parakeet_qnn` 不存在；导入文件与备份逐字节一致（`cmp` 全部 SAME）；预热日志 `MT warm-up done: VoxNexus CPU target=zh`、`ASR warm-up done: SenseVoice-Small threads=2`；界面无缺失横幅 |
| 天玑真机 HY 整包导入（全新私有模型目录） | 经系统文件选择器导入 `HYSubtitlePlayer-0.3.4-modelpack.zip` 成功：解压 4 个文件（SenseVoice、Parakeet CPU、Hy-MT3-1.8B）；真机 SHA256 与清单一致（`c71f0c…` / `f449eb…` / `b68557…` / `bae6e5…`）；预热日志 `ASR warm-up done: SenseVoice-Small threads=2`、`MT warm-up done: CPU target=zh`（MTK 无 Hexagon，自动走 CPU 翻译），无崩溃、无缺失横幅 |
| 未在真机验证的部分 | 非 HTP v75 的骁龙设备以 `QnnSupport.isSupported()` 的 SoC 白名单逻辑覆盖，未单独真机验证；天玑真机验证了 0.3.4 安装升级、两包导入/跳过 QNN/预热，未做长时间播放性能矩阵与低内存压力测试 |

## 1.2 0.3.5 网络源字幕预生成卡顿修复（2026-12-17）

问题定位：网络源经 `MediaExtractor` 读取时，每个音频样本会触发多次 `readAt`（音频数据 + moov 中 stsz/stco 表项）。旧单缓存会反复下载视频数据，逐样本请求还带来大量 HTTP/SMB 往返，导致 Jellyfin/SMB 预生成慢于播放、字幕跟不上，即使已有若干条字幕仍会等待。

修复：`AdaptiveRangeCache` 改为 6 块 LRU 自适应范围缓存（≤64B 元数据读按 16 KiB 取块，音频/流数据按 512 KiB 取块），`HttpMediaDataSource` 与 `SmbMediaDataSource` 共用；HTTP 成功响应保持 keep-alive 连接复用。统计日志仅在数据源关闭时输出大小、读取/请求次数与耗时，不记录 URL 或凭据。

| 项目 | 实测 / 产物 |
|---|---|
| 测试数据 | 项目内合成测试视频 `.cache/testpt/hymvp_zh_high.mp4`（23.13 s，25 Mbps H.264 1080p 噪声画面 + 92 kbps AAC 48 kHz 双声道，72,662,126 B）；本地 Range HTTP 服务 + `adb reverse` 模拟网络源，不接触任何真实 Jellyfin/SMB 数据 |
| 修复前模式 | 23.13 s 音频触发 2097 次读，逐样本 2048 B Range 请求；64 KiB 单缓存测试拉取约 131 MB、约 0.85× 实时 |
| 0.3.5 HTTP 预生成（天玑 测试机） | 122 次 512 KiB Range 请求、64 MB、fetch 3.15 s；从就绪到 `preprocess finished` 约 5.7 s（约 4× 实时，且与 ExoPlayer 并发播放），5 条字幕与译文全部完成，首句门控正常 |
| 0.3.5 HTTP 预生成（TB710FU，voxnexus） | 122 次请求、64 MB、fetch 2.80 s，预生成约 5–6 s 完成，无卡顿门控等待；同样通过合成测试片验证 |
| 本地文件回归 | 两台设备升级 0.3.5 正式版后，用项目测试片 `hymvp_zh_long.mp4` 本地播放：天玑约 1.5 s、TB710FU 约 1.1 s 完成 5 条字幕预生成，首句门控正常 |
| SMB 路径 | `SmbMediaDataSource` 已接入同一 `AdaptiveRangeCache`，将逐样本小读合并为 512 KiB 大块读取；受隐私边界限制，未连接用户真实 SMB 共享验证，也未能用临时 SMB 服务跑通握手（jcifs 与测试服务协议不兼容），需以实际共享播放复测 |
| 0.3.5 APK 产物 | HY `110,345,752 B` SHA256 `4815e1be24cfc8e0fd9b5576d6b54f2c788f1fbbd88fb428c4d2e23bd16dfbef`；Vox 骁龙版 `157,236,233 B` `d79da158ba1012e5a4ff88cc2fd777d209d9bd3a667c5b7f3e73c10d00fd4d39`；Vox 天玑版 `67,435,145 B` `efec300ba7a9fa62938940e77164c87bf45cf961a27e0c5b2f0f00d5d2fb6d2b` |
| 安装状态 | 两台设备（天玑 测试机 与 TB710FU）的 HY 与对应 Vox 版本均已覆盖升级至 0.3.5（versionCode 16），保留原数据与模型；模型包仍沿用 0.3.4 的两个离线模型包，无需重新导入 |

## 1.3 0.3.6 预生成一致性与门控修复（2026-12-17）

本轮针对 0.3.5 之后仍可能影响体验的边界问题做定向修复：① 预处理器水位改为“已提交字幕/安全前缀”水位（`inflight` 未提交识别结果会挡住水位），避免停止/重启时截断开头或永久缺字幕；segmenter 在入声（voiceOnset）与候选语音期间不推进安全前缀，只在静音/句末/最大分段后推进；② `CaptionTimelineCache.processedEndNear(pos,1500)` 取代离散全时间线前沿，修复 seek 回已缓存片段时被远处未来字幕掩盖而误放行/漏暂停；③ 静音段与欠载门控由 ticker 驱动释放，首次 `prepare()` 前清 `playWhenReady`，避免静音开头干等 12 s 超时或起播首帧泄漏；④ 翻译失败/未就绪按 key 退避（1.5 s / 3 s），HTTP `fetchRange` 对单次瞬时 IOException 150 ms 后重试一次。

| 项目 | 实测 / 产物 |
|---|---|
| 测试数据（隐私边界） | 仅使用项目合成测试片：`resources/test/hymvp_zh_long.mp4`（23.13 s 中文 5 句）、`.cache/testpt/silent_lead.mp4`（77 s 黑屏：前 60 s 静音 + 后 17 s 中文语音）、`.cache/testpt/long_150.mp4`（150 s 英文循环语音）；未读取设备偏好、未访问真实 SMB/Jellyfin 服务器与私人媒体 |
| 0.3.6 APK 产物 | HY `110,362,136 B` SHA256 `546190cd39273f91f4e31c3f6fc7da28aa9a7f44de37b0d1fe92203c9c179731`；Vox 骁龙版 `157,252,617 B` `ecdf0afc7ff3060ea8553fe9fb4ed62bcf2b3377371f9b4e03909e61065dfeac`；Vox 天玑版 `67,451,529 B` `45575ba6458e7d16ab165e653301ae5cf32e2bd1ef4a08236e6a7a3101367673` |
| 安装状态 | 天玑 测试机 与 TB710FU 的 HY、对应 Vox 版本均覆盖升级至 0.3.6（versionCode 17），保留原数据、偏好与模型，无需重导模型包 |
| 静音开头门控释放（天玑 HY） | `silent_lead.mp4`：preprocess 启动 20:09:54.895 → ASR ready 20:09:56.369 → `pre-gate released: tick kind=START` 20:09:56.514（打开后约 1.6 s；ASR 就绪后约 145 ms，未等 12 s 超时） |
| 静音开头门控释放（TB710FU HY） | preprocess 启动 20:11:10.929 → ASR ready 20:11:12.956 → `pre-gate released: tick kind=START` 20:11:13.107（打开后约 1.6 s） |
| 本地 23 s 回归（天玑 HY，当前引擎 SenseVoice-Small） | 5 条字幕 20:10:07.416–20:10:09.081 完成，`preprocess finished` 20:10:09.176（约 3.3 s）；译文 20:10:10.710 全部完成；`timed caption show #1 pos=154ms`、`#2 pos=1351ms`、`#3 pos=5774ms`、`#4 pos=11512ms`，与语音同步 |
| 本地 23 s 回归（天玑 Vox / TB710FU Vox） | 天玑 Vox：5 条字幕 20:10:51.472–20:10:52.730、finished 20:10:52.787；TB Vox：5 条字幕 20:11:23.413–20:11:24.465、finished 20:11:24.497；首句门控均正常释放，`timed caption show` 时间与音频对齐 |
| 已缓存片段 seek 回跳（水位一致性，天玑 Vox） | `long_150.mp4` 预生成进行中已提交 #17（46940–48960 ms）后 seek 回 9900 ms：旧 worker `dispatch finished, new utterances=17` → 新 worker `start from=9900 asrStart=49640 seed=9900`，ASR ready `effective=49340`；随后输出完整句 `49700–52700 ms [Local subtitle recognition should appear automatically.]`（对照连续运行 49720–52720 ms，无截断）；目标位置 #4 字幕即时显示（`timed caption show #4 pos=9900ms`），未触发多余门控 |
| 未缓存区域 seek 门控（天玑 Vox） | seek 至 98.7 s：`seek pre-gate: pos=98700ms resume=true` → 新 worker `start from=98700 asrStart=98700` → 约 200 ms 后 `pre-gate released: first-caption kind=SEEK`，播放继续且后续字幕持续生成 |
| 未缓存区域 seek 门控（TB710FU Vox） | seek 至 99.6 s：`seek pre-gate: pos=99600ms resume=true` → `start from=99600 asrStart=99600` → 200 ms 内 `pre-gate released: first-caption kind=SEEK`；后续 17 条新字幕在约 6.1 s 内处理完，全片 39 条字幕，`timed caption show #25 pos=105181ms` 等显示正常 |
| 代码走查但未故障注入 | HTTP `fetchRangeOnce` 单次瞬时失败重试、翻译未就绪/失败退避、`processedEndNear` 对不连续远未来缓存的过滤、欠载门控 ticker 释放：均已通过 `:app:compileHymtDebugKotlin` 与三 flavor 全量构建，但受隐私边界与测试环境限制未做对应真机故障注入；留待后续用本地 mock 服务补充 |
| 尚未消除的体验边界 | 网络源预生成与 ExoPlayer 播放仍各自解包读取音视频交错数据，高码率 4K/WiFi 场景存在约 2× 码率的重复下载风险；本轮未引入共享块缓存或服务端音轨转码。SMB 路径仅复用 `AdaptiveRangeCache` 并编译验证，仍需在实际共享环境复测 |

## 1.4 0.3.7 Jellyfin 影视墙（2026-12-17）

新增 Jellyfin 原生海报影视墙：首页为“继续观看”横向海报条 + “媒体库”网格；媒体库/合集/剧集/季/集页面使用响应式 `GridView`（手机竖屏 3 列、横屏最多 7 列，平板最多 8 列）；音频目录自动回退列表；页面右上提供“列表 / 影视墙”切换。海报通过 `JellyfinItem.posterRef()` 依次取自身 Primary、剧集封面 `SeriesPrimaryImageTag`、自身 Backdrop、父级 Backdrop，均缺失时显示按条目 ID 生成的渐变占位卡。

- 数据与图片链路：`JellyfinClient` 新增 `JellyfinPosterRef`、图片字段解析与 `imageUrl()`；海报请求携带 `Authorization` 与 `X-Emby-Token` 请求头，URL 不含令牌；`JellyfinPosterLoader` 提供 4 线程异步加载、`ImageView.tag` 防复用错图、RGB_565 解码、内存 LRU（8–40 MB）与磁盘 LRU（上限 96 MB，位于 `cacheDir/jellyfin_posters`），失败保留占位图。
- 页面布局：同时更新 `layout/activity_jellyfin_browser.xml` 与 `layout-sw600dp/activity_jellyfin_browser.xml`；电视剧集页继续沿用原有文件夹、季、集导航。

| 测试项目 | 实测结果（仅本地合成 mock Jellyfin，未接触真实服务器/私人媒体） |
|---|---|
| 构建与产物 | HY `110,394,904 B` SHA256 `59e4bd588690745de781d05a29fb950d2be0b5f62c6c533388cabe91e2a7afa7`；Vox 骁龙版 `157,285,385 B` `05985224bd6a62d4ca708982e7b063e1831abd854c10e15eab13030ebe8e725c`；Vox 天玑版 `67,484,297 B` `e319a90bd669daeb22dae7324be58f32dea4d8cb209e3978b864a07a47cae439` |
| 安装状态 | 天玑 测试机 与 TB710FU 的 HY、对应 Vox 均覆盖升级至 0.3.7（versionCode 18）；测试用 mock 服务器与临时海报缓存已清理 |
| 平板双栏首页（TB710FU） | “继续观看”横向海报条 3 张（含剧集封面回退与无图占位）、“媒体库”网格 3 项；首页与网格均正常显示，剧集卡使用 `SeriesPrimaryImageTag` 请求 `/Items/series-1/Images/Primary` |
| 电影媒体库（TB710FU） | 12 项显示为 7 列海报墙，图片加载完成；缺失封面（无封面影片、合集）显示渐变占位与图标；点击“列表”切回原有列表，再切回“影视墙”正常；返回根目录、打开“音乐”自动回退列表且隐藏切换按钮 |
| 剧集层级（TB710FU） | 电影库 → 星际漫游 → 第 1 季 → 3 集均以海报墙展示；集封面正确复用剧集海报且未重复发起网络请求（内存/磁盘缓存命中），集副标题显示 `S01E01 · 45:00` |
| 手机布局（天玑竖屏） | 首页显示“继续观看”横向条与 2 列“媒体库”网格，海报与占位卡显示正常；无 `sw600dp` 布局崩溃（测试中发现的平板布局缺失问题已在最终构建前修复） |
| 图片认证与缓存 | mock 服务日志确认所有 `/Items/{id}/Images/...` 请求 `auth=True`（请求头鉴权），URL 中无测试令牌；图片请求均携带 `maxWidth=384&quality=85&tag=<tag>`；未授权请求返回 401 时仅保留占位图 |

## 1.5 0.3.8 预生成漏字幕修复（2026-12-17）

用户在天玑 测试机 上以 VoxTrans 0.3.7 播放影片时反馈漏字幕严重。真机 logcat（23:49–23:52，仅分析字幕流水，不记录媒体内容）定位到三处叠加原因：

1. **相邻语句被误判为重叠而删除（主因）**：`CaptionTimelineCache.recordUtterance` 以 ±90 ms 容差把“重叠”旧子句从缓存与可见时间线中移除；而离线 VAD 在连续背景音场景会把语音切成 5940 ms 首尾相接片段（`endMs == 下一段 startMs`），每段新识别都会把上一段删掉。真机日志中该时段 64 条语句有 43 条被删除（仅 21 条存活），660–691 s 连续数条字幕从未显示。修复为仅当新旧时间区间真实重叠超过 120 ms 才替换旧子句；Seek 重启时 ASR 300 ms 预卷造成的边界重叠仍会被正确替换。
2. **持续配乐/环境声下 VAD 失效**：原噪声地板只在安静帧（<0.65×阈值）更新，背景声高于 0.0128 阈值后永不上升，VAD 看不到句间停顿，整段被切成 6.2 s 上限片段（日志中 667–708 s 连续出现 5940 ms 背靠背分段）。修复为取最近 8 s 帧 RMS 的 15% 分位作为噪声地板（每 200 ms 重算、单次 ±0.001 限幅），句间停顿恢复后字幕按自然句输出。
3. **纯标点噪声**：ASR 对音乐段输出 "." / "。" 仍生成字幕并进入翻译队列。现过滤无字母/数字/假名/汉字的结果，不写入缓存、不排队翻译。

| 测试项目 | 实测结果（本地合成素材与构建产物，未改动用户媒体） |
|---|---|
| 构建与产物 | HY `110,394,904 B` SHA256 `232063304c6cd9f905c6350e7d325e837957449bc7dc61d163def4a1c0fd6baf`；Vox 骁龙版 `157,285,385 B` `223c2065663ef376f25faccd73fd7c4b2f7ce306adde70abeef0df3bcc177296`；Vox 天玑版 `67,484,297 B` `5113523583bcb57cb8be71f3a4fd14232b9cdd40ec82f313428f48b97a1b4f50`；aapt2 核对包名与版本 0.3.8/19，dex 确认包含修复代码，16 KB 对齐与签名通过 |
| 日志回放验证 | 按真机 23:49–23:52 的 64 条语句回放新旧重叠规则：旧规则存活 21 条，新规则存活 48 条（其余 16 条为纯标点，新逻辑过滤后不生成字幕） |
| VAD 离线仿真（`speech_zh_long.wav`） | 纯净语音：新旧分段一致（5 句，160–1140 / 1380–4220 / 5720–9980 / 11500–15820 / 17320–20840 ms）；叠加 RMS 0.02–0.04 连续背景音：旧算法 3 段全部为 6220 ms 上限切分，新算法 0 段上限切分并按句停顿切分 |
| 部署状态 | Vox 天玑版 0.3.8 已推送至天玑设备 `/sdcard/Download/VoxTransPlayer-0.3.8-dimensity-debug.apk`（设备端 sha256sum 一致）；推送时用户仍在播放旧版 0.3.7，未强制覆盖安装，待用户安装后复测真实影片 |

## 1.6 0.3.9 字幕显示效果优化（2026-12-18）

- 字幕卡片：宽度上限 760dp → 620dp，左右边距 28dp → 40dp，内边距 20/10dp → 24/12dp；背景由纯色改为上浅下深的半透明渐变（`#D60A0E16 → #BD070A10`）+ 14dp 圆角 + 1dp 淡描边 + 6dp elevation，减少对画面的遮挡。
- 排版：译文字号 23sp → 22sp、行距 +3dp、加强阴影；原文 15sp、上间距 5dp、颜色 `#D9FFFFFF`；仅原文模式维持 21sp 加粗。
- 动效：字幕切换时 150 ms 淡入上移（alpha 0.72→1、translationY 5dp→0，DecelerateInterpolator），同卡片不变，隐藏/立即隐藏时复位。

| 测试项目 | 实测结果 |
|---|---|
| 构建与产物 | HY `110,394,904 B` SHA256 `37aab8fcf89003a9f07976788c3cfc2a3511390b8fcdb613b61d9302b6c94017`；Vox 骁龙版 `157,285,385 B` `858397a0e6d4f0bd52c88d6e05a95c71367c004b1e8f4eb3db3508cdf0b4e384`；Vox 天玑版 `67,484,297 B` `bcd643863a9399c42bb57b236af48e32bcfa522fb1db7244b837e6c3198c3cf2` |
| 天玑真机验证 | 覆盖安装 0.3.9（versionCode 20）后真机播放截图确认双语句字幕卡片、窄卡片圆角渐变背景与字号层级生效；字幕连续显示正常 |

## 1.7 0.4.0 三种字幕显示模式（2026-12-18）

- 新增 `CaptionMode`：`SOURCE`（字幕，仅原文）、`BILINGUAL`（字幕+翻译）、`TRANSLATION`（翻译，仅译文），存储于 `caption.mode`；旧版仅 `translation.enabled` 时按开/关迁移为「字幕+翻译」/「字幕」。
- 「翻译」模式只渲染译文，原文不显示；翻译未就绪或未导入模型时回退显示原文，不出现空白卡片。译文与原文相同时双语句模式自动不重复原文。
- 设置页去掉「翻译字幕」开关，改为「字幕模式」三选一单选组；未导入翻译模型时后两项置灰。
- 播放栏：「字幕」按钮点击按 字幕 → 字幕+翻译 → 翻译 → 字幕 循环（字幕关时先开启并显示当前模式）；「译 English」按钮改为点击弹出目标语言单选、长按进入设置。

| 测试项目 | 实测结果 |
|---|---|
| 构建与产物 | HY `110,411,288 B` SHA256 `82c618d935bf4f3fab6f531081991fe4a867295ad11d10ae6b5fb067676d6576`；Vox 骁龙版 `157,301,769 B` `80cb23979fb27d8b2fe3f2bd533aa6f851308f68dd39b6ac982c8b9ce9d3962b`；Vox 天玑版 `67,500,681 B` `eacec3487d6b47da2597efd87d73d1f25d53ffb257863e0e0df6ed23de869b35` |
| 天玑真机验证 | 覆盖安装 0.4.0 后用测试视频逐一切换：翻译模式仅显示英文译文；字幕模式仅显示中文原文；字幕+翻译显示英文大字+中文小字；设置页单选组与持久化（caption.mode）正常。测试后已清理设备端测试视频与最近记录 |

## 1.8 0.5.0 句级断句与内部说话人换人切分（2026-12-18）

- 识别层与翻译层解耦：`OfflineCaptionPreprocessor` 先按“说话人换人点 + 同人短停顿（≤700 ms）”装配完整语义句（最长 12 s / 72 units），ASR 以换人点为界逐块识别；翻译按完整句入队一次、带上一句上下文（`TranslateRequest.context`，LlamaServer 提示词含“上文台词”），译文缓存在句级，展示层超长句（>34 units）才按标点拆卡并共享同一句译文。UI 不显示说话人标签，SRT 输出不变。
- 声纹换人检测：新增 `SpeakerChangeDetector` + 官方同构 `SpeakerEmbeddingExtractor`/`OnlineStream` JNI 绑定，模型为 `speaker/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx`（28,281,139 B，SHA256 `E6AF4D4C444F3DAB01D991BB9B7D5AF98EB979E329F6C8880A19D5553561ED25`，192 维）。两阶段检测：1.2 s 窗 / 0.5 s 步长过滤 RMS<0.25×max 的静音窗，跨窗最小余弦定位候选边界；再在 ±0.4 s（步长 0.2 s）比较左右各 ≤2.4 s 聚合声纹，聚合余弦 < 0.40 才切分并吸附到停顿。单句 ≥2.6 s 才检测；模型缺失时自动退回原逻辑。
- 宿主 Python 仿真（CAM++ + 真实普通话样本）：40 组同/异说话人拼接音频（含/不含 0.25 s 静音）聚合余弦最高 0.36，边界误差均值 0.19 s、≤0.3 s 占 32/40；单说话人 `speech_zh.wav`/`speech_zh_long.wav` 裁剪首尾静音后聚合余弦 0.69 / 0.46，不误切。Windows TTS 合成音区分度失真，仅用真实录音调参。
- 模型包：`build-model-packs.ps1` 升级 0.5.0，两包均新增 `speaker/…onnx` 条目；`ModelStore` 中 speaker 为可选条目，旧 0.4.0 包仍可导入但 `hasSpeaker=false`。

| 测试项目 | 实测结果 |
|---|---|
| 构建与产物 | 三 flavor 构建成功（20 s）。HY `110,435,864 B` SHA256 `46C58777D1158CED78E05A169C5963AD3FF86BA853F2149751FEA70A05545AD8`；Vox 骁龙版 `157,326,345 B` `710A448B1227CFFDD98C9BDBF0E84BC390DD3F7C018C74158B97B451BCABCC0B`；Vox 天玑版 `67,525,257 B` `FE2EC8C1E907A9F8F42182C0DCF06A1163944D706469DA28F39E8A8ABA82C803` |
| 模型包（仅两个） | HY：`HYSubtitlePlayer-0.5.0-modelpack.zip` `2,102,011,586 B` SHA256 `0831bd6a4d4c363df6b0d83cfc99e9ef2af039bfdefd0187eabf3854905c36a3`；VoxTrans：`VoxTransPlayer-0.5.0-modelpack.zip` `1,740,685,816 B` `72888aa22241c778524db9a98e398664532b4197460b44bb588d4dea1c321741`；清单 `dist/model-packs-0.5.0.sha256` |
| 宿主算法验证 | 上述两阶段聚合检测在真实中文样本与项目自带单说话人测试音频通过（跨人 ≤0.36 / 同人 ≥0.46，阈值 0.40）；Windows 宿主 Python 验证，非 Android 真机 |
| 真机验证 | **未完成**：构建期间 `adb devices` 持续为空，USB 仅枚举到耳机/键鼠 HID，无 Android ADB 接口；0.5.0 未安装到天玑/骁龙，`HY-Speaker`/`HY-Preproc` 真机日志、JNI 实际加载、声纹模型 `files/speaker/` 推送、旧模型包设备导入新包跳过/生效、句级上下文翻译与预门控画面均待设备恢复连接后补测 |

## 1.9 0.5.1 拖动安全与声纹性能预算加固（2026-12-18）

- 声纹资源生命周期：CAM++ 改为进程级懒加载共享实例（`SpeakerChangeDetector.acquire`），不再每次 seek/启动都加载 28 MB 模型；所有 native 调用在 `ioLock` 下串行，失败时显式 `release()`；`detectOne` 在每次 embedding 前检查取消，seek 最多只等一次在飞 native 调用。
- 单飞门控：`OfflineCaptionPreprocessor` 增加进程级 `asrSessionGate`（公平 Semaphore），新预处理器最多等旧会话 1200 ms 让其关闭 ASR/CAM++，超时记录 `producer gate bypass` 并继续，保证有界等待；旧会话仍靠 `cancel` 在帧/embedding 边界快速退出。
- 首句短路：每次启动/拖动后的第一条 utterance 跳过换人检测（仍只算 1 次整句 embedding 供合并/后续处理），避免首字幕等待被完整两阶段检测拉长。
- 自适应降级：按单次检测耗时与缓冲余量分三级 `0 FULL / 1 LIGHT / 2 OFF`；FULL 软预算 `max(600ms, 12% 句长)`、连续 2 次或被播放头追上（buffer < -200ms）降级；LIGHT 软预算 `max(400ms, 10% 句长)`，仅对 ≥3.6 s 句子做中心点校验；OFF 完全跳过 native 调用并回退旧合并逻辑；每 16 句在缓冲 >2.5 s 时探测恢复，LIGHT 连续 8 句低耗时恢复 FULL。
- 块长与算法：ASR 硬上限 6.2 s → 5.8 s；声纹窗 1.2 s、hop 0.5 s、验证侧 2.4 s、偏移由 5 点减为 `-0.4/0/+0.4 s` 3 点；聚合阈值 0.42，聚合分 >0.36 且未找到停顿则拒绝切分；检测出的说话人边界打 `noJoinAfter` 标记，禁止句子层跨人合并。
- 字幕展示：`splitForDisplay` 改为按句时长做动态规划均衡分组（每卡 ≤34 units，优先每卡 ≥1600 ms），避免长句尾部出现一闪而过的碎卡；`CaptionTimelineCache` 传入句时长。
- 宿主仿真（`.cache/test_spk12.py` 等，40 组真实普通话拼接 + 裁剪后单说话人）：新配置单说话人最小聚合相似度 0.50 且 0 误切；40 组跨人最大 0.42、0 漏切，边界误差均值 0.20 s、≤0.3 s 35/40、≤0.4 s 36/40；每组平均 11.6 次 embedding / 18.5 s 音频（最大 14 次 / 23.4 s），对比 5 点旧配置 16.7 次 / 27.9 s；5.8 s 级长句理论最坏 10 窗 + 6 验证 = 16 次（旧 21 次）。

| 测试项目 | 实测结果 |
|---|---|
| 构建与产物 | 三 flavor 构建成功（38 s）。HY `110,460,440 B` SHA256 `ADCFA8D4010A274A1BDC0E95C3C3BCE883CA438BDE3BD57F722BEEE05865B097`；Vox 骁龙版 `157,350,921 B` `7185133147B32CDD05B5E34C8346476F759440430AC44F7DF1B2310AB00F2623`；Vox 天玑版 `67,549,833 B` `643335176BF74AFD8795CD1A21498706B351E67B29FA4212837C978DCD3B2B74` |
| 模型包（仅两个） | HY：`HYSubtitlePlayer-0.5.1-modelpack.zip` `2,102,011,586 B` SHA256 `408fb6daa7dd9d6286121a3fbd03a48105d72e01eb27fbbe27aa08e19dd777ed`；VoxTrans：`VoxTransPlayer-0.5.1-modelpack.zip` `1,740,685,816 B` `a4650404f1a181a226e40ca8fb8b6a2ee2583516fd9d17d1d339de06953d8a05`；清单 `dist/model-packs-0.5.1.sha256`（内容与 0.5.0 一致，仅 manifest version 更新） |
| 真机验证 | **未完成**：本轮构建期间设备仍被带离，`adb devices` 为空。待设备恢复后补做：拖动风暴（20 次/3 s）单 worker 与 `producer waited/gate bypass` 日志、`HY-Speaker` 模型加载次数=1、`speaker-budget` 降级/恢复、首字幕延迟、`turnEnd/noJoinAfter` 断句、长句均衡拆卡、SRT 与三种显示模式回归 |

## 1.10 0.5.2 完整 SRT 就绪提示与导出加固（2026-12-18）

- 完整性判定：`CaptionTimelineCache` 新增 `coversWholeTimeline()` 与 `allTranslated(targetCode)`。仅当预生成时间线覆盖 `[0, EOF]`、至少有一句字幕，且当前模式需要翻译（`translationOn && hasMt`）时所有句对当前目标语言均有译文，才判定“完整 SRT 就绪”；纯静音/无字幕不点亮。拖动后只要补跑合并出的区间重新覆盖 `[0, EOF]`，同样视为完整。
- 图标反馈：播放页右上角 `btnLog`（字幕记录/导出 SRT 入口）在就绪时图标 tint 由白色变为主题强调色，`contentDescription` 改为“查看完整字幕（可导出 SRT）”，无需新增任何布局控件；实时 URL/直播模式不会点亮。在预生成启动/重建、字幕卡新增与删除、译文更新、预处理结束、模式/目标切换、缓存失效/重置时刷新；`preMode` 回退到实时模式时熄灭。
- 导出一致性：离线模式导出改为读取 `CaptionTimelineCache` 权威快照（而非可能被清空的 `preLog`），按 `startMs` 稳定排序，过滤空句，对 400 ms 内同文同译的重复卡去重；实时模式仍走 `CaptionCoordinator`。
- 构建与校验：三 flavor 构建成功（46 s），aapt 校验 versionCode 24 / 0.5.2。HY `110,460,440 B` SHA256 `0910F1A65BC65B8EDAAE5D8150C0B8AF090FBC9338E41B0EC2120BC200ECC645`；Vox 骁龙版 `157,350,921 B` `71328F64CDBA2D54521FC3D7D1A8815D73BF944963DEF7D57E993CD4B5B962BB`；Vox 天玑版 `67,549,833 B` `3571DCEA49EA2C23D3B8765A0B09E103241DD75310E2D2F4C0FA7BDB4B9CE33C`。模型包沿用 0.5.1 两包（内容未变，直接兼容导入）。
- 真机验证：**未完成**：`adb devices` 仍为空。待设备恢复后补测：完整生成后图标变强调色、导出 SRT 序号/时间顺序正确且无重复、拖动打断后回扫补全至 EOF 图标点亮、字幕模式切到“字幕”（仅原文）立即就绪而“字幕+翻译”等待全译文、实时模式不点亮。

## 1.11 0.5.3 离线模型包导入入口修复（2026-12-18）

- 问题：旧逻辑在 `isModelPackReady=true` 时隐藏 `btnImportAsr`，已导入 0.4.0 旧包的设备无法在界面重新导入含声纹的 0.5.1 模型包。
- 修复：设置 → 离线模型中的“导入 / 更新模型包（.zip）”按钮改为常驻（已有完整模型也可见），副标题说明可随时覆盖更新；`isModelPackReady`/`modelPackMissing` 纳入声纹模型，旧包会显示缺“声纹模型”并可通过首页横幅或设置页直接重新导入；模型状态行增加“声纹已就绪/未导入”。
- 行为不变：导入仍校验 manifest、大小、SHA-256、GGUF/ELF 与设备约束后原子替换，失败不破坏旧模型；0.5.1 两个模型包可直接用于 0.5.3。
- 构建：三 flavor 构建成功（40 s），versionCode 25 / 0.5.3。HY `110,460,440 B` SHA256 `02A78F7B1B5E41DB4E823BA1B1A2C7747AFB0AB7DD534D1038A0ADDAC3D91D53`；Vox 骁龙版 `157,350,921 B` `556BF2B5BA44CDF5E64916A27B800AF3EF71D3125F0E2BD22BA9E689050858B8`；Vox 天玑版 `67,549,833 B` `8F577FDF93277BB385875F700C3D4587AC9E5873E73F7EF9DACD92807EAE2E4A`。真机未验证（`adb devices` 为空）。

## 1.12 0.5.4 MITNC 许可与开源大模型标注（2026-12-21）

- 新增根目录 `LICENSE`：MITNC-1.0（MIT + NO CLAUDE，`LicenseRef-MITNC-1.0`），对除 Anthropic, PBC 及其排除方以外的所有用户保留 MIT 式宽松授权（允许商用）；对排除方不授予任何权利并保留 TDM 权利；模型权重与第三方库仍遵循各自许可。MITNC-1.0 属 source-available，非 OSI 开源许可证。
- README 首屏与“许可协议”章节强调本项目识别/断句/翻译基于**开源大模型**本地生成（SenseVoice、Parakeet、Hy-MT3、VoxNexus、CAM++），并链接模型各自许可。
- App 内署名文案与三 flavor `credits` 更新为“开源大模型驱动”，设置/首页可见；模型包逻辑不变。
- 构建：三 flavor 构建成功（42 s），versionCode 26 / 0.5.4。HY `110,460,440 B` SHA256 `ADED3A5EF4385E50628E757DA03A040E62C89AF2DFB8A6167C28F1DFA8E3FB4B`；Vox 骁龙版 `157,350,921 B` `A74F3631C9396ACC0A0CA112769546E2FE7EA64D047BEFCD7D3A7EEEBBD2EA77`；Vox 天玑版 `67,549,833 B` `ECC5CCF04413BA924FB79EF48F3E86492F10BCB5594B134BC69CE3F59BD63B63`。真机未验证（`adb devices` 为空）。

## 1.13 0.5.5 翻译提示词污染修复与拖动回看整句（2026-12-22）

- Hy-MT3 提示词改为官方短模板（无上文/有上文两套），不再使用自定义“影视字幕/引号内一句”包装；新增整句引号清理与提示词残留检测，异常时用无上文模板重试一次，仍异常则拒收且不写缓存。上下文只在上一句距当前句 ≤8 s 时提供，避免拖动回看后误用陈旧台词。
- 首字幕门控扩展到 `START / SEEK / TOGGLE / SETTINGS`：需要翻译时等待锚点附近第一条字幕的译文再开播（保留 12 s 超时与缓冲 lead 条件），首条双语字幕不再无译文闪出。
- 拖动到未处理区域时向前解码回看 5.8 s（对齐 ASR 分段上限），回看音频仅作上下文、不标为已处理；若回看窗口起点位于文件中途，紧贴窗口起点且在拖动点前结束的被截断尾句会被丢弃。片尾句中拖动不再产生“档案。”残句。
- 构建：三 flavor 成功，versionCode 27 / 0.5.5。HY `110,468,632 B` SHA256 `B6DEAD1266721880CADB60AAD4474B144D8D0DCF46946A72DDEFD55CC60E46D8`；Vox 骁龙版 `157,359,113 B` `18FF86E4EBD1E3146AF7D6019E66A09830F04C8D8A5112A68E0EC369AB200F1C`；Vox 天玑版 `67,558,025 B` `AEF66BACF287EABBF3A930AA24D1CE0598613D4FED07F9388E6AED2C9C0AA73F`。`aapt dump badging` 三版均为 versionCode 27 / 0.5.5。
- 真机环境：骁龙测试机（SM8650，Android 16）覆盖安装 0.5.5，仅用项目测试片 `hymvp_zh_long.mp4`（23.13 s，5 句中文）；未读取用户偏好、Jellyfin/SMB 或私人媒体，测完已清理推送文件与临时界面 dump。

| 测试项目 | 实测结果 |
|---|---|
| HY 基线（目标英语） | 5/5 句识别；首字幕门控 `awaiting first translation -> first-translation` 后才放行，首卡显示时译文已就绪；5 句译文全部正常：`Hello everyone.` / `Welcome to the local subtitles player.` / `Today we're going to test real-time speech recognition and translation.` / `Artificial intelligence is changing the way we watch videos.` / `I hope you like this fully offline solution.`，无提示词残留；`srt-ready` 点亮 |
| HY 片尾句中拖动（约 20.7 s） | 回看日志 `skip lookback edge fragment 14704-15544ms`，随后整句识别 `17324-20564ms [希望你喜欢这个完全离线的方案。]`；门控 `awaiting first translation kind=SEEK` 等译文 `Hope you like this fully offline solution.` 后释放；无“档案。”残句 |
| HY 连续拖动风暴（4 次） | 4 次拖动均取消旧会话，最终从 0 扫描得到 5 条字幕、5 条正常译文，`srt-ready` 点亮，无卡死、无提示词泄漏、无 gate bypass |
| Vox 基线（目标中文） | 5/5 句识别与译出；首门控等首译文后释放；`srt-ready` 点亮 |
| Vox 片尾句中拖动（约 20.7 s） | 回看丢弃截断尾句 `14704-15544ms`，直接得到完整句 `17324-20564ms`；门控等译文后释放；不再出现旧版 `20127-20567 [档案。]` 残句 |
| Vox 连续拖动风暴（4 次，最终回到 0） | 每次 seek 正确取消并重启，最终 5 条字幕、`preprocess finished: captions=5`、`srt-ready` 点亮，无卡死或永久漏字幕 |
| 未覆盖 | 150 s 长片、前 60 s 静音片、SRT 导出文件逐条校验、天玑真机；超过 5.8 s 连续无停顿语音跨拖动点仍可能从分段边界切开 |

## 1.14 0.5.6 收尾优化与双机同步安装（2026-12-22）

- 同语种直通：离线预生成中 `源语言=zh` 且目标为简体中文时直接复用 ASR 原文作为译文，不再调用翻译模型；避免 Hy-MT3 中文到中文的轻微改写（如漏“的”）与无谓耗时。仅限 zh→zh，避免 Parakeet 启发式语种判断在拉丁短句上误跳过翻译。
- 译文队列清理：重识别替换旧句后，若排队任务对应的 sentence id 已不在时间线缓存中则直接跳过，不再重复翻译已废弃字幕。
- 界面文案收尾：模型状态行在有 QNN 能力设备上补充“NPU 已就绪/未导入”；模型齐全后导入按钮文案改为“重新导入 / 更新模型包”；三 flavor 的“怎么工作”说明改为“先分段生成字幕，再按句补齐译文 / 等首条译文与缓冲到位再播放”。
- 构建：三 flavor 成功，versionCode 28 / 0.5.6。HY `110,472,728 B` SHA256 `FE10299721849B33B3734E712C65AD2B5DE88F8AE018D30ACE45668FDEA1F9E4`；Vox 骁龙版 `157,363,209 B` `7B941B83E6DACFEB52405DF855DB395FC140CA1EAF343D29AAB259C24964E7C8`；Vox 天玑版 `67,562,121 B` `FD1DECA7867C3284E0A4F984F6C1C1C073BD1DBB805812F64F528D785F9D193D`。
- 同步安装：骁龙测试机与天玑测试机的 HY、对应 Vox 版本均已覆盖安装至 0.5.6（versionCode 28），保留原数据与模型；骁龙 Vox 的 QNN 四件套与约 640 MB 首次 context 已就绪。
- 真机冒烟（均只用项目测试片 `hymvp_zh_long.mp4`，测完清理）：

| 设备 / App | 实测结果 |
|---|---|
| 骁龙 Vox 设置页 | “Parakeet v3 · NPU 已就绪”；模型状态行显示“声纹已就绪 · NPU 已就绪”；按钮显示“重新导入 / 更新 VoxTrans 模型包” |
| 骁龙 Vox QNN | 切换到 NPU 后日志 `preprocess ASR ready (Parakeet v3 · NPU)`、`ASR warm-up done: Parakeet v3 · NPU threads=2`，`files/parakeet_qnn` 生成 encoder/decoder/joiner context；验证后恢复原 SenseVoice 选择 |
| 骁龙 Vox（中文目标） | 5 句 `same-language target=zh; reuse source`，无 MT 调用，`pre-gate released: first-caption`，`preprocess finished: captions=5`，`srt-ready` |
| 骁龙 HY（英语目标） | 5 句识别、5 条干净英文译文，首门控等首译文后释放，`srt-ready`，无提示词残留 |
| 天玑 Vox（英语目标） | 5 句识别并译出：`Hello everyone.` / `Welcome to the local subtitle player.` / `Today we are going to test real-time speech recognition and translation.` / `Artificial intelligence is changing the way we watch videos.` / `I hope you like this completely offline solution.`；`captions=5`、`srt-ready` |
| 天玑 HY（中文目标） | 5 句 `same-language target=zh; reuse source`，首卡直接带译文释放门控，`captions=5`、`srt-ready`，较 0.5.5 省去 5 次 Hy-MT3 调用 |
| 未覆盖 | 150 s 长片、前 60 s 静音片、SRT 导出文件逐条校验；超过 5.8 s 连续无停顿语音跨拖动点仍可能从分段边界切开 |

## 1.15 0.5.7 修复声纹切分静默丢字幕（2026-12-23）

- 根因：`speaker-split` 分支把 `audio` 数组内的相对采样下标 `cs/ce` 直接当作毫秒时间戳。正常播放到中段或拖动后，`minEmitMs = asrStart + 120` 已是几万到上百万毫秒，而分块 `cEnd` 只有约 0.3–5.8 s，所有分块都在 `if (cEnd <= minEmitMs) continue` 被静默跳过：ASR 实际已跑完，但没有 `utterance / card / sentence` 输出。长视频播放日志中连续多组 `speaker-split ... chunks=2/3` 后无任何字幕卡，与 23 s 测试片（未触发 speaker-split）全部通过的现象吻合。
- 修复：分块时间改为 `(segmentArrayStartSample + cs/ce) * 1000 / targetRate`，与普通整句时间口径一致；切点离相邻边界不足 450 ms 时忽略该切点而不是丢弃整块音频；对空白分块与因 `minEmitMs` 跳过的分块补警告日志。空白分块仍不生成假字幕。
- 性能说明：被丢弃前分块 ASR 已经执行，本次修复只恢复原有输出、卡片和翻译，不增加主要识别开销；真机测试中预处理仍按 45 s lookahead 正常保持领先。
- 构建：三 flavor 成功，versionCode 29 / 0.5.7。HY `110,476,824 B` SHA256 `F10839209A5E77A880AC0DF2DFA17F97E2C2B6BDC71534C0162709BDC3418107`；Vox 骁龙版 `157,367,305 B` `BADF7CF8EEDDC99470E9287F5454138666985A1FEADE420AA85CD450AF467074`；Vox 天玑版 `67,566,217 B` `346DFF5A776EA6C80687202370D1A1AF58E089D0FF1472199178500B0AB98DEF`。`aapt dump badging` 三版均为 versionCode 29 / 0.5.7。
- 安装：骁龙测试机（HY + Vox 骁龙版）与天玑测试机（HY + Vox 天玑版）均已覆盖安装 0.5.7（versionCode 29），保留原数据与模型。

真机回归（仅使用项目测试片与合成片，测完已清理设备文件、MediaStore 条目与临时界面 dump）：

| 测试项目 | 实测结果 |
|---|---|
| 声纹切分（从头播放） | 20 s 静音前导 + 约 10.9 s 无长停顿的交替音色连续语音。出现 `speaker-split 23740-28740ms chunks=3 cuts=[29440,69760]`，随后依次输出 `utterance 23740-25420ms turnEnd=true`、`25420-27940ms turnEnd=true`、`27940-28740ms turnEnd=false`，3 条均生成 `card/sentence` 并完成翻译，时间范围与音频一致（旧逻辑会落成约 0.5–5 s）；之后普通句继续输出。 |
| 声纹切分（拖动后） | 89.86 s 测试片前 70 s 为静音，播放约 1.8 s 后拖动到 69.8 s：日志 `from=69822 asrStart=64022`，检出 `speaker-split 73742-78742ms chunks=2 cuts=[25760]`，输出 `73742-75192ms`、`75192-78742ms` 两条（旧逻辑因 `minEmitMs≈64142` 全部跳过），另输出 `79182-80842ms`；播放器按时间显示 `timed caption show #4 pos=73773ms`、`#6 pos=75196ms`、`#8 pos=79174ms`，无空白丢段。 |
| 无声纹切分基线 | 另一段合成交替语音因停顿被 VAD 分为 8 个短句，未触发 speaker-split，仍走整句 `utterance` 路径，8 条卡片与译文均正常输出；分段正常路径无回归。 |
| 天玑 Vox 声纹切分 | 同一交替音色测试片：`speaker-split 23740-28740ms chunks=3 cuts=[29440,69760]`，3 块均按 23.7–28.7 s 出卡并完成翻译。声纹检测耗时触发 `speaker-budget level=0->1 reason=hard-cost` 降级，但未影响分块字幕输出，预处理缓冲约 27.7 s。 |
| 未覆盖 | 150 s 长片、SRT 导出文件逐条校验；超过 5.8 s 连续无停顿语音跨拖动点仍可能从分段边界切开。 |

## 1.16 0.5.8 核心数感知线程预算与 CAM++ 预算策略（2026-12-23）

- 线程预算：新增纯策略 `ThreadPlanPolicy`，按 `Runtime.availableProcessors()` 动态计算，不再按 SoC 品牌固定 4+4。并发峰值按 `ASR + MT` 计：CAM++ 与 ASR 在 producer 线程串行，不额外扣核；只保留 UI/播放器核心（≥6 核留 2 个，4–5 核留 1 个）。实际可见 6 核骁龙在 SenseVoice + CPU 翻译（Vox/QNN）下为 `asr=2 + mt=2`，共 4 个工作线程、2 个 UI 核心余量；6 核 HY（Hexagon HTP 只需 1 个 CPU 线程）为 `asr=3 + mt=1`；8 核 CPU MT 为 `asr=4 + mt=2`；4 核为 `2+1`。CPU 翻译最多 2 线程，HTP 翻译固定 1 线程。
- CAM++ 预算：`SpeakerBudgetPolicy` 把软预算降级改为缓冲余量感知——软预算超时仅在 `bufferAhead < 6s` 时累计、连续 2 次才降级；`hard-cost`（耗时 ≥ 2×软预算）或落后播放仍立即降级；缓冲 ≥6s 时吸收软超时并保持 FULL。`LIGHT` 恢复条件为连续 8 次耗时 ≤0.8×软预算且缓冲 ≥6s，避免临时降级后永久停留在快模式。
- 单测：三 flavor 均运行 `ThreadPlanPolicyTest`（9 项，含 2–12 核×引擎×CPU/HTP 不超配检查）与 `SpeakerBudgetPolicyTest`（7 项），全部通过（每 flavor 16 tests / 0 failures）。
- 构建：三 flavor 成功，versionCode 30 / 0.5.8。HY `110,472,728 B` SHA256 `B683803B3720B4971FF7F537EF0EAEECEC2176F98DB8B7BB9DA5EA6257B04C9F`；Vox 骁龙版 `157,367,305 B` `632446813F78746538270D40D81E89A0D58EED9513A3D0FF7B4EBBEA300910F0`；Vox 天玑版 `67,562,121 B` `2843145D54FE3BAF0BA5CF562F82A506B13796BF2EBC87FACC330D2D4EF59DDB`。`aapt dump badging` 三版均为 versionCode 30 / 0.5.8。
- 真机验证（2026-12-23，已完成）：两台在线设备均覆盖安装 `versionCode 30 / 0.5.8`（骁龙：HY + Vox 骁龙版；天玑：HY + Vox 天玑版），`dumpsys package` 校验一致。
  - 6 核骁龙 Vox：`preprocess budget: cores=6 hex=false uiReserve=2 camSerialized=true asr=2 mt=2 mtCfg=2 activeCpu=4 mtCpu=true queue=4`，SenseVoice-Small `threads=2`。31.6 s 交替音色测试片输出 5 条字幕、`speaker-split 23740-28740ms chunks=3`、5 条译文和 `srt-ready`；`speaker-CHANGE` 耗时 531 ms / 346 ms，缓冲约 28–30 s，全程无 `speaker-budget` 降级日志（软超时被缓冲吸收）。
  - 6 核骁龙 HY：`preprocess budget: cores=6 hex=true uiReserve=2 camSerialized=true asr=3 mt=1 mtCfg=1 activeCpu=4 mtCpu=false queue=12`，SenseVoice-Small `threads=3`。23.1 s 中文测试片 5 条字幕、5 条译文、`srt-ready`；`speaker-check none` 耗时 386–782 ms，其中 782 ms 超过软预算但缓冲充足，未触发降级。
  - 8 核天玑 Vox：`preprocess budget: cores=8 hex=false uiReserve=2 camSerialized=true asr=4 mt=2 mtCfg=2 activeCpu=6 mtCpu=true queue=4`，SenseVoice-Small `threads=4`。31.6 s 交替音色测试片 5 条字幕、5 条译文、`srt-ready`；`speaker-budget level=0->1 reason=hard-cost cost=1689ms audio=5000ms buffer=28277ms soft=600ms` 仍按预期立即降级，字幕与译文正常。
  - 8 核天玑 HY：`cores=8 hex=false uiReserve=2 camSerialized=true asr=4 mt=2 mtCfg=2 activeCpu=6 mtCpu=true queue=4`，SenseVoice-Small `threads=4`。23.1 s 中文测试片 5 条字幕、`srt-ready`；`speaker-check none` 耗时 687–985 ms，缓冲充足，无降级。
  - 拖动回归：两台 Vox 打开 90 s 测试片后立即拖动到约 70 s。天玑 `seek 70871ms → preprocess from=70871 asrStart=65071`，`speaker-split 73731-78731ms chunks=3`，输出 5 条字幕与 5 条译文并 `preprocess finished`；骁龙 `seek 67237ms → preprocess from=67237 asrStart=61437`，从 70.0 s 起续跑并输出 4 条字幕、译文完成，无漏卡或旧字幕错序；本次骁龙拖动回归中 CAM++ 仅切出 1 个换人点（3 块退化为 2 块，且第二块首字多带一个“吧”），属于切点判定边界抖动，不影响字幕完整性。

## 1.17 0.5.9 首句检测、切点吸附与失效最近播放清理（2026-12-23）

- P1① 首句 CAM++：启动/拖动后的首句仅在 `bufferAhead >= 6s` 时检测；首句切点任一侧不足 1.2 s 则丢弃（避免孤立语气词被拆出误识别）；首句检测成本小于 `bufferAhead` 时视为命中预读窗口、不计入预算，超窗仍按硬/软预算降级。
- P1② 切点吸附：`SpeakerCutSnap` 在 rawCut ±600 ms 内提取连续安静低谷（20 ms 帧 / 10 ms 步进），按宽度×深度/距离取前 2 个候选；`SpeakerChangeDetector` 用左右各 800 ms 局部 CAM++ 相似度选真实换人点（相似度接近时取更近 rawCut）。半径从 360 ms 扩到 600 ms，用于覆盖拖动后 CAM++ 网格相位导致 rawCut 提前约 0.4–0.5 s、旧半径够不到真实句间停顿的问题；日志新增 `rawCut`、`snap=[候选(相似度) ...]`。
- P1③ 失效最近播放：本地 `content://`/`file://` 播放报 `FileNotFoundException` / `ERROR_CODE_IO_FILE_NOT_FOUND` 时，关闭播放并只从 `recents.v1` 移除该 URI，弹“文件已不存在”提示并保留其他最近记录（含 SMB）。0.5.9 骁龙真机已用 MediaStore 删除后的文件验证：提示文案、按钮与“仅移除该条”均符合预期。
- 单测：三 flavor 全部通过（`ThreadPlanPolicyTest`、`SpeakerBudgetPolicyTest` 9 项、`SpeakerCutSnapTest` 6 项，新增“400 ms 外句间停顿仍被纳入候选”回归用例）。
- 构建：三 flavor 成功，versionCode 31 / 0.5.9。HY `110,485,016 B` SHA256 `C17CD0E4B5CC443CB2CBC7C43E26D4D551405D4F489F0AC11FFD145AA5950157`；Vox 骁龙版 `157,375,497 B` `6C53A21CC8BCDEB1F4AE7A5B1301F7784F63BD57F9608516CAD30B5BB8D71B74`；Vox 天玑版 `67,574,409 B` `05B5B01C376B4403BF737A89C4DC8F3BC5BE8E4165AC2ECC8EF400AFFF6CD7DD`。`aapt dump badging` 三版均为 versionCode 31 / 0.5.9。
- 覆盖安装：两台在线设备均安装 `versionCode 31 / 0.5.9` 的 HY 与 Vox（骁龙、天玑 flavor 对应），`dumpsys package` 校验一致。
  - 6 核骁龙 Vox：最终构建 fresh seek 到 67.755 s。首句 69.995–73.275 s 合并正确；主句 `speaker-CHANGE 180-5160ms pairSim=0.03 aggSim=0.09 rawCut=1630ms cut=1880ms snap=[1880(0.14) 1130(0.43)] embs=18 cost=628ms`；第二换人 `speaker-CHANGE 1880-5160ms pairSim=0.29 aggSim=0.09 rawCut=4130ms cut=4375ms snap=[4375(0.04) 4030(0.10)] embs=15 cost=398ms`；`speaker-split 73735-78715ms chunks=3 cuts=[30080,70000]`；输出“我们出去走走吧。”“好，等我拿上外套就走。”“快点吧。”及对应译文，定时显示在 73.7 s/75.4 s 等位置命中。
  - 8 核天玑 Vox：连续播放通过；fresh seek 到 67.216 s 时，首句短尾切点被拒绝并合并为“你好，今天天气真不错。是啊。”。主句 `speaker-CHANGE 160-5160ms pairSim=0.08 aggSim=0.12 rawCut=1360ms cut=1860ms snap=[1860(0.21) 1130(0.41)] embs=18 cost=1671ms`；第二换人 `speaker-CHANGE 1860-5160ms pairSim=0.26 aggSim=0.07 rawCut=4360ms cut=4365ms snap=[4365(0.04)] embs=13 cost=1212ms`；`speaker-budget level=0->1 reason=hard-cost cost=2883ms audio=5000ms buffer=10685ms soft=600ms`；`speaker-split 73736-78736ms chunks=3 cuts=[29760,69840]`；三块字幕与译文均正确，定时显示分别为 73.764 s / 75.416 s / 77.963 s，无漏字幕或切进词内。该结果验证了 600 ms 候选半径修复旧版 rawCut=1360 ms 只够到 1590 ms 词内停顿的问题。
- 说明：HY 0.5.9 仅完成两台设备覆盖安装；本轮未重跑 HY 播放场景（0.5.8 已覆盖，共享代码由单测与 Vox 真机验证）。测试结束后已清理两台设备的测试视频、MediaStore 条目和测试最近播放记录（保留原有用户记录），并删除临时 wav 与测试截图。

## 1.18 0.6.0 字幕语种连续性、噪声抑制与 SRT 逻辑整理（2026-12-24）

- 语种/噪声过滤：新增 `SubtitleLanguageGate`，SenseVoice 保持 `language="auto"`；`nospeech` 与非语音 event（BGM / Applause / Laughter / Crying / Sneeze / Breath / Cough）在 native session 直接返回空文本。主语言由文本脚本 + 模型标签推断，冲突时以脚本为准；跨脚本且 < 4 reading units 的短碎片丢弃（“네 / はい / the”），较长外语保留但需第二句或 ≥20 units 长段才切换主语言；同脚本短变体沿用会话标签；弱种子语言（<3 units）遇到 ≥2 units 的实质异语种结果时 `reseed`。
- 噪声兜底：`SubtitleLanguageGate` 增加语速合理性（时长 ≥200 ms 且 > `max(3, 12 units/s)` 丢弃）、低信息密度（时长 ≥2 s 且 < `0.5 units/s` 丢弃）与 8 s 内同一短句重复 3 次判循环幻觉。离线 `emitPiece` 与实时 `emitStableClauses/emitFinalTail` 均接入；句子拼接语言取较长片段的语言，避免短外语尾巴改变翻译源语言提示。
- 同时包含工作区已有改动：SRT 导出逻辑抽取到 `CaptionSrt`、`ClauseSplitter.allocateTimes` 极端短段下界保护、翻译服务/状态字段 `@Volatile` 可见性修正；行为不变。
- 单测：三 flavor 全部通过；`SubtitleLanguageGateTest` 18 项，覆盖短碎片丢弃、脚本纠偏、混合语言、切换确认、低密度/语速、弱种子重播种、循环重复与非语音 event。
- 构建：三 flavor 成功，versionCode 32 / 0.6.0。HY `110,517,784 B` SHA256 `EB0548F0E0FFFE6C7473C161FEDB173415A02C82BDE45D112B6EDA5BEE8D47A`；Vox 骁龙版 `157,408,265 B` `86B9E0B4336B0837C9E4D3AB70D045D5F49748F36FCAF08D83EC95527654E15A`；Vox 天玑版 `67,607,177 B` `97E3477AFC0C4E8E4249A834D7D0EBDAEA7BFCF6FAB0BF6D8158BF0FCE878B2C`。`aapt dump badging` 三版均为 versionCode 32 / 0.6.0。
- 覆盖安装：TB710FU 已安装 HY 与 Vox 骁龙版 0.6.0（versionCode 32），`dumpsys package` 校验一致。

| 测试项目 | 实测结果 |
|---|---|
| HY 离线 `hymvp_zh_long.mp4` | 5/5 句，日志 `lang=zh/seed` + 4×`zh/same`；5 条英文译文正常，`srt-ready` |
| HY 实时 URL 同片 | 5/5 子句，`lang=zh/seed` + `zh/same`；5 条译文正常，无漏句 |
| 8 s 合成粉红噪声（离线） | 修复前 5.8 s 段输出 `[The.]` 被当作首句；加入低信息密度判定后日志 `drop utterance 0-5800ms reason=sparse [The.]`，`captions=0` |
| 8 s 合成粉红噪声（实时 URL） | 部分假设出现 `Yeah.` / `그.`，但未形成字幕子句，无字幕输出 |
| 中英混合合成片（中文 8 s + 英文 15 s，离线） | 中文 `zh/seed`、`zh/same`；首个英文句 `lang=en/foreign`，第二句 `lang=en/switch`，其后 `en/same`；共 8 句字幕与译文，未误丢 |
| Vox SenseVoice（临时切换）同片 | 5/5 句 `lang=zh/seed` + `zh/same`，zh→zh 复用原文，`captions=5`、`srt-ready`；测试后已恢复 `asr.engine=parakeet_qnn` |
| Vox QNN 原配置 | 启动与播放正常；Parakeet 不支持中文，中文样本输出拉丁音译（既有能力边界，不作为 0.6.0 字幕正确性项） |

- 清理：删除 `/sdcard/Download` 测试视频与 MediaStore 行，清理两 App 测试最近播放记录（保留用户记录），恢复 Vox ASR 选择；无应用崩溃。
- 未覆盖：天玑设备本轮未连接；150 s 长片、低内存与长时间连续播放矩阵未复测。

## 1.19 0.6.1 关于页与 VoxNexus 许可要求（2026-12-25）

- 新增 App 内「关于」页（`MainActivity` 中 `aboutRoot` 覆盖层）。展示按许可要求分层：应用信息卡 + Vox 专属 `aboutVoxNexusCard` + `aboutAttributions` 模型署名卡（HTML 链接）+ 作者页脚；不把完整许可文本、通用依赖清单或 MITNC 全文放入 App。入口：首页页脚“关于与许可 ›”与设置页“关于”卡片；返回键优先关闭关于页再回设置/首页。
- VoxTrans（`voxnexus` / `voxdim`）的「VoxNexus 模型许可」卡片：显著展示 **Powered by VoxNexus**，列明 VoxNexus MT Community License 1.0 要求（免费商用限组织及关联方年营收 ≤ 100 万美元；首次商用前在 voxnexus.ai/community-license/register 或 Hugging Face 模型仓库申请表单注册；超过门槛 30 天内通知并取得 Enterprise License；分发须附许可协议与 Gemma Terms、保留 NOTICE 并告知商业用户；非商业/评估无需注册），并提供“许可注册”与“Gemma 条款”按钮。HY 版不涉及 VoxNexus 模型，卡片保持隐藏。
- 模型署名卡：SenseVoiceSmall（FunAudioLLM / FunASR，Alibaba Group，原始模型与 FunASR Model License v1.1 链接）、Parakeet TDT 0.6B v3（NVIDIA，CC BY 4.0，标注 handy-computer/transcribe.cpp GGUF 转换/量化）、3D-Speaker CAM++（Alibaba / ModelScope，Apache-2.0），HY 版另含 Hy-MT3-1.8B（Tencent Hunyuan，Apache-2.0）。
- 开源合规审查：`docs/DEVELOPMENT.md` 新增第 7 节「开源合规与内容展示」（展示边界、组件许可矩阵、关于页实现位置、待补事项、商业使用操作义务、变更检查清单）；`com.k2fsa.sherpa.onnx` 7 个 Kotlin 文件补充 Apache-2.0 来源与修改声明；README 修正许可/模型描述并链接第 7 节。审查发现的主要缺口：模型包未携带 VoxNexus/Parakeet/SenseVoice/Hy-MT3/CAM++ 许可与 NOTICE；`resources/licenses/` 缺多处许可文本；APK 无第三方声明（AndroidX/Media3/jcifs-ng LGPL/QNN 等）；QNN 再分发条款待核实；根 LICENSE 的 “weights” 范围表述与 README 不一致待澄清。
- 构建：三 flavor 成功，versionCode 33 / 0.6.1。HY `110,534,241 B` SHA256 `43DECD1F396274F500F56F5FB663B14704314D19946EC3AD416392EF4FCDA20A`；Vox 骁龙版 `157,424,722 B` `0B0AA4F669E60D7CBB07401B0A11606AC85DBDB6E66BD135AE70DAFB006F7DE4`；Vox 天玑版 `67,623,634 B` `CC50DEB39555A258A6CCBE2D7D75C91640F1BC72B0BA591BC1043619E654A85D`。`aapt dump badging` 三版均为 versionCode 33 / 0.6.1；16 KB 对齐与 debug keystore 签名通过。三 flavor 单元测试 80/80 通过。
- 已推送更新后的 `HYSubtitlePlayer-0.6.1-debug.apk` 与 `VoxTransPlayer-0.6.1-snapdragon-debug.apk` 至 TB710FU `/sdcard/Download`，设备端 SHA256 与本地一致。
- 真机界面验证：**未完成**。TB710FU 在线但处于锁屏密码界面，无法进入应用逐项检查关于页排版与链接跳转；仅确认 0.6.0 历史版本可安装。待设备解锁后需补测：两入口可打开关于页、Vox 卡片可见且文案完整、模型署名链接可点、HY 不显示 VoxNexus 卡片、返回键层级正确。

## 1.20 0.6.2 全量开源合规审查与关于页开源鸣谢（2026-12-25）

- 审查范围：全部随 App / 模型包 / 测试材料分发的第三方内容，不限于 VoxNexus 模型：
  - 模型 5 个：SenseVoiceSmall（FunASR Model License v1.1 + clarification）、Parakeet TDT 0.6B v3（CC BY 4.0，GGUF + QNN 导出件）、Hy-MT3-1.8B（Apache-2.0，仅 HY）、3D-Speaker CAM++（Apache-2.0）、VoxNexus-MT-0.6B（VoxNexus MT Community License 1.0 + Gemma Terms，仅 Vox）。
  - native 引擎/运行库：sherpa-onnx、llama.cpp/ggml（含 Hexagon/htp 变体）、ONNX Runtime、transcribe.cpp、VoxNexus 引擎、OpenSSL（仅 hymt，内嵌版本串 4.1.1、OPENSSLDIR 指向 Termux 前缀，来源待核实）、LLVM libc++；Qualcomm QNN 5 个 .so 为专有组件（仅 voxnexus），不列入开源鸣谢。
  - JVM 依赖：`voxnexusDebugRuntimeClasspath` 47 个模块——AndroidX 21、Media3 11、Kotlin + coroutines + JetBrains annotations 8、Guava 3、jcifs-ng 1（POM `LGPL` + 上游 LICENSE 核对为 LGPL-2.1）、BouncyCastle 1（Bouncy Castle Licence，JAR 内 `org/bouncycastle/LICENSE.class`）、SLF4J 2（MIT）；JUnit / Hamcrest 仅测试不随 APK。
  - 仓库内：`com.k2fsa.sherpa.onnx` 7 个改编文件已有 Apache-2.0 来源/修改声明；图标为自绘矢量（未用第三方图标集）；`resources/test/` 为自制/合成媒体；无 mpv-android 代码或二进制。
- 关于页更新：`about_attributions_title` 改为「开源鸣谢」；三 flavor 的 `about_attributions` 重写为「模型 / 推理引擎与运行库 / 开源组件」三类清单（名称、作者/组织、许可与链接），HY 含 Hy-MT3 与 OpenSSL，Vox 两版含 VoxNexus 引擎与 “VoxNexus-MT-0.6B 见上方卡片” 指引，页脚注明版权归原作者、完整许可见对应项目仓库。`author_signature` 与三 flavor `credits` 的“开源大模型驱动”统一改为“本地大模型驱动”。
- 文档：`docs/DEVELOPMENT.md` §7 重写为全量口径（7.0 审查口径与证据、7.1 展示边界、7.2 模型/引擎/JVM 依赖/仓库素材矩阵、7.3 关于页实现、7.4 待补事项、7.5 商业使用义务、7.6 检查清单）；README 同步。
- 主要待补（未在本轮改动）：VoxNexus 许可 / NOTICE / Gemma Terms 未进 `dist/*-modelpack.zip`（P0）；`resources/licenses/` 尚无模型与第三方组件许可全文及统一 `THIRD_PARTY_NOTICES.md`；jcifs-ng LGPL-2.1 在 APK 内的替换说明未定；QNN 再分发条款与 libcrypto/libssl、Hexagon/htp、parakeet_jni、VoxNexus 引擎的构建来源记录待补。
- 构建：三 flavor 成功，versionCode 34 / 0.6.2。HY `110,538,337 B` SHA256 `9A3D98D75A4F6E029B6C63B50C353E0B8C559933B386B8DB9772590D49FFE5DF`；Vox 骁龙版 `157,428,818 B` `175AD48A9BA03169AD560C82916AD6512496C49C8BB1B370CBF90B66D1311418`；Vox 天玑版 `67,627,730 B` `5F673C7CE796F9677A23A04EB5A4EFCEB3875C73F14A67BF512D44EC1EFB440A`。`aapt dump badging` 三版均为 versionCode 34 / 0.6.2；16 KB 对齐与 debug keystore 签名通过。三 flavor 单元测试 80/80 通过。
- 已推送 `HYSubtitlePlayer-0.6.2-debug.apk` 与 `VoxTransPlayer-0.6.2-snapdragon-debug.apk` 至 TB710FU `/sdcard/Download`，设备端 SHA256 与本地一致。
- 真机界面验证：**未完成**（TB710FU 仍处于锁屏密码界面，设备已装版本 0.6.0）。待解锁后补测：关于页三类鸣谢完整显示与链接可点、HY 无 VoxNexus 卡片、Vox 卡片与 VoxNexus 引擎条目可见、返回键层级正确。

## 1.21 0.6.3 文档、代码注释、App 文案与版面优化（2026-12-25）

- 文档：README 重排定位、许可口径与展示说明，拆分超长段落；`docs/DEVELOPMENT.md` 加目录并拆分长句、修正笔误，§7.3 同步关于页新版面，新增 §8「界面文案与版面规范」（文案归属与命名、术语统一、字号/行距层级、关于页密集文本规则、修改检查清单）；`docs/MODELS_AND_MEMORY.md` 适用版本更新至 0.6.2–0.6.3 与 0.6.2 APK 体积；`docs/RUNTIME_TEST_MATRIX.md` 加导航。
- 代码注释：`MainActivity` 新增类级职责总览，11 处分隔注释改为中文语义章节，关键字段（翻译引擎、离线预生成、时间线缓存）、`versionLine`、`bindAttribution` 与 `cycleCaptionMode` 注释清晰化；未改动业务逻辑。
- App 文案：7 个布局文件中 168 处硬编码中文（含 `text`/`hint`/`contentDescription`）全部收进 `strings.xml`，清理 4 个未使用字符串；统一术语「仅原文 / 原文 + 译文 / 仅译文」、“本地大模型驱动”、引擎语种说明；修正“修改重新登录”等病句；VoxNexus 5 条商业要求拆为独立字符串，鸣谢拆为三组 flavor 私有字符串。
- 版面：关于页 VoxNexus 要求由整块改为 5 个独立 TextView（条目间距 8 dp）；开源鸣谢由单个长文本改为「模型 / 推理引擎与运行库 / 开源组件」三组小标题 + 正文 + 脚注（`MainActivity.bindAttribution` 统一渲染）；设置页说明文字提至 11.5 sp 并补行距；多义文案拆 key（设置页单选项与播放器按钮、首页入口与设置页标题、手机竖屏与平板横屏空态）。
- 构建：三 flavor 成功，versionCode 35 / 0.6.3。HY `110,579,297 B` SHA256 `5128E994ED2A1501FFA045F4B7625265628BE1F712C5BA1104376A369023F305`；Vox 骁龙版 `157,469,778 B` `0687A9069D1D57C4F90CFBAE52FFF270AB0DA96332BA0A823C44BCAA8CD1B238`；Vox 天玑版 `67,664,594 B` `0BC291E43984946DBD0C4EDA5CACD6FA0B667EFD2A6089AADFC11B9F029BBEE1`。`aapt dump badging` 三版均为 versionCode 35 / 0.6.3；16 KB 对齐与 debug keystore 签名通过；三 flavor 单元测试 80/80 通过；`aapt dump resources` 抽查新版关于页字符串存在。
- 已推送 `HYSubtitlePlayer-0.6.3-debug.apk` 与 `VoxTransPlayer-0.6.3-snapdragon-debug.apk` 至 TB710FU `/sdcard/Download`，设备端 SHA256 与本地一致。
- 真机界面验证：**未完成**（TB710FU 仍锁屏，`mDreamingLockscreen=true`）。补测结果见 1.22。

## 1.22 0.6.3 关于页真机视觉验证（2026-12-25）

- 设备 TB710FU 已解锁（横屏 3200×2000），安装 0.6.3 的 HY 版（`com.hymvp.player`）与 Vox 天玑版（`com.hymvp.vox`）并逐页检查。
- 入口：首页页脚“关于与许可 ›”可正常打开关于页；顶部返回箭头与系统返回键均可关闭关于页并回到首页（不退出 Activity）。
- HY 版：应用信息卡显示“HY 字幕播放器 / 版本 0.6.3 · 35 / 实时语音识别 · 本地翻译 · 全程离线”，不显示 VoxNexus 卡片；「开源鸣谢」按「模型 / 推理引擎与运行库 / 开源组件」三组展示，含 Hy-MT3-1.8B 与 OpenSSL，链接为强调色下划线；底部脚注与作者署名“由 略懂的大龙猫 制作 · MITNC · 本地大模型驱动”正常显示。
- Vox 天玑版：应用信息卡显示“VoxTrans 字幕播放器 / 版本 0.6.3 · 35 · 天玑版”；「VoxNexus 模型许可」卡片显著展示 **Powered by VoxNexus**，5 条商业使用要求逐条清晰分行、无截断，提供“许可注册 / Gemma 条款”两个按钮与商标脚注；「开源鸣谢」中 VoxNexus-MT-0.6B 指向上方卡片，运行库组含 VoxNexus 推理引擎，组件组不含 OpenSSL，与 flavor 差异一致。
- 视觉结论：深色卡片层级、分组小标题、行距与链接配色可读性良好；长清单单屏可滚动、无重叠或溢出。本地截图存于 `screenshots/about_hy_top.png`、`about_hy_credits.png`、`about_vox_license.png`、`about_vox_credits.png`（不入库）。
- 仍未覆盖：鸣谢/VoxNexus 外链的实际浏览器跳转、设置页入口与文案、SMB/Jellyfin 浏览页与对话框文案待补测。

## 1.23 0.6.4 关于页改版与软件信息展示（2026-12-25）

- 改版口径：关于页收敛为两张卡片。① 软件信息：软件名称、版本、作者（略懂的大龙猫）、开源地址 `https://github.com/94486/HYMVP`、项目开源协议（三个 flavor 统一 `MITNC-1.0`，附 LICENSE 链接）；② 开源鸣谢：用到的其它相关开源项目统一只在此展现，按「模型 / 推理引擎与运行库 / 开源组件」三类，每条仅列模块名称与开源许可协议（VoxNexus-MT-0.6B 与 VoxNexus 引擎同样只在鸣谢中列名称与许可协议）。
- 移除内容：独立 `aboutVoxNexusCard`（Powered by VoxNexus、5 条商业要求、注册/Gemma 按钮与商标脚注）、鸣谢脚注与重复的作者页脚；清理 `about_voxnexus_*`、`about_attr_footnote` 字符串及 `MainActivity` 中 VoxNexus 卡片绑定与 `openExternalUrl`；新增 `aboutInfo` 由 `bindAttribution` 渲染。VoxNexus 商业义务与署名细节保留在 §7.5 与随附材料说明中。
- 文档同步：README「App 内『关于』页的展示」、`docs/DEVELOPMENT.md` §7.1/§7.3/§8.3/§8.4、`docs/MODELS_AND_MEMORY.md` 适用版本与 APK 体积。
- 构建：三 flavor 单元测试 80/80 通过；16 KB 对齐与 debug keystore 签名通过；`aapt dump badging` 三版均 versionCode 36 / 0.6.4。HY `110,571,105 B` SHA256 `D6A6E893C6234B26DFDF555EF7174B60202F236A0F0FD06B2F9C35253D59E2D2`；Vox 骁龙版 `157,461,586 B` `D0D4CCD3BA82AE206ED105AD94F3E7A49885ACE0D3B712C553FC77B7DFEE6646`；Vox 天玑版 `67,660,498 B` `117513BC6B4C0AFB9691560705BB7EC5D5D50AE6FC7DD479028DD863BAA142B2`。
- 静态校验：129 个字符串键、布局 7 文件 `@string` 引用零缺失、零硬编码中文、无旧 VoxNexus 卡片代码残留。
- 设备：三包均已推送 TB710FU `/sdcard/Download`，设备端 SHA256 与本地完全一致；已安装 HY 与 Vox 天玑版 0.6.4。新版关于页真机补测见 1.24。

## 1.24 0.6.4 天玑设备推送安装与新版关于页真机验证（2026-12-25）

- 设备与推送：新增天玑设备 `USOV5TNZ8XUW6DJR`（25060RK16C，`ro.hardware=mt6991`），此前 `com.hymvp.vox` / `com.hymvp.player` 均为 0.5.9（versionCode 31）；TB710FU（`HA28X1GF`，qcom）上 `com.hymvp.vox` 仍为 0.6.3。将 `VoxTransPlayer-0.6.4-dimensity-debug.apk`（67,660,498 B，SHA256 `117513BC…42B2`）推送到两台设备 `/sdcard/Download`，设备端哈希与本地一致；`adb install -r` 覆盖安装成功，两台设备 `com.hymvp.vox` 均升至 versionCode 36 / 0.6.4。
- 设置页入口（新设备实测）：首页右上角设置齿轮进入设置页，滚动到底部可见「关于 / 软件信息与开源鸣谢」入口，点击可打开新版关于页；底部另显示“由 略懂的大龙猫 制作 · MITNC · 本地大模型驱动”与模型包导入提示。
- 新版关于页视觉验证（25060RK16C 横屏 2772×1280）：① 软件信息卡居中显示图标、软件名称「VoxTrans 字幕播放器」、版本「0.6.4 · 36 · 天玑版」、作者「略懂的大龙猫」、开源地址 `https://github.com/94486/HYMVP` 与开源协议 `MITNC-1.0 (MIT + NO CLAUDE)`，两项均为强调色下划线链接；② 开源鸣谢卡按「模型 / 推理引擎与运行库 / 开源组件」三组展示，每条仅列名称与许可协议——模型组含 SenseVoiceSmall（FunASR Model License v1.1）、Parakeet TDT 0.6B v3（CC BY 4.0）、VoxNexus-MT-0.6B（VoxNexus MT Community License 1.0）与 3D-Speaker CAM++（Apache-2.0）；引擎组含 sherpa-onnx、llama.cpp / ggml、ONNX Runtime、transcribe.cpp、VoxNexus 推理引擎、LLVM libc++；组件组含 AndroidX / Jetpack、Android Media3 (ExoPlayer)、Kotlin 标准库、kotlinx.coroutines、JetBrains Annotations、Guava、SLF4J、Bouncy Castle、jcifs-ng。无独立 VoxNexus 许可卡片，长列表可滚动、无重叠或截断。
- 截图存于 `screenshots/about_064_voxdim_info.png`、`about_064_voxdim_credits_top.png`、`about_064_voxdim_credits_bottom.png`（不入库）。
- 仍未覆盖：鸣谢与开源协议链接的实际浏览器跳转、SMB/Jellyfin 浏览页与对话框文案、天玑设备离线推理实测。

## 2. 正常路径性能基线（0.2.7–0.2.8 真机实测）

| 场景 | App / ASR / 翻译 | 首张字幕后可播 | 预生成完成 | 全部字幕译文完成 | 内存观测 | 备注 |
|---|---|---|---|---|---|---|
| Vox QNN（0.2.7 基线） | Vox / Parakeet v3 · NPU / VoxNexus CPU | 0.41 s | 0.65 s | 1.06 s | PSS 约 220 MB，可用 2.76 GB | 15.01 s 音频，6 条字幕 |
| Vox QNN（0.2.8 防护后回归） | 同上 | 0.33 s | 0.66 s | 0.77 s | 可用 2.51 GB | 15.01 s 音频，6 条字幕 |
| Vox SenseVoice CPU | Vox / SenseVoice-Small / VoxNexus CPU | 0.17 s | 0.93 s | 1.11 s | PSS 560 MB，可用 3.15 GB | 5 条字幕（短句合并后） |
| Vox Parakeet CPU | Vox / Parakeet v3 CPU / VoxNexus CPU | 0.28 s | 2.91 s | 2.99 s | PSS 1.12 GB，可用 3.07 GB | QNN 相比 CPU 明显更快且省内存 |
| HY 本地视频（Hexagon） | HY / SenseVoice-Small / Hy-MT3-1.8B Hexagon | 0.52 s | 1.61 s | 2.11 s | PSS 约 0.5 GB + llama-server 子进程，可用 1.66 GB | 16.36 s 中文视频，5 条字幕；llama-server decode 35.2–35.9 tok/s |

### 冷启动、缓存与回退（0.3.1 补充）

| 项目 | 实测值 |
|---|---|
| Vox 冷启动到首帧（0.2.8） | 483 ms |
| Vox QNN 缓存加载 + 预热（0.3.0 升级启动） | 进程启动后 1.7 s 完成（context 已存在） |
| Vox QNN 缓存加载 + 预热（0.3.1 恢复原上下文后） | 进程启动后 2.76 s 完成（VoxNexus 约 1.06 s） |
| QNN 首次生成 context（0.3.0 前基线） | 同机约 27.8 s；生成后 `encoder.bin` 609,787,904 B、`decoder.bin` 23,715,840 B、`joiner.bin` 6,537,216 B，约 640 MB |
| QNN 自动修复后重建 context（0.3.1） | 进程启动 → provisioning 修复 0.81 s 完成（17:07:50.875→51.681）→ 新 `.bin` 于 17:08 生成，17:08:04.271 出现 `ASR warm-up done: Parakeet v3 · NPU threads=2`（修复完成后约 12.6 s） |
| QnnGuard 回退后 CPU Parakeet 预热（0.3.1） | 1.15 s 完成（threads=4） |
| QnnGuard 回退后 SenseVoice 预热（0.3.2） | 进程启动后 1.76 s 完成（SenseVoice-Small threads=4，VoxNexus 约 1.26 s） |
| HY Hexagon 模型加载（0.2.8） | llama-server 约 2.7 s 从加载到 listening |
| 后台切回后的自动预热（0.2.8） | Vox 返回后约 2–3 s 重新 acquire QNN（含互斥等待 0.7 s + 模型加载） |

## 3. 0.3.1 / 0.3.2 故障注入与自愈实测

| 编号 | 场景 / 注入 | 0.3.0 或旧逻辑结果 | 0.3.1 / 0.3.2 结果与防护 |
|---|---|---|---|
| Q1 | 保留 ELF magic，仅清零 `libencoder.so` 偏移 4 的 12 字节，**保留 `.bin` 上下文** | QNN 使用缓存上下文可正常识别播放，未触发重新加载模型 | 未再复测；说明仅损坏模型文件而上下文有效时不会立即暴露，必须同时校验模型文件与上下文来源 |
| Q2 | 清零 `libencoder.so` 偏移 4 的 12 字节 **并移走** `encoder/decoder/joiner.bin` | 日志 `Failed to dlopen .../libencoder.so`，随后 `CheckEncoder` 后进程以 `Process ... exited cleanly (255)` 退出（`ApplicationExitInfo` reason=EXIT_SELF status=255）；Kotlin `catch(Throwable)` 无法捕获 native `exit(255)`，原 QNN→CPU fallback 失效 | 已修复：`ModelStore.hasElfMagic` 校验完整 AArch64 ELF 头（magic、class=2、data=1、version=1、e_machine=183），损坏文件被判无效，启动时自动从 APK 重拷并删除旧 QNN 上下文 |
| Q3 | 0.3.1 实机注入：清零 `libencoder.so` 偏移 4 的 12 字节并保留旧 `.bin`，冷启动 Vox | — | 进程启动后 0.81 s 完成 provisioning（`bundled model provisioning started/done`），旧上下文被清除并重新生成，17:08:04.271 预热成功：`ASR warm-up done: Parakeet v3 · NPU threads=2`；`libencoder.so` 恢复为 593,423,888 B（17:07），三个 `.bin` 均为 17:08 新文件。无需用户手动清除缓存 |
| Q4 | 0.3.1 尝试再次制造 native 崩溃：保留 ELF ident，改写偏移 64 的 32 字节 program header 并移走 `.bin` | 预期 dlopen 失败退出 | 实测未触发退出：QNN 仍重建上下文并完成 NPU 预热（说明该位置损坏未阻断 QNN 加载流程，不能作为 native 崩溃注入点）；随后已恢复原始 `libencoder.so` 与 `.bin` 上下文 |
| Q5 | 0.3.1 `QnnGuard` 异常退出回退路径（状态注入：`qnn_guard.xml` 中 `init_inflight=true`，保存选择为 `parakeet_qnn`） | 旧逻辑下次启动仍会尝试 QNN | 启动日志 `W HY-Main: QNN init exited abnormally last session; switched to CPU Parakeet`；ASR 预热 1.15 s 完成：`Parakeet v3 threads=4`；`hymvp.xml` 中 `asr.engine` 自动写为 `parakeet`；`qnn_guard.xml` 复位为 `init_inflight=false`；随后播放 `english_test.wav` 正常输出并翻译 5 条字幕（首字幕 0.49 s 就绪，末条译文约 5.0 s 完成） |
| Q6 | 恢复原 QNN 模型/上下文/偏好后启动 Vox | — | 无 provisioning；`MT warm-up done: VoxNexus CPU target=zh` 与 `ASR warm-up done: Parakeet v3 · NPU threads=2` 均成功；原 `asr.engine=parakeet_qnn` 与私有播放记录保留 |
| Q7 | 0.3.2 QnnGuard 回退（状态注入 `init_inflight=true`，保存选择 `parakeet_qnn`） | 0.3.1 曾切到 CPU Parakeet（需 485 MB 模型） | 日志 `W QNN init exited abnormally last session; switched to sensevoice`；`asr.engine` 写为 `sensevoice`；SenseVoice-Small threads=4 约 1.76 s 预热完成；播放 `english_test.wav` 正常输出并翻译 5 条字幕（首字幕 0.37 s 就绪，末条译文约 1.59 s 完成）。验证后已恢复 `asr.engine=parakeet_qnn` 并确认 QNN 正常预热 |
| Q8 | 0.3.2 临时移走 Vox `files/parakeet` 后检查自动选择与设置页 | 0.3.1 会显示“内置 Parakeet 未就绪” | AUTO 仍解析为 SenseVoice 并正常预热；设置页 `Parakeet v3 · 未导入` 不可选，`Parakeet v3 · NPU 已就绪` 正常保留，出现“导入 Parakeet v3”按钮；已恢复目录 |

### QNN 保护边界说明

- **可拦截**：构造或初始化阶段抛出的 Java 异常 → `QnnFallbackSession` 同进程回退 CPU：已导入 Parakeet CPU 时优先用 Parakeet CPU，否则使用内置 SenseVoice-Small。
- **跨进程拦截**：native 初始化期间直接 `exit(255)` / 崩溃导致进程退出 → 下次启动由 `QnnGuard` 检测到 `init_inflight=true`，优先切换到 SenseVoice CPU（缺失时用 Parakeet CPU/AUTO）并提示用户，用户可在设置页手动重试 NPU。
- **预检拦截**：模型文件 ELF 头被破坏、大小不符或缺失 → `ModelStore` 启动 provisioning 自动从 APK 修复并清除旧 QNN 上下文。
- **未覆盖**：模型文件 ELF 头合法但内部权重/段内容损坏时无法通过预检识别；如果 QNN 不崩溃而只是输出异常，应用无法自动感知。外部应用（如 HyTrans）占用 HTP 仍需内存预检与用户提示配合。

## 4. 其他 0.3.0–0.3.2 体验修复

| 项目 | 实现与验证状态 |
|---|---|
| 后台返回翻译补齐 | `MainActivity.onStart` 在 `preMode && preDone && isTimelineCovered(pos)` 且存在未翻译条目时，静默调用 `startPreprocessing(pos, trimFuture=false, keepCaptionVisible=true)`，以 translation-only 模式补齐；新增 `hasUntranslatedCaptionsFrom`。代码已编译通过，未做故障注入测试 |
| HTP 低内存保护 | 选中 QNN 或 HY Hexagon 翻译时，`warmUpModels` 检查 `ActivityManager.MemoryInfo.availMem`，低于 900 MB 跳过自动 NPU 预热并提示关闭其他 NPU/占内存应用（`HTP_WARMUP_MIN_AVAIL_BYTES`）。未在真机低内存状态触发验证 |
| 首启准备阶段交互 | provisioning 期间禁用四个打开入口与导入按钮；`refreshSettingsUi` 在 `bundledModelsReady()` 前不执行 `validateAsrChoice()`，避免首启/恢复备份时丢失已保存的 QNN 选择；完成后恢复 `coordinator.setTranslationEnabled(translationOn && models.hasMt)` |
| 设置页简化（0.3.2 更新） | SenseVoice（双 flavor）与 VoxNexus/QNN（Vox）保持内置，仅显示缺失的可选导入按钮：两版均只在 Parakeet CPU 缺失时显示“导入 Parakeet v3”；Vox 仅在 QNN 缺失时显示“导入 Parakeet NPU 模型”；HY 保留“导入 Hy-MT3 模型”+“重新检测”，Vox 保留“重新检测”；文案改为“SenseVoice 已内置；Parakeet 可选导入”等 |
| ASR 选择与回退（0.3.2） | `AUTO` 固定优先 SenseVoice，仅当 SenseVoice 缺失时才回退 Parakeet CPU，再回退 QNN；不会同时运行两个 ASR。QNN 的 CPU fallback 从“仅 Parakeet CPU”改为 `Parakeet CPU（若已导入）?: SenseVoice CPU` |
| ASR 选择与回退（0.3.3） | Vox 两版均重新内置 Parakeet CPU；QNN 初始化异常跨进程回退与 `QnnFallbackSession` 统一为优先 Parakeet CPU（保持欧洲语言覆盖），其次 SenseVoice；`AUTO` 仍优先 SenseVoice；HY 未导入 Parakeet 时仍回退 SenseVoice |
| 回退日志 | `AsrModels.QnnFallbackSession` 增加 CPU fallback 日志；QNN 状态文案补充“失败自动回退 SenseVoice CPU；请勿同时运行其他 NPU 应用” |

## 5. 双 App HTP 冲突防护基线（0.2.8 实测，0.3.1/0.3.2 升级启动复验正常）

| 编号 | 场景 / 操作 | 0.2.7 未防护结果 | 0.2.8 / 0.3.1 防护结果 |
|---|---|---|---|
| C1 | HY 已播放译制视频并退到后台 → 冷启动 Vox（QNN） | **触发 LMK**：Vox 启动约 1.2 s，`lowmemorykiller` 杀掉 `com.hymvp.player`（释放 312,092 kB RSS + 156,820 kB swap）；随后 `libllama_server.so` 被 PhantomProcess 清理 | HY 退后台主动停止翻译服务并清空 ASR 会话；Vox QNN 加载前广播要求 HY 释放 HTP；HY 保持存活，Vox 正常加载，无 LMK |
| C2 | Vox QNN 常驻前台 → 启动 HY 首页（Hexagon 预热） | 两个 HTP 模型可同时驻留，可用内存跌至 **780 MB**；Vox QNN 预生成 0.70 s、译文 1.07 s，未崩溃但随时可能被 LMK 回收 | Vox 退后台释放 QNN 会话、停止 VoxNexus 翻译子进程；HY 启动前广播要求 Vox 释放 HTP；HY 预热完成时可用内存 **1.64 GB**，无 Vox 翻译子进程残留 |
| C3 | HY Hexagon 常驻 → 切回 Vox（QNN） | 未防护状态可用内存约 780 MB | Vox 广播 `STOP_ENGINE` → HY 释放 translation server + SenseVoice → Vox QNN 预热成功；两 App 存活，可用内存 **2.52 GB** |
| C4 | 0.2.8 防护后播放回归：Vox QNN 本机文件 | — | 首字幕 0.33 s，预生成 0.66 s，最后译文 0.77 s，6 条字幕正常 |
| C5 | 0.2.8 防护后播放回归：HY Hexagon 本地视频 | — | 预生成启动正常，首字幕门控释放，中文→英语 5 条字幕翻译正常 |
| C6 | 直播 URL 播放 → 按 HOME 退后台 → 返回继续播放 | — | 退后台释放翻译子进程与 QNN 会话；返回后自动重启翻译服务并重新 acquire QNN，继续输出并翻译字幕，无异常 |
| F1 | URL 不可达 | 播放器进入“无法播放 / 重试 / 返回首页”错误界面，无崩溃 | 同左，错误可恢复 |
| F2 | 选定 QNN 但 QNN 模型被移除 | 回退“自动选择”并提示未导入 | 0.3.1：启动 provisioning 自动从 APK 修复（见 Q3）；若设备不支持则禁用 QNN 选项 |
| F3 | 非 HTP v75 设备或 HY 版 / Vox 天玑版尝试 QNN | QNN 单选隐藏；`QnnSupport.isSupported()` 还校验 `MT_ENGINE == voxnexus`、`QNN_BUNDLED`、SoC 与 QNN 运行库 | 0.3.3：天玑版 flavor 不打包 QNN 四件套与 `libQnn*.so`，`QNN_BUNDLED=false` 直接禁用 QNN；升级/跨装后启动会清理遗留 `files/parakeet_qnn` 并重置 `asr.engine` |
| F4 | Vox 选 QNN 但 Parakeet CPU 缺失或 QNN 初始化异常 | 旧版设置页仅提示未导入；QNN 失败无兜底 | 0.3.3：Vox 两版均内置 Parakeet CPU，QNN 的 Java/跨进程回退均优先 Parakeet CPU，其次 SenseVoice（HY 无 Parakeet 时仍回退 SenseVoice） |
| F5 | 外部 Hexagon 应用（如 HyTrans 1.9.7）占用 | 不受 HYMVP 广播控制 | **防护边界**：HY↔Vox 自动互斥；外部应用只能通过内存预检（900 MB 阈值）和设置页“请勿同时运行其他 NPU 应用”提示规避 |

双 App 切换顺序日志（0.3.1 复验）：HY 启动 → `HTP guard: peer requested release (com.hymvp.vox.action.RELEASE_QNN)` → Vox `ASR session released for peer` → HY `ASR warm-up done: SenseVoice-Small threads=4` → HY `MT warm-up done: Hexagon NPU target=en`，全程无 LMK。

## 6. 尚未覆盖 / 下一轮建议

- 天玑设备：0.2.x–0.3.3 未在联发科硬件实测；0.3.4 已在 测试机（MT6991，Android 17）真机完成升级安装、Vox 统一包导入并跳过 QNN、HY 整包导入与 CPU 预热验证（见 1.1）。尚未覆盖天玑真机长时间播放性能矩阵、低内存状态及非 HTP v75 骁龙真机。
- 0.3.4 天玑/骁龙首次导入均由同一模型包完成；骁龙首次 QNN 上下文生成沿用 0.3.3 的约 12.3 s 基线，天玑版不再需要 QNN 上下文。
- QnnGuard 路径通过状态注入验证，未在 0.3.3 上再次制造 native `exit(255)`（同一故障已被 ELF 头预检拦截）。
- QnnFallbackSession 的“QNN 初始化抛 Java 异常后同进程回退 CPU”路径已通过代码走查/编译验证，未单独构造 Java 异常注入。
- 低内存 HTP warmup 规避（900 MB）未在真机低内存状态触发验证；外部 Hexagon 应用无法通过广播约束。
- 后台返回 translation-only 补齐路径未做故障注入测试。

## 7. 本轮原始日志

- `.cache/vox_032_qnn_guard_sensevoice.log`：0.3.2 QnnGuard 状态注入后切换到 SenseVoice 的启动日志
- `.cache/vox_031_qnn_crash_fallback.log`：Q3/Q4 尝试 program header 注入时的日志（未崩溃，非最终注入）
- `.cache/vox_031_qnn_guard_switch.log`：0.3.1 Q5 QnnGuard 状态注入后切 CPU Parakeet 的启动日志
- `.cache/vox_031_cpu_playback.log`：0.3.1 Q5 回退 CPU Parakeet 后播放与翻译字幕日志
- `.cache/vox_030_upgrade_launch.log`：0.3.0 Vox 升级启动跳过 provisioning、MT/ASR 预热成功
- `.cache/vox_030_provision.log`、`.cache/vox_030_provision_after.log`：0.3.0 Vox 模拟首启 1.09 GB 复制 1.4 s 与预热成功
- `.cache/vox_030_qnn_fallback.log`：Q1 损坏 ELF 头但保留上下文时 QNN 正常识别
- `.cache/vox_030_qnn_fallback2.log`：Q2 移走上下文后 QNN native 退出（EXIT_SELF 255）的旧逻辑对照
- `.cache/hy_030_upgrade_launch.log`、`.cache/build92.log`、`.cache/build93.log`：HY 升级与 0.3.1/0.3.2 构建日志
- `.cache/build103.log`、`.cache/build104.log`：0.3.3 三版（HY / Vox 骁龙版 / Vox 天玑版）构建与签名日志
- `.cache/b036_build.log`：0.3.6 三版构建与签名日志
- 0.2.8 基线日志：`.cache/matrix_*.log`（正常路径、冲突防护、播放回归）