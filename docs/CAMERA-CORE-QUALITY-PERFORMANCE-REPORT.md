# Camera Core 稳定性、性能与速度审计及执行报告

> 初次审计：2026-11-03；最近修订：2026-11-20。
> 范围：`:camera-core` 的会话生命周期、拍照、录像、存储、变焦、对焦与测试体系。
> 核心基准：**稳定优先，性能以持续运行资源表现为准，快速以真实操作耗时为准。**
> 非目标：不讨论 UI，不在本轮引入 HEVC、UltraHDR、物理多摄等扩展能力。
> 当前基线：CameraX 1.5.3、minSdk 24、compileSdk 36。
> 方法：源码审计 + JVM/fake 测试 + Pixel9_API36（API 36）模拟器 instrumentation。已有模拟器结果，但尚无实体机结果，不能据此推断厂商兼容性、温升、画质或发布稳定性。

---

## 0. 执行摘要

当前架构方向可以保留：单会话绑定多个 UseCase、统一变焦/对焦所有权、不可变状态、类型化错误、照片先记账再拍摄、保存串行化。这些设计有利于响应速度和功能一致性，不需要重写整套相机管线。

当前影响三个核心目标的主要问题是：

1. **稳定**：录像收尾、相机会话状态、照片恢复和关闭流程仍存在卡死、泄漏、重复保存或错误发布素材的风险。
2. **性能**：默认多路流、主线程存储 IO、照片双写和偏激进的录像默认配置可能增加主线程、内存带宽、编码器与存储压力。
3. **快速**：打开、拍照、开始录像、停止录像和重绑都有可优化路径，但目前没有统一埋点和真机 p50/p95，不能预设收益。

本报告将工作严格分成三层：

> **P0：稳定性发布阻断项 → P1：建立性能基线并治理明确开销 → P2：只优化已经测量证明的速度瓶颈。**

行车分段循环、空间回收和素材保护是后续产品核心能力，不与 P0 修复或性能实验混为一批。HEVC、UltraHDR、物理多摄、严格无缝分段不进入近期路线。

---

## 1. 目标定义与证据边界

### 1.1 三个核心目标

| 目标 | 在本项目中的含义 | 不应使用的替代指标 |
|---|---|---|
| 稳定 | 无崩溃、无 ANR、无永久卡死；素材不错误发布；异常后可恢复；队列、fd、pending 不无限增长 | 仅在正常路径运行成功 |
| 性能 | 长时间运行时 CPU、内存、线程、存储、编码器和热状态可持续，无无界积压 | 单次跑分、只看瞬时预览帧率 |
| 快速 | 从真实操作到真实完成节点的 p50/p95 可接受，且无静默降级 | 用动画或缩略图掩盖实际保存延迟 |

### 1.2 结论分类

- **代码事实**：可由当前源码直接确认。
- **机制推断**：依据 Camera2/CameraX、协程和存储行为推导，影响程度需要真机验证。
- **实测项**：必须依靠真机、tracing、码流工具或耐久测试取得。

`docs/UPGRADE-ROADMAP.md` 可作为完整技术 backlog。本文是收敛后的执行基线；其中的固定毫秒收益和未实测画质结论都不能作为发布承诺。

---

## 2. P0：稳定性发布阻断项

以下问题没有完成前，不应通过增加画质选项或新采集能力扩大测试面。

### 2.1 录像收尾、关闭和残片发布

**2026-11-03 本批已落地（源码 + JVM fake 验证）**：

1. Finalize、主动停止、会话关闭和超时统一进入幂等 `finish()`：`camera-core/src/main/java/com/recordingcamera/core/video/VideoRecordingController.kt:344`。
2. 每次录制使用 recording generation；重复或迟到的 Finalize 不得清理、失败或发布下一代录制。
3. 看门狗只武装一次；超时后关闭 recording、隔离输出并允许再次录像，不再只把状态改回 `Idle`。
4. 同步 `close()` 不在主线程等待 Finalize；输出验证与收尾在 IO 调度器执行，Controller 内部挂起 `closeAndAwait(timeout)` 覆盖有序等待和总超时。
5. `CameraX` final 类型由最小 `VideoRecordingGateway` 隔离；fake 测试覆盖 Finalize 缺失/重复/跨代迟到、同步关闭和有序关闭超时。
6. 发布前通过 `MediaExtractor` 验证视频轨道；不可播放文件进入 `quarantine()`，不发送正常 `VideoSaved`，也不清除 MediaStore `IS_PENDING`。
7. `ERROR_NONE`、时长/文件上限、满盘和真实编码失败分别处理；有效素材不因达到上限或满盘被直接删除，满盘错误使用 `StorageInsufficient`。
8. MediaStore 发布更新失败、SAF 描述符关闭/隔离失败不再被静默吞掉。

**本批验证**：`VideoRecordingControllerTest` 10 例；完整 JVM 单测 102 例通过。该结果不证明真实 CameraX 回调、厂商封装器、MediaStore/SAF 或断电恢复行为。

**2026-11-06 核心补齐（源码 + JVM fake 验证）**：

- 输出分配移出主线程，`Preparing` 可停止/关闭；分配默认 10 s 软超时，迟到输出回滚或隔离。SAF 的同步 Provider 调用不能被协程超时硬取消。
- 区分存储不可用、满盘、一般写入失败、SAF 授权撤销和分配超时；文件/MediaStore 做基础空间与挂载预检，通用 SAF Provider 不宣称可可靠预查剩余空间。
- `QuarantinedVideoStore` 在 `noBackupFilesDir/camera-core/quarantined_videos.tsv` 持久保存原目的地与隔离位置；新增 `listQuarantinedVideos()` / `deleteQuarantinedVideo(id)`，删除失败保留索引。
- 新增 `P0DeviceSmokeTest`，用于真实 CameraX 录像、`MediaExtractor` 轨道验证、MediaStore 非 pending/非空发布和私有残片跨 Core 恢复；设备测试 APK 已编译，**没有连接真机执行**。

**仍需后续完成**：

- 对外 `CameraCore.closeAndAwait()` 已统一接入已接受拍照的传感器回调、照片保存队列和录像 Finalize draining，当前契约见 §2.8；同步 `close()` 仍保持非阻塞。公开门面的并发关闭和强制清理后的真实资源状态仍需 instrumentation/真机验收。
- MediaStore 隔离行保持 pending；进程重启后必须查询持久隔离索引，不能把 pending 行当正常成品。
- 真实 SAF fd 计数、授权撤销、无响应 Provider 和 MediaStore 更新故障注入仍需真机执行；两小时模拟器结果见 §2.8，8 小时发布耐久和实体机录像尚未通过。
- 不新增 `VideoPartialSaved` 来掩盖验证或持久恢复语义；如需该事件，必须单独评估公开 API 兼容性。

### 2.2 会话真实状态、串行化与恢复

**2026-11-04 本批已落地（源码 + JVM fake 验证）**：

1. `CameraStateMonitor` 订阅 `cameraInfo.cameraState`，只有当前代次收到真实 `OPEN` 才进入 READY，`open()` 成功不再只表示绑定返回。
2. 新增 `CameraStatus.INTERRUPTED` 和 `CameraError.SessionLost`。占用映射为 `InUse`，意外关闭映射为 `Disconnected`，禁用映射为 `CameraUnavailable`；权限缺失和禁用不自动重试。
3. `CameraSessionGate` 串行执行 `open/switchLens/updateConfig`；同步 `close()` 立即使当前代次失效，后续挂起操作拒绝执行。每次重绑分配 session generation。
4. CameraState、绑定返回和手电 Future 校验代次；重绑、失败和关闭移除 CameraState observer。中断后旧代次即使再次 OPEN 也不能直接恢复 READY，必须重绑并重建控制器。
5. 可恢复中断按 250/500/1000 ms 最多重绑 3 次，宿主主动发起会话操作会取消自动恢复。
6. `close()` 捕获 provider 局部变量后异步 `unbindAll()`，不再因先置空而跳过解绑。
7. provider 等待与真实 OPEN 等待使用 `openTimeoutMillis`。**CameraX 同步 `bindToLifecycle` 仍不能被 `withTimeout` 硬取消，本批没有宣称整个 bind 有硬 deadline**；绑定返回后的代次检查会解绑并拒绝迟到结果。

**本批测试**：新增 `CameraStateMonitorTest` 6 例和 `CameraSessionGateTest` 2 例，复用 `testing/FakeCoreStateSink`，异步测试统一使用共享测试调度器和虚拟时间；`CameraCoreApiContractTest` 覆盖新增错误及其可恢复性。测试证明策略、代次隔离和互斥边界，不证明真实 CameraX 绑定或设备恢复。

**2026-11-04 实际验证**：`:camera-core:assembleDebug`、`:camera-core:testDebugUnitTest`、`:camera-core:lintDebug` 与 `:camera-core:assembleRelease` 均通过；110 个 JVM 单测，0 失败、0 跳过；lint 0 error、11 warning。未执行 instrumentation 或真机测试。

**兼容性与剩余验收**：

- 新增公开 `INTERRUPTED` 枚举值与 `SessionLost` 分支可能破坏宿主 exhaustive `when`，按项目版本规则属于 **MAJOR 级源码兼容影响**；现有 JVM 方法签名、默认配置和依赖未变。
- Pixel9_API36 模拟器已验证 `open/switchLens/open` 并发请求串行完成、打开中同步 `close()` 非阻塞且迟到操作失效，以及同进程竞争 Camera2 客户端导致的 `InUse` 中断、释放后自动恢复和可播放录像；跨应用优先级、实体机抢占/断开和厂商行为仍需真机验收，不能用 fake 或模拟器局部场景宣布 P0 会话项已完全退出。

### 2.3 照片保存所有权与崩溃去重

**2026-11-04 本批已落地（源码 + JVM fake 验证）**：

1. 新增 `photo/PhotoSaveQueue.kt`，保存 worker、配额和失败任务随 `CameraCore` 存活，重绑只替换轻量 `PhotoCaptureController`，不再重建 worker 或重新恢复同一 journal。
2. journal 按存储路径在进程内共享，capture ID 使用进程内认领；另一队列 owner 不能接管仍在保存的相同任务。语义是**至少一次处理 + 持久化去重**，不是仅凭内存锁宣称 exactly-once。
3. 每次拍摄使用稳定 UUID，完整 ID 写入输出显示名；journal 同时持久化原目的地与 attempts。恢复先通过 `PhotoSink.findExisting()` 核对已发布目标，存在则补清临时文件和 journal，不再次 `store()`。
4. 私有文件、MediaStore、旧式公共目录和 SAF 均实现目标查询；MediaStore 只接受非 pending 且非空的行，重投前清理同名 stale pending；SAF 清理同名空残片。
5. 拍摄失败清理临时文件与 journal；保存失败保留证据并继续占用配额，手动重试不绕过上限。最多尝试 3 次，最终失败会发类型化错误并清除任务，避免无限重试和失败队列无界增长。
6. 新中间文件和 journal 位于 `noBackupFilesDir/camera-core`；启动时在 IO worker 迁移旧 `filesDir` 记录。孤儿清理先枚举 `.part` 候选，再重新读取 journal，避免把枚举期间新接收且已记账的照片误删；只删除仍不被有效记录引用的文件。
7. 新增公开 `CameraCore.closeAndAwait(timeoutMillis)`，统一等待录像 Finalize 与照片 draining；同步 `close()` 仍非阻塞。当前实现按同一总预算先等已接受拍照的传感器回调，再等保存队列和录像 Finalize（见 §2.8）。超时返回 `false`、强制关闭 worker 并保留未完成任务供后续恢复；调用方取消不会取消共享关闭操作。

**本批测试**：`PhotoSaveQueueTest` 10 例覆盖跨 owner 去重、发布后 journal 未清理的恢复窗口、重试上限、失败配额、孤儿清理及目录枚举期间新拍照的竞态、有序关闭、超时接管、拍摄失败和旧目录迁移；`PendingPhotoJournalTest` 增至 6 例并覆盖目的地/attempts 持久化，`CameraCoreApiContractTest` 增至 11 例，覆盖统一关闭及 `PhotoSink.findExisting` 的默认方法兼容性。

**2026-11-04 实际验证**：`:camera-core:assembleDebug`、`:camera-core:testDebugUnitTest`、`:camera-core:lintDebug` 与 `:camera-core:assembleRelease` 均通过；121 个 JVM 单测，0 失败、0 跳过；lint 0 error、11 warning。未执行 instrumentation 或真机测试。

**兼容性与剩余验收**：

- 新增 `closeAndAwait` 与带默认实现的 `PhotoSink.findExisting` 属于向后兼容新增能力；既有 JVM 方法签名、配置构造和依赖未变。新照片的显示名包含完整 capture UUID，这是可观察的文件命名变化。
- 2026-11-24 `P0ProcessDeathTest` 已在模拟器验证私有文件、MediaStore 和独立测试 Provider 的 SAF 照片“目标已发布、journal 未清账”窗口的真实进程 kill、新进程恢复与持久去重；真实传感器拍摄中进程死亡、真实断电、MediaStore/SAF 查询故障以及系统 SAF 持久授权撤销仍未覆盖，不能据此宣称跨进程并发恢复或全部目的地异常已验收。
- 拍前 journal 的同步 IO 仍在主线程，本批保持“先持久记账再拍”的顺序，没有把它提前伪装为完成；移出主线程属于 P1，必须另做异步时序改造和回归。

### 2.4 成品记录与事件语义

**2026-11-05 本批已落地（源码 + JVM 契约验证）**：

1. 明确持久边界：照片 journal 只记录未完成任务，成功后移除；已发布照片/录像的实际目标是成品事实来源。核心不维护完整成品目录，也不默认引入持久 outbox。
2. `CameraCore.state` 是进程内可合并的最新状态。`lastPhoto` / `lastVideo` 只表示当前核心实例的最近成品，不是重启后的完整恢复来源；`error` 现在同时投影会话、异步拍照和异步录像失败，事件被遗漏后仍能读到最近失败。
3. `CameraCore.events` 明确为 `replay = 0`、32 条缓冲、`DROP_OLDEST + tryEmit` 的即时通知。无订阅者不重放，慢订阅者会丢旧事件；不把 SharedFlow 或额外协程积压当作可靠存储。
4. 门面与 fake 共用 `projectEvent()`，避免测试状态投影与真实实现漂移；`createCoreEventFlow()` 集中固定事件流配置。
5. 宿主需要完整媒体历史时，自行持久化 `SavedPhoto` / `SavedVideo` 或查询目标；重启后创建新 `CameraCore` 并恢复未完成任务，不依赖事件重放。

**本批测试**：`CoreStateProjectionTest` 2 例覆盖失败状态投影和非失败通知不变异；`CoreEventFlowTest` 2 例通过真实 SharedFlow 验证无订阅者不重放、慢订阅者缓冲溢出后保留最新 32 条。测试不证明真实 Android 生命周期、宿主索引或进程死亡行为。

**2026-11-05 实际验证**：`:camera-core:assembleDebug`、`:camera-core:testDebugUnitTest`、`:camera-core:lintDebug` 与 `:camera-core:assembleRelease` 均通过；125 个 JVM 单测，0 失败、0 跳过；lint 0 error、11 warning。未执行 instrumentation 或真机测试。

**兼容性与边界**：没有新增/删除公开成员、事件分支或依赖；`state.error` 现在包含异步媒体失败，属于向后兼容的稳定修复，但其“最近失败”语义不能当作完整错误日志。共享即时通知仍可能丢事件，这是公开契约，不再宣称可靠投递。

**仍需验收**：宿主索引落库与重启对账、后台/前台切换时订阅生命周期，以及系统 SAF 授权撤销等异常后的目标查询。2026-11-24 已在真实门面验证私有文件、MediaStore 和独立测试 Provider 的 SAF 照片进程死亡后目标查询和 `RecoveredPhoto` 恢复，SAF 恢复结果包含实际宽高与字节数；这不代表宿主持久索引、系统 SAF 异常、录像恢复或所有错误状态均已完成端到端验收。

### 2.5 配置正确性

**2026-11-06 核心已修复，真机待验收**：

- `video.bitRate` 明确需要重绑，不再把只改 config 字段当成 Recorder 已更新。
- `rotationSource` 热更新会替换活动来源，更新 Preview/ImageCapture，未录像时也更新 VideoCapture；录制中不修改当前视频的旋转。
- 标准管线的闪光变化通过会话串行化重绑，重新计算 capture mode/ZSL；扩展管线保持热更新并保留厂商闪光策略。CameraX 1.5.3 没有运行时 capture-mode setter，不能用只改闪光字段伪装完成。
- 防抖 QualitySelector 从 `decision.quality` 起向下、再向上回退，最高 FHD；不再固定从 FHD 开始。
- 帧率只选设备公布的实际区间，优先最窄区间，不再构造未声明的 `fps..fps`。
- AppPrivate 和旧式 Gallery 录像输出创建并验证父目录。
- `ConfigDiffTest` 和 `VideoCaptureQualityPolicyTest` 已更新成功/边界预期；实际 ZSL、码率、旋转和防抖组合仍需真机验证。
- 防抖 SessionConfig 组合预检仍是独立后续项；CameraX 1.5.3 单项能力不能证明完整组合可用。

### 2.6 存储故障与宿主恢复契约

**2026-11-06 核心契约已落地（源码 + JVM 验证）**：

- 输出分配在后台 Executor 执行；文件/MediaStore 开始录制前检查父目录、挂载状态和基础 16 MiB 空间，通用 SAF 只检查实际创建/打开结果，不虚报可预查剩余空间。
- 新增 `StorageUnavailable`；区分满盘、写入失败、存储不可用、SAF grant 撤销和分配超时。grant 撤销映射为 `PermissionMissing`，不会误报录音权限。
- SAF 查询和打开 fd 有 10 s 可观测软超时；迟到分配由 `AtomicBoolean` 决定消费或清理，停止、关闭和旧代次均不会把迟到输出交给新录制。
- 不可播放输出不会发布为成功；隔离索引可跨 Core 读取，删除失败保留记录。
- `StorageErrorPolicyTest`、真实阻塞 Provider 的 fake 控制器回归和 `QuarantinedVideoStoreTest` 已覆盖映射、软超时、迟到回滚、撤销后重试及删除失败。
- **2026-11-20 模拟器故障注入**：`P0ProviderDeviceTest` 通过测试 APK 的 `:p0Provider` 独立进程 `DocumentsProvider` 和真实 `DocumentsContract` 调用，验证打开拒绝映射为 `PermissionMissing`、已建文档回滚、无 fd 泄漏，以及 10 秒分配软超时后释放阻塞会关闭迟到 fd 并删除文档；两种故障后同一 Core 均能再次录制并通过 `MediaExtractor` 可播放性检查。
- **仍未注入验证**：系统 SAF 持久授权真实撤销、满盘、存储拔出和 MediaStore 发布更新失败。测试 Provider 的故障与 fd 计数不能替代这些场景。

核心与宿主边界保持不变：

- 核心负责会话、任务记录、错误分类、恢复入口和资源清理。
- 宿主负责前台服务、权限申请、进程/服务重启和开机策略。
- 进程重启后由宿主创建新 CameraCore，并显式驱动未完成任务恢复和隔离残片处理。
- 权限或前台服务条件不满足时不得自动反复打开相机。

**公开兼容性**：新增 `StorageUnavailable` 可能破坏宿主 exhaustive `when`，属于 MAJOR 级源码兼容影响；新增隔离查询/删除 API 为向后兼容能力。`startRecording()` 的 JVM 形状未变，但成功仅表示“已接受”，异步准备失败由 `state` / `events` 报告。

### 2.7 后台异常与线程边界

**2026-11-06 核心已修复（源码 + JVM 验证）**：

- `ZoomDispatcher` 局部捕获硬件异常并计入 `failedCount`，`CancellationException` 继续抛出；成功后通过 `onResult` 确认 `submittedRatio`，失败、超时和 detach 后允许重试，不自动无限重试。
- `FocusOperations` 隔离 CameraX final 类型；Camera2 回调只投递 AF 状态及接收时 generation，主线程状态机完成 tracker、pending 和 settle。
- CameraX 对焦自动取消为 5 s，本地超时为 6 s；当前会话 AF 基线缺失时缓存 `FOCUSED_LOCKED` 不会误完成请求。
- 调用方取消对焦会清理 pending、取消硬件操作并恢复 Idle，取消异常继续传播；close 关闭 AF worker。
- `ZoomDispatcherTest` 覆盖异常后继续消费和成功确认，`FocusControllerTest` 覆盖旧代次、5/6 s 窗口、同步硬件失败和调用方取消。没有引入全局异常总线或 mock 框架；真实硬件 Future/3A 仍需设备验证。

**2026-11-06 本批完整验证**：`:camera-core:assembleDebug`、`:camera-core:testDebugUnitTest`、`:camera-core:lintDebug`、`:camera-core:assembleRelease` 均通过；146 个 JVM 单测，0 失败、0 跳过，lint 0 error、14 warning。`:camera-core:assembleDebugAndroidTest` 通过，`scripts/verify-p0.sh` 通过 `bash -n`。**无已连接设备，所有 instrumentation 与 2/8 小时耐久均未执行；P0 仍是发布阻断状态。**

### 2.8 2026-11-16–24 设备回归与当前验证

此前日期小节保留当时的审计和验证记录，当前状态以本节及 §7 为准。

- **拍照重绑/关闭**：`PhotoCaptureGateway` 隔离 CameraX 快门；`PhotoCaptureController` 跟踪已接受但未回调的传感器请求。重绑在 `unbindAll()` 前等待这些回调，有序关闭在一个总预算内依次等待传感器、保存队列和录像 Finalize。新增 4 个 JVM 回归和 1 个真实拍照后有序关闭设备场景。
- **会话状态竞态**：设备测试发现复用的 `CameraInfo` 会重放上一代 `OPEN/CLOSED`。现在在本轮绑定前安装 observer，读取当前状态源，并在状态流离开 `OPEN` 前拒绝缓存 `OPEN`；真实打开后的无错误 `CLOSED` 仍按断开处理。任何状态类型携带的 `StateError` 都先进入中断映射，避免 CameraX 以 `OPENING + ERROR_CAMERA_IN_USE` 报告重开失败时吞掉抢占。`CameraStateMonitorTest` 增至 8 例，覆盖缓存状态重放和 `OPENING` 携带错误的回归。
- **真实会话验收（2026-11-17）**：新增 `P0SessionDeviceTest` 3 例。并发 `open/switchLens/open` 全部成功且最终回到后置 READY；打开中同步 `close()` 未阻塞主线程，在途 `open` 返回 `SessionClosed`，后续打开也被拒绝，状态保持 CLOSED；录像中修改码率要求重绑，返回 `InvalidState`，停止后的视频仍可播放。定向 XML 为 3 个测试、0 失败、0 跳过。
- **完整本地验证（2026-11-23）**：153 个 JVM 单测通过（0 失败、0 错误、0 跳过），lint 0 error、16 warning，`assembleDebug` / `assembleRelease` 通过。
- **照片进程死亡恢复（2026-11-24）**：`P0ProcessDeathTest` 使用测试 APK 的 `:p0Crash` 独立进程、真实 `PhotoSaveQueue` 和 `PendingPhotoJournal`，分别向私有文件、MediaStore 和独立测试 `DocumentsProvider` 的 SAF 目录发布 16×12 JPEG，并在发布后、journal 清账前暂停。父测试 kill 旧 PID，等待服务断连和自动重启，再由新 PID 创建 `CameraCore`、打开真实相机并恢复。验证同一显示名仅有一个可解码成品、宽高/时间戳/镜头等元数据保持不变、`.part` 删除且磁盘 journal 清账；MediaStore 与 SAF 分支均检查 `content://` URI、无本地路径、尺寸和字节数，MediaStore 另查非 pending。SAF 回归先复现恢复后宽高为 `0`（修复前 `expected:<16> but was:<0>`），随后让 `DocumentTreePhotoSink.findExisting()` 在 IO 调度器以 `inJustDecodeBounds` 读取实际 JPEG 边界，回归转绿；仍保留临时文件和字节数。该测试不是传感器拍摄中进程死亡、录像进程死亡、真实断电或系统 SAF 持久授权撤销测试。
- **Provider 故障恢复（2026-11-20）**：新增 `P0ProviderDeviceTest` 2 例。测试 APK 的 `:p0Provider` 独立进程 `DocumentsProvider` 分别注入打开 `SecurityException` 和有界阻塞；前者验证 `PermissionMissing`、文档回滚和零 fd 泄漏，后者验证 10 秒 `Timeout("allocate video output")`、释放后的迟到 fd 关闭及文档删除。两种故障后均由同一 Core 成功录制可播放视频，并核对写入打开/关闭次数。该结果只适用于独立进程测试 Provider，不是系统 SAF 持久授权真实撤销。
- **相机竞争恢复（2026-11-20）**：新增 `P0CameraInterruptionDeviceTest`。同进程第二个 Camera2 客户端打开同一后置摄像头，相机服务真实逐出 CameraX 客户端；核心发出 `SessionFailed(InUse)` 并进入 `INTERRUPTED`，释放竞争客户端后自动重绑回 READY，同一 Core 随后录出可播放视频。设备回归先复现了 `OPENING` 携带 `ERROR_CAMERA_IN_USE` 被忽略的问题，新增 JVM 回归在修复前失败、修复后通过。该结果不覆盖跨应用优先级、后台切换或实体机抢占。
- **模拟器设备场景（2026-11-24）**：Pixel 9 配置的 API 36 模拟器默认 `device` 的 XML 共 15 项，实际执行 14 个短时场景并通过，0 失败、0 错误，另有显式 soak 1 项按默认规则跳过。覆盖私有录像、MediaStore 录像、私有残片恢复、50 张／10 次重绑、拍照后有序关闭、上述 3 个会话场景、相机竞争恢复、私有文件／MediaStore／独立测试 Provider 的 SAF 照片进程死亡恢复及上述 2 个 Provider 故障场景。视频由 `MediaExtractor` 检查轨道，MediaStore 行非 pending、非空。额外连续三轮 50 张／10 次重绑专项通过；本批未新增耐久请求。
- **短耐久**：65 秒完成 3 段，逐段验证并删除；fd 样本为 158→156→155，未出现持续增长。
- **实际输出**：首次两小时请求前 3 段的 `MediaFormat` 样本为 720×1280（HD 竖幅），帧率标记 29–30，fd 为 159→157→156。测试请求 FHD/30，但模拟器实际不是 FHD；该样本不是两小时全程通过结论，更不能替代实体机 FHD 性能验收。
- **两小时失败与首次取样修正**：首次 7200 秒请求在 15 分 30 秒退出，前 28 段完成并删除，第 29 次即时采样由基线 159 升至 229，不能计为通过。首次加入静默窗口后的 240 秒定向复现完成 7 段，fd 为 217→215→204→217→168→231→189，实际输出为 720×1280、13–22 fps；该结果只验证取样逻辑，不代表两小时通过。进一步将窗口限制为真实峰峰值不超过 2 后，另一次复测在第 4 段由基线 135 升至 170，仍超过原上限 32 而失败。
- **生命周期诊断（2026-11-17）**：临时、显式启用的十二段诊断在各段 Finalize、校验、删除和空闲 5 秒后记录 fd；空闲样本为 174→164→177→190→211→217→189→215→211→184→190→170，关闭 10 秒后为 110，接近打开后的 108。CameraX 1.5.3 的 `Recorder.onRecordingFinalized` 可保留编码器供后续录制复用，reset／解绑才进入释放路径；设备日志也确认失败后的解绑触发 `MediaCodec.release()`。该诊断没有执行正式 fd 预算断言，不能算验收通过，也不据此宣称产品不存在泄漏。
- **当前观测契约**：正式测试在每段停止前的活跃编码阶段于 10 秒上限内等待 fd 连续 1 秒真实峰峰值不超过 2，再执行相对首段最多增长 32 的原断言；关闭后另等 fd 在 10 秒内回到相对打开后同一预算并静默。录像时长、轨道验证、逐段删除和原增长预算均未放宽。
- **修正后定向复测（2026-11-17）**：240 秒请求完成 7 段，逐段验证并删除；活跃 fd 为 188→186→192→187→188→187→189，关闭后为 110（打开后为 107）。实际输出为 720×1280、6–12 fps，XML 为 1 个测试、0 失败、0 跳过。该短测只验证新观测点，完整两小时结果见下项。
- **两小时重跑通过（2026-11-17）**：Pixel9_API36（API 36）模拟器 10:39–12:40 执行 `soak 7200`，构建成功；XML 为 6 个测试、0 失败、0 错误、0 跳过，其中耐久耗时 7211.932 秒。按剩余时间切分共完成 192 段，编号连续，全部通过 `MediaExtractor` 视频轨道检查并逐段删除，累计验证 3,076,994,870 字节。各段停止前的活跃 fd 为 283–302（首段 301，最大增长 1），原始采样为 279–304；关闭后为 210，低于打开后的 218，均满足增长不超过 32 的预算。全部输出为 720×1280、7–12 fps，不是请求的 FHD/30。前后 `/data`、`/sdcard` 的 `df -h` 均为已用 1.2 GB、可用 4.4 GB、22%。这仅证明当前模拟器配置下两小时开发阻断通过，不证明 FHD/30 性能、8 小时耐久或实体机发布验收通过。

这些结果覆盖模拟器正常 CameraX 绑定、存储路径、私有文件／MediaStore／独立测试 Provider 的 SAF 照片已发布未清账时的进程死亡恢复、独立进程测试 Provider 的打开拒绝/无响应超时和迟到 fd 回收，以及同进程 Camera2 竞争客户端导致的 `InUse` 中断与释放后恢复；不覆盖厂商 3A、系统 SAF 持久授权真实撤销、满盘、存储拔出、MediaStore 发布更新失败、真实传感器拍摄或录像中的进程死亡、真实断电、跨应用/实体机相机抢占或实体机性能。两小时仅完成上述模拟器验证，8 小时耐久及实体机发布验收仍未通过。

---

## 3. P1：性能基线与明确开销治理

### 3.1 最小可观测性，不建设重型监控框架

第一版只需：

- `sessionId / captureId / recordingId` 串联日志和事件。
- 内部 Logger 接口及关键阶段耗时。
- 实际分辨率、目标/实际帧率、码率、防抖和降级原因。
- 保存队列深度、录制字节进度、错误类型和收尾结果。

完整 ActivePhotoProfile、复杂成品质量元数据和宿主监控系统不属于 P0/P1 前置条件。

### 3.2 必须建立的性能指标

| 操作 | 起止节点 |
|---|---|
| 冷启动 | `openStart → providerReady → bound → CameraState.OPEN → firstFrame` |
| 同相机重绑 | 发起重绑 → 新会话 OPEN/首帧 |
| 镜头切换 | 发起切换 → 新镜头 OPEN/首帧，单独统计，不与同相机重绑混用 |
| 拍照 | `capture → takePictureAccepted → onImageSaved → PhotoSaved` |
| 开始录像 | `startRecording → outputAllocated → prepared → VideoRecordEvent.Start` |
| 停止录像 | `stopRecording → Finalize → outputPublished` |
| 持续性能 | CPU、内存、线程、主线程 IO、掉帧、帧时间抖动、存储写入、热状态 |

使用 Perfetto/系统 tracing、StrictMode 或等效工具定位主线程 IO 和线程竞争。冷启动与重绑分别给出 p50/p95，不只记录平均值。

### 3.3 已确认或高度可疑的开销

#### 默认 Analysis 与主线程逐帧调度

当前默认绑定 Analysis，并在主线程执行仅关闭 ImageProxy 的 analyzer：`camera-core/src/main/java/com/recordingcamera/core/internal/CameraBinder.kt:96`。

处理顺序：

1. 测量关闭 Analysis 后 AE/AF、绑定期望和持续帧表现。
2. 无实际需求的设备默认关闭。
3. 仅对已知问题机型保留 quirk。
4. 必须启用时使用专用单线程执行器并立即关闭 ImageProxy。

纯录像长跑是否需要绑定 ImageCapture，可作为后续独立实验；不能为此恢复频繁模式重绑。

#### 主线程照片 journal IO

拍摄前的 `PhotoSaveQueue.beginCapture()` 仍在调用方主线程同步执行 `journal.record`：`camera-core/src/main/java/com/recordingcamera/core/photo/PhotoSaveQueue.kt:150`。保存 worker 已在 IO 调度器执行，本批没有声称拍前 IO 已移出主线程。

应移出主线程，但仍必须保持“持久记录成功后才触发传感器拍摄”的顺序。不能简单发一个异步写任务就立即拍照。

#### 录像启动中的 SAF 工作

DocumentTree 输出分配会查询目录、创建文档并打开 fd，慢 Provider 可能延迟开始录制。当前已在后台 Executor 分配，以 Preparing 串行化请求并设置软超时；这不消除 Provider 本身的延迟，也不代表底层同步调用可被取消。后续按 P1 分别记录 outputAllocation、prepareRecording 和 Start 耗时。

#### 照片双写

Gallery 当前先写临时文件，再复制到 MediaStore：`camera-core/src/main/java/com/recordingcamera/core/storage/GalleryPhotoSink.kt:101`。

这是明确写入量，但 **MediaStore 直写不是 P0 默认修复**。只有 tracing 证明复制是关键瓶颈，并且直写后的 pending、崩溃去重和恢复语义有同等测试后，才作为独立优化实施。

### 3.4 录像资源基线

当前默认 `VideoQuality.HIGHEST`，未显式指定帧率，自动策略还可能选择较高帧率上限。对于长时间行车记录，先只建立一个 **FHD/30 稳定基线**，测量码率、掉帧、热状态和存储消耗，再决定是否需要其他档位。

当前码率对应的理论视频数据量如下，不含音频和容器开销：

| 画质档 | 默认码率 | 约 1 小时 | 约 8 小时 |
|---|---:|---:|---:|
| FHD | 20 Mbps | 9.0 GB | 72.0 GB |
| UHD | 45 Mbps | 20.3 GB | 162.0 GB |

高码率有利于纹理细节，但不能修复虚焦、运动模糊或传感器噪点。码率调整必须同时记录清晰度样本、掉帧、温升与文件体积。

---

## 4. P2：只优化已经证明的速度瓶颈

以下项目均不能预设收益，必须独立变更、独立 A/B、独立回滚：

| 优化 | 保留条件 | 主要风险 |
|---|---|---|
| Extension OFF 短路 | OFF 路径确实产生扩展初始化调用 | 低风险，可优先；不得改变非 OFF 语义 |
| 静态能力缓存 | tracing 显示重复读取占明显耗时 | 需要明确 key 和失效边界 |
| `warmUp()` | 总应用冷启动到相机首帧确实改善 | 可能只是把成本提前到 Application 启动 |
| 同相机减少 `unbindAll()` | CameraX 生命周期测试通过且重绑确实更快 | 旧资源未释放、旧回调串入新会话 |
| MediaStore 直写 | 双写是主要瓶颈且恢复测试等价 | pending、重复发布和崩溃恢复复杂化 |
| vsync 变焦 | 当前 ticker 被证明影响跟手性 | 不能增加硬件请求积压 |
| SessionConfig 预检 | 能减少失败 bind 且最终配置一致 | 不能只查询单项能力代替完整组合 |

**postview 不进入近期快速优化**：它主要改善感知反馈，并不缩短真实拍摄和保存时间，还会增加 Bitmap 与回调链路。当前不做 UI，也没有必要为此扩展核心管线。

### CameraX 1.6.2 升级原则

官方稳定版 1.6.2 提供 CameraPipe、默认 Media3 Muxer、稳定 SessionConfig 和组合预检能力，值得评估。但必须：

1. 先有关键异常路径回归测试。
2. 作为独立依赖变更，不与大规模状态机重写混合。
3. 使用相同设备、相同场景和相同测试比较 1.5.3/1.6.2。
4. 验证录像异常终止、SAF、MediaStore、扩展和现有 Camera2Interop 行为。
5. 保留回滚能力；Media3 Muxer 的收益以文件实测为准，不能仅凭版本说明保证断电后所有文件可播放。

1.7.0-rc01 不作为当前稳定基线。

---

## 5. 画质结论：服务于稳定、性能和速度

画质分析用于选择合理基线，不在本轮扩展为独立画质工程。

### 5.1 拍照

可以保留的方向：

- BALANCED 约 12MP、SPEED 约 8MP，避免默认追求传感器最高像素。
- 非扩展、闪光关闭且设备支持时使用 ZSL。
- 非扩展管线按能力启用 OIS，并让 CameraX 管理拍照 3A。

需要修正或验证：

- 高像素并非所有设备都无收益，最终尺寸应从真实候选中选择，并记录 `resolutionInfo`。
- JPEG QUALITY=100 应与 95/98 对比文件大小、可见差异和保存耗时，不作为默认性能方向。
- `ExtensionPreference.AUTO` 当前是无条件 Night 优先，不是暗光检测：`camera-core/src/main/java/com/recordingcamera/core/internal/ExtensionsResolver.kt:84`。
- `getOutputSizes(JPEG)` 最大像素不能直接等同于硬件编码器速度或上限：`camera-core/src/main/java/com/recordingcamera/core/internal/CameraCapabilitiesReader.kt:50`。
- 闪光热更新必须同步校验 ZSL。

### 5.2 录像

- 30fps 下限有助于限制暗光长曝光和运动模糊，但可能以增加 ISO 噪点为代价。
- 先修正设备未声明帧率区间、码率热更新失效和防抖质量选择错误，再谈调参。
- 当前只建立 FHD/30 基线；FHD/60、UHD/30 等多档画质等基线稳定后再评估。
- 所有自动降级必须公开请求值、实际值和原因，不能把请求配置当成真实成片配置。

常规验收只保留同场景原始样本、实际分辨率/帧率/码率、文件大小、对焦成功率、掉帧和帧时间。MTF、SNR 等实验室指标移入可选专项，不阻塞核心迭代。

---

## 6. 行车核心能力：在 P0 之后独立实施

### 6.1 分段循环录像

- 按时间或大小封段，Finalize 验证通过后发布并自动续录。
- 识别 pending、可恢复残片和正常成品。
- 记录每段起止时间、大小、实际配置和段间间隔。
- 普通单 Recorder 顺序 stop → Finalize → start 不承诺严格无缝或“最多丢一帧”。

### 6.2 循环存储与素材保护

- 总配额和最低剩余空间双限制。
- 只删除最旧且未保护片段。
- 不删除正在录制、Finalize、pending 或受保护文件。
- 提供片段锁定/解锁 API，并统一 AppPrivate、MediaStore、SAF 的逻辑语义。

### 6.3 长跑健康管理

- 用录像 Status 和编码进度建立心跳。
- 区分相机冻结、编码停滞、Finalize 停滞和存储停滞。
- 热状态和存储压力触发受控降级，并公开原因和实际值。
- 前台服务、唤醒和电池策略仍由宿主负责。

---

## 7. 分阶段执行与退出门槛

### P0：稳定，未完成不得扩展功能

**当前状态（2026-11-24 核对）**：§2 核心实现与 JVM/fake 回归已落地，153 个 JVM 单测、lint、Debug/Release 通过。Pixel 9 配置的 API 36 模拟器的 14 个短时设备场景通过（XML 15 项，显式 soak 1 项跳过），覆盖正常绑定、真实会话并发/关闭、同进程 Camera2 竞争客户端导致的中断与恢复、私有/MediaStore 录像、残片恢复、拍照后有序关闭、50 张／10 次重绑、私有文件／MediaStore／独立测试 Provider 的 SAF 照片已发布未清账时的进程死亡恢复，以及独立进程测试 Provider 的打开拒绝/阻塞和迟到 fd 回收；完整两小时耐久也已通过，详见 §2.8。真实传感器拍摄或录像中的进程死亡、真实断电、系统 SAF 持久授权真实撤销、满盘、存储拔出、MediaStore 发布更新失败、跨应用/实体机相机抢占、厂商兼容性、8 小时耐久和实体机性能尚未通过。**不能把“代码完成”、两小时模拟器开发阻断通过或模拟器局部异常路径通过写成“P0 发布验收完成”。**

工作项：

1. 为录像和照片 CameraX 边界增加最小 fake/gateway 测试，不引入大型 DI 框架。
2. 完成录像幂等收尾、非阻塞关闭/挂起 draining、generation 和残片验证。
3. 完成 CameraState、操作串行化和软超时迟到结果隔离。
4. 完成照片进程级保存所有权、capture ID 去重、孤儿恢复和重试上限。
5. 明确持久记录与 Flow 通知语义。
6. 修正帧率、码率、rotationSource、目录创建和闪光/ZSL 等配置错误。
7. 建立存储故障与宿主恢复契约。

绝对退出门槛：

- 注入 Finalize 不到达后能再次录像，无永久 Preparing/Finalizing。
- 无持续 fd 增长、无永久 MediaStore pending、无旧 generation 事件污染。
- 连拍重绑及“发布后崩溃”恢复测试无重复成品、无无解释丢失。
- 不可播放残片不会作为正常成品发布。
- 主线程没有为 draining/Finalize 做阻塞等待。

### P1：性能，建立基线并治理明确开销

工作项：

1. 建立最小埋点、Perfetto/StrictMode 和实际配置记录。
2. 独立升级并 A/B 验证 CameraX 1.6.2。
3. 治理主线程 journal/SAF IO 和默认 Analysis。
4. 建立 FHD/30 基线，测量持续编码、存储、内存和热状态。
5. 检查所有队列、重试和恢复是否有上限。

退出门槛：

- 至少一台中低端和一台高端设备具有同场景前后数据。
- 无无界队列、无线程/fd 随重绑增长、无已确认主线程磁盘写入。
- 2 小时开发阻断测试无崩溃、ANR、不可解释停录或不可播放成品。
- 性能变化同时报告画质与配置，禁止靠静默降质获得虚假提升。

### P2：快速，只处理 tracing 排名靠前的瓶颈

工作项：

1. 优先实施 Extension OFF 短路等低风险项。
2. 分别实验能力缓存、warmUp、同相机重绑和 SessionConfig 预检。
3. 只有双写被证明是瓶颈时才实施 MediaStore 直写。
4. 分别报告冷启动、重绑、拍照、开始录像和停止录像的 p50/p95。

退出门槛：

- 每项优化有前后同设备数据、相同正确性测试和独立回滚方式。
- 不用 postview、动画或提前事件替代真实完成指标。
- 基线建立前不承诺固定毫秒收益；基线后按设备档制定性能预算。

### P3：行车产品核心能力

在 P0 完成后独立推进分段循环、空间回收、素材保护和长跑健康管理。其验收不能降低 P0 的素材与资源清理标准。

---

## 8. 持续集成与发布验证

### 8.1 每次变更的自动门槛

至少自动执行：

```bash
./scripts/verify-p0.sh jvm
# assembleDebug + testDebugUnitTest + lintDebug + assembleRelease
```

- JVM 单测覆盖状态机、错误码、重试、超时、generation 和去重。
- 关键变更增加 instrumentation 冒烟，不用纯 Kotlin 单测代替真实 CameraX/MediaStore/SAF 验证。
- 如果继续作为公共库发布，再增加 API 兼容性检查；当前 `CameraCoreApiContractTest` 只是最低护栏。
- 测试源码随变更审查，构建产物、本地日志和临时文件不进入版本控制。

### 8.2 必测异常场景

1. Finalize 永不返回、重复返回和跨 generation 迟到：已有 JVM fake 回归。
2. close/open/switchLens 并发，主线程不阻塞，旧事件被隔离：已有 JVM 策略回归；`P0SessionDeviceTest` 已在模拟器真实门面验证并发打开/镜头切换、打开中同步关闭和迟到操作失效。
3. 连拍中重绑，以及目标已发布但 journal 未清理时进程死亡：前者已有 50 张／10 次重绑设备回归；后者已有 JVM 恢复窗口测试和 `P0ProcessDeathTest` 真实进程 kill／重启恢复验证，当前覆盖私有文件、MediaStore 和独立测试 Provider 的 SAF 照片，不覆盖真实系统 SAF 授权撤销、传感器拍摄中或录像中的进程死亡。
4. 满盘、存储卸载/拔出、SAF 授权撤销、Provider 无响应、MediaStore 更新失败：错误映射和阻塞 Provider fake 已测；`P0ProviderDeviceTest` 已在模拟器通过独立进程测试 `DocumentsProvider` 验证打开拒绝、无响应软超时、文档回滚和迟到 fd 回收，并在故障后恢复可播放录像。系统 SAF 持久授权真实撤销、满盘、存储拔出和 MediaStore 发布更新失败仍需宿主/设备。
5. 录像中停止进程，使用 MediaExtractor/ffprobe 检查文件：尚待真实宿主执行。
6. 有条件时进行真实断电测试；不能用 force-stop 结果代替断电保证。
7. 相机被其他应用抢占后，状态及时离开 READY，并按有限策略恢复：`P0CameraInterruptionDeviceTest` 已用同进程第二个 Camera2 客户端验证真实相机服务冲突、`InUse` 中断、释放后恢复和可播放录像；其他应用优先级、后台切换及实体机抢占仍待验收。
8. `P0CaptureRebindTest` 执行 50 次真实拍照，每 5 张立即重绑，核对唯一 capture ID、成品和 `.part`；它**不是**进程死亡测试。

`P0DeviceSmokeTest` 覆盖真实私有录像、MediaExtractor、MediaStore 发布和私有残片持久恢复；`P0ProcessDeathTest` 通过独立 `:p0Crash` 测试进程覆盖私有文件、MediaStore 和独立测试 Provider 的 SAF 照片已发布未清账窗口的真实进程死亡恢复；`P0ProviderDeviceTest` 通过独立 `:p0Provider` 测试进程注入文档打开故障；`P0CameraInterruptionDeviceTest` 通过竞争 Camera2 客户端覆盖相机服务冲突与恢复。运行 `./scripts/verify-p0.sh device` 前先连接并授权设备；adb 不可用时用 `ADB=/path/to/adb` 指定。设备检查失败立即退出，不会退化为只跑 JVM。

### 8.3 耐久与发布门槛

- **2 小时**：`./scripts/verify-p0.sh soak 7200`，开发阶段阻断测试。2026-11-17 Pixel9_API36（API 36）模拟器已通过：192 段全部验证、删除，同次 6 项设备测试 0 失败、0 跳过；活跃 fd 为 283–302，关闭后为 210（打开后为 218），实际输出为 720×1280、7–12 fps，详见 §2.8。
- **8 小时或产品实际工作周期**：`./scripts/verify-p0.sh soak 28800`，发布前耐久测试，尚未执行。
- `P0SoakTest` 只有显式传入正数 `soakSeconds` 才执行；默认请求 FHD/30 私有录像，按约 30 s 分段，逐段验证视频轨道，记录 `MediaFormat` 实际尺寸/帧率和 fd，并在验证后删除该段。fd 在每段停止前的活跃编码阶段采样，10 秒内等待连续 1 秒真实峰峰值不超过 2；相对首段增长上限保持 32，越界记录 fd 类型。关闭后另等 10 秒，要求 fd 回到相对打开后同一预算并静默。首轮模拟器样本为 720×1280、29–30 fps，完整重跑为 720×1280、7–12 fps，均不得写成 FHD 实测。它不是产品级无缝分段能力。
- 仍需宿主记录崩溃、ANR、掉段、pending 行、存储积压、热降级和段间间隔；设备必须供电并预留存储空间。
- 分段功能上线后，发布门槛必须覆盖完整循环存储周期，而不仅是一次长文件录制。

---

## 9. 延期与非目标清单

以下内容不是永久否定，而是当前不具备优先级：

- postview 和仅为感知速度增加的 UI 反馈链路。
- 同时建设运动、高分辨率等多套画质档。
- MTF/SNR 等实验室画质体系。
- 默认持久化 outbox 和完整质量元数据平台。
- 未经 tracing 证明收益的 MediaStore 直写、warmUp、去除 unbindAll。
- HEVC、HDR/UltraHDR、物理多摄和严格无缝分段。
- 以 JPEG 100、最高像素、最高码率作为统一优化方向。
- 重写整套 Camera2 管线或引入大型 DI/监控框架。
- 任何 UI 设计与实现。

---

## 10. 外部参考

| 参考 | 借鉴内容 | 使用边界 |
|---|---|---|
| [CameraX 官方版本说明](https://developer.android.com/jetpack/androidx/releases/camera) | 1.6.2 CameraPipe、Media3 Muxer、SessionConfig | 升级不替代应用层状态机和真机验证 |
| [Android CameraX Samples](https://github.com/android/camera-samples) | CameraState、FocusMetering、UseCaseGroup | 示例简化错误处理不能直接用于长跑录像 |
| [GrapheneOS Camera](https://github.com/GrapheneOS/Camera) | 保存与 UseCase 解耦、执行器隔离、状态恢复 | 不引入无关 UI 和宿主业务 |
| [Alibi](https://github.com/myzel394/Alibi) | 前台长时间运行、分段和异常收尾 | 不恢复模式切换完整重绑 |
| [AndroidX Media3](https://github.com/androidx/media) | Muxer 与异常中断下的视频保留 | 不预设断电后所有文件可播放 |

---

## 11. 最终执行基线

本项目近期只遵循以下闭环：

> **先保证素材、会话和资源正确 → 再测量持续性能 → 最后优化已经证明的速度瓶颈。**

- **稳定**是绝对发布门槛，不用平均性能或正常路径成功抵消异常失败。
- **性能**以长时间资源表现和无界积压为核心，不靠静默降质获得提升。
- **快速**以真实首帧、Start、PhotoSaved、Finalize 等完成节点衡量，不以感知反馈替代。
- 画质只保留一个可验证基线，新画质和新格式不得阻塞 P0/P1。
- 所有优化独立变更、独立测量、独立回滚，避免把依赖升级、状态机重写和性能实验混成一次修改。
