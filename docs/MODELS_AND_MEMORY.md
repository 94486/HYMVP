# HYMVP 模型、量化与内存占用清单

- 适用版本：0.6.4（模型文件与模型包内容自 0.5.1 起未变化）
- 统计日期：2026-12-18；APK 体积于 2026-12-25 更新至 0.6.4
- 说明：文件大小来自仓库 `resources/models/` 实测；内存为估算区间，标注“实测”的数值来自 `docs/RUNTIME_TEST_MATRIX.md` 中 TB710FU（8 GB，SM8650）真机数据。翻译服务运行在独立子进程，不计入 App 的 PSS；QNN 的 HTP/DMA 内存也不一定完整反映在 App PSS 中。

## 1. 三个 flavor 的模型组合

| App / 版本 | 语音识别 ASR | 翻译 MT | 说话人换人检测 | 解包后模型体积 | 模型包 zip |
|---|---|---|---|---:|---:|
| HY 字幕播放器（`com.hymvp.player`） | SenseVoice-Small（默认）；Parakeet v3 CPU 可选 | Hy-MT3-1.8B Q4_K_M（Hexagon NPU 或 CPU 回退） | CAM++ 声纹 | 2,101.7 MB（约 2.00 GiB） | 2,102.0 MB（2,004.6 MiB） |
| VoxTrans 骁龙版（`com.hymvp.vox`，voxnexus） | SenseVoice-Small / Parakeet v3 CPU / Parakeet v3 QNN（仅 HTP v75） | VoxNexus-MT-0.6B Q4_0（CPU） | CAM++ 声纹 | 1,740.4 MB（约 1.66 GiB）；首次 QNN 运行再生成约 640 MB context | 同左 1,740.7 MB（1,660.0 MiB） |
| VoxTrans 天玑版（`com.hymvp.vox`，voxdim） | SenseVoice-Small / Parakeet v3 CPU | VoxNexus-MT-0.6B Q4_0（CPU） | CAM++ 声纹 | 1,116.1 MB（约 1.06 GiB，导入时跳过 QNN 四件套） | 同上 1,740.7 MB（共用同一模型包，QNN 文件按设备跳过） |

> 运行时不会把所有模型同时加载：ASR 只加载当前选中的一种；翻译仅在开启翻译时加载；说话人模型仅在离线预生成字幕时按需加载，且全进程共享一个实例。

## 2. 模型明细、量化与体积

| 角色 | 模型 / 文件 | 量化或格式 | 文件大小 | 备注 |
|---|---|---|---:|---|
| ASR（默认） | SenseVoice-Small `models/SenseVoice/model.int8.onnx` + `tokens.txt` | ONNX int8 | 239,233,841 B（228.2 MiB）+ 315,894 B | 中/英/日/韩/粤；ONNX Runtime CPU，RTF 约 0.02–0.03 |
| ASR（欧洲语种） | Parakeet TDT 0.6B v3 `models/parakeet/parakeet-tdt-0.6b-v3-Q4_K_M.gguf` | GGUF Q4_K_M | 485,425,504 B（462.9 MiB） | transcribe.cpp JNI CPU；25 种欧洲语言，不支持中日韩 |
| ASR（骁龙 NPU） | Parakeet v3 QNN `models/parakeet_qnn/libencoder.so` / `libdecoder.so` / `libjoiner.so` / `tokens.txt` | QNN HTP v75 预编译（`.so` 合计约 595.7 MiB；按体积约 8-bit 权重，具体转换精度以官方 QNN 配置为准） | 593,423,888 + 24,063,784 + 6,727,192 + 93,939 = 624,308,803 B（595.4 MiB） | 仅 VoxTrans 骁龙版打包、仅 SM8650/SM8635/SM7675 HTP v75 生效；首次运行生成 context（见下） |
| QNN context 缓存 | `encoder.bin` / `decoder.bin` / `joiner.bin` | 设备首次运行生成的 HTP 上下文 | 实测 609,787,904 + 23,715,840 + 6,537,216 = 640,040,960 B（约 610.4 MiB） | 首次生成约 12–28 s；之后热加载约 1.7–2.4 s；可用空间校验预留约 700 MB |
| MT（HY） | Hy-MT3-1.8B `models/Hy-MT3-1.8B-Q4_K_M.gguf` | GGUF Q4_K_M | 1,348,432,160 B（1,286.0 MiB） | llama-server 子进程；骁龙走 Hexagon NPU（`-ngl 99 --device HTP0`），失败/非支持的 flavor 回退 CPU；解码约 35 tok/s |
| MT（VoxTrans） | VoxNexus-MT-0.6B `models/VoxNexus-MT-0.6B-Q4_0.gguf` | GGUF Q4_0 | 362,850,848 B（346.0 MiB） | llama-server 子进程，CPU；短句翻译约 0.11–0.32 s |
| 说话人检测 | 3D-Speaker CAM++ `models/speaker/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx` | ONNX FP32（未量化） | 28,281,139 B（27.0 MiB） | 0.5.0 起新增；进程级懒加载共享，仅离线字幕预生成用于内部换人断句；不显示说话人标签 |

## 3. 整体工程内存口径

程序运行时不是一个模型的内存相加，而是以下五部分同时存在：

| 成本项 | 常驻量级 | 工程说明 |
|---|---:|---|
| App 进程基线 | 0.20–0.35 GB | UI、JNI 库、ExoPlayer/系统解码器、Surface、缩略图与文字缓存；Jellyfin 海报内存 LRU 8–40 MB、磁盘 LRU 96 MB（磁盘不计内存）。4K/高码率或海报浏览高峰再 +0.10–0.20 GB |
| ASR（随选择变化） | 0.25–0.90 GB | 进程内常驻，已包含 App 基线以外的权重与推理缓冲；SenseVoice 约 0.3–0.4 GB 增量，Parakeet CPU 约 0.7–0.9 GB 增量，QNN 的 App PSS 很小但 HTP/context 另算 |
| 离线字幕/声纹/预生成 | 0.05–0.15 GB | 声纹 CAM++ 懒加载共享约 0.04–0.10 GB；PCM 队列、45/90 s 预读缓冲、缓存句与字幕卡、拖动后的旧会话残留共同约 0.05–0.10 GB |
| 翻译子进程 | Vox 0.45–0.60 GB；HY 1.5–2.0 GB | `llama-server` 独立进程，不计入 App PSS；模型权重 + KV cache/计算缓冲 + 进程开销，是整机预算的大头 |
| 加速器/驱动预留 | QNN 约 0.55–0.65 GB | HTP context/DMA 由 QNN 分配，可能不完全体现在 App PSS；HY Hexagon 翻译的 HTP 占用已含在翻译子进程中核算 |
| 系统与短时峰值余量 | +0.3–0.5 GB | 给 LMK 判断、ExoPlayer 缓冲、GC/临时张量、视频解码、系统服务波动留出的安全余量 |

实测锚点（TB710FU，8 GB，`MemTotal` 7.76 GB）：Vox + SenseVoice 的 App PSS 约 560 MB；Vox + Parakeet CPU 的 App PSS 约 1.12 GB；Vox + QNN 的 App PSS 约 220 MB；HY + SenseVoice + Hexagon 翻译的 App PSS 约 0.5 GB（不含翻译子进程）。这些 PSS 已覆盖 App 基线 + 播放器 + ASR，但都不含独立翻译子进程和完整的 HTP 驱动占用，因此下面的整机场景预算在其基础上补齐。

## 4. 整机场景内存预算与最低内存要求

| 整体使用场景 | 稳态整机占用 | 峰值占用（拖动/预生成/4K） | 建议最低可用内存 | 设备总内存建议 |
|---|---:|---:|---:|---:|
| 任意 App：仅 SenseVoice，不翻译 | 0.55–0.75 GB | 0.75–0.95 GB | 1.0–1.2 GB | 4 GB 可用 |
| Vox 天玑默认：SenseVoice + VoxNexus + 声纹 | 1.1–1.3 GB | 1.25–1.5 GB | 1.5–1.8 GB | 4 GB 偏紧，6 GB 推荐 |
| Vox 天玑外语：Parakeet CPU + VoxNexus + 声纹 | 1.6–1.9 GB | 1.8–2.1 GB | 2.1–2.4 GB | 6 GB 最低，8 GB 推荐 |
| Vox 骁龙：Parakeet QNN + VoxNexus + 声纹 | 1.3–1.5 GB | 1.55–1.8 GB | 1.8–2.1 GB | 6 GB 最低，8 GB 推荐 |
| HY 默认：SenseVoice + Hy-MT3 + 声纹 | 2.1–2.6 GB | 2.4–3.0 GB | 2.7–3.2 GB | 6 GB 紧张，8 GB 推荐 |
| HY 外语：Parakeet CPU + Hy-MT3 + 声纹 | 2.6–3.2 GB | 2.9–3.6 GB | 3.2–3.8 GB | 8 GB 且后台干净，12 GB 舒适 |
| 仅播放本地视频/音频，字幕关闭 | 0.25–0.45 GB | 0.45–0.60 GB | 0.7–0.9 GB | 4 GB 可用 |

> 这里的“稳态/峰值”是**整机口径**：已包含 App 基线、播放器、字幕管线、声纹、翻译子进程和加速器上下文；表格不再把模型单独相加。峰值与稳态的差值主要来自 4K/高码率解码、拖动后新旧预处理会话交叠、音轨缓存和 ExoPlayer 缓冲；如果同时在后台挂社交/浏览器类应用，需再预留 0.3–0.6 GB。

### 设备总内存结论（按整机预算）

| 设备内存 | 可覆盖场景 | 不建议/风险 |
|---|---|---|
| 4 GB | 仅 SenseVoice 不翻译；Vox 天玑默认组合在系统干净时可试 | 不建议 4K 高码率 + VoxNexus + 声纹；Parakeet CPU、QNN、HY + Hy-MT3 均容易触发 LMK |
| 6 GB | Vox 两版全部常见场景；HY + Hy-MT3 保持后台干净时可用，但不保证峰值 | HY + Parakeet CPU + Hy-MT3 不要使用；QNN 仍需避免其他 HTP 应用同时驻留 |
| 8 GB | HY 默认、Vox 两版、Parakeet CPU/QNN + 翻译均可覆盖；HY 外语组合需后台干净 | 极端情况：4K 高码率播放 + 多任务 + HY 外语组合仍可能回收后台；HTP 互斥仍需遵守 |
| 12 GB 及以上 | 所有场景和峰值均有充足余量 | 只需处理 HTP 互斥与存储空间，不受整机内存约束 |

> 注意：当前“HTP 低内存保护”仅在可用内存低于 900 MB 时跳过自动 NPU 预热，这不是整机最低内存线，只是 NPU 预热保护阈值。按上表，整机进入安全区建议至少保留：Vox 默认 1.5 GB、Vox Parakeet CPU 2.1 GB、Vox QNN 1.8 GB、HY + Hy-MT3 2.7 GB 的可用内存；低于对应线时优先关闭其他后台应用，或改用更轻的 ASR/关闭翻译。

## 5. 磁盘占用速查

| 项目 | 占用 |
|---|---:|
| HY 模型解包后 | 约 2.10 GB |
| Vox 模型解包后（骁龙版） | 约 1.74 GB |
| Vox 模型解包后（天玑版，实际落盘） | 约 1.12 GB |
| Vox 骁龙首次生成 QNN context 后追加 | 约 0.64 GB（累计约 2.38 GB） |
| 模型包 zip（导入后可删除） | HY 2.10 GB / Vox 1.74 GB |
| 0.6.4 APK（安装后保留的安装包） | HY 110,571,105 B（约 110.6 MB）/ Vox 骁龙 157,461,586 B（约 157.5 MB）/ Vox 天玑 67,660,498 B（约 67.7 MB） |

## 6. 关键依据

- 模型文件与大小：`resources/models/` 实际文件；`app/src/main/java/com/hymvp/player/data/ModelStore.kt`。
- 模型包与版本：`dist/HYSubtitlePlayer-0.5.1-modelpack.zip`、`dist/VoxTransPlayer-0.5.1-modelpack.zip`（0.5.2–0.6.2 直接沿用）。
- 真机内存/预热/QNN 数据：`docs/RUNTIME_TEST_MATRIX.md`（0.2.7–0.5.1 实测记录）。
- 量化与引擎选型背景：模型文件名、体积与公开引擎说明（SenseVoice int8、Parakeet Q4_K_M/QNN、VoxNexus 等）。