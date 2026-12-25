# HYMVP 开发文档

本文只保留改代码前必须知道的结构、约束和验证流程。版本：0.6.3。

**目录**

| 节 | 内容 |
|---|---|
| [1](#1-目录与职责) | 目录结构与模块职责 |
| [2](#2-两条字幕链路) | 离线预生成与实时字幕链路 |
| [3](#3-必须保持的不变量) | 拖动并发、断句声纹、语言过滤、缓存 SRT、翻译门控、HTP 内存、模型包 |
| [4](#4-构建版本与发布) | 构建、版本与发布检查 |
| [5](#5-调试与验证) | 日志、单测、真机验证与当前遗留 |
| [6](#6-常见坑) | 容易踩的坑 |
| [7](#7-开源合规与内容展示) | 开源合规矩阵、关于页展示边界与待补事项 |
| [8](#8-界面文案与版面规范) | 界面文字、字号层级与版面约定 |

## 1. 目录与职责

```
app/src/main/java/com/hymvp/player/
  MainActivity.kt            应用入口/首页/播放页/设置/关于；持有预生成会话、时间线缓存、SRT 导出
  JellyfinBrowserActivity.kt Jellyfin 影视墙与剧集/文件夹浏览
  SmbBrowserActivity.kt      SMB 局域网浏览
  asr/                       模型解析、ASR 会话缓存、QNN 支持探测、HTP 互斥、线程预算、实时 ASR
  caption/                   离线预生成、时间线缓存、断句拆卡、声纹换人、实时字幕协调
  player/                    AudioPcmDecoder（音轨转 16 kHz 单声道）、PcmTap（播放器音频旁路）
  net/                       SMB/Jellyfin 客户端、发现、凭据、海报加载、Range 缓存
  translate/                 llama-server 子进程（HY/VoxNexus）、翻译引擎抽象
  data/                      ModelStore（模型/模型包）、CredentialCipher
app/src/{hymt,voxnexus,voxdim}/  flavor 差异：jniLibs、字符串/颜色资源
resources/models/            模型源文件（不进 APK，由 build-model-packs.ps1 打包）
scripts/                     构建签名与模型包脚本
docs/                        模型内存清单、运行测试矩阵
```

`MainActivity` 目前是主要编排者，改动播放/字幕逻辑前先看它如何创建和停止 `OfflineCaptionPreprocessor`。不要把新逻辑散落到 Activity 之外又在多个线程直接改 UI 状态。

## 2. 两条字幕链路

### 2.1 离线预生成（本地文件、URL 直链、Jellyfin Direct Play）

1. `MainActivity.startPreprocessing()` 按播放位置和缓存覆盖区间决定 `asrStart`：
   - 未覆盖且 `fromMs > 0`：向前回看 5.8 s（`SEEK_CONTEXT_LOOKBACK_MS`）以识别跨拖动点的整句，但已处理区间只从目标位置起记。
   - 部分覆盖：从覆盖前沿续跑；已到 `EOF`：只补翻译。
2. `AudioPcmDecoder` 将音轨解为 16 kHz 单声道 PCM；`OfflineCaptionPreprocessor` 产出语音块并调用 ASR。若回看窗口起点位于文件中间，丢弃紧贴窗口起点且在拖动点前结束的截断尾句，避免生成“档案。”这类残句。
3. ASR 文本先做句子聚合（`SENTENCE_JOIN_GAP_MS=700`、最长 12 s / 72 units），句内用 `ClauseSplitter` 拆成显示卡。
4. 句子写入 `CaptionTimelineCache`（句层 + 卡片层 + 译文），通过 `onCaptionReady/Updated/Removed` 回调刷新 `timedCaptions` 和 `preLog`。
5. 开启翻译时，MT 任务进入按 `startMs` 排序的优先队列，由 `llama-server` 后台补齐；当前目标语言的译文按句共享给所有卡片。
6. 拖动、切换目标语言与切换模式统一走 `schedulePreRestart()`：先停旧会话并递增 `preGeneration`，保留缓存，再按新参数重启。旧会话回调必须靠 generation 丢弃。

**权威数据是 `CaptionTimelineCache`，不是 `preLog`。** `preLog` 只服务字幕记录弹窗；导出 SRT 使用 `offlineExportEntries()` 从缓存快照生成。

### 2.2 实时链路（转码/HLS/DASH/直播等不满足离线条件）

播放器通过 `PcmTap` 旁路 PCM → `StreamingAsrEngine` 实时识别 → `CaptionCoordinator` 维护字幕与译文。直播/实时模式不会点亮“完整 SRT”图标；`btnLog` 导出走 `coordinator.entries`。

## 3. 必须保持的不变量

### 拖动与并发安全

- 每个预生成会话有 `preGeneration`；任何异步回调先校验 generation，避免旧会话写回新时间线。
- `OfflineCaptionPreprocessor` 使用进程级 `asrSessionGate`（最多等 1200 ms）确保旧 ASR/CAM++ 会话退出后再启动新会话；超时记录 `producer gate bypass` 继续，不能无限等待。
- 所有 native 声纹调用在 `SpeakerChangeDetector.ioLock` 下串行；`embedding/detect` 每步检查取消标记。
- 旧会话取消后必须在帧、队列、embedding 边界快速退出；禁止新增不可取消的长阻塞调用。

### 断句与声纹

- 仅 producer 线程可修改声纹预算等级：`FULL → LIGHT → OFF`。软预算超时只在 `bufferAhead < 6s` 时累计，连续 2 次降级；`hard-cost`（耗时 ≥ 2×软预算）或落后播放立即降级。`LIGHT` 恢复需连续 8 次耗时 ≤ 0.8×软预算且缓冲 ≥ 6s。缓冲充足时不因软预算超时丢掉 FULL 断句质量。
- 每次启动或拖动后的首句仅在 `bufferAhead >= 6s` 时执行换人检测（`SpeakerBudgetPolicy.shouldDetectFirst`）；首句检测成本若 `< bufferAhead` 不扣预算，超窗仍按声纹预算策略降级。首句切点经 `filterFirstDetectCuts` 过滤：任一侧子块不足 1.2 s 的切点丢弃，避免孤立语气词被拆出误识别。
- 换人切点分三步确定：
  1. CAM++ 窗口网格给出 `rawCut`；
  2. `SpeakerChangeDetector` 在 ±400 ms 偏移验证；
  3. `SpeakerCutSnap` 在 `rawCut ±600 ms` 内找连续安静低谷（20 ms 帧 / 10 ms 步进），按「宽度 × 深度 / 距离」取前 2 个候选，再用左右各 800 ms 局部 CAM++ 相似度选出真实换人点（相似度接近时取更近 `rawCut`）。
  不要退回单帧最低能量；600 ms 半径用于覆盖拖动后 CAM++ 网格相位导致 `rawCut` 提前约 0.4–0.5 s 的情况。
- 5.8 s ASR 硬上限与 3 点偏移验证是宿主仿真后的定稿；不要随意恢复 6.2 s 或 5 点偏移。首句换人检测只在缓冲充足时运行，且最多吸收一次“命中预读窗口”的首句成本，不能把短首句固定开销转嫁给后续完整句。
- 声纹切出的非最后块必须带 `noJoinAfter=true`，禁止句级拼接跨人；检出 cuts 后逐块识别，前一块取消立即停。
- `speaker-split` 的 `cuts` 是 `audio` 数组内的相对采样下标；计算字幕时间必须加 `segmentArrayStartSample` 转成绝对媒体时间，否则长视频/拖动后会全部被 `minEmitMs` 丢弃。切点离首尾不足 450 ms 时忽略该切点，不能跳过该块音频。
- 会话开始首句检查 `FULL/LIGHT/OFF` 与最小句长（2.6 s / 3.6 s），别在每句强行跑完整检测。
- UI 不显示说话人标签；声纹结果不进 SRT/日志正文。

### 语言与噪声过滤

- SenseVoice 保持 `language="auto"` 以支持混合语言，不要在识别配置里锁死单一语种。
- SenseVoice `nospeech` 与非语音 event（BGM / Applause / Laughter / Crying / Sneeze / Breath / Cough）在 native session 直接返回空文本，不进入字幕层。
- 两条链路的识别结果都经 `SubtitleLanguageGate`（离线 `emitPiece`、实时 `emitStableClauses/emitFinalTail`）：
  - 主语言由文本脚本 + 模型标签推断，两者冲突时以脚本为准。
  - 主语言确立后，跨脚本且 < 4 reading units 的短结果丢弃（误识别的“네 / はい / the”）；较长外语结果保留，但需连续第二句（或 ≥ 20 units 的长段）才切换主语言，避免单段噪声翻转会话语言。
  - 同脚本短变体沿用会话标签，避免翻译源语言抖动；首个弱种子语言（< 3 units）遇到 ≥ 2 units 的实质异语种结果时允许 `reseed`，避免噪声首句锁死主语言。
- `SubtitleLanguageGate` 同时过滤异常语速与循环幻觉：
  - 时长 ≥ 200 ms 且超过 `max(3, 12 units/s)` 丢弃；时长 ≥ 2 s 且低于 `0.5 units/s` 丢弃（覆盖 5.8 s 噪声只出 “The.” 的情况）。
  - 8 s 内同一短句重复 3 次判为循环幻觉。
  - 调整阈值前先跑 `SubtitleLanguageGateTest`，并确认混合语言场景不被误杀。

### 缓存与 SRT 完整度

- 缓存用 `markProcessed(from,to)` 记录已处理音频区间，`EOF_SENTINEL` 表示到片尾；区间 gap ≤220 ms 自动合并。
- `recordSentence` 对重叠 >120 ms 的旧卡删除，并复用“文本相同且起始差 ≤350 ms”的旧译文，避免重复字幕和重复翻译。
- 最近播放中的本地 `content://`/`file://` 文件报 `FileNotFoundException` 或 `ERROR_CODE_IO_FILE_NOT_FOUND` 时，关闭播放并只移除该 URI 的最近记录，弹“文件已不存在”提示；不得清理其他最近记录，远程 SMB/URL 不走该分支。
- SRT 就绪条件（`MainActivity.computeFullSrtReady`）：
  1. 仅 `preMode && playerVisible`；
  2. `coversWholeTimeline()`（区间覆盖 `[0, EOF]`）且 `sentenceCount() > 0`；
  3. 若 `translationOn && hasMt`，`allTranslated(当前目标语言)` 为真。
- 拖动后只要区间重新合并覆盖 `[0, EOF]` 也算完整；有缺口不点亮。纯静音不点亮。
- 导出必须排序（`startMs`）、过滤空句、对 400 ms 内同文同译去重；`srtTime` 与最短 1200 ms 时长不要回退。

### 翻译与开播门控

- Hy-MT3 必须用官方短模板（中文提示 + 中文目标全称）：无上文用 `将以下文本翻译为{target}，注意只需要输出翻译后的结果，不要额外解释：`；有上文用 `{context}\n参考上面的信息，把下面的文本翻译成{target}，注意不需要翻译上文，也不要额外解释：`。不要再加“影视字幕/引号内一句”等长包装，否则译成英语时模型会把指令本身翻出来。
- `LlamaServer` 对输出做整句引号清理，并检测提示词残留：命中后改用无上文模板重试一次，仍异常则抛错让 worker 重试，绝不把污染译文写入缓存。`caption.previousSentenceText` 只在上一句结束距当前句开头 ≤8 s 时返回，避免拖动回看后把很远的旧句当上下文。
- 只要当前模式需要翻译且 MT 模型存在，`START / SEEK / TOGGLE / SETTINGS` 预门控都等待锚点附近第一条字幕的译文（或 12 s 超时）；译文到达后还要满足缓冲 lead 才开播，首条字幕不会以无译文状态闪出。
- 离线预生成中 `源语言=zh` 且目标为简体中文时直接把 ASR 原文写入译文并跳过后台翻译；仅限 zh→zh，其他语种仍走模型。排队中的翻译任务若 sentence id 已被重识别替换（`cache.hasSentence=false`）必须跳过，避免重复调用。

### HTP / QNN / 内存

- QNN 只在 `voxnexus` 且 SoC 为 SM8650/SM8635/SM7675（HTP v75）时启用；`voxdim` 永远不启用，导入统一包时跳过 QNN 文件。
- QNN 初始化可能 native `exit(255)`：保留 `QnnGuard` 的 `init_inflight` 标记、下次启动切 CPU 兜底；保留 `QnnFallbackSession` 同进程 fallback。
- HY Hexagon 翻译与 Vox QNN 共占 HTP：保留 `HtpArbiter` 互斥广播，避免两个 App 同时持有 HTP 触发 LMK。
- 预热前可用内存低于 900 MB 跳过自动 NPU 预热并提示；整机内存预算与最低要求见 `docs/MODELS_AND_MEMORY.md`。
- 线程与队列容量统一走 `ThreadBudget`，不要在调用点硬编码线程数；分配由 `ThreadPlanPolicy` 按 `Runtime.availableProcessors()` 动态计算，不按 SoC 品牌写死。
  - 峰值并发按 `ASR + MT` 计；CAM++ 与 ASR 在 producer 线程串行，不额外扣核。
  - 只保留 2 个 UI/播放器核心（4–5 核留 1 个）；CPU 翻译最多 2 线程。
  - 具体分配：6 核 SenseVoice + CPU MT 为 ASR 2 + MT 2；6 核 HY（HTP 翻译只需 1 个 CPU 线程）为 ASR 3 + MT 1；8 核 CPU MT 为 ASR 4 + MT 2。
- 预生成队列有界（容量由 `ThreadBudget.preprocQueueCapacity` 决定），45/90 s lookahead；新增缓存或队列必须有界并响应取消，避免再次出现“字幕处理不过来、拖动后不再生成”。

### 模型与模型包

- 模型源文件命名与 `ModelStore` 常量严格一致：`SenseVoice/model.int8.onnx`、`parakeet/parakeet-tdt-0.6b-v3-Q4_K_M.gguf`、`Hy-MT3-1.8B-Q4_K_M.gguf`、`VoxNexus-MT-0.6B-Q4_0.gguf`、`speaker/…onnx`、`parakeet_qnn/lib*.so`。
- 模型包格式：首项 `model-pack.json`（format=1、packId、version、files[path,size,sha256,requires?]），ZIP_STORED；导入先完整校验大小/SHA-256/ELF 或 GGUF 头/设备约束/可用空间，再原子替换。
- 不匹配设备的条目按 `requires` 跳过，不算导入失败；QNN 首次运行另生成约 640 MB context，空间校验预留约 700 MB。
- QNN `.bin` 上下文不随模型包分发；模型包导入成功后清空旧 context。

## 4. 构建、版本与发布

- 版本号是 `app/build.gradle` 中三个 flavor 的 `versionCode` / `versionName`，没有单一常量，必须三处同步。
- 模型包版本只在模型文件变化时更新 `scripts/build-model-packs.ps1` 的 `version`；脚本为 Windows PowerShell 5.1 保存，需保持 UTF-8 BOM。
- `build-and-sign.ps1` 负责三 flavor 构建、16 KB `zipalign`、debug keystore 签名与对齐校验；APK 输出到 `dist/`。
- 发布前检查：
  1. 三 flavor `aapt dump badging` 的 `versionCode/versionName` 一致；
  2. 记录三 APK（及需要时模型包）的大小与 SHA-256；
  3. 更新 `docs/RUNTIME_TEST_MATRIX.md`（版本行 + 新小节，未做真机验证必须写明）；
  4. 设备在线时 `adb devices` 确认后推 `/sdcard/Download` 交付；离线时明确说明真机未验证。

## 5. 调试与验证

- 关键日志 TAG：`HY-Main`（主流程/门控/QNN/HTP）、`HY-Preproc`（预生成预算/队列/EOF）、`HY-Speaker`（声纹检测耗时/降级/加载）。
- 常用过滤：`adb logcat -s HY-Main HY-Preproc HY-Speaker`。
- 纯逻辑单元测试在 `app/src/test`（`ThreadPlanPolicyTest`、`SpeakerBudgetPolicyTest` 9 项、`SpeakerCutSnapTest` 6 项、`SubtitleLanguageGateTest` 18 项，以及 `CaptionTimelineCacheTest`、`ClauseSplitterTest`、`CaptionSrtTest`、`HyMtPromptTest`、`AdaptiveRangeCacheTest`），改动线程计划、声纹预算、切点吸附、语言/噪声过滤、断句/时间线缓存/译文复用/SRT 导出或 Hy-MT 提示词后先跑 `gradlew testHymtDebugUnitTest testVoxnexusDebugUnitTest testVoxdimDebugUnitTest`，再跑 `assemble` 和真机验证。
- 声纹算法回归脚本在 `.cache/test_spk*.py`（用本机 Python 3 运行，样本用项目内或公开音频）；改阈值、窗长、偏移前先跑 40 组拼接/单说话人基线。
- 真机测试只用项目自带媒体（如 `resources/test/hymvp_zh_long.mp4`、`speech_zh.wav`）和合成测试片，不访问用户 Jellyfin/SMB/偏好/私人媒体；测完清理推送文件、MediaStore 与最近记录。
- 不向仓库提交程序界面截图/录屏；截图中可能包含 Jellyfin/SMB 地址与账号、私人媒体名、海报、设备序列号/通知栏信息。必须展示时只用项目测试数据并打码敏感区域，截图目录已由 `.gitignore` 排除。
- 当前遗留（详见 `docs/RUNTIME_TEST_MATRIX.md` 1.18–1.20）：
  - **0.6.2–0.6.3 已完成**：全量开源合规审查（模型 / native 引擎与运行库 / 47 个 JVM 依赖 / 仓库素材）、关于页三类「开源鸣谢」、统一“本地大模型驱动”措辞（0.6.2）；文档、代码注释、App 文案与版面优化，布局硬编码文案全部收进 `strings.xml`，关于页许可要求与鸣谢分组排版（0.6.3）；三 flavor 构建/签名与 80/80 单测通过。
  - **0.6.0 真机回归已完成**：TB710FU 上完成 HY 离线与实时字幕、合成噪声样本丢弃（`reason=sparse`）、中英混合语言切换（`foreign -> switch`）与 Vox SenseVoice 离线回归；测试后已恢复 Vox 原 QNN 选择并清理测试媒体与最近记录。
  - **待补测**：TB710FU 当前锁屏，0.6.1–0.6.3 关于页真机界面未验证；天玑设备本轮未连接；150 s 长片与低内存压力矩阵仍未覆盖。

## 6. 常见坑

- 不要用 `preLog` 判断完整性或导出：它会被清空/重建，且不含区间覆盖信息。
- 不要在 `onProgress` 这类高频回调中遍历整个时间线或发 `notifyDataSetChanged` 之外的昂贵刷新；SRT 图标只在状态可能变化时刷新。
- 访问 `timelineCache` 内部状态必须走它的锁内 API；`preLock` 只保护 `timedCaptions`。
- 修改翻译开关/目标语言后要同时更新 `coordinator`、`startPreprocessing` 和 SRT 就绪状态；仅改 UI 会留下旧译文或错误图标。
- 改 `CaptionTimelineCache` 的区间合并/EOF 语义前，先检查 `startPreprocessing`、`schedulePreRestart`、`coversToEof`、`coveredUntil`、`processedEndNear` 与 SRT 完整度判断。
- 新增 native 库或模型文件时同步检查 `noCompress`、flavor jniLibs、`ModelStore` 校验常量、模型包 manifest 与文档。

## 7. 开源合规与内容展示

### 7.0 审查口径与证据

本轮审查对象是**随 App / 模型包 / 测试材料分发的全部第三方内容**，不只是单个模型：

- **模型权重**：SenseVoiceSmall、Parakeet TDT 0.6B v3（GGUF + QNN 导出件）、Hy-MT3-1.8B、3D-Speaker CAM++、VoxNexus-MT-0.6B。
- **推理引擎与 native 运行库**：sherpa-onnx、llama.cpp / ggml（含 Hexagon 变体）、ONNX Runtime、transcribe.cpp、VoxNexus 引擎、OpenSSL、LLVM libc++；Qualcomm QNN 为专有组件，单列不进开源鸣谢。
- **应用层 JVM 依赖**：`voxnexusDebugRuntimeClasspath` 解析出的 47 个模块（AndroidX 21、Media3 11、Kotlin/coroutines/annotations 8、Guava 3、jcifs-ng 1、BouncyCastle 1、SLF4J 2）。
- **仓库内第三方代码与素材**：`com.k2fsa.sherpa.onnx` 7 个 Kotlin 封装、图标矢量、`resources/test/` 媒体。

证据来源：`./gradlew :app:dependencies` 导出（`.cache/deps-vox.txt` / `deps-hymt.txt` / `deps-test.txt`，不入库）；Gradle 缓存内 POM、JAR `META-INF/MANIFEST.MF` 与 JAR 内嵌 `LICENSE` 类；上游 LICENSE 原文（Apache / GNU / GitHub raw）；模型卡与 GGUF 内嵌元数据；native 库 `strings` 版权/版本串；仓库文件清单。无证据的许可一律标“待核实”，不默认当成 MIT / Apache-2.0。

### 7.1 展示边界（原则）

1. **App 关于页「开源鸣谢」**：按「模型 / 推理引擎与运行库 / 开源组件」三类，列出全部随 App 使用的开源项目（名称、作者或组织、许可名称与链接）。只放名称、许可与链接，不放许可全文；不列仅测试或构建期依赖（JUnit、Hamcrest、Gradle、Android SDK）；Qualcomm QNN 等专有组件不入开源鸣谢。
   - VoxNexus 卡片（仅 `voxnexus` / `voxdim`）：显著展示 `Powered by VoxNexus`、VoxNexus MT Community License 1.0 的商业使用要求（营收门槛、首次商用注册、超出需 Enterprise License）、注册与 Gemma 条款入口；卡片放在鸣谢之前。
   - SenseVoiceSmall：按 FunASR 模型协议 v1.1 与 SenseVoiceSmall clarification，注明 “SenseVoiceSmall by FunAudioLLM / FunASR, Alibaba Group”，保留模型名并提供原始模型与协议链接。
   - Parakeet：按 CC BY 4.0 署名 NVIDIA、许可链接，并注明 GGUF 转换/量化来源 transcribe.cpp。
   - Hy-MT3（仅 HY）、CAM++：署名 + 模型卡/许可链接；Vox 两版在模型段注明 VoxNexus-MT-0.6B 见上方卡片，不重复列许可。
2. **随附材料 / 仓库**：完整许可文本、NOTICE、第三方组件声明放 `resources/licenses/`（或随模型包 / 发布材料），与对应分发物一起提供；不放进关于页。
3. **本开发文档**：下方矩阵是唯一维护入口；改模型、native 库、依赖或关于页文案前先核对并更新本节。

### 7.2 组件许可与义务矩阵

#### 模型

| 组件（文件） | 适用范围 | 许可与证据 | 主要义务 | 展示 / 履行状态 |
|---|---|---|---|---|
| SenseVoiceSmall（`resources/models/SenseVoice/model.int8.onnx`、`tokens.txt`） | 全部；HY/Vox 模型包 | FunASR Model Open Source License Agreement v1.1 + SenseVoiceSmall clarification（HF 模型卡 `license: other`，以 `MODEL_LICENSE.md` 为准；ModelScope 页面标 Apache-2.0，与 HF 不一致，不采信） | §2.2 使用/复制/修改/分享须注明出处与作者并保留 `SenseVoiceSmall` 名称；clarification 允许商用及转换/量化分发，建议在关于/许可证页署名并提供模型与协议链接、随权重附协议并标注转换来源 | 关于页鸣谢已署名并链接原始模型与协议。**缺口**：`resources/models/SenseVoice/`、`resources/licenses/` 与模型包均未附 `MODEL_LICENSE.md`/NOTICE |
| Parakeet TDT 0.6B v3（`parakeet-tdt-0.6b-v3-Q4_K_M.gguf`；`parakeet_qnn/{libencoder,libdecoder,libjoiner}.so`、`tokens.txt`） | 全部；HY/Vox 模型包；QNN 四件套仅骁龙 HTP v75 | CC BY 4.0（NVIDIA `nvidia/parakeet-tdt-0.6b-v3`；GGUF 内嵌元数据确认 `cc-by-4.0`）；GGUF 转换/量化：handy-computer/transcribe.cpp | 署名创作者/版权、附许可声明与链接、注明修改（转换/量化）、保留 NOTICE | 关于页已署名 NVIDIA + CC BY 4.0 + transcribe.cpp；`resources/models/parakeet/{LICENSE,NOTICE}` 完整。**缺口**：模型包未含；`parakeet_qnn/` 四件套来源与构建记录未落盘（源模型同为 NVIDIA，义务按 CC BY 4.0） |
| Hy-MT3-1.8B Q4_K_M（`Hy-MT3-1.8B-Q4_K_M.gguf`） | 仅 `hymt`；HY 模型包 | Apache-2.0（`tencent/Hy-MT3-1.8B` / `-GGUF` 模型卡） | 附 Apache-2.0 副本、保留版权/归属/NOTICE（如有）、修改文件显著声明 | 关于页（HY）署名 Tencent Hunyuan + 模型卡 + Apache-2.0。**缺口**：仓库与模型包未附许可文本、量化来源记录 |
| 3D-Speaker CAM++（`resources/models/speaker/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx`） | 全部；HY/Vox 模型包 | Apache-2.0（ModelScope `iic/speech_campplus_sv_zh-cn_16k-common`） | 同上 | 关于页署名 Alibaba / ModelScope + 模型页 + Apache-2.0。**缺口**：未附许可文本 |
| VoxNexus-MT-0.6B Q4_0（`VoxNexus-MT-0.6B-Q4_0.gguf`） | 仅 `voxnexus` / `voxdim`；VoxTrans 模型包 | VoxNexus MT Community License 1.0 + Gemma Terms（T5Gemma 2 衍生） | §5.2 显著 “Powered by VoxNexus”；§5.1(a) 随附协议与 Gemma Terms 副本；§5.1(b) 保留 NOTICE；§5.1(c) 告知商业用户营收门槛与注册；§9 商标仅署名、不用 logo | 关于页 VoxNexus 卡片已满足 §5.2、§5.1(c)，仅 Vox 两版显示；`resources/licenses/voxnexus-mt/` 已有 `VoxNexus-LICENSE`、`VoxNexus-NOTICE`、`VoxNexus-GEMMA_TERMS`、`LICENSE`、`ENGINE-LICENSE`。**缺口（P0）**：`dist/*-modelpack.zip` 未携带上述文件 |

#### 推理引擎与 native 运行库

| 组件（文件） | 适用范围 | 许可与证据 | 主要义务 | 展示 / 履行状态 |
|---|---|---|---|---|
| sherpa-onnx（`libsherpa-onnx-jni.so` + `com.k2fsa.sherpa.onnx` 7 个 Kotlin 封装） | 全部 APK | Apache-2.0（k2-fsa/sherpa-onnx；封装文件头已声明） | 附许可副本、保留版权/归属/NOTICE、修改文件显著声明变更 | 7 个封装已加 “Adapted from k2-fsa/sherpa-onnx … modified for HYMVP” 文件头；关于页已列。**缺口**：`resources/licenses/` 与发布材料未附 Apache-2.0 文本 |
| llama.cpp / ggml（`libggml*.so`、`libllama.so`；HY 另含 `libmtmd.so`、`libllama-common.so`、`libllama-server-impl.so`、`libllama_server.so`、`libggml-hexagon.so`、`libggml-htp-v73/75/79/81/85.so`） | 全部 APK（HY 多 4 个 llama.cpp 库与 Hexagon 变体） | MIT（The ggml authors；上游 LICENSE）；Hexagon/htp 变体为 ggml Hexagon 后端构建，仓库无构建记录，来源待补 | 保留版权与许可声明；记录来源/构建 | 关于页已列。**缺口**：未附 MIT 文本与版权行；`libggml-htp-*`、`libggml-hexagon` 来源/commit 未记录 |
| ONNX Runtime（`libonnxruntime.so`） | 全部 APK | MIT（Microsoft；上游 LICENSE） | 保留版权与许可声明 | 关于页已列。**缺口**：未附 MIT 文本与版权行 |
| transcribe.cpp（`libparakeet_jni.so`、`libparakeet_jni_base.so`；内嵌 ggml、miniz，均 MIT） | 全部 APK | MIT（The transcribe.cpp authors；上游 LICENSE） | 保留版权与许可声明 | 关于页已列。**缺口**：未附 MIT 文本与构建来源记录 |
| VoxNexus 引擎（`libvoxnexus-mt.so`、`libvoxnexus_cli.so`） | 仅 `voxnexus` / `voxdim` APK | MIT（The ggml authors + VoxNexus；`resources/licenses/voxnexus-mt/{LICENSE,ENGINE-LICENSE}`） | 保留版权与许可声明 | 关于页 Vox 两版已列。**缺口**：APK 发布材料未附 |
| OpenSSL（`libcrypto.so`、`libssl.so`） | 仅 `hymt` APK | Apache-2.0（OpenSSL）；二进制内嵌版本串 `OpenSSL 4.1.1`，`OPENSSLDIR` 指向 `/data/data/com.termux`，来源/构建记录待核实 | 附许可副本、保留版权；确认版本与构建来源 | 关于页 HY 版已列。**缺口**：未附许可文本；来源记录待补 |
| LLVM libc++（`libc++_shared.so`） | 全部 APK | Apache-2.0 with LLVM Exception（LLVM libc++，NDK 工具链提供） | 附许可/例外声明、保留归属 | 关于页已列。**缺口**：发布材料未附文本（NDK 自带） |
| Qualcomm QNN（`libQnnHtp.so`、`libQnnHtpPrepare.so`、`libQnnHtpV75Skel.so`、`libQnnHtpV75Stub.so`、`libQnnSystem.so`） | 仅 `voxnexus` APK | **专有**（Qualcomm AI Engine Direct / QNN SDK）；不按开源许可处理，不进开源鸣谢 | 核对 SDK 再分发条款、允许打包的库与必需声明 | **缺口（P1）**：仓库无 Qualcomm 许可/Notice 与来源记录；确认后放 `resources/licenses/qualcomm-qnn/` |

#### 应用层 JVM 依赖（`voxnexusDebugRuntimeClasspath` 47 个模块，全部 APK）

| 组件（模块与版本） | 许可与证据 | 主要义务 | 展示 / 履行状态 |
|---|---|---|---|
| AndroidX / Jetpack：core-ktx、core 1.13.1；annotation、annotation-jvm 1.6.0；annotation-experimental 1.4.0；collection 1.2.0；concurrent-futures 1.1.0；interpolator 1.0.0；lifecycle-runtime、lifecycle-common 2.6.2；arch core-common、core-runtime 2.2.0；profileinstaller 1.3.0；startup-runtime 1.1.1；tracing 1.0.0；versionedparcelable 1.1.1；exifinterface 1.3.6；media 1.7.0；recyclerview 1.3.0；customview、customview-poolingcontainer 1.0.0（21 个） | Apache-2.0（各 POM 均为 `The Apache Software License, Version 2.0`） | 随分发附许可副本、保留归属与 NOTICE（如有） | 关于页已列 AndroidX / Jetpack。**缺口**：APK 发布材料未附第三方声明与 Apache-2.0 文本 |
| Android Media3 1.5.1：exoplayer、exoplayer-hls、exoplayer-dash、exoplayer-rtsp、ui、common、datasource、container、database、decoder、extractor（11 个） | Apache-2.0（各 POM） | 同上 | 关于页已列 Android Media3 (ExoPlayer)。**缺口**：同上 |
| Kotlin：kotlin-stdlib、kotlin-stdlib-common 2.0.21；kotlin-bom 1.8.0（仅 BOM）；kotlinx-coroutines-android、core、core-jvm 1.6.4；coroutines-bom 1.6.4（仅 BOM）；org.jetbrains annotations 13.0 | Apache-2.0（各 POM） | 同上 | 关于页已列 Kotlin 标准库 / kotlinx.coroutines / JetBrains Annotations。**缺口**：同上 |
| Guava 33.3.1-android；failureaccess 1.0.2；listenablefuture（空占位模块） | Apache-2.0（Manifest `Bundle-License: http://www.apache.org/licenses/LICENSE-2.0.txt`；上游） | 同上 | 关于页已列 Guava。**缺口**：同上 |
| jcifs-ng 2.1.10 | **LGPL-2.1**（POM license `LGPL`；上游 `LICENSE` 为 GNU LGPL v2.1；Manifest `Bundle-Vendor: AgNO3 GmbH & Co. KG`） | 附 LGPL-2.1 副本与版权声明；允许用户替换该库并重新链接（需给出替换方式或重新打包说明）、保留反向工程调试条款 | 关于页已列 jcifs-ng · AgNO3 · LGPL-2.1。**缺口（P1）**：未附 LGPL 文本与版权声明；APK/DEX 一体化打包下的替换方案未定（补替换说明或评估替换该依赖） |
| BouncyCastle bcprov-jdk18on 1.76（jcifs-ng 传递依赖） | Bouncy Castle Licence（MIT 风格；JAR 内 `org/bouncycastle/LICENSE.class` 含 “Copyright (c) 2000-2023 The Legion of the Bouncy Castle Inc.”） | 保留版权与许可声明 | 关于页已列 Bouncy Castle。**缺口**：未附许可文本 |
| SLF4J API / NOP 1.7.36 | MIT（QOS.ch；POM 无 license 标签，按上游项目许可） | 保留版权与许可声明 | 关于页已列 SLF4J。**缺口**：未附 MIT 文本与版权行 |
| JUnit 4.13.2 / Hamcrest 1.3 | EPL-1.0 / BSD-3-Clause（仅 `testImplementation`） | 不随 APK 分发，无需在 App 展示 | 无（关于页不列） |

#### 仓库内其他第三方内容

| 内容 | 范围 | 结论 | 处理 |
|---|---|---|---|
| `app/src/main/java/com/k2fsa/sherpa/onnx/*.kt`（7 个） | 仓库/APK | 改编自 k2-fsa/sherpa-onnx（Apache-2.0） | 文件头已加来源与 “modified for HYMVP” 修改声明（满足 Apache-2.0 §4(b)） |
| `app/src/main/res/drawable/ic_*.xml`、`ic_launcher_foreground.xml` | APK | 项目自绘矢量（注释均为 “Refined …”；未使用 Material Icons 等第三方图标集） | 无第三方义务 |
| `resources/test/*.mp4`、`*.wav` | 仅测试 | 项目自制/合成（README 与测试矩阵记录），未随 App 分发 | 无第三方义务 |
| mpv-android | 未包含 | README 仅说明“界面参考”；仓库与 APK 无 mpv-android 代码或二进制（jniLibs 无 libmpv） | 若后续引入/复制其代码（GPLv3）须按 GPLv3 履行 |
| 构建工具链（Gradle Wrapper、AGP、Kotlin 编译器、Android SDK/NDK） | 不随 App 分发 | Apache-2.0 等 | 不进入 App 鸣谢与第三方声明 |

### 7.3 关于页实现位置

- 布局：`app/src/main/res/layout/activity_main.xml` 的 `aboutRoot` 覆盖层，自上而下为应用信息卡、`aboutVoxNexusCard`（仅 Vox 两版）、开源鸣谢卡、`aboutAuthor` 页脚。
- 入口与返回：首页页脚 `btnAbout`、设置页 `settingsAboutRow` 打开 `openAbout()`；`onBackPressed` 先 `closeAbout()` 再处理设置/播放页；`openMedia` 会顺带关闭关于页。
- VoxNexus 卡片：`aboutVoxNexusCard` 仅当 `BuildConfig.MT_ENGINE == "voxnexus"` 时可见（`voxnexus`、`voxdim` 均为该值）；HY 保持 `gone`。5 条商业使用要求（`about_voxnexus_req_1..5`）各占一个 TextView，条目间距 8 dp，避免长文本挤成一整块。按钮 `btnVoxRegister` 打开 `https://voxnexus.ai/community-license/register`，`btnVoxGemma` 打开 `https://gemma.ai/resources/terms`。
- 开源鸣谢：标题 `about_attributions_title`（“开源鸣谢”），正文在卡片内按「模型 / 推理引擎与运行库 / 开源组件」分三组，每组由小标题（12.5 sp bold accent）与正文 TextView 组成；三个 flavor 私有字符串 `about_attr_models`、`about_attr_engines`、`about_attr_components`（CDATA HTML），由 `MainActivity.bindAttribution()` 统一渲染（`HtmlCompat.fromHtml` + `LinkMovementMethod` + accent 链接色），卡片末尾为 `about_attr_footnote`。内容分组：
  - **模型**：SenseVoiceSmall、Parakeet、CAM++；HY 另含 Hy-MT3-1.8B；Vox 两版以“VoxNexus-MT-0.6B · 见上方「VoxNexus 模型许可」卡片”指引，不重复列许可。
  - **推理引擎与运行库**：sherpa-onnx、llama.cpp / ggml、ONNX Runtime、transcribe.cpp、LLVM libc++（三版共有）；HY 另含 OpenSSL；Vox 两版另含 VoxNexus 引擎。QNN 为专有组件，不列入。
  - **开源组件**：AndroidX / Jetpack、Android Media3 (ExoPlayer)、Kotlin 标准库 / kotlinx.coroutines / JetBrains Annotations、Guava、SLF4J、Bouncy Castle、jcifs-ng（LGPL-2.1）。
  - 未列 JUnit/Hamcrest（测试依赖）与构建工具。
- 文案红线：Vox 版必须保留 “Powered by VoxNexus” 原文与商业使用要求；鸣谢只写名称、许可与链接，不搬许可全文；不写“开源大模型驱动”（VoxNexus 非 OSI 开源，App 署名、首页 `credits` 与 README 已统一为“本地大模型驱动”）；改 `about_*` 文案前对照 §7.2 的义务与展示状态。

### 7.4 待补合规事项（按优先级）

1. **VoxNexus 分发材料（P0，若对外分发 VoxTrans 模型包）**：模型包附带 `VoxNexus-LICENSE`、`VoxNexus-NOTICE`、`VoxNexus-GEMMA_TERMS`。`ModelStore.importModelPack` 当前拒绝清单外条目（`模型包包含清单外文件`），需二选一：允许包内 `licenses/` 前缀条目并在导入时跳过解压（升模型包版本，旧 App 提示升级）；或在模型包下载页/发布材料旁单独提供许可包并告知用户。
2. **模型许可与来源落盘（P1）**：`resources/licenses/models/` 增 `sensevoice/MODEL_LICENSE.md`（含官方 clarification）、`parakeet/{LICENSE,NOTICE}`（从 `resources/models/parakeet/` 同步）、`hy-mt3/LICENSE` + 模型卡来源记录、`campplus/LICENSE` + 模型页来源记录；随模型包/发布材料附带；补 `parakeet_qnn/` 与 Hy-MT3 量化来源说明。
3. **APK 第三方声明与许可文本（P1）**：`resources/licenses/third-party/` 按组件放 Apache-2.0、MIT（llama.cpp / onnxruntime / transcribe.cpp / SLF4J，保留各自版权行）、Bouncy Castle Licence、LGPL-2.1、LLVM libc++（含例外）文本，并生成统一 `THIRD_PARTY_NOTICES.md`（含 AndroidX / Media3 / Kotlin / coroutines / Guava / jcifs-ng / BouncyCastle / SLF4J / 各 native 库）；随 APK 发布材料提供，不进关于页。
4. **LGPL 合规（jcifs-ng，P1）**：补 LGPL-2.1 文本与 AgNO3 版权声明；给出 APK 内替换/重新打包的书面说明（或隔离为可替换模块），再评估是否替换该依赖。
5. **专有组件与 native 来源记录（P1）**：向 SDK 来源确认 Qualcomm QNN 再分发条款与必需 Notice，放 `resources/licenses/qualcomm-qnn/`；补 `libcrypto/libssl`（Termux 前缀 + OpenSSL 4.1.1 待核实）、`libggml-htp-*`、`libggml-hexagon`、`libparakeet_jni*`、`libvoxnexus*` 的来源 URL / commit / 构建脚本 / SHA-256。
6. **MITNC “weights” 范围（P2）**：README 已澄清“仅指项目自行产出，不含第三方模型权重”；`LICENSE` 原文未改，建议在 `LICENSE` 顶部加注或随发布 NOTICE 声明。

### 7.5 商业使用操作义务（非 UI）

- VoxNexus §4.1：首次商业使用前，若组织及关联方年营收不超过 USD 1,000,000，必须在 `https://voxnexus.ai/community-license/register` 或模型 Hugging Face 仓库申请表单注册并声明营收门槛；§3.3：超过门槛须在知悉后 30 天内通知 `partner@voxnexus.ai` 并取得 Enterprise License（原有商业使用过渡期 90 天）；供应链中每个 Commercial Entity 分别评估/注册，Integrated Product 的 End User 不单独评估。
- 该义务由发布方/运营方承担，不能以关于页文案代替；关于页仅履行 §5.1(c) 的告知与 §5.2 的署名。商业化分发前保留注册 ID 与许可记录。

### 7.6 变更检查清单

- 新增/替换模型、native 库或第三方代码：记录来源 URL、版本/commit、许可、义务与构建方式；在 `resources/licenses/` 放许可全文与 NOTICE；更新 §7.2 矩阵、模型包脚本与对应 flavor 的 `about_attributions`。
- 新增 Maven 依赖：核对 POM 许可；进入 APK 的加入关于页「开源组件」段与第三方声明；测试依赖保持 `testImplementation` 且不列关于页。
- 修改关于页：验证 VoxNexus 卡片仅 Vox 两版可见、“Powered by VoxNexus” 与商业使用要求完整、三类鸣谢齐全且链接可点；不要塞入许可全文、测试依赖或构建工具。
- 发布前：`unzip -l` 检查模型包是否带 `licenses/`；核对 README / 关于页文案与实际许可一致（措辞用“本地大模型驱动”）；更新 `docs/RUNTIME_TEST_MATRIX.md` 的合规验证记录。

## 8. 界面文案与版面规范

### 8.1 文案归属与命名

- **所有界面文字统一放 `app/src/main/res/values/strings.xml`**，包括 `android:text`、`android:hint`、`android:contentDescription` 与对话框按钮；布局 XML 与 Kotlin 中不再写死中文文案。
- 按页面与用途分组命名，并用 XML 注释分段：`cd_*` 无障碍描述、`nav_*` / `action_*` 通用动作、`field_*` 表单标签、`smb_*` / `jf_*` 各页面专有、`about_*` 关于页、`setting_*` 设置项。
- 多义文案必须拆成不同 key，避免改一处误伤另一处：
  - `mode_bilingual`（设置页单选项“原文 + 译文”）与 `btn_asr_default`（播放器按钮“字幕+翻译”）。
  - `settings_row_title`（首页入口“字幕与翻译”）与 `settings_section_captions`（设置页卡片标题）。
  - `smb_empty_portrait`（手机竖屏“选择上方设备…”）与 `smb_empty_landscape`（平板横屏“选择左侧设备…”）。
- 初始占位文案（如 `time_placeholder`、`server_saved_zero`、`model_banner_title`）仅供布局预览，运行时由代码覆盖；新增占位文案同样进 `strings.xml`。

### 8.2 术语与表达约定

| 场景 | 统一表达 | 避免 |
|---|---|---|
| 字幕显示模式 | 仅原文 / 原文 + 译文 / 仅译文 | 同一模式在设置页与说明中混用不同叫法 |
| 能力定位 | 本地大模型驱动 | 开源大模型驱动（VoxNexus 非 OSI 开源） |
| ASR 支持语种 | SenseVoice：中/英/日/韩/粤 · Parakeet v3：25 种欧洲语言 | 笼统写“欧洲语言”“中日韩粤”而不指明模型 |
| 模式切换说明 | 播放中切换模式或目标语言，将从当前位置重新生成译文 | 只列部分模式、漏掉目标语言切换 |
| 无障碍与动作 | 修改并重新登录、刷新目录、显示字幕 | 病句（如“修改重新登录”） |

### 8.3 字号、行距与间距

深色主题（`#080A0F` 背景、`#8E9AAE` 次要文字）下，辅助说明不宜小于 11.5 sp，长文本须留足行距：

| 层级 | 字号 | 行距 / 间距 | 用途 |
|---|---:|---|---|
| 页面标题 | 24 sp bold | 顶部 16 dp、底部 8 dp | 设置页、关于页标题 |
| 主操作标题 | 19–23 sp bold | 与副标题间隔 6 dp | 首页品牌与 hero 卡 |
| 卡片标题 | 16 sp bold | 与正文间隔 10–14 dp | 各设置卡、关于页卡片 |
| 分组小标题 | 12.5 sp bold accent | 与正文间隔 6 dp，组间 14 dp | 关于页 VoxNexus 要求、鸣谢三组 |
| 正文 / 选项 | 12–14.5 sp | 2–3 dp | 说明文字、单选标签、许可条目 |
| 脚注 / 署名 | 11 sp | 2–3 dp | 版权脚注、作者署名 |

- 卡片内边距统一 18 dp，卡片间距 14 dp；长说明文字使用 `lineSpacingExtra="2dp"` 以上。
- 关于页是全应用文字最密集的页面：VoxNexus 5 条商业要求与鸣谢 3 组内容必须按条目 / 分组拆成独立 TextView（条目间距 8 dp、组间 14 dp），不得合并成单个 `\n` 长文本块。
- 鸣谢正文只放名称、作者/组织、许可与链接；完整许可文本与第三方声明随发布材料提供，不塞进关于页（见 §7.1）。

### 8.4 修改检查清单

1. 新增或调整界面文字：先查 `strings.xml` 是否已有可复用 key；无对应 key 时按 §8.1 命名新增，并同步三 flavor 覆盖项。
2. 改字号或间距：对照 §8.3 的层级，保证深色背景下的可读性，不把说明文字缩到 11 sp 以下。
3. 改关于页或合规文案：对照 §7.2 的义务与 §7.3 的实现位置，确认 VoxNexus 卡片仅 Vox 两版显示、三类鸣谢齐全、链接可点。
4. 校验：确认布局无硬编码中文、字符串引用无缺失；构建三 flavor 并用 `aapt dump resources` 抽查关于页文案；设备解锁后补测实际排版与链接跳转。
