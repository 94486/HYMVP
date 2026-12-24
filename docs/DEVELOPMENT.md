# HYMVP 开发文档

本文只保留改代码前必须知道的结构、约束和验证流程。版本：0.6.0。

## 1. 目录与职责

```
app/src/main/java/com/hymvp/player/
  MainActivity.kt            应用入口/首页/播放页/设置；持有预生成会话、时间线缓存、SRT 导出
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

1. `MainActivity.startPreprocessing()` 根据当前播放位置和缓存覆盖区间决定 `asrStart`：未覆盖且 `fromMs > 0` 时向前回看 5.8 s（`SEEK_CONTEXT_LOOKBACK_MS`）以识别跨拖动点的整句，但已处理区间只从目标位置起记；部分覆盖从覆盖前沿续跑，已到 `EOF` 则只补翻译。
2. `AudioPcmDecoder` 将音轨解为 16 kHz 单声道 PCM；`OfflineCaptionPreprocessor` 产出语音块并调用 ASR。回看窗口起点位于文件中间时，会丢弃紧贴窗口起点且在拖动点前结束的被截断尾句，避免生成“档案。”这类残句。
3. ASR 文本先做句子聚合（`SENTENCE_JOIN_GAP_MS=700`、最长 12 s / 72 units），句内用 `ClauseSplitter` 拆成显示卡。
4. 句子写入 `CaptionTimelineCache`（句层 + 卡片层 + 译文），通过 `onCaptionReady/Updated/Removed` 回调刷新 `timedCaptions` 和 `preLog`。
5. 开启翻译时，MT 任务进入按 `startMs` 排序的优先队列，`llama-server` 后台补齐；当前目标语言的译文按句共享给所有卡片。
6. 拖动/切换目标/切换模式统一走 `schedulePreRestart()`：先停旧会话并递增 `preGeneration`，保留缓存，再按新参数重启。旧会话回调必须靠 generation 丢弃。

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

- 仅 producer 线程可修改声纹预算等级：`FULL → LIGHT → OFF`。软预算超时只在 `bufferAhead < 6s` 时累计，连续 2 次降级；`hard-cost`（耗时 ≥ 2×软预算）或落后播放立即降级。`LIGHT` 恢复需连续 8 次耗时 ≤0.8×软预算且缓冲 ≥6s。缓冲充足时不因软预算超时丢掉 FULL 断句质量。
- 每次启动/拖动后的首句仅在 `bufferAhead >= 6s` 时执行换人检测（`SpeakerBudgetPolicy.shouldDetectFirst`）；首句检测成本若 `< bufferAhead` 不扣预算，超窗仍按 0.5.8 预算策略降级。首句切点经 `filterFirstDetectCuts` 过滤：任一侧子块不足 1.2 s 的切点丢弃，避免孤立语气词被拆出误识别。
- 换人切点先由 CAM++ 窗口网格给出 rawCut，再交给 `SpeakerChangeDetector` 在 ±400 ms 偏移验证；`SpeakerCutSnap` 在 rawCut ±600 ms 内找连续安静低谷（20 ms 帧 / 10 ms 步进），按宽度×深度/距离取前 2 个候选，再用左右各 800 ms 局部 CAM++ 相似度选真实换人点（相似度接近取更近 rawCut）。不要退回单帧最低能量；600 ms 半径用于覆盖拖动后 CAM++ 网格相位导致 rawCut 提前约 0.4–0.5 s 的情况。
- 5.8 s ASR 硬上限与 3 点偏移验证是宿主仿真后的定稿；不要随意恢复 6.2 s 或 5 点偏移。首句换人检测只在缓冲充足时运行，且最多吸收一次“命中预读窗口”的首句成本，不能把短首句固定开销转嫁给后续完整句。
- 声纹切出的非最后块必须带 `noJoinAfter=true`，禁止句级拼接跨人；检出 cuts 后逐块识别，前一块取消立即停。
- `speaker-split` 的 `cuts` 是 `audio` 数组内的相对采样下标；计算字幕时间必须加 `segmentArrayStartSample` 转成绝对媒体时间，否则长视频/拖动后会全部被 `minEmitMs` 丢弃。切点离首尾不足 450 ms 时忽略该切点，不能跳过该块音频。
- 会话开始首句检查 `FULL/LIGHT/OFF` 与最小句长（2.6 s / 3.6 s），别在每句强行跑完整检测。
- UI 不显示说话人标签；声纹结果不进 SRT/日志正文。

### 语言与噪声过滤

- SenseVoice 保持 `language="auto"` 以支持混合语言，不要在识别配置里锁死单一语种。
- SenseVoice `nospeech` 与非语音 event（BGM / Applause / Laughter / Crying / Sneeze / Breath / Cough）在 native session 直接返回空文本，不进入字幕层。
- 两条链路的识别结果都经 `SubtitleLanguageGate`（离线 `emitPiece`、实时 `emitStableClauses/emitFinalTail`）：主语言由文本脚本 + 模型标签推断，模型标签与脚本冲突时以脚本为准；主语言确立后，跨脚本且 < 4 reading units 的短结果丢弃（误识别的“네 / はい / the”）；较长外语结果保留，需连续第二句（或 ≥20 units 的长段）才切换主语言，避免单段噪声翻转会话语言；同脚本短变体沿用会话标签，避免翻译源语言抖动；首个弱种子语言（<3 units）遇到 ≥2 units 的实质异语种结果时允许 `reseed`，避免噪声首句锁死主语言。
- `SubtitleLanguageGate` 同时做语速/信息密度合理性（时长 ≥200 ms 时超过 `max(3, 12 units/s)` 丢弃；时长 ≥2 s 时低于 `0.5 units/s` 丢弃，覆盖 5.8 s 噪声只出 “The.” 的情况）与 8 s 内同一短句重复 3 次判为循环幻觉；阈值调整前先跑 `SubtitleLanguageGateTest` 并确认混合语言场景不被误杀。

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
- 线程/队列容量统一走 `ThreadBudget`，不要在调用点硬编码线程数；分配由 `ThreadPlanPolicy` 按 `Runtime.availableProcessors()` 动态计算，不按 SoC 品牌写死。峰值并发按 `ASR + MT` 计，CAM++ 与 ASR 在 producer 线程串行、不额外扣核；只保留 2 个 UI/播放器核心（4–5 核留 1 个）。6 核 SenseVoice+CPU MT 为 ASR 2 + MT 2 = 4 工作线程；HTP 翻译只需 1 个 CPU 线程，因此 6 核 HY 为 ASR 3 + MT 1；8 核 CPU MT 为 ASR 4 + MT 2；CPU 翻译最多 2 线程。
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
- 当前遗留：0.6.0 已通过三 flavor 单测与构建；骁龙测试机 TB710FU 已覆盖安装 HY / Vox 0.6.0，完成 HY 离线与实时字幕、合成噪声样本丢弃（`reason=sparse`）、中英混合语言切换（`foreign -> switch`）与 Vox SenseVoice 离线回归；测试后已恢复 Vox 原 QNN 选择并清理测试媒体/最近记录。天玑设备本轮未连接，未复测；150 s 长片与低内存压力矩阵仍未覆盖。详见 `docs/RUNTIME_TEST_MATRIX.md` 1.18。

## 6. 常见坑

- 不要用 `preLog` 判断完整性或导出：它会被清空/重建，且不含区间覆盖信息。
- 不要在 `onProgress` 这类高频回调中遍历整个时间线或发 `notifyDataSetChanged` 之外的昂贵刷新；SRT 图标只在状态可能变化时刷新。
- 访问 `timelineCache` 内部状态必须走它的锁内 API；`preLock` 只保护 `timedCaptions`。
- 修改翻译开关/目标语言后要同时更新 `coordinator`、`startPreprocessing` 和 SRT 就绪状态；仅改 UI 会留下旧译文或错误图标。
- 改 `CaptionTimelineCache` 的区间合并/EOF 语义前，先检查 `startPreprocessing`、`schedulePreRestart`、`coversToEof`、`coveredUntil`、`processedEndNear` 与 SRT 完整度判断。
- 新增 native 库或模型文件时同步检查 `noCompress`、flavor jniLibs、`ModelStore` 校验常量、模型包 manifest 与文档。