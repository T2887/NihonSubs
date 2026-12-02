# SubtitleEditforAndroid（TsumugiSub）深度拆解与对比

> 拆解时间：2026-12-03　拆解人：lead（第 130+ 轮会话）
> 对象：`H:\_asmr\_tsumugi\repo`（GitHub 上的 SubtitleEditforAndroid，包名 `com.subtitleedit`，应用名 TsumugiSub）
> 目的：**不是**评判它好不好，而是逐项拆开看它怎么做，与 NihonSubs 对比，把真正优秀的部分移植过来。
> 证据来源：全部结论都来自 repo 内原文（Kotlin 源码与 docs），凡未读到原文的一律标注「未验证」。

---

## 0. 方法说明与可信度分级

| 标记 | 含义 |
|---|---|
| ✅ | 读过源码原文，附文件:行号 |
| 🔶 | 只读到接口签名/注释/文档，未追完整实现 |
| ⬜ | 未验证，只是从命名推测（本文默认不写这类结论） |

模块规模（`app/src/main/java/com/subtitleedit` 下文件数/体积）：
util 154 文件 1.19 MB、feature 65 / 677 KB、ui 60 / 551 KB、player 75 / 585 KB、editor 41 / 301 KB、view 10 / 294 KB、library 19、repository 12、work 9、chat 9、model 7、localllm 6、usecase 8、audio 4、mpv 10、nativebridge 4、demix 3、translation 6。

对比基线（我们）：`asmr-mobile-os`，Java 单 Activity（MainActivity.java）+ assets/run.sh 编排 + Rust `libasmrmobile.so` + `libllamaserver.so`/sherpa-onnx 作为**独立可执行进程**跑 pipeline。

---

## 1. 一句话总览

准确说它不是「一个字幕工具」，而是「**一个本地媒体工具箱**」（Android 上少见的全离线媒体工作站）：播放器 + 媒体库（专辑/歌手/收听统计）+ 格式转码（ffmpeg）+ 音视频合并 + 标签/封面编辑 + 压缩包解压 + 字幕编辑器 + ASR + 本地 LLM（聊天/翻译）+ TTS + 网页翻译 + 转录对齐。字幕只是它的一个功能面。

其中与「字幕生成」直接相关的那条主线是：ASR 引擎和 LLM 引擎都是**用户可选的下拉项**，全部推理在应用进程内（JNI 静态库），长任务由 WorkManager 承载、带逐文件检查点与崩溃恢复，翻译支持多文件并行会话、暂停/断点续翻、队列持久化。**§2.5 是全量功能地图**（含每个模块的代码量），§3.11 之后是字幕主线之外的其余功能拆解。

我们是「**垂直的单流程 ASMR 流水线**」：一条 `run.sh` 从视频抽音频→识别→翻译→输出 SRT/LRC/软字幕，参数为 ASMR 场景硬调（LoRA、术语表、拟声词归一、两线程 big-core 亲和）。

**结论先说**：它的「能力广度」和「任务可靠性工程」明显强于我们；我们的「ASMR 领域的输出质量调优」和「单机吞吐」强于它。真正值得抄的不是它的功能列表，而是它**四件工程做法**（第 4 章 P0/P1）：

1. **逐文件检查点 + digest 校验**（崩溃后能判断文件到底写没写成功）
2. **翻译暂停/续翻的安全断点回退策略**（`SubtitleTranslationResumePolicy.resumeIndex`）
3. **进程内 JNI 推理 + 多 KV 会话并行**（省掉 HTTP 一跳与一个进程的内存副本）
4. **模型用 ParcelFileDescriptor 直传**（`/proc/self/fd/<fd>`，SAF 文件不用先拷）

---

## 2. 总体架构对比

| 维度 | SubtitleEditforAndroid | NihonSubs（我们） |
|---|---|---|
| 语言/框架 | Kotlin + Compose + WorkManager + DI | Java + XML 布局，单 Activity |
| 推理调用方式 | **进程内 JNI**，llama.cpp / sherpa-onnx 编进 APK | **外部可执行进程**（`libllamaserver.so` 当 llama-server 用，sherpa 同理），HTTP + 文件传参 |
| 编排方式 | Kotlin Worker（可取消、可续跑、进度回调） | `assets/run.sh` 一个脚本，App 解析 stdout |
| 模型来源 | 应用内下载器（HuggingFace/ModelScope）+ SAF 导入 | 打包进 assets zip（`asmr-models.zip`）+ 网盘补下 |
| 模型可选性 | 多引擎多模型，用户选 | 固定一套（zipformer/SenseVoice + Hy-MT2 + LoRA） |
| 长任务可靠性 | 强（检查点、digest、WorkManager 去重） | 弱（脚本跑到哪算哪，杀进程即全丢） |
| 翻译并发 | 多文件并行会话（`parallelSessions`） | 串行，一次一个文件 |
| 特色能力 | 人声分离（HTDemucs）、播放器、字幕编辑器、强制对齐、TXT 翻译 | 软字幕封装、LRC 输出、拟声词归一、批量队列 |

---

## 2.5 全景功能地图（全量，不是抽样）

按代码量排序（`app/src/main/java/com/subtitleedit` 下各目录 `.kt` 文件数与体积，实测统计）：

| 模块 | 文件数 | 体积 | 职能 |
|---|---|---|---|
| util | 154 | 1,187 KB | 模型下载/参数/格式解析/工具函数（最大的杂项层） |
| feature | 65 | 677 KB | 各功能页的 Compose UI（Screen 层） |
| player | 75 | 585 KB | 播放器（含 mpv 绑定 10 文件） |
| ui | 60 | 551 KB | 主界面：目录浏览/文件预览/对话框 |
| editor | 41 | 301 KB | 字幕编辑器（编辑会话、历史、时间拖拽、VTT 编辑） |
| view | 10 | 294 KB | 自绘控件（波形时间轴 81 KB） |
| library | 19 | 137 KB | **媒体库**：专辑/歌手/文件观察者/播放队列/收听统计 |
| chat | 9+6 | 92 KB | **本地/云端 LLM 聊天**，含工具调用与 FTS 全文检索历史 |
| work | 9 | 74 KB | WorkManager 长任务与检查点 |
| filepicker | 5 | 46 KB | SAF 文件选择 |
| audio | 4 | 35 KB | 音频焦点/解码 |
| localllm | 6 | 32 KB | llama.cpp JNI 服务封装 |
| translation | 6 | 28 KB | 网页翻译（Foxlet 模型）、文本分块、缓存 |
| adapter / repository / model / task / di | 共 24 | 40 KB | 数据层与 DI |
| demix | 3 | 21 KB | 人声分离（HTDemucs ONNX） |
| mpv | 10 | 17 KB | mpv JNI |
| nativebridge | 4 | 9 KB | 原生桥 |
| usecase | 8 | 11 KB | 字幕文档加载/保存/格式转换/搜索替换/同步/模型下载 |
| 根包 **.kt** | **137 个** | — | Activity + ViewModel + 命令构造器（大量功能在此层） |

根包里的「功能入口」一览（文件名即功能，可直接对应 UI）：
- **媒体处理**：`MediaConvertCommand.kt`(22KB) / `MediaConvertViewModel.kt`(58KB) 转码；`MediaMuxCommand.kt`(4KB) + `MediaMuxViewModel.kt`(15KB) 合并/拆分；`MediaTagEditorViewModel.kt`(28KB) 标签编辑；`BatchConvertViewModel.kt` 批量转码。
- **本地 AI**：`SpeechToSubtitleViewModel`(23KB) ASR；`AutoTranslateViewModel`(61KB) 翻译队列；`VocalSeparationViewModel`(22KB) 人声分离；`TranscriptMatchViewModel`(17KB) 转录对齐；`ModelManagementViewModel`(25KB) 模型管理；`TtsSettingsActivity`(10KB) TTS。
- **编辑/管理**：`EditorActivity`(**225KB**，最大单文件) / `EditorEditHistory`(15KB) / `EditorFormatEditSession`(14KB)；`MainActivity`(115KB) 目录浏览与文件操作；压缩包一族 `ArchiveExtractionRunner`/`ArchiveCompressionController`/`ArchivePasswordDialogController` 等 10 个文件。
- **设置**：`SettingsViewModel`、`AiSettingsViewModel`(23KB)、`LlmSettings`、`WhisperSettings`、`Qwen3AsrSettings`、`VadModelSettings`、`AsrTimelineSettings`、`VocalSeparationSettings`、`PageTranslationSettings`——**每种模型都有独立设置页**。

**这个体量说明一件事**：它不是「一个聪明的小功能」，而是**两年量级的持续开发**。我们要学的不是它的功能数量，而是它把每个功能都做成「有设置页、有模型管理、有任务进度、有恢复」的完整闭环。

---

## 3. 字幕主线逐项拆解

### 3.1 ASR 子系统：模型矩阵与「按模型换分段策略」

✅ `util\ModelDownloader.kt` 里的 ASR 模型矩阵：
- sherpa-onnx **SenseVoice**（zh/en/ja/ko/yue，含 **QNN/NPU 5s 与 10s 变体**）
- **Whisper** tiny / small / large-v3 / turbo
- NeMo **Parakeet** 0.6b v3 int8，以及 **Parakeet-ja**
- **Qwen3-ASR-onnx**（ModelScope `zengshuishui/Qwen3-ASR-onnx`）

**关键设计**：同一个识别管线，按模型类型切换不同的分段策略。✅ `work\SpeechToSubtitleRunner.kt:325-334`：

```kotlin
val fixedSegmentText = if (
    modelType == SettingsManager.ASR_MODEL_SENSEVOICE &&
    settings.getSenseVoiceProvider() == SettingsManager.SENSEVOICE_PROVIDER_NPU
) {
    string(R.string.speech_to_subtitle_config_fixed_segment_npu, settings.getSenseVoiceNpuDurationSeconds())
} else if (modelType == SettingsManager.ASR_MODEL_QWEN3_ASR) {
    string(R.string.speech_to_subtitle_config_fixed_segment_qwen)
} else {
    string(R.string.speech_to_subtitle_config_fixed_segment, settings.getSpeechFixedSegmentSeconds(modelType))
}
```

即：**NPU 版 SenseVoice 的固定段长单独可配；Qwen3-ASR 有自己的一套；其余模型共用一套**。这是「模型特性驱动参数」而非「一套参数套所有模型」。

**可借鉴点（中）**：我们只有一个 zipformer + 一个 SenseVoice，确实不需要矩阵；但「**相同模型在不同执行后端（CPU/NPU）上要换分段参数**」这条原则我们没做——目前 NNAPI/NPU 我们直接放弃了（实测负优化），所以这条对我们优先级低。

### 3.2 分段：固定周期 + VAD 概率最低点切（这一条我们确实弱）

✅ `FixedVadSegmenter.splitByLowestVadProbability`（源码副本 `H:\_asmr\_tsumugi\src\FixedVadSegmenter.kt`，142 行）：

- 目标段长 `periodSamples`（对应「固定段秒数」设置）
- 在 `[center - period/2, center + period/2]` 窗口内滑动搜索
- 每帧取 **3 帧平均 VAD 概率**，找**概率最低**的位置作为切点
- `maxSegmentSamples = 1.5 * periodSamples` 兜底

**为什么这条重要**：固定长度硬切会在字中间切断（音频被拦腰截断 → ASR 出半句、时间戳断裂）。它的做法是「**长度大致固定，但切点选在语音最像静音的地方**」。

**我们现在的做法**：`run.sh` 直接把音频交给 sherpa-onnx 的 **VAD 模式**（`--vad`），由 sherpa 内部 VAD 段模型切分。也就是说我们**完全委托**给上游，没有自己的兜底切点优化。

**对比判断**：我们的委托策略在 ASMR 长静音场景通常更自然（VAD 段长自适应），但**当 VAD 判错或段过长时我们没有纠偏手段**。它的「固定周期 + 最低概率点」只在「必须固定段长」的场合（NPU 固定输入、Whisper 30s 窗口）才必要。
**优先级：低**（移植到我们收益小，风险中）。

### 3.3 时间戳三条路线（它最值得看的工程之一）

✅ `TokenTimestampGenerator.kt`（461 行）+ `TokenTimestampSegmenter.kt` + `ForcedAlignment.kt`（198 行）+ `VadTimestampGenerator.kt`：

| 路线 | 做法 |
|---|---|
| ① token 时间戳实验 | 直接用解码器 token 的时序做时间轴 |
| ② VAD 时间戳 | 用 VAD 段的起止时间直接当字幕时间 |
| ③ **Qwen3 强制对齐** | `QwenLogMelExtractor` → `Qwen3ForcedAlignerOnnx.align` → `segmentsFromForcedAlignment` |

再加一条很聪明的兜底：✅ `subtractOccupiedRanges`——**二次 VAD 只补「未被已有时段覆盖」的区间**。即先用一条路线产时间轴，再用 VAD 把漏掉的地方补上，且不与已有段重叠。

✅ `ForcedAlignmentSegmenter.split`：把对齐器的 unit 按 `splitGapMs` 聚合，`contextMs = (gap/2).coerceIn(100,500)` 做前后文扩展。

✅ `Runner2.kt:159` `recognizeWithTokenTimeline` 与普通 `recognize` 是**两条并列路径**，由 `request.useTokenTimeline` 开关，UI 上还能显示当前用的是哪条（`speech_to_subtitle_timeline_forced_alignment` / `_experiment`）。

**与我们对比**：我们的时间戳完全来自 sherpa-onnx 的段结果（VAD 段的 start/end 直接当字幕时间）。**我们没有「文本单元级时间戳」和「强制对齐」能力。**
**影响**：ASMR 里长句被 VAD 切成 1 段但字幕该分 2 行时，我们只能整段一个时间；如果做「一句拆两行、时间按字比例分配」就需要 token 级时间戳。

**可借鉴点（中高）**：`subtractOccupiedRanges` 的「补漏不重叠」思路，以及 `splitGapMs`+上下文扩展的聚合方式，是**纯算法、无模型依赖**，可以移植成我们 SRT 后处理的一环。
**优先级：中**。

### 3.4 合并策略：MergePolicy（292 行，纯策略类，最容易被误判为「小玩意」）

✅ `TimedTextMergePolicy.merge`（`H:\_asmr\_tsumugi\src\MergePolicy.kt`）：
- `smart` 模式：**按 gap 从 0 开始逐轮递增**，每轮尝试合并相邻段，直到不再变化（收敛式合并，不是一次性贪心）
- `punctuationSplitIndex`：用 `Character.getType(...)` 按**字符类型**判标点并切分（中英日通用，不靠硬编码标点表）
- `characterCount`：按「字母/数字 run」计数（避免把长英文单词算成多个字）
- `mergeShortPairs`：解决合并后产生的新冲突

**与我们对比**：我们 SRT 出来后基本不做合并/拆分（只有拟声词归一和 LoRA 翻译）。**它的 MergePolicy 是通用字幕后处理，可直接借鉴**。
**优先级：中**（我们 ASMR 句子短，需求不强；但「过短段合并」「标点切分」在长句场景有用）。

### 3.5 本地 LLM 子系统（它最强的部分，也是我们差距最大的部分）

✅ `localllm\LocalLlmService.kt:21`：**bound Service，跑在独立 `:llama` 进程**（manifest `android:process=":llama"`），持有 llama.cpp native handle。

接口（全部走 Binder，不落 HTTP）：

```
loadModel(requestedModelKey, modelPath, modelFd, repackEnabled, callback)
generate(requestedModelKey, ..., contextSize, temperature, topP, repetitionPenalty,
         thinkingBudget, roles[], contents[], thinkingEnabled, parallelSessionKey, callback)
cancel(requestId) / releaseSession(sessionKey) / isModelLoaded / memoryBytes / unload
```

四个关键设计：

1. ✅ **模型经 ParcelFileDescriptor 传**：`loadPath = "/proc/self/fd/<fd>"`。SAF（`content://`）选的文件**不用先拷进私有目录**就能加载——直接拿 fd 给 llama.cpp。我们目前是「必须先拷到 `/data/user/0/com.nihonsubs/files/models`」，3.4 GB 模型要拷一次（这也是我们 v1.1.7 迁移模型的痛点）。
2. ✅ **读写锁 + 多会话并行**：`modelLock = ReentrantReadWriteLock(true)`（加载/卸载拿写锁，生成拿读锁）；`parallelSessions: ConcurrentHashMap<String, InferenceSession>`，每个会话用 `LocalLlmNative.createSession(handle)` 建**独立 KV**，实现**多文件同时翻译**。我们是**串行**，一个文件翻完才下一个。
3. ✅ **进程隔离**：LLM 在 `:llama` 进程，OOM 或崩溃不拖死 UI。我们的 llama-server 也是独立进程——**这一点我们不落后**，只是我们用 shell 起、它用 Service 管。
4. ✅ **调用失败统一收敛**：`LocalLlmEngine` 用 `bindService + CompletableDeferred`，binder 断开时把 `pendingRequests` 全部失败掉，不会永久挂起。我们的做法是「等 120 秒超时」——**这一条它明显更好**。

✅ `LocalLlmBackendStager.kt:16`：把 `libggml-cpu-*.so` 从 APK 解到 `codeCacheDir/llama-backends/<abi>/`——**因为某些发行版的 `nativeLibraryDir` 枚举不到这些条目**。先查 `nativeLibraryDir` 有就直接用，没有才解压，按文件大小判断是否已解过。这是踩过坑才会写的代码（我们踩的是「`/data/app/~~xxx==` 路径 + LD_LIBRARY_PATH」，本质同源）。
✅ 参数钳制：`MIN_CONTEXT=1024 / MAX_CONTEXT=32768`，temperature 0..2，topP 0..1，repetitionPenalty 1..2，thinkingBudget 64..contextSize。

**可借鉴点（高）**：①fd 直传（省 3.4 GB 拷贝与一半存储）②多 KV 会话并行（多文件吞吐直接翻倍）③binder 断开即失败（不再死等超时）。
**优先级：高（P1）**。

### 3.6 翻译队列：暂停 / 断点续翻 / 队列持久化（最复杂的部分）

✅ `AutoTranslateViewModel.kt`（61 KB）：

- `translateDocument(:756)`：`entries` 快照 + `translationResumeStart` 断点 → `translator.translateSubtitles(subtitles = entries.drop(requestStart), startPosition = requestStart+1, maxSubtitlesPerBatch = file.translationBatchSize, retryOnNoOutput = true, preserveConversationOnFirstBatch, isPaused, isCancelled)`
- 每批回来：`replaceTranslatedTail` + `persistQueueSnapshot` + `publishLiveProgress`
- 连续错误：`MAX_CONSECUTIVE_ERRORS`，退避 `delay(consecutiveErrors * 500 ms, 上限 3 s)`
- **暂停**：`pauseTranslation` → `checkpointTranslationForResume` 用 `SubtitleTranslationResumePolicy.resumeIndex` **回退到安全断点**再抛 `CancellationException`
- **TXT**：`translateTextDocument(:871)` 用 `TxtTranslationSession` 按词边界分块（`SubtitleTextSplitOps.wordStartAt`），逐块翻、逐块存 `completedTranslationsSnapshot()`

**与我们对比**：
- 我们有「暂停/继续」，但暂停是暂停**整个 shell 脚本**（`SIGSTOP` 式或直接不处理），**没有「回退到安全断点」的概念**——因为批次边界不透明，暂停点可能落在半批中间。
- 我们的队列只是「文件列表 + 状态」，没有「进度快照持久化」，**杀进程就归零**。
- 我们的重试是固定 3 次（在 python 侧），没有「退避延时 + 连续错误计数」这层。

**可借鉴点（高）**：「**批次边界即检查点**」+「**暂停时回退到上一层安全边界**」+「**每批落盘快照**」。这三件能让「89 分钟整片翻到 70% 被杀」不再从头来。
**优先级：高（P0）**。

### 3.7 长任务架构：WorkManager + 逐文件检查点（它最扎实的部分）

✅ `work\SpeechToSubtitleWorker.kt:38`：`CoroutineWorker` + `setForeground`：
- `FOREGROUND_SERVICE_TYPE_DATA_SYNC`，通知 `CHANNEL_ID="speech-to-subtitle-tasks"`，`IMPORTANCE_LOW`
- 通知带取消 action（`WorkManager.createCancelPendingIntent`）
- `PROGRESS_INTERVAL_MS = 250`，`setProgress` 用 `KEY_MESSAGE/KEY_PROGRESS/KEY_LOG_REVISION`
- **文本截断 `MAX_DATA_TEXT_CHARS = 500`** —— 绕开 WorkManager `Data` 的 10 KB 限制（踩过坑）

✅ `work\SpeechToSubtitleTaskStore.kt:55`：`noBackupFilesDir/speech-to-subtitle/<workId>/` 下：
| 文件 | 作用 |
|---|---|
| `request.json` | 全部参数（encoder/decoder/joiner/tokens/vad/forcedAligner 路径、useVad、useTokenTimeline、输出目录、overwrite、addToAutoTranslate、disableVadForTxt） |
| `outcome-<i>.json` | 每个文件的最终结果 |
| `pending-<i>.json` | **写盘前先记 `digest = SHA-256 的 Base64`**，写完用 `recoverOutput()` 校验一致才算完成 |
| `log.txt` | 日志 |
| `acknowledged` | 用户已读标记 |

全部走 `AtomicFile.startWrite/finishWrite` 防半截文件。`readOutcome(index)` 让 Worker **跳过已完成文件**（逐文件续跑）。

✅ `TaskWorkScheduler.kt:27`：所有任务走 WorkManager 唯一名，`ExistingWorkPolicy.KEEP`（重复提交复用未完成任务）；`SPEECH_TO_SUBTITLE_WORK="speech-to-subtitle"`、`ASR_MODEL_WORK`、`GENERAL_MODEL_WORK`、`LLM_MODEL_WORK_PREFIX="download-llm-model-<optionId>"`；标签 `model-kind:`/`model-option:` 用于重试时还原参数；模型下载 `Constraints = NetworkType.CONNECTED` + `BackoffPolicy.EXPONENTIAL` 10s。

**与我们对比**：我们的「检查点」只有 `_sv_progress`（补车道 idx/total）和 `_mt_preview`，**没有 digest 校验**，也**没有 WorkManager 级去重**（重复点开始会起两份）、**没有前台服务类型声明**（后台被杀风险高）。

**「pending + digest」为什么值得抄**：手机杀进程时最糟糕的状态是「文件存在但内容只有一半」。有了 digest，重启后能明确判断「这个文件到底写完了没有」，可以安全重做或跳过。这个思路跟具体框架无关，**用在我们 shell 流程里也能做**（写前记 sha256 到 `.pending`，写完校验后重命名为正式文件）。
**优先级：高（P0）**。

### 3.8 模型管理：应用内下载器 vs 我们的网盘 + zip

✅ `work\ModelDownloadWorker.kt:31`：OkHttp（connect 30 s / read 5 min），进度 500 ms 节流；`ModelDownloadRetryPolicy.shouldRetry(error, runAttemptCount)` 决定 `Result.retry()`。

它把「**模型即资源**」做成了完整工程：列表（HuggingFace/ModelScope URL）→ 下载（WorkManager 可续、可退避）→ 校验 → 落盘到私有目录 → UI 显示占用/删除。

**与我们对比**：我们是 `asmr-models.zip`（1.55 GB，6 条目）打包进 assets，首次启动解压，缺模型时弹网盘链接（夸克，人工复制 `GHXq` 提取码）。**用户体验上我们明显更差**（用户要手动去网盘下 1.5 GB）。
**但**：我们这么做是因为模型经过 ASMR 微调，公网没有稳定直链。所以**不能简单照抄**。
**可借鉴点（中）**：至少把「网盘步骤」的人机摩擦降到最低（直达链接 + 一键复制 + 下载完成后自动校验大小/sha256 再认账）。
**优先级：中**。

### 3.9 人声分离（HTDemucs ONNX）—— 我们完全没有的能力

✅ `demix\VocalSeparationEngine.kt:31`：独立 ONNX 推理（`StemSplitio/htdemucs-onnx` 的 `htdemucs_fp16weights.onnx`）：
- 输入 `mix [1,2,343980]`、输出 `stems [1,4,2,343980]`
- 44.1 kHz 双声道，`SEGMENT=343980`（7.8 s），`STRIDE` 带 5 % 重叠
- `buildTransitionWindow` 线性交叉淡化累加（避免块边界爆音）
- `StreamingWavWriter` 边算边写盘（不把整段音频放内存）
- 可选 `chunkParallelEnabled` 最多 2 块并行
- `OrtSession` 设 ALL_OPT + `setMemoryPatternOptimization(false)` + CPU arena + intraOp 线程数（默认 6，`coerceIn(1..8)`）
- `validateModel` 校验输入/输出名
- Stem 索引 `VOCALS=3 / DRUMS=0 / BASS=1 / OTHER=2`

**对我们的意义**：ASMR 里常有 BGM/环境音盖住人声，**人声分离后再喂 ASR 能明显提准确率**。这是它比我们多出来的、**真正影响识别质量**的能力。
**成本**：需要额外下 ~200 MB 模型 + 定期算力（7.8 s 一块，重叠累加，实时率大概 0.3~1×）。
**优先级：中高（P2）**，且必须做成**可选开关**（默认关，因为会显著拖慢总时长）。

### 3.10 播放器 / 编辑器 / 聊天（简评，未深挖）

🔶 `player\` 75 文件 585 KB（含 10 个 `mpv\` 文件）——它内嵌 mpv 做视频播放与逐帧定位；`editor\` 41 文件 301 KB 做字幕编辑、`view` 10 文件 294 KB（含 `WaveformTimelineView.kt` 81 KB）做波形时间轴。
**这部分对我们价值低**：NihonSubs 定位是「一键出字幕」，不做编辑工作站。**明确不抄。**

---

### 3.11 媒体转码：ffmpeg 命令计划器（不是「拼一个字符串」）

✅ `MediaConvertCommand.kt:30` 是整个应用的转码核心，设计得像一个**编译器前端**：

- `plan(...)` 返回 `List<List<String>>`——**一条命令或两条命令**（双遍编码）。判断依据 `MediaConvertVideoSettingsSupport.usesTwoPass(format, options, source)`；第一遍输出到 `/dev/null` 只做分析，第二遍才写目标文件。
- `build(...)` 入参 13 个，把「输入源探测结果、目标格式、用户选项、可用像素格式、字幕轨、音频轨、封面、歌词、元数据、硬件编码器白名单」全部当作编译输入，输出 argv 列表（不是 shell 字符串，**天然免疫引号注入**）。
- **硬件解码白名单是有原因的**（源码注释原文）：

```kotlin
// MediaCodec decoders need 8-bit 4:2:0 input; 10-bit and 4:2:2/4:4:4 fail or silently truncate on many devices.
private val hardwareDecodable = setOf("h264","hevc","vp8","vp9","av1","mpeg4","mpeg2video")
private val hardwareDecodePixelFormats = setOf("yuv420p","yuvj420p","nv12")
```

- **硬件编码失败自动降级软件**：`usesHardwareEncoder(...)` 单独暴露给调用方，注释写着 `True when the plan runs a MediaCodec encoder, i.e. when a software retry is meaningful.`；`build` 里 `allowHardware=false` 时用 `softwareFallback(requestedVideo)` 换掉编码器。**即「先硬件试，失败自动重来一遍软件」**。
- **质量档位按编码器分别映射**（`quality(codec, options)`）：用户只看到「高/中/低/最低」四档，代码里映射成
  - `libx264/libx265/libvpx/libvpx-vp9/libaom-av1` → CRF 18 / 23 / 28 / 33
  - `libtheora` → 9 / 7 / 5 / 3（它的质量轴是反的）
  - 其他 → 2 / 4 / 8 / 12
  - 硬件编码器 → `null`（MediaCodec 不支持 CRF）
- 另有 `sampleRates` 的**稳定索引表**（`listOf(0,48000,44100,...)`，注释 `Keep existing indices stable; the video settings present these values in ascending order.`）——**索引即持久化的设置值**，改动顺序会让老用户的设置错位。这是「设置存 id 不存值」的经典做法。

**可借鉴点（中）**：「**argv 列表而非 shell 字符串**」和「**硬件失败自动软件重试**」两条，我们 `run.sh` 里 ffmpeg 调用是字符串拼接，且没有失败重试。
**优先级：中（P2）**。

### 3.12 合并/拆分（mux）：按容器选 muxer，按编码选音频扩展名

✅ `MediaMuxCommand.kt`：
- `videoMuxer(fileName, probeFormat)`：按扩展名决定 muxer（`when (fileName.substringAfterLast('.','').lowercase())`）
- `audioFormat(codecs)`：按音频编码列表返回 `MediaMuxAudioFormat(extension, muxer)`——**不是所有编码都能装进同一个容器**
- `merge(video, audio, output, muxer, source, ...)` / `splitVideo` / `splitAudio`：支持**从多轨文件里把视频轨和音频轨分别抽出来**

**与我们对比**：我们的软字幕封装（`ASMR_SOFTSUB=1` → `-map 0:v? -map 0:a? -map 1:s -c copy -c:s copy`）是**单条命令写死**，没有「按容器选 muxer / 按编码选扩展名」这层判断。这在 mkv 场景够用，但**换容器就会出错**。
**优先级：低**（我们只做 mkv）。

### 3.13 标签 / 封面 / 歌词编辑（ID3、Matroska、Ogg）

✅ 根包 `MediaTag*` + `library\*CoverReader`：`Id3CoverReader`、`MatroskaCoverReader`、`OggCoverReader`、`SoftwareMediaCoverReader` → **按容器格式分别实现封面读取**；`MediaConvertId3Lyrics.kt`(24 KB) + `Id3LyricsReader.kt`(13 KB) 处理「把字幕塞进 ID3 歌词标签」这件事，`MediaConvertAudioLyrics.usesSubtitleTracks(format)` 判断「这个音频容器是存 LRC 标签还是存字幕流」。

**与我们对比**：我们正是做 LRC 的（`fmt_lrc_ts` / `lrc_out_path`）。它比我们多想了一步：**同一个 LRC 可以写成独立文件，也可以嵌进 MP3 的歌词标签**。
**可借鉴点（低-中）**：给用户一个「LRC 写进音频标签」的选项，ASMR 用户用某些播放器时更方便。**优先级：低**。

### 3.14 媒体库 + 播放器：它 30 % 代码量的地方

✅ `library\`：`MediaLibraryDatabase` + `MediaLibraryRepository` + `MediaLibraryFileObserver`（文件系统变动自动入库）+ `MediaAlbumCatalog`/`MediaSingerCatalog`/`MediaFolderCatalog`（专辑/歌手/文件夹三种视图）+ `ListeningStatsStore`/`ListeningDay`（收听统计）+ `MediaPlaybackQueries`/`SharedMediaCache`。
✅ `player\` 75 文件 + `mpv\` 10 文件：内嵌 **mpv**（不是 ExoPlayer）做播放与逐帧定位。

**与我们对比**：完全不同的产品方向。**不抄**（见 4.3）。

### 3.15 本地 LLM 聊天 + 工具调用（它把 llama.cpp 用到了第二层）

✅ `chat\ChatBackend.kt`(18 处结构)：一套**多后端统一**的聊天客户端——SSE 流式解析（`readStreamingResponse`）、`StreamDelta`、`addReasoningParameters`、`deepSeekReasoningEffort(level)`、`retryAfterMs`（读 `Retry-After` 头退避）、`normalizeToolArguments`、`formatApiError`。
✅ `chat\LocalLlmBackend.kt`：把同一个接口接到本地 llama.cpp，`parseThinking(text)` 分离思考段。
✅ `chat\ChatTools.kt:9`：**本地工具调用**，内置两个 JSON-Schema 工具：
- `recent_chats`（最近对话/翻译任务摘要，limit 1..30）
- `conversation_search`（**FTS 全文检索**本地历史，返回 `conversation_id/title/role/position/snippet`）
注释原文：`Built-in local tools shared by the standalone chat and translation adapters.` —— **翻译适配器也能调这些工具**，也就是说它在翻译时可以把「以前翻过什么」当上下文检索出来。

✅ 历史库：`ChatHistoryDatabase` + `ChatHistoryMessageFtsEntity`（FTS 表）+ `ChatHistorySessionEntity`。

**可借鉴点（低-中）**：我们的翻译完全无状态（每句独立）。它的「**检索历史译文作为术语/风格参考**」是提升长片一致性的正经办法。**优先级：低**（但方向对，我们已经有术语表，可以扩展成「检索相似句」）。

### 3.16 网页翻译 / TTS / 转录对齐

✅ `translation\FoxletPageTranslation.kt:19`：**端侧网页翻译模型**（`PageTranslationModel`、`PageTranslationCatalog`、`LanguagePair.toPageModel()`、`download/delete/openPreview`，用 `Mutex` 管 catalog 与 inference 锁）。
✅ `TtsSettingsActivity.kt` + `TtsSection`：接系统 TTS 引擎做朗读。
✅ `TranscriptMatchViewModel.kt:53`：**转录对齐**——给「文本文件 + 音频文件」，把已有文本对齐到音频时间轴上（`selectText` / `selectAudio` / `start`，支持 `setLanguage` / `setFormat` / 输出目录 / VAD 模型可读性检查 `canReadVadModel`）。

**与我们对比**：`TranscriptMatch` 和我们 3.3 的强制对齐是同一个问题的两种解法。**如果将来要做「已有日文台本 + 音频 → 带时间的字幕」，它就是现成的参考实现**。
**优先级：低（P2，等有需求再看）**。

### 3.17 压缩包与文件管理（顺手一记）

✅ 根包 `Archive*` 10 个文件：`ArchiveExtractionRunner`、`ArchiveCompressionController`、`ArchiveConflictDialogController`（重名冲突）、`ArchivePasswordDialogController`（加密包）、`ArchiveProgressDialogController`、`ArchiveTestRunner`（解压前测试）、`ArchivePreviewViewModel`。
✅ `MainActivity.kt`(115 KB) 是**文件管理器**：目录浏览、批量重命名（`BatchRenameDialog` + `BatchRenameOrderDialog` + `RenamePatternField` + `BatchRenameHistoryDialog`）、图片预览与手势。

**可借鉴点（低）**：「**解压前先 ArchiveTestRunner 测一遍**」和「加密包先问密码」是减少「解压一半炸掉」的实用做法。**优先级：低**。

---

## 4. 逐项对比与移植清单

### 4.1 谁强在哪（不看功能多少，看真实影响）

| 项目 | 它 | 我们 | 判定 |
|---|---|---|---|
| 单文件出字幕速度（ASMR 30 s 样本） | 未测（模型不同，不可比） | 14.06 s（1.2.4 实测） | 我们自己的基线 |
| 翻译每句耗时（E2B vs Hy-MT2，同机） | — | Hy-MT2 1.83 s/句；E2B 11.3 s/句（见附录） | **我们现有选择是对的** |
| 长任务可靠性 | 检查点 + digest + WorkManager 去重 | 无 | **它强** |
| 暂停/续翻 | 安全断点回退 + 快照 | 暂停即整脚本，杀进程归零 | **它强** |
| 多文件并行翻译 | 多 KV 会话并行 | 串行 | **它强** |
| 模型免拷贝加载 | fd 直传 | 必须先拷 3.4 GB | **它强** |
| 死等超时 | binder 断开即失败 | 等 120 s 超时 | **它强** |
| ASMR 输出质量（拟声词/术语/LoRA） | 无（通用模型 + 可选 gemma） | 拟声归一 + 术语表 + v12a LoRA | **我们强** |
| 软字幕封装（mkv 内嵌） | 未见 | 已实现并整片验证 | **我们强** |
| LRC 输出 | 有（`SubtitleParser.toLRC`） | 有 | 平 |
| 人声分离 | 有（HTDemucs） | 无 | **它强** |
| 时间戳粒度 | token 级 / 强制对齐 / 补漏不重叠 | 段级（依赖 sherpa VAD） | **它强** |
| 模型获取体验 | 应用内下载 | 网盘手动 | **它强**（但我们受限于私有微调模型） |
| 吞吐调优（big-core 亲和/线程数/内存避 FUSE） | 有线程数钳制 | taskset + nice + 强制 2 线程（踩过 kernel panic） | **我们更懂这台机器** |

### 4.2 移植清单（按 ROI 排序）

#### P0 —— 立刻做，纯工程无风险

**P0-1 逐文件检查点 + digest 校验**
- 现状：`run.sh` 跑到哪算哪；App 只解析 `_sv_progress`/`_mt_preview`。
- 做法：每个输出文件写盘前生成 `<name>.pending.json`（记录目标路径、预期大小或 srt 行数、sha256），写完后校验一致，再重命名为正式文件并删除 pending。App 启动/续跑时先扫 pending：校验通过 → 认定完成；不通过 → 删除重做。
- 参考实现：`work/SpeechToSubtitleTaskStore.kt:55` 的 `pending-<i>.json` + `recoverOutput()`。
- 收益：89 分钟整片场景下，「杀进程 → 重跑」不再从 0 开始。

**P0-2 翻译批次边界 = 检查点，暂停回退到安全边界**
- 现状：暂停只影响 shell 循环，没有「本批是否翻完」的概念。
- 做法：`main.rs` 每完成一批（当前 batch=1 句，未来可 8 句）就把「已翻句数」写 `_mt_done`；暂停时先等当前批落盘再停；续跑时从 `_mt_done` 读起点。
- 参考：`AutoTranslateViewModel` 的 `checkpointTranslationForResume` + `SubtitleTranslationResumePolicy.resumeIndex`。

**P0-3 调用失败不要死等超时**
- 现状：`run.sh` 里 `server_alive` 轮询 + 120 s 中止。
- 做法：健康检查间隔内**真的发一个最小 /completion 请求**（我们已经在用 `/health`，但 llama.cpp 加载期会先返回 `{"error":"Loading model"}`，要区分）；curl 加 `--max-time 5` 并在连续 3 次失败后立刻报错退出，而不是等满 120 s。

#### P1 —— 值得做，需要改架构

**P1-1 多文件并行翻译（多 KV 会话或双 server）**
- 现状：串行。
- 最低成本版本：**起两个 llama-server 实例**（端口 18081/18082），各 `-np 1`，文件级分发。内存代价：Hy-MT2 1.1 GB × 2 ≈ 2.2 GB，设备 8 GB 可承受；E2B 3.4 GB × 2 不可行。
- 更彻底：JNI + `createSession` 多 KV（抄它的做法），但要重编 llama.cpp。

**P1-2 模型 fd 直传，免拷贝**
- 现状：网盘下的模型必须先拷进私有目录（v1.1.3 `copyModel()`）。
- 做法：Java 侧 `ParcelFileDescriptor.open(file, MODE_READ_ONLY)` 拿 fd，把 `/proc/self/fd/<fd>` 传给 llama-server 的 `--model`。（注意：这是子进程继承 fd，需要 `ProcessBuilder` 不关闭 fd 且 \`FD_CLOEXEC\` 未置位——比 Service 内传 fd 复杂，需要验证。）

**P1-3 时间戳补漏（subtractOccupiedRanges 思路）**
- 做法：ASR 段出来后，对「段间空隙 > 阈值」的区间再跑一次轻量 VAD，只有在检测到语音时才补充新段，且不与已有段重叠。

#### P2 —— 看需求，成本较高

**P2-1 人声分离（HTDemucs ONNX）**：可选项，默认关。需要 ONNX Runtime Android + ~200 MB 模型。
**P2-2 token 级时间戳 / 强制对齐**：需要模型 + 大量验证，ASMR 收益不确定。
**P2-3 应用内模型下载**：受限于我们的私有微调模型，只能做「网盘链接直达 + 校验」。

### 4.3 明确不抄

| 部分 | 理由 |
|---|---|
| 字幕编辑器 / 波形时间轴 / 内嵌播放器（player 585 KB + editor 301 KB + view 294 KB） | 我们是一键工具，不做工作站；这些是它 30 % 以上的代码量 |
| 多 ASR 引擎矩阵（Whisper/Parakeet/Qwen3-ASR） | 我们只需要日语，多引擎 = 多份模型与维护成本 |
| NNAPI/QNN/NPU 路线 | 我们已实测负优化（zipformer CPU 7 s vs NNAPI 36 s；SenseVoice 5 s vs 24 s），且 Google 已在 Android 15 弃用 NNAPI |
| WorkManager 本身 | 我们的 pipeline 是 shell，用 WorkManager 要整条重写；**但它的「检查点思想」要抄**（P0-1/P0-2） |

---

## 5. 附：E2B 真机实测（交接说明「E2B 三组数字」的补齐进度）

模型：`gemma-4-E2B-asmr-Q4_K_M.gguf`，3,416,120,096 B（PC 端已 ASMR 微调，LoRA 已合并进权重）。
设备：Redmi K30 Ultra（MT6885，8 GB），模型推送到 `/data/local/tmp/gemma-e2b.gguf`。

**速度（已测）**：`-c 4096 -np 1 -t 2`，无 taskset，`cache_prompt=true`，6 句不同台词：

| 指标 | 数值 |
|---|---|
| 模型加载 | 9 s |
| 每句 prompt 长度 | 235~238 token |
| **每句 prompt eval** | **10,082~10,386 ms（约 43 ms/token，23 tok/s）** |
| 每句生成 | 947~1,331 ms / 7~12 token（约 8.3 tok/s） |
| **合计** | **约 11.3 s/句** |
| 结束原因 | 6/6 `eos`（模板与停止串正确，无 thinking 泄漏） |

**质量（已看，6/6 正常）**：「主人，您不在的时候好寂寞啊」「总觉得好想见你」「主人您是纯情又很有魅力的那个人」「我正在祈祷工作能快点结束」「舔弄舔弄舔弄，舒服吗？」「请稍等一下，我现在就来」——**语气与拟声处理优于 Hy-MT2 的常见输出**。

**关键机制（已复现）**：同一句连发 4 次 → 第 1 次 `prompt_n=236 / 10,599 ms`，第 2~4 次 `prompt_n=5 / 291~370 ms`。**句子一变就整段重算**（日志里 `f_sim_best=0.940, f_keep=0.902` 但依旧全量 evaluate）。
⇒ 结论：E2B 的 11.3 s/句里，**10.5 s 是「每句重算 system 前缀」**，只有 1.1 s 是真正生成。

**对照（同机 Hy-MT2）**：`total time = 1,832 ms / 25 token`（含 ~230 token prompt）⇒ prompt eval 约 3 ms/token，比 E2B 快 14 倍。推断主因：hy.gguf 仅 1.1 GB 可常驻内存，E2B 3.4 GB 超过当时的可用内存（MemAvailable 2.19 GB / kill 残留后 3.5 GB），权重需从闪存反复读。

**前缀缓存为什么救不回来（已定案）**：分别用 `--cache-reuse 256` 与 `--cache-reuse 32` 重跑，服务启动日志在第 8.6 秒明确打印：

```
0.08.619.401 W srv load_model: cache_reuse is not supported by this context, it will be disabled
```

即**这个 llama.cpp 构建与该模型的组合不支持部分 KV 复用**（只支持「新 prompt 是旧 prompt 的完整延续」这一种），所以 system 前缀每句都要重算，`--cache-reuse` 参数被服务端直接忽略。日志里 `f_sim_best=0.940 / f_keep=0.902` 只是选 slot 的打分，不代表复用。

**换 4 线程 + big-core 亲和后的提升**：`taskset F0 -t 4` 把 prompt eval 从 26.01 ms/token 提到 **25.19 ms/token**（43 → 25 的差别主要来自这轮 drop_caches + 更少内存竞争，非线程数），单句合计约 **7.5~8 s**（6.0 s prompt + 1~2 s 生成）。仍远超交接说明的 4 s 放弃线。

**内存**：drop_caches 后 MemAvailable 3.68 GB，跑完 4 句降到 2.19 GB ⇒ 推理期常驻约 **1.5 GB** 之外的权重持续换页，这正是 prompt eval 只有 36~40 tok/s 的原因（Hy-MT2 1.1 GB 可完全常驻，同样 230 token 只要 0.7 s）。

**结论**：**E2B 在 K30U 上不可用**（单句 7.5 s+，无法通过参数/线程/缓存优化到 2.5 s/句以内）。它的质量确实更好（语气与拟声处理更自然），但代价是 5~6 倍时间。若要利用它的质量，唯一可行路线是「批量翻译摊薄 system 前缀成本」（附录 B）。

---

### 附录 B：E2B 批量 8 句（摊薄系统提示成本）实测

思路来自 PC 端 `light_translate.py:916-952`：一次 8 句带 `[序号]`，把 236 token 的 system 成本摊到 8 句上。
参数：`taskset F0 -t 4 -c 2048 -np 1`，drop_caches 后 MemAvailable 3.75 GB，8 句一次性请求，`n_predict=400`。

| 指标 | 数值 |
|---|---|
| prompt | 389 token / **10,629 ms**（27.33 ms/token，36.6 tok/s） |
| 生成 | 97 token / **10,549 ms**（109.9 ms/token，9.1 tok/s） |
| **合计** | **21,178 ms / 8 句 = 2.65 s/句** |
| 结束原因 | `eos`（`stop_type: eos`），未截断 |
| **峰值 RSS** | **3,721,048 kB ≈ 3.55 GB**（跑完 MemAvailable 只剩 2.26 GB） |
| 质量 | 8/8 全部正确、格式完整、无合并漏行 |

输出原文：
```
[1] 主人不在的时候好寂寞啊
[2] 总觉得好想见主人
[3] 主人真是纯情又很有魅力呢
[4] 希望工作能快点结束啊
[5] 舔舔，舒服吗？
[6] 等一下哦，我马上就来
[7] 在耳朵边低语，喜欢吧？
[8] 已经忍不住了
```

**判定**：批量把「每句 7.5 s」压到「每句 2.65 s」——**摊薄有效（2.8 倍）**，落在交接说明的「2.5~4 s 勉强可接受」区间。但：
- 仍比 Hy-MT2 单句 1.83 s 慢 45 %；按 90 分钟片 2000 句算，E2B 要 88 分钟，Hy-MT2 约 61 分钟（单句）或更短（批量）。
- **峰值 3.55 GB RSS** 在 8 GB 机器上很危险（现代 Android 的 lmkd 随时可能杀 `:llama` 进程）。
- 质量确实更好（8/8 通顺、语气自然、拟声词处理正确）。

→ **建议**：E2B 只作为「高精度模式」可选项，前提是我们先把翻译改成批量请求（这本身也是 P0-2 检查点的天然单位）。默认仍走 Hy-MT2 + LoRA。

---

*本文档随拆解推进持续更新。所有标 ✅ 的结论都能在 `H:\_asmr\_tsumugi\repo` 对应文件里复核。*
