# recording-camera — 相机核心库

从 Alibi（`app.myzel394.alibi`）的相机实现中提取、重构并补强的 **纯核心库**：拍照、录像、变焦、对焦、闪光/手电、扩展（夜拍/HDR）、三种存储目标与崩溃恢复。
**本模块不含任何界面**，所有交互通过 `StateFlow` / `SharedFlow` 与挂起函数暴露，宿主（Activity、Service、Compose 页面）自行决定 UI。

- 模块：`:camera-core`（`com.android.library`，namespace `com.recordingcamera.core`）
- 依赖：CameraX 1.5.3、Kotlin 2.0.21、AGP 8.9.1、minSdk 24、compileSdk 36

## 相对原实现的关键改动

| 原实现（Alibi） | 本库 |
| --- | --- |
| 拍照服务与录像服务各自绑定相机，模式切换整轮重绑 | 单个 `CameraCore` 会话同时绑定 Preview + ImageCapture + VideoCapture，变焦/对焦/手电只有一份所有权 |
| 变焦用 32 ms 时间戳队列，可能出现“上一帧未完成即丢弃下一帧” | `Channel(CONFLATED)` + 单次在途 `setZoomRatio` + 150 ms 看门狗，结构上就是 latest-wins，硬件卡顿不会拖死 ticker |
| 对焦成功/失败靠回调 + 分散的 generation 变量 | 统一 `FocusController`，`StateFlow<FocusState>`，AF 回调合流到主线程，CameraX 5 s 自动取消 + 本地 6 s 超时 |
| 状态是若干可变字段 + 全量 `publish()` | 单一不可变 `CameraCoreState`，变焦只做窄更新，避免无谓重组 |
| 错误是字符串消息 | `sealed class CameraError`，17 种可判别的失败原因 |
| 存储散落在 Helper 中 | `PhotoSink` 抽象 + 持久化日志（拍摄前落盘记录），进程被杀后可恢复 |
| 录像状态由服务内散落字段维护 | `VideoRecordingController` 状态机 Idle → Preparing → Recording ⇄ Paused → Finalizing，含时长/文件上限自动停止与 15 s 收尾看门狗 |

## 目录结构

```
camera-core/src/main/java/com/recordingcamera/core/
├── CameraCore.kt            门面：会话、绑定、拍照/录像入口、缩放/对焦/手电
├── CameraCoreState.kt       状态与事件（含 SavedPhoto / SavedVideo）
├── CameraCapabilities.kt    设备能力快照（变焦范围、ZSL、OIS、CAF、硬件 JPEG 上限…）
├── CameraError.kt           类型化错误
├── Config.kt                全部配置数据类与枚举
├── internal/                绑定与用例构建（降级链、扩展解析、能力读取、拍摄参数策略）
├── zoom/                    SmoothZoom（帧率无关缓动）+ ZoomDispatcher + ZoomController
├── focus/                   FocusController + FocusAfTracker（AF 状态机）
├── photo/                   拍摄控制器、JPEG 策略、目标分辨率、在途配额
├── video/                   录像控制器、防抖策略、输出分配（私有目录/相册/SAF）
├── storage/                 PhotoSink 三件套 + 待处理照片日志
└── util/                    Future 适配、命名、生命周期宿主、屏幕旋转来源
```

## 快速开始

```kotlin
val core = CameraCore(context, CameraCoreConfig(
    lens = CameraLens.BACK,
    extension = ExtensionPreference.AUTO,          // 夜拍 > HDR，不支持则静默回退
    photo = PhotoConfig(destination = MediaDestination.Gallery("Pictures/RecordingCamera")),
    video = VideoConfig(destination = MediaDestination.Gallery("Movies/RecordingCamera")),
))

// 状态与事件
lifecycleScope.launch {
    core.state.collect { state -> render(state) }        // 单一状态源
}
lifecycleScope.launch {
    core.events.collect { event -> when (event) {
        is CameraCoreEvent.PhotoSaved     -> toast(event.photo.displayName)
        is CameraCoreEvent.VideoSaved     -> toast(event.video.displayName)
        is CameraCoreEvent.VideoAutoStopped -> toast("已按上限停止：${event.reason}")
        is CameraCoreEvent.PhotoSaveFailed  -> toast("保存失败：${event.error.message}")
        else -> Unit
    } }
}

// 打开会话（服务里请自己驱动 SimpleLifecycleOwner，见下文）
lifecycleScope.launch {
    core.open().onFailure { /* 已经归一化成 CameraError */ }
}

core.setPreviewSurfaceProvider(previewView.surfaceProvider)
core.setMeteringPointFactory(previewView.meteringPointFactory)

core.capture()                                  // 拍照
core.startRecording()                           // 开始录像
core.stopRecording()                            // 请求收尾；结果见 state / events

core.setZoomRatio(2.0f)                         // 绝对倍率：立即生效
core.zoomBy(1.1f)                               // 双指相对：16 ms ticker 缓动
core.focusAt(x, y)                              // 挂起，返回 FocusState
core.setFlashMode(FlashMode.AUTO)               // 标准管线异步重绑，结果看 state
core.setTorch(true)
```

在**前台服务**中使用（没有 Activity 生命周期）：

```kotlin
class CameraService : Service() {
    private lateinit var owner: SimpleLifecycleOwner
    private lateinit var core: CameraCore

    override fun onCreate() {
        owner = SimpleLifecycleOwner().also { it.resume() }
        core = CameraCore(this)
    }

    override fun onDestroy() { core.close(); owner.destroy() }
}
```

> `CameraCore` 内部已自带 `SimpleLifecycleOwner`；上例演示的是“宿主自己控制生命周期”的方式，两种都可用，`open()` 时会自动 `resume()` 内部实例。

## 主要 API

| 分类 | 成员 |
| --- | --- |
| 会话 | `open(config)`、`switchLens(lens)`、`updateConfig(config)`、`close()`、`suspend closeAndAwait(timeout)`、`updateRotation()`、`config` |
| 预览 | `setPreviewSurfaceProvider(SurfaceProvider?)` |
| 拍照 | `capture()`、`pendingPhotos`、`retryFailedPhotoSaves()`、`setFlashMode()` |
| 录像 | `startRecording()`、`stopRecording()`、`pauseRecording()`、`resumeRecording()`、`suspend listQuarantinedVideos()`、`suspend deleteQuarantinedVideo(id)` |
| 变焦 | `setZoomRatio()`、`setZoomFraction(0..1)`、`zoomBy()`、`stepZoom()`、`cancelZoomAnimation()` |
| 对焦 | `setMeteringPointFactory()`、`suspend focusAt(x, y, size)`、`cancelFocus()` |
| 手电 | `setTorch(enabled): Result<Unit>`、`torchAvailable` |
| 观测 | `state: StateFlow<CameraCoreState>`、`events: SharedFlow<CameraCoreEvent>`；派生 `state.linearZoom`、`state.canCapturePhoto`、`state.isFinalizing` |
| 静态助手 | `CameraCore.requiredPermissions()`、`missingPermissions(context)`、`isSupported(context, lens)` |

`updateConfig(config)` 会先比对重绑需求（`ConfigDiff`）：目的地、前后摄镜像、录音开关、录像时长/文件上限等可在下一次操作中生效；`rotationSource` 会替换活动来源并更新 Preview/ImageCapture，未录像时也更新 VideoCapture。镜头、扩展、标准管线闪光、录像码率、画质档、宽高比、防抖、帧率和在途配额需要重绑；录像进行中请求重绑会返回 `InvalidState`，不会打断当前文件。

`setFlashMode()` 在标准管线通过会话串行化**异步重绑**以重新计算 capture mode/ZSL，扩展管线保持厂商闪光策略；它没有“已完成”返回值，应观察 `state` 判断结果。`startRecording()` 返回成功只表示请求已进入异步 `Preparing`，不表示 CameraX 已发出 `Start`，也不表示文件已保存；启动失败和 Finalize 结果通过 `state` / `events` 获取。SAF 输出分配默认有 10 s 软超时，阻塞的同步 Provider 调用可能迟到返回，核心随后回滚或隔离该输出。

同步 `close()` 立即拒绝新请求，并以默认 10 秒预算异步处理已接受的照片和录像。需要等待退出时，调用 `closeAndAwait(timeoutMillis = 10_000)`。同一次关闭中，录像请求停止并等待 Finalize，照片等待传感器回调后排空保存队列，两条路径共用一个总预算。首次调用决定关闭预算，后续 `closeAndAwait()` 可用自己的等待上限观察共享结果。完成返回 `true`，超时返回 `false` 并强制清理，未完成照片保留 journal/temp 供新 `CameraCore` 恢复。调用方取消等待时，共享关闭继续执行。`timeoutMillis` 必须非负。宿主需要保留自己的事件订阅和存储依赖直到收尾完成。

### 状态、事件与成品记录

- `state` 是可合并的最新状态，仅在当前 `CameraCore` 实例存活。`lastPhoto` / `lastVideo` 只是最近成品投影，重启后为 `null`，不是完整媒体历史；`error` 保留最近会话或异步拍照/录像失败，也不是错误日志。
- `events` 是 `replay = 0`、缓冲 32 条、`DROP_OLDEST` 的即时 `SharedFlow`。无订阅者时事件不保留，慢订阅者可能丢失旧事件；不得把它当作可靠任务队列或 exactly-once 通知。
- 成品在 `PhotoSaved` / `RecoveredPhoto` / `VideoSaved` 发出前已经写入目标。照片 journal 只记录未完成任务，成功后移除；核心**不提供完整成品目录或默认持久 outbox**。
- 需要完整历史的宿主应持久化收到的 `SavedPhoto` / `SavedVideo`，并在启动或重新订阅时查询自己的索引或目标存储。进程重启后创建新 `CameraCore` 并 `open()` 恢复未完成任务，不能等待旧事件重放。

### Java 互操作

`PhotoConfig` / `VideoConfig` / `CameraCoreConfig` 带 `@JvmOverloads`，Java 可只传关心的字段；返回 `Result<Unit>` 的 6 个入口带显式 `@JvmName`（`open`/`switchLens`/`updateConfig`/`capture`/`startRecording`/`setTorch`），JVM 侧名字不含 Kotlin 的值类后缀，Java 与反射都能稳定按名调用。公开签名由 `CameraCoreApiContractTest` 锁定，删改成员会先在这里失败。

### 存储目标

```kotlin
MediaDestination.AppPrivate                              // filesDir/…，配合 FileProvider
MediaDestination.Gallery("Pictures/RecordingCamera")     // MediaStore（<Q 回退到 DCIM + 扫描）
MediaDestination.DocumentTree(treeUri, "MyCam")          // SAF 目录，任意 DocumentProvider
```

### 错误

`CameraError` 子类：`NotReady`、`PermissionMissing`、`InUse`、`Disconnected`、`CameraUnavailable`、`BindFailed`、`SessionLost`、`SessionClosed`、`CaptureFailed`、`QueueSaturated`、`StorageFailed`、`StorageUnavailable`、`StorageInsufficient`、`RecordingFailed`、`Timeout`、`Unsupported`、`InvalidState`。全部可 `when` 分支，不做字符串匹配；`error.isRecoverable` 直接回答“重试有没有意义”（`PermissionMissing`、`SessionClosed`、`CameraUnavailable`、`Unsupported`、`InvalidState` 为 `false`，其余为 `true`）。`setTorch` 返回 `Result<Unit>`：`NotReady`（无 READY 会话）与 `Unsupported`（无闪光灯）在这里当场返回，而不是静默忽略；返回值表示已提交请求，实际结果随后反映到 `state.torchEnabled`。

隔离残片不会发送 `VideoSaved`。宿主可用 `listQuarantinedVideos()` 读取 `noBackupFilesDir` 中的持久索引，再用 `deleteQuarantinedVideo(id)` 显式删除；删除失败返回错误并保留记录。MediaStore 残片继续保持 pending，不能当正常成品展示。

**兼容性提示**：`CameraStatus.INTERRUPTED`、`CameraError.SessionLost` 和 `CameraError.StorageUnavailable` 是新增公开分支，宿主的 exhaustive `when` 需要补齐，属于 MAJOR 级源码兼容影响。`closeAndAwait()`、带默认实现的 `PhotoSink.findExisting()`、隔离查询/删除 API 为向后兼容新增能力，既有 JVM 方法签名未改变；新照片显示名包含完整 capture UUID。`startRecording()` 的“已接受而非已完成”时序与标准管线 `setFlashMode()` 的异步重绑属于可观察行为变化，宿主不得依赖旧的同步时序。`state.error` 保留最近会话或异步媒体失败，不是完整错误日志。项目尚未声明对外发布版本，不自行指定版本号。

## 内建稳健性

- **真实会话状态**：`open()` 只有在当前代次收到 CameraX `CameraState.OPEN` 后才成功返回。取消打开或重绑会释放该代次的绑定，状态回到 `IDLE`，可再次打开。`open/switchLens/updateConfig` 串行执行。关闭和重绑只解绑核心拥有的用例，宿主绑定继续由宿主维护。
- **中断与有限恢复**：相机被抢占、意外断开或发生运行期错误时进入 `INTERRUPTED`；可恢复错误按 250/500/1000 ms 最多重绑 3 次。旧会话回调不能覆盖新会话，权限缺失和设备禁用不自动重试。
- **超时边界**：provider 与 OPEN 等待使用 `openTimeoutMillis`；同步 `bindToLifecycle` 不能被硬取消，迟到结果由代次检查和清理隔离。`close()` 保持非阻塞。
- **绑定降级链**：`Preview+Capture+Video+Analysis` → 去 Analysis → 去 Video → 默认预览分辨率，四步全失败才报 `BindFailed`。
- **拍摄配额**：默认 8 张 / 128 MiB 在途，包含等待手动重试的失败任务；超限立即拒绝并报 `QueueSaturated`（快门不会被无声丢弃）。
- **崩溃恢复**：新任务先写入 `noBackupFilesDir/camera-core/pending_photos.tsv` 再拍，显示名包含稳定 UUID，journal 保存原目的地和尝试次数；下次 `open()` 先按稳定 ID 查询已发布成品，未发布才重投并发布 `RecoveredPhoto`。旧 `filesDir` 记录会迁移，无法读取的 journal 不会阻塞新拍摄。这是至少一次处理 + 持久化去重，不承诺跨进程 exactly-once。
- **有界保存与重试**：保存队列跨重绑存活，`ArrayDeque` + 单 worker 串行保存。每次尝试先持久化计数，目标查询失败也计入最多 3 次的上限。仍可重试的失败任务保留临时文件并占用配额，由 `retryFailedPhotoSaves()` 触发重试。SAF 恢复验证 JPEG 完整性，临时源文件可用时核对内容，再决定复用或重写目标。
- **录像收尾**：主动停止、Finalize、看门狗和关闭共用幂等收尾；每次录制按 generation 隔离迟到事件。Finalize 15 s 未到达会关闭 recording、隔离输出并报 `Timeout`，之后可以再次录像。
- **残片保护**：Android 10 及以上的相册录像使用核心预留的 MediaStore pending 行，并把 fd 交给 CameraX。核心在 `MediaExtractor` 验证视频轨道后才解除 pending。不可播放文件进入隔离，达到时长或文件上限时仍保留已验证素材。
- **变焦幂等**：绝对输入立即 `snapTo`，相对输入累加后缓动；镜头切换前记录倍率，重绑后自动恢复并夹到新范围。
- **对焦防陈旧**：只有出现过扫描态（PASSIVE/ACTIVE_SCAN）或状态发生变化后的 `FOCUSED_LOCKED` 才算成功，恒定焦点算法不会误报。

## 构建与验证

```bash
export JAVA_HOME="C:/Program Files/Microsoft/jdk-17.0.20.101-hotspot"
./scripts/verify-p0.sh jvm
# 等价的原始 Gradle 门槛：
./gradlew :camera-core:assembleDebug :camera-core:testDebugUnitTest :camera-core:lintDebug
./gradlew :camera-core:assembleRelease

# 有已授权实体机或模拟器时执行冒烟、MediaStore、拍照跨重绑、会话、照片进程死亡恢复及测试 Provider 故障注入；长跑默认跳过。
./scripts/verify-p0.sh device
# 显式选择 2 小时开发阻断或 8 小时发布耐久，确保设备供电且空间足够。
./scripts/verify-p0.sh soak 7200
./scripts/verify-p0.sh soak 28800
```

设备脚本在 `adb get-state` 失败时立即停止。adb 不在 PATH 时，用 `ADB=/path/to/adb` 指定；多设备环境使用 `ANDROID_SERIAL`。报告位于 `camera-core/build/reports` 和 `camera-core/build/outputs/androidTest-results`。测试只清理自己生成的文件/媒体行，耐久每段校验后删除该段并记录实际分辨率、帧率和 fd。8 小时 FHD/20 Mbps 基线累计写入约 72 GB（不是同时占用），不包含音频和容器开销；请求画质不等于设备实际输出。

2026-11-24 实际验证：**153 个 JVM 单测通过（0 失败、0 错误、0 跳过）**，lint 0 error、16 warning；`assembleDebug`、`assembleRelease` 通过。API 36 的 Pixel 9 配置模拟器的设备 XML 共 15 项：**14 个短时设备场景通过（0 失败、0 错误；另有显式 soak 1 项默认跳过）**：私有录像和 MediaStore 录像均完成真实 `MediaExtractor` 可播放性检查，MediaStore 非 pending、非空，私有残片可跨 Core 恢复；50 张照片跨 10 次重绑无重复、无失败，拍照后 `closeAndAwait()` 等待保存完成；`P0SessionDeviceTest` 验证并发 `open/switchLens/open` 串行执行、`open` 期间同步 `close()` 非阻塞且迟到操作失效，以及录像中拒绝重绑后成品仍可播放。`P0CameraInterruptionDeviceTest` 用同进程第二个 Camera2 客户端触发真实相机服务冲突，验证 `InUse` 中断、释放后有限恢复及同一 Core 录像可播放；这不代表跨应用优先级或实体机抢占已验收。`P0ProcessDeathTest` 分别在独立测试进程发布私有文件、MediaStore 和独立测试 Provider 的 SAF 照片后、journal 清账前 kill 该进程，由重启后的新进程和 `CameraCore` 恢复原记录；同一显示名仅有一个可解码成品，MediaStore 结果为非 pending 的 `content://` URI，SAF 结果保留实际 16×12 宽高和字节数，`.part` 与磁盘 journal 记录均清理。`P0ProviderDeviceTest` 通过测试 APK 的独立进程 `DocumentsProvider` 注入打开拒绝和有界阻塞，分别验证 `PermissionMissing`、10 秒分配软超时、文档回滚、迟到 fd 关闭及同一 Core 恢复可播放录像；这不等同于系统 SAF 持久授权真实撤销。额外连续三轮 50 张／10 次重绑专项也通过。
65 秒短耐久完成 3 段录像并逐段验证、删除，fd 样本为 158→156→155。首次两小时请求在 15 分 30 秒退出：前 28 段完成并删除，第 29 次 fd 即时采样由基线 159 升至 229，不能计为通过。首次取样修正的 240 秒定向复现完成 7 段，fd 为 217→215→204→217→168→231→189，实际输出为 720×1280、13–22 fps；进一步按真实峰峰值限制静默窗口后，另一次复测在第 4 段由基线 135 升至 170，仍超过原上限 32 而失败。以上短测均不替代两小时验收。

2026-11-17 的临时十二段生命周期诊断中，各段删除并空闲 5 秒后的 fd 在 164–217 间波动，关闭 10 秒后为 110，接近打开后的 108；该诊断没有执行正式 fd 预算断言，不算通过证据。CameraX 的 Finalize 不等于编码器立即释放，正式测试现改为在每段停止前的活跃编码阶段等待 fd 连续 1 秒波动不超过 2，保留相对首段最多增长 32 的预算；关闭后另等有界回收并检查同一预算，轨道验证和逐段删除要求不变。新观测点的 240 秒定向复测完成 7 段并逐段验证、删除，活跃 fd 为 188→186→192→187→188→187→189，关闭后为 110（打开后为 107）；实际输出为 720×1280、6–12 fps。随后完整 `soak 7200` 重跑完成 **192 段**，全部逐段验证并删除；同次 6 项设备测试 0 失败、0 跳过。活跃 fd 为 283–302（首段 301，原始采样 279–304），关闭后为 210（打开后为 218）；实际输出均为 720×1280、7–12 fps。测试请求 FHD/30，不把请求值当成实际成片配置。测试前后 `/data` 和 `/sdcard` 的 `df -h` 均显示已用 1.2 GB、可用 4.4 GB。**本次仅表明两小时模拟器开发阻断通过；8 小时耐久和实体机验收尚未完成，不能据此排除持续泄漏或视为 P0 发布验收完成。**JVM/fake 本身不证明真实 CameraX、MediaStore/SAF 或设备行为；模拟器测试也不覆盖厂商 3A、系统 SAF 持久授权真实撤销、满盘、存储拔出、MediaStore 发布更新失败、真实传感器拍摄或录像中的进程死亡、真实断电、跨应用或实体机相机抢占，以及中低端/高端实体机性能。

六项稳定性修复复验（2026-11-24）。156 项 JVM 单测通过，Lint 为 0 错误、16 条警告，Debug、Release 和设备测试 APK 构建通过。API 36 模拟器通过 19 项短时测试，另单独通过 65 秒录像耐久，3 段均可播放。实体机和本轮 2/8 小时耐久仍待验证。

## 已知限制

- 录像 during 旋转不会改变视频方向（CameraX 把 rotation 烘进已绑定的用例），需要 `open()` 重绑；拍照可通过 `updateRotation()` 即时纠正。
- SAF 录像输出走 `FileDescriptorOutputOptions`，需要 API 26+；更低版本请用相册或私有目录。
- 扩展（夜拍/HDR）由厂商实现决定，`ExtensionPreference.AUTO` 在不支持的机型上静默回退到标准管线。
- `targetSdk 34`：为与 Alibi 保持一致；库本身不声明 targetSdk 行为，最终以宿主为准。
