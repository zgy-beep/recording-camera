# 架构与设计决策

本文件记录 `camera-core` 的实现结构与**为什么这样做**。改代码前先读这里，尤其是“不变量”一节。

## 1. 线程与协程模型

| 执行者 | 用途 |
| --- | --- |
| `Dispatchers.Main.immediate`（`CameraCore.scope`） | 状态流转、控制器编排、缩放 ticker、对焦超时 |
| `ContextCompat.getMainExecutor` | `takePicture` 回调、`Recording.start` 事件、Future 监听 |
| `Dispatchers.IO` / 其 Executor | 照片落盘 worker、相册/SAF 写入、日志读写、录像输出分配、验证与收尾 |
| CameraX 内部线程 | Camera2 会话与图像管线 |

约定：

- **所有 `CameraCoreState` 变更都在主线程**（`MutableStateFlow.update`），因此宿主可以直接读状态渲染。
- 阻塞 IO（`openAssetFileDescriptor`、`File.renameTo`、`DocumentFile` 查询）只在 IO 线程出现。拍前 journal 的同步 IO 目前仍在主线程，移出主线程是 P1 待办，且不得破坏“先持久记账再拍”的顺序。
- Controller 都持有 `scope`，**不自己创建 scope**：`CameraCore.close()` 立即返回，但只在已发起的照片保存与录像输出清理 Job 结束后取消共享 scope，避免清理协程被提前取消；宿主需要退出完成点时使用 `closeAndAwait()`。
- `ListenableFuture` 通过 `util/Futures.kt` 的 `awaitValue(timeout, operation)` 转为挂起调用，超时抛 `CameraError.Timeout`；`onResult` 用于必须回主线程的轻量回调。

## 2. 会话生命周期

```
IDLE ──open()──► OPENING ──CameraState.OPEN──► READY ──close()──► CLOSED
                    │                            │
                    │                            └──抢占/断开/错误──► INTERRUPTED
                    └──绑定/打开失败──► FAILED                         │
                                                                      └─最多 3 次退避重绑─► OPENING
```

`open()` 的固定顺序（顺序本身就是契约）：

1. `CameraSessionGate` 串行化 `open/switchLens/updateConfig`；`close()` 同步使当前 generation 失效。
2. 若正在录像 → `InvalidState`（重绑会杀掉 `Recording`）。
3. 分配新 generation，记录 `state.zoomRatio`（后面重绑要恢复）。
4. 旧快门边界停止接收新请求，并在 `unbindAll()` 前等待已接受拍照的传感器回调；跨重绑存活的保存队列此时不关闭。
5. 移除旧 CameraState observer，`detachControllers()` + `provider.unbindAll()` 释放旧会话。
6. `ProcessCameraProvider.getInstance().awaitValue(openTimeoutMillis)`。
7. `bindSession()`：能力读取 → 扩展解析 → 拍摄参数 → 防抖决策 → 启动 CameraState 观测 → 绑定 → 控制器装配，保持 `OPENING`。观测在本轮 `binder.bind()` 之前安装。
8. 只有当前代次收到属于本轮打开序列的真实 `OPEN` 才置 `READY` 并让 `open()` 返回成功。

同一个 `CameraInfo` 会跨重绑复用，CameraX 的异步 LiveData 转发可能重放上一代 `OPEN/CLOSED`。observer 收到通知时读取 `liveData.value`；`CameraStateMonitor` 在状态流离开 `OPEN` 之前不接受缓存 `OPEN`，首次真实打开前的无错误 `CLOSED` 不视为本代断开，真实打开后的 `CLOSED` 仍必须中断。提前订阅和这项状态机约束共同防止旧 `OPEN` 提前完成重绑，不使用固定延时掩盖竞态。

`CameraStateMonitor` 对任何状态类型携带的 `StateError` 都先进入中断映射：CameraX 重开时可能在 `OPENING` 中携带 `ERROR_CAMERA_IN_USE`，不能只处理 `ERROR` 类型。抢占映射为 `InUse`、意外关闭映射为 `Disconnected`、其他运行期会话错误映射为 `SessionLost`。一旦中断，旧代次后续 OPEN 也不能直接恢复 READY；必须重绑并重建控制器。可恢复错误按 250/500/1000 ms 最多重试 3 次，权限缺失和设备禁用不自动重试。

provider 等待与 CameraState OPEN 等待都有超时；CameraX 同步 `bindToLifecycle` 本身不能被 `withTimeout` 硬取消，本批不宣称同步 bind 有硬超时。关闭或超时后通过 generation、移除 observer 和 `unbindAll` 隔离迟到结果。手电 Future 同样携带会话代次。

`bindSession()` 中控制器创建顺序有意固定：`FocusController` 必须在 `binder.bind()` **之前**创建，因为它的 Camera2 会话回调要装到 Preview 用例上，晚一步就拿不到 AF_STATE。

`detachControllers()` 只关闭旧代次的 CameraX 快门边界并释放其引用；`PhotoSaveQueue` 由 `CameraCore` 持有，保存 worker 不随重绑关闭或重建。

## 3. 绑定降级链

`internal/CameraBinder.kt` 依次尝试：

1. Preview + ImageCapture + VideoCapture + ImageAnalysis
2. 去掉 ImageAnalysis
3. 再去掉 VideoCapture
4. 再去掉分辨率选择器（用 CameraX 默认预览尺寸）

每一步都**重新构建用例实例**（CameraX 用例不能跨失败重试复用），失败时 `unbindAll()` 清场。全部失败抛 `BindFailed(attempts, cause)`。
`BoundSession.useCases` 会如实反映最终绑定成功的那一组，宿主据此禁用不可用功能（`state.availableUseCases`）。

ImageAnalysis 的作用不是识别，而是**让非 ZSL 管线持续有请求在跑**，否则部分机型 AE/AF 会停滞。所以它由 `keepAnalysisStreamForAutofocus` 与扩展能力共同控制。

## 4. 能力读取与拍摄参数

`CameraCapabilitiesReader` 通过 `Camera2CameraInfo.getCameraCharacteristic` 直读 Camera2 特征（全部 `runCatching`，缺失即 `null`），产出 `CameraCapabilities`：

- `min/maxZoomRatio` ← `cameraInfo.zoomState`；`intrinsicZoomRatio` ← `intrinsicZoomRatio`（未知按 1x）
- `maxHardwareJpegPixels` ← `SCALER_STREAM_CONFIGURATION_MAP.getOutputSizes(JPEG)` 的最大像素数
- `opticalStabilizationSupported` / `continuousAutoFocusSupported` / `videoStabilizationSupported` ← 对应 `LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION`、`CONTROL_AF_AVAILABLE_MODES`、`CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES`

`CaptureProfileFactory.build()` 把用户意图（速度/均衡/画质、闪光、扩展）翻译成一个不可变的 `CaptureProfile`：

- ZSL 只在 `flash == OFF && isZslSupported && !qualityPriority && !extensionActive` 时开启（带闪光或扩展的 ZSL 不成立）。
- 速度模式才启用 OIS/高帧率；画质模式才要 HQ 降噪/锐化并禁用高帧率（两者互斥，这是硬件的真实约束）。
- `selectFrameRate()`：先过滤 `lower >= 30`，再按 `|upper - 目标|`、区间宽度、上限降序挑选 —— 同为 60fps 时优先**窄区间**（`60..60` 胜过 `30..60`），否则 AE 会在暗光下落回 30fps。

`internal/UseCaseFactory.kt` 把这些翻译成 CameraX builder 调用；只有 `!extensionActive` 时才挂 `Camera2Interop` 的捕获请求选项（扩展会用厂商配置覆盖这些值）。

`ConfigDiff` 只对实际读取点有效的配置走热更新：目的地、镜像、音频开关、录像限制与 timeout 在后续操作使用；`rotationSource` 替换活动来源并同步 Preview/ImageCapture，未录像时同步 VideoCapture。标准管线闪光变化、录像码率及其他绑定期参数必须经 `sessionGate` 串行化重绑；CameraX 1.5.3 无运行时 capture-mode/ZSL setter，不能仅修改 `ImageCapture.flashMode` 就宣称 ZSL 已修正。`setFlashMode()` 没有完成返回值，扩展管线由厂商策略接管闪光。

## 5. 拍照管线

```
capture() → PhotoSaveQueue.beginCapture（配额 + UUID + journal CAPTURED）
        → takePicture → 有界任务队列 → 单 worker → findExisting / PhotoSink.store
        → journal remove → 事件 PhotoSaved / RecoveredPhoto
```

不变量：

- **先持久记账再拍**。`journal.record` 在 `takePicture` 之前完成；临时文件与 journal 位于 `noBackupFilesDir/camera-core`，旧 `filesDir` 记录由 IO worker 迁移。拍前同步 journal IO 仍在主线程，列入 P1，不在本批伪装成已解决。
- **稳定标识与持久去重**。完整 capture UUID 写入显示名，journal 保存原目的地与 attempts。恢复先查询目标是否已经发布；命中则只清理临时文件和 journal，不再次写目标。语义是“至少一次处理 + 持久化去重”，不是端到端 exactly-once。
- **配额先占后放**。`PendingCaptureBudget.tryAcquire()` 失败直接返回 `QueueSaturated`。失败任务仍占用张数/字节配额，手动重试复用既有预留，不绕过上位限制；最多保存 3 次，最终失败明确上报并清理任务。
- **保存严格串行且有界**。`ArrayDeque` + 单 worker，入队任务都必须先取得配额，不再使用无界 Channel。保存队列随 `CameraCore` 跨重绑存活；journal 进程内共享，capture ID 的进程内认领阻止另一队列重复接管活跃任务。
- **失败路径不丢证据**。拍摄失败删除无效 `.part` 并清理 journal；可重试保存失败保留临时文件和记录。启动时先枚举 `.part` 候选，再重新读取 journal，只清理仍不被有效记录引用的孤儿，避免误删枚举期间新接收且已记账的照片；其他文件不动。
- `CameraCore.close()` 非阻塞，并等待照片/录像清理 Job 后才取消共享 scope；挂起 `closeAndAwait(timeoutMillis)` 用同一总预算先等已接受拍照的传感器回调，再等照片保存队列和录像 Finalize。超时强制关闭 worker，未完成任务保留供后续 owner 恢复；重绑只等待传感器回调，不提前关闭保存队列。
- journal 是带 tombstone 的 append-only TSV；当前格式 10 列（id/阶段/临时路径/显示名/时间戳/镜头/attempts/目的地类型/两个目的地参数），带 `\\ \t \n` 转义并兼容旧 6 列记录。压缩时才使用 `.tmp` + 重命名；无法读取的 journal 不阻塞新拍摄。

## 6. 变焦管线

```
宿主输入 ─┬─ zoomBy(scale)  → SmoothZoom.scaleBy  → 缓动
          └─ setZoomRatio(r) → SmoothZoom.snapTo   → 立即
                                     │
                          16 ms ticker (advance)
                                     │
                      变化 > submitEpsilon 才提交
                                     ▼
                    ZoomDispatcher: Channel(CONFLATED) → 单次在途 setZoomRatio
```

- `SmoothZoom` 用 `1 - exp(-dt/τ)`（τ=60 ms），**帧率无关**：10×16 ms 与 5×32 ms 落点一致，已由单测锁定。`dt` 上限 64 ms，防止卡顿后瞬移。
- `ZoomDispatcher` 取代原来的 32 ms 时间戳队列：`CONFLATED` 保证只保留最新值，`withTimeoutOrNull(150)` 保证硬件 Future 悬挂时 worker 也能继续。硬件异常局部计入 `failedCount`，取消异常继续抛出；成功/失败/超时通过 `onResult` 回报。`ZoomController.submittedRatio` 只在成功后确认，失败、超时和 detach 后允许重试最新值，不自动无限重试。
- 只有绝对输入（滑杆、按钮、恢复上次倍率）允许 `snapTo`；相对输入（捏合）必须缓动，否则手感是“跳变”。
- 状态发布有 `publishEpsilon = 0.002` 的死区，避免每帧都触发宿主重组。

## 7. 对焦管线

`FocusController.focusAt(x, y, size)`：

1. 分配 `generation++`，取消上一次的 `CompletableDeferred` 与超时任务（旧请求结果直接作废）。
2. `FocusOperations` 隔离 CameraX final 类型：`cancelFocusAndMetering()` 后再 `startFocusAndMetering(...)`，连续两次对焦不排队积压硬件 Future。
3. `FocusMeteringAction` 用 `FLAG_AF | FLAG_AE`，CameraX 自动取消窗口为 **5 s**，本地硬超时为 **6 s**。
4. CameraX Future 只投递结果；Camera2 回调只把 AF 状态和接收时 generation 打包进 `Channel(CONFLATED)`。所属主线程 scope 消费后才检查代次、运行 tracker 并 settle。
5. 新相机会话没有 AF 基线时，首个缓存终态不能完成新请求；同一请求内，扫描态或相对基线的状态变化才使终态可信。`reset()` 保留当前会话的 `lastState`，attach/detach 重置基线。
6. 调用方取消继续抛出 `CancellationException`，并清理 pending、取消硬件操作、恢复 Idle；close 同时关闭 AF worker。

`FocusAfTracker` 拒绝恒定焦点设备重放的陈旧 `FOCUSED_LOCKED`。`FocusController.captureCallback` 通过 `Camera2Interop.Extender.setSessionCaptureCallback` 挂在 Preview 用例上，它不做状态机或 Future 阻塞工作。

## 8. 录像管线

```
start() → 返回“已接受” → Preparing → 后台 Executor 分配输出
        → 主线程 prepareRecording → start(executor) → Start/Status → Recording
        → stop() → Finalizing → Finalize → IO 验证 → 发布或隔离
```

- `start()` 的 `Result` 只表示请求已接受；准备失败、CameraX Start 和保存结果通过状态/事件观察。Preparing 阶段允许停止或关闭，handle/output 尚未创建也走同一收尾路径。
- `VideoStabilizationPolicy`：防抖只在设备支持时开启；请求 `HIGHEST/UHD` 时画质压到 **FHD**、帧率压到 **30**。`REQUIRE` 不可满足时返回 `Unsupported`；其余请求画质从 `decision.quality` 向下、再向上回退，范围不超过 FHD，不再固定 FHD/HD/SD。
- 帧率仅使用设备公布的真实区间，优先窄区间。文件/MediaStore 输出预检目录、挂载与基础空间，SAF 只以实际 Provider 结果为准。错误区分 `StorageUnavailable`、`StorageInsufficient`、一般写入失败和 grant 撤销。
- 分配默认 10 s 软超时，不能硬取消阻塞的同步 Provider；`AtomicBoolean` 决定正常消费或迟到清理，迟到输出回滚，失败则尝试隔离。recording generation 隔离旧 Finalize，不得清理或发布新代次。
- `Finalize`、重复 `stop()`、看门狗和关闭统一进入幂等 `finish()`。看门狗只武装一次；15 s 超时关闭 recording、隔离输出并允许后续录制。输出清理取消异常必须继续传播。
- 同步 `close()` 不等待，公开 `CameraCore.closeAndAwait(timeoutMillis)` 以统一总预算依次等待已接受拍照的传感器回调、照片保存队列 draining 和录像 Finalize。清理 Job 完成后才取消共享 scope；超时强制清理不会把未完成照片记录当作已保存。
- `AllocatedVideoOutput.finalize()` 只在验证通过后发布；`quarantine()` 返回隔离位置，并由 `QuarantinedVideoStore` 持久记录原目的地。MediaStore 发布更新、SAF 描述符关闭/隔离失败都显式上报，隔离残片不发送 `VideoSaved`。
- `ERROR_NONE`、时长/文件上限、满盘和真实编码失败分别分类；达到上限不删除有效素材。时长/文件上限由 `Status` 驱动，停止后补发 `VideoAutoStopped(reason)`。

## 9. 存储抽象

`PhotoSink` 提供 `store(source, displayName, lens, capturedAtMillis)`、按稳定显示名查询成品的 `findExisting(...)` 和 best-effort `discard(photo)`。`findExisting` 的默认实现返回 `null`，保持既有自定义实现兼容；内置三种实现均支持目标查询：

- `InternalPhotoSink`：`filesDir` 内 `renameTo`（同分区原子），返回 `file://` 而非 `content://`，宿主需要自己配 `FileProvider`。
- `GalleryPhotoSink`：API 29+ 走 MediaStore（`RELATIVE_PATH` + `IS_PENDING` 1→0）；更早版本写 `Environment.getExternalStorageDirectory()` 后 `MediaScannerConnection.scanFile`。重投时只接受已发布且非空的目标，并清理同名 stale pending。
- `DocumentTreePhotoSink`：只用 `DocumentsContract`（不引 `documentfile` 依赖），在 tree 下找/建子目录再建文档；查询已发布目标并清理同名空残片。

尺寸通过 `BitmapFactory` 的 `inJustDecodeBounds` 读取（不解码像素），视频大小/SavedPhoto 字节数来自实际写入结果的 `openAssetFileDescriptor().length`。

## 10. 状态、事件与事实来源

- 一个 `CameraCoreState`（不可变 data class）：`status/lens/capabilities/availableUseCases/zoomRatio/zoomRatioRange/focus/flashMode/torchEnabled/activeExtension/photo/video/lastPhoto/lastVideo/error`。
- 控制器拿到的是 `CoreStateSink`（`current / update / emit`），不是 `CameraCore` —— 这样控制器之间不互相引用，也便于单测。`projectEvent()` 是门面与 fake 共用的状态投影：成功事件更新 `lastPhoto/lastVideo`，拍照/录像/会话失败更新 `error`。
- `StateFlow` 只保留当前实例的最新状态，可以合并中间值。`lastPhoto/lastVideo` 是易失的最近成品投影，`error` 是最近失败而非错误历史；进程重启后都不能当作恢复数据源。
- `events` 固定为 `replay = 0`、32 条缓冲、`DROP_OLDEST + tryEmit`。它是即时通知，不保证每个事件送达；无订阅者即丢弃，慢订阅者会丢旧事件。不能用挂起发送或无界协程积压伪装可靠投递。
- 成品在成功事件之前已经写入目标，实际目标是成品事实来源；照片 journal 只负责未完成任务恢复，成功后移除。核心不维护完整成品索引或默认 outbox，需要完整历史的宿主自行持久化或查询目标，并在重启后创建新核心恢复未完成任务。
- 变焦的窄更新（只改 `zoomRatio`）是刻意的：全量 `publish()` 会让每一帧重组整个画面。

## 11. 测试地图（153 个 JVM 单测，2026-11-23 实际执行）

| 文件 | 锁定的行为 |
| --- | --- |
| `zoom/SmoothZoomTest` | 缓动曲线、dt 上限、帧率无关、范围夹取 |
| `zoom/ZoomDispatcherTest` | latest-wins、看门狗、硬件异常后继续消费、成功确认与 close 拒收 |
| `zoom/ZoomMathTest` | 倍率与线性位置的对数映射 |
| `focus/FocusAfTrackerTest` | 陈旧锁焦拒绝、扫描态校验、reset 保留基线 |
| `focus/FocusControllerTest` | AF/Future 只投递、会话基线、旧代次、5/6 s 窗口、硬件失败及调用方取消 |
| `storage/PendingPhotoJournalTest` | 转义往返、阶段推进、损坏日志处理、目的地与 attempts 持久化 |
| `storage/QuarantinedVideoStoreTest` | 跨 Core 索引读取、显式删除、删除失败保留记录 |
| `photo/PhotoSaveQueueTest` | 跨 owner 去重、发布后崩溃窗口、重试与配额、孤儿清理、迁移及有序/超时关闭 |
| `photo/PhotoCaptureControllerTest` | 已接受传感器请求 draining、同步失败、关闭超时与调用方取消 |
| `photo/PhotoTargetSizeTest` | 宽高比匹配、硬件上限等比夹取、偶数尺寸 |
| `photo/JpegPolicyTest` | 画质优先级 100 / ZSL 95 / 默认 98、覆盖优先 |
| `photo/PendingCaptureBudgetTest` | 张数与字节双闸门、释放不为负 |
| `video/VideoStabilizationPolicyTest` | 包络降级到 FHD/30、REQUIRE 不可满足 |
| `video/VideoCaptureQualityPolicyTest` | 码率、真实公布帧率区间和防抖质量顺序 |
| `video/VideoRecordingControllerTest` | Finalize 缺失/重复/迟到、Preparing 停止、Provider 软超时及迟到回滚、存储故障与隔离 |
| `video/StorageErrorPolicyTest` | 空间/挂载预检、errno、grant 撤销映射 |
| `util/MediaNamingTest` | 命名格式、字典序＝时间序、同毫秒去重 |
| `internal/CaptureProfileFactoryTest` | ZSL/闪光/扩展/画质组合、帧率挑选 |
| `internal/ConfigDiffTest` | 码率、闪光/ZSL、旋转源和其他配置的真实生效点 |
| `internal/CameraStateMonitorTest` | 真实 OPEN、缓存 OPEN/CLOSED 重放、旧代次隔离、中断映射和有限退避 |
| `internal/CameraSessionGateTest` | 会话操作互斥、close 使迟到操作失效 |
| `internal/CoreStateProjectionTest` | 会话/媒体失败投影到最新状态，非失败通知不改写状态 |
| `internal/CoreEventFlowTest` | 无订阅者不重放、慢订阅者溢出后保留最新 32 条 |
| `CameraCoreApiContractTest` | 公开 JVM 签名、统一关闭、隔离 API、错误可恢复性与 Java 互操作最低护栏 |

共享 `testing/FakeCoreStateSink` 与门面使用同一 `projectEvent()`，统一状态与事件观测；Controller 和照片保存队列的 IO 调度器与所属 `runTest` 使用同一个 `TestScheduler`，超时和看门狗使用虚拟时间，不用 `Thread.sleep()` 等待异步结果。

设备测试位于 `src/androidTest`：`P0DeviceSmokeTest` 覆盖真实录像、MediaStore 发布和残片恢复；`P0CaptureRebindTest` 每组 5 张立即重绑，共 50 张，并验证已接受拍照后的有序关闭；`P0SessionDeviceTest` 覆盖真实门面的并发打开/镜头切换、打开中同步关闭和录像中拒绝重绑；`P0ProcessDeathTest` 使用测试 APK 的 `:p0Crash` 独立进程和真实磁盘 journal，在私有文件、MediaStore 或独立测试 Provider 的 SAF 照片已发布但未清账时 kill 进程，再由重启后的新进程与 `CameraCore` 验证按稳定 ID 去重恢复。journal 的 `create()` 共享与活跃 capture 认领仍是进程内边界，测试通过独立磁盘实例核对清账，不把它解释为跨进程互斥锁。`P0ProviderDeviceTest` 使用测试 APK 的 `:p0Provider` 独立进程 `DocumentsProvider`，通过真实 `DocumentsContract` 注入打开拒绝和有界阻塞，分别检查 `PermissionMissing`、10 秒分配软超时、文档回滚、写入 fd 关闭及同一 Core 恢复可播放录像；该夹具不代表系统 SAF 持久授权真实撤销。`P0SoakTest` 必须显式传入 `soakSeconds`，逐段检查视频轨道、记录实际分辨率/帧率和 fd 趋势，并删除已验证分段。CameraX Finalize 后 `Recorder` 可继续持有编码器，fd 静默也不代表资源已经释放；因此在每段停止前的活跃编码阶段于 10 秒上限内等待 fd 连续 1 秒波动不超过 2，相对首段的允许增长仍为 32。关闭后另等 fd 在 10 秒内回到相对打开后同一预算并静默，避免把异步回收误报为释放完成。统一入口是 `scripts/verify-p0.sh` 的 `device` / `soak <seconds>`。2026-11-24 Pixel 9 配置的 API 36 模拟器的 14 个短时设备场景通过（XML 共 15 项，0 失败、0 错误），默认 `device` 中显式 soak 1 项跳过；65 秒短耐久完成 3 段，fd 为 158→156→155。额外连续三轮 50 张／10 次重绑专项也通过。首次两小时请求在第 29 次即时 fd 采样时失败。2026-11-17 新观测点的 240 秒／7 段定向复测通过，活跃 fd 为 186–192，关闭后为 110（打开后为 107）。随后完整 7200 秒重跑完成 192 段，全部轨道验证并删除；活跃 fd 为 283–302（首段 301），关闭后为 210（打开后为 218），实际输出均为 720×1280、7–12 fps。同次 6 项设备测试 0 失败、0 跳过，两小时模拟器开发阻断通过；8 小时耐久和实体机验收仍未完成。

仍未通过验收：跨应用/实体机相机抢占后的断开与有限退避恢复、绑定降级路径、厂商 Camera2/3A 行为、系统 SAF 持久授权真实撤销、满盘、存储拔出、MediaStore 发布更新失败、真实传感器拍摄或录像中的进程死亡、真实断电，以及中低端和高端实体机性能。`P0CameraInterruptionDeviceTest` 已在模拟器验证同进程 Camera2 竞争客户端导致的 `InUse` 中断、释放后自动恢复和同一 Core 可播放录像；私有文件、MediaStore 和独立测试 Provider 的 SAF 照片的已发布未清账恢复窗口（含实际宽高和字节数）以及独立进程测试 Provider 的故障回收也已验证，但均不代表上述剩余场景已覆盖。

## 12. 后续可扩展点

- 曝光补偿（`CameraControl.setExposureCompensationIndex`）与测光区域。
- 变焦的 `setLinearZoom` 曲线（当前用倍率线性缓动，广角端手感偏快）。
- 录像期间切镜头（CameraX 1.4+ 支持 `CameraEffect`/`CameraInfo` 组合，但需要重绑与 `Recording` 迁移）。
- 多帧合成/夜景的软件管线（当前只透传厂商扩展）。
