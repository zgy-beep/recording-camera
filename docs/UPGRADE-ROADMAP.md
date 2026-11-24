# camera-core 核心升级路线图（稳定 / 性能 / 速度）

> 范围：`camera-core` 库内核。**不含任何 UI 设计**（`PreviewView` 由宿主提供，本库只提供能力）。
> 依据：源码逐行审计（CameraX 1.5.3 实际字节码核对）+ 官方 1.6/1.7 release notes + 同类优秀项目实现。
> 证据说明：未标“已完成”的 `文件:行号` 是初始审计快照，不能当作当前源码位置；已完成条目单独标记，当前能力与执行顺序以 `docs/CAMERA-CORE-QUALITY-PERFORMANCE-REPORT.md` 为准。固定毫秒均为未实测估算，不是收益承诺。

---

## 0. 一句话结论

内核的**架构选择是对的**（单会话多 use case、串行保存队列、先记账再拍、防抖包络），比 Alibi 上游"每切模式整轮重绑"领先一个档次；
初始审计的欠账集中在五处：**① 相机生命周期完全没观测、② 若干失败路径没有清场（会越用越坏）、③ 录像的"失败语义"整体是反的——`hasError()` 即删文件、`Finalize` 不是唯一出口、`close()` 直接丢 output、没有 `moov`/分段兜底、④ 打开/快门关键路径上有 3 段可白拿的延迟、⑤ 没有用上 CameraX 1.6 起才有的兜底能力（Media3 muxer / Feature Group / CameraPipe）**。

2026-11-04 进度：A1 的真实会话状态、串行化与有限恢复，A4 的录像幂等收尾、残片验证和错误分类，A5/A6 的照片保存队列、持久去重与孤儿清理，以及 S3 的关闭解绑已有核心实现与 JVM 回归。
2026-11-05 进度：报告 §2.4 已明确成品事实来源、最新状态投影与 best-effort 事件契约，异步媒体失败同步反映到 `state.error`；没有引入默认持久 outbox。
2026-11-06 进度：报告 §2.1、§2.5–§2.7 的配置生效点、异步录像输出分配、存储错误/隔离恢复索引及变焦/对焦异常边界已有核心实现与 JVM 回归；新增可执行设备测试和 `scripts/verify-p0.sh`。
2026-11-16 进度：151 个 JVM 单测、lint、Debug/Release 通过。Pixel9_API36 模拟器已完成真实私有/MediaStore 录像及可播放性、私有残片恢复、拍照后有序关闭、50 张／10 次重绑和 65 秒／3 段短耐久；额外连续三轮拍照重绑专项通过。设备实测还修复了 CameraX 重放旧会话状态造成的提前 READY/错误断连，并在重绑和有序关闭中等待已接受的传感器回调。模拟器结果不替代实体机、真实故障注入及发布耐久验收。

按本文 M0→M4 顺序推进，预期可以拿到：

| 指标 / 场景 | 初始审计（未实测估算或旧行为） | 目标 | 主要来源 |
|---|---|---|---|
| `open()` → `READY` p50（冷启） | 575–1770 ms | 100–300 ms | 预热 + 扩展惰性化 + 能力缓存（B1/B2/B4） |
| `open()` → `READY` p50（切镜头/重绑） | 375–1330 ms | 50–200 ms | 去掉 `unbindAll`（B3） |
| 快门 → 有视觉反馈 p95 | 500–2000 ms | ≤150 ms | postview + MediaStore 直写 + journal 移出主线程（B7/B8/B9） |
| 连续录像 2 h | 进程被杀/断电后 MP4 可能不可播 | 可播（或可恢复） | CameraX 1.6 Media3 muxer（C1） |
| 被其他 App 抢占相机 | 原实现永久卡在 `READY`；当前已有 `INTERRUPTED` 和有限恢复，真机待验收 | 可观测中断 + 有限恢复 | `CameraState` 观测（A1） |
| 连拍 100 张 + 中途 rebind | 可能出现重复照片 / 孤儿 `.part` | 0 重复、0 孤儿 | journal 所有权 + part GC（A3/A4） |
| 开了防抖的中低端机 | 「预览正常，但 `startRecording` 永远 `NotReady`」（能力"或"合并导致 bind 抛错后被降级链吃掉） | 一次 bind 成功或明确报 `StabilizationDegraded` | S13/S16/S17 + C2 |
| 磁盘写满 | 原实现可能删除唯一有效素材；当前按错误码分类且不删除已验证素材 | 保留已验证素材 + `StorageInsufficient`；不新增 `VideoPartialSaved` | A4 |

---

## 1. 对标：从这些项目直接抄什么

| 项目 | 抄什么 | 对应条目 |
|---|---|---|
| `androidx` **camera-samples**（CameraXBasic / CameraXAdvanced / CameraXVideo） | `cameraInfo.cameraState.observe` 驱动状态机；`startFocusAndMetering` future 为唯一对焦结论（不自设更短超时）；不对 `ImageCapture` 钉 `CONTROL_AF_MODE`；`setLinearZoom`；`UseCaseGroup` + `ViewPort`；切换画质用 rebind 而非 `unbindAll` | A1、A2、B3、B10、C5 |
| **GrapheneOS Camera** | `ImageAnalysis` 用独立 `HandlerThread`；`DisplayListener` 驱动旋转；app 级 saver 单例 + 持久化队列表（保存不属于 use case 生命周期）；`cameraState` 的 `CLOSED/ERROR` 重建会话 | A3、B5、B6、B10 |
| **AOSP Camera2Video / MediaProvider** | 写失败即删除已插入的 pending 行；`_display_name` 用 UTC 时间戳；`MediaScannerConnection` 删除后必须重扫 | A5、B9、C3 |
| **Alibi**（本库上游） | 扩展 OFF 先短路再取 manager；`withContext(Dispatchers.IO)` 包住 provider/manager；`ZoomRequestQueue` 的"单飞 + 最新值覆盖 + 不把延迟当失败" | B1、B4、B10 |
| **AndroidX Media3** | 1.6 起 `VideoCapture` 默认 Media3 muxer，进程被杀也不产生不可播 MP4；`Recorder` 音频参数（1.7） | C1、C4 |
| **OpenCamera** | 机型 quirk 表（按 `Build.MODEL` / `INFO_SUPPORTED_HARDWARE_LEVEL` 关掉不可用组合），用于替代"4 步试错" | B6 |
| **CameraX 1.6 `CameraXConfig`** | `setAvailableCamerasLimiter` + 预热，砍掉首帧前 300–700 ms 的 provider 初始化 | B2 |

---

## M0 立即可做（低风险，1–2 天，先止血）

**这 6 组改动大多在 10 行以内（A4 会牵出录像收尾的统一改造），但分别对应"进程崩溃""永久卡死""越用越坏""满盘删素材"四类事故，应当先合并。**

### A1 订阅 `CameraState`，`READY` 只在 `OPEN` 后置位（核心改造已落地，真机待验收）

- **已完成**：`CameraStateMonitor` 只接受当前 generation 的真实 `OPEN`；`open()` 等待该状态后才成功返回。中断进入 `CameraStatus.INTERRUPTED`，按错误区分 `InUse`、`Disconnected`、`CameraUnavailable` 与 `SessionLost`。
- **已完成**：`CameraSessionGate` 串行执行打开、切镜头和配置重绑；`close()` 同步失效当前代次。重绑、失败和关闭移除 observer，旧 OPEN 不会直接恢复 READY。
- **已完成**：可恢复错误按 250/500/1000 ms 最多重试 3 次；宿主主动操作取消自动恢复。provider/OPEN 等待有超时，但同步 `bindToLifecycle` 没有硬取消，绑定返回后通过 generation 检查隔离迟到结果。
- **2026-11-16 设备修复**：在本轮绑定前安装 observer，并过滤 CameraX 重放的缓存 `OPEN`；首次真实打开前的缓存 `CLOSED` 不再误报断开。三轮真实 50 张／10 次重绑专项通过。
- **回归测试**：`CameraStateMonitorTest` 和 `CameraSessionGateTest` 共 10 例，覆盖真实 OPEN、缓存状态重放、`OPENING` 携带 `StateError`、旧代次、重复中断、detach、互斥和有限退避策略。
- **兼容性**：新增公开 `INTERRUPTED` 与 `SessionLost` 属于 MAJOR 级源码兼容影响，宿主 exhaustive `when` 必须补分支。
- **2026-11-20 模拟器验收**：`P0CameraInterruptionDeviceTest` 以同进程第二个 Camera2 客户端触发真实相机服务冲突，验证 `InUse` 中断、释放后的有限恢复及同一 Core 可播放录像；同时修复 `OPENING` 携带 `ERROR_CAMERA_IN_USE` 被忽略的问题。该测试不代表跨应用优先级或实体机抢占已覆盖。
- **仍未完成**：跨应用/实体机抢占与断开恢复、Monkey、实体机并发和厂商 Camera2 行为仍需实体机验收；首帧埋点仍待 P1 统一实施，不能把 CameraState.OPEN 当作首帧。详见 `docs/CAMERA-CORE-QUALITY-PERFORMANCE-REPORT.md` §2.2、§2.8。

### A2 对焦：超时预算重排 + 跨线程状态机单线程化（核心已落地，真机待验收）

- **初始证据**：旧实现 `DEFAULT_TIMEOUT_MILLIS = 2_500` 早于 CameraX 自动取消和内部 AF 窗口；`generation`/`pending`/`tracker` 还被相机回调线程直接读写，存在旧锁焦完成新请求的风险。
- **已完成**：CameraX `setAutoCancelDuration(5, SECONDS)`，本地超时 6 s；Camera2 回调只把 AF 状态与接收时 generation 打包进 `Channel(CONFLATED)`，tracker、pending、settle 均在主线程 scope 收敛。同步硬件异常转为对焦失败，调用方取消恢复 Idle 并取消硬件操作。
- **额外修复**：新绑定没有当前会话 AF 基线时，首个缓存 `FOCUSED_LOCKED` 不再完成请求；`FocusControllerTest` 覆盖 AF/Future 投递、旧代次、5/6 s 窗口、同步失败和调用方取消。
- **仍需验收**：低光真机对焦成功率、≤6 s 收敛和终态稳定性；JVM fake 不证明厂商 3A 行为。

### A3 变焦管线封住异常逃逸（核心已落地，真机待验收）

- **初始证据**：旧 `ZoomDispatcher` 没有局部捕获硬件 Future 异常，worker 退出后变焦失效；提交时提前推进 `submittedRatio` 又会阻止失败后的重试。
- **已完成**：局部捕获硬件异常并计入 `failedCount`，取消异常继续传播；`onResult` 统一回传成功/失败/超时，`submittedRatio` 只在成功后确认，失败、超时和 detach 后允许重试最新值。不增加全局 `CoroutineExceptionHandler`，不自动无限重试。
- **回归测试**：`ZoomDispatcherTest` 覆盖异常后继续消费、failedCount 和成功确认；`ZoomController` 保持 latest-wins 与单次在途。
- **仍需验收**：真机拔插/抢占和真实硬件 Future 延迟；150 ms 看门狗的跟手性调优仍是独立性能实验，不在稳定修复中预设收益。

### A4 录像 `Finalize` 必须是唯一收尾出口（核心改造已落地，真机待验收）

- **已完成**：Finalize、停止、关闭和看门狗统一走幂等 `finish()`；每次录制使用 generation，旧事件不能清理下一代；重复停止不会重挂看门狗。超时和同步关闭都会关闭 recording 并清理/隔离输出，不再直接丢弃 `output`。
- **已完成**：输出验证和清理在 IO 调度器执行；公开 `CameraCore.closeAndAwait(timeoutMillis)` 以统一总预算等待已接受的传感器回调、照片保存队列和录像 Finalize，同步 `close()` 保持非阻塞，并在清理 Job 结束后才取消共享 scope。
- **已完成**：正常完成、时长/文件上限、满盘和编码失败按错误码分类；发布前使用 `MediaExtractor` 验证视频轨道，不可播放文件进入隔离，不发送正常 `VideoSaved`。没有引入语义未定的 `VideoPartialSaved`。
- **回归测试**：`VideoRecordingControllerTest` 覆盖 Finalize 缺失、重复、跨代迟到、同步关闭、有序关闭超时、上限/满盘和不可播放残片；`PhotoCaptureControllerTest` / `PhotoSaveQueueTest` 覆盖照片传感器与保存两侧语义，API 契约锁定公开入口。
- **2026-11-06 新增**：异步输出分配、Preparing 停止/关闭、10 s 软超时与迟到输出回滚；存储错误分类及 `QuarantinedVideoStore` 持久索引、公开查询/删除入口已有 JVM 回归。
- **2026-11-16/17 模拟器验证**：私有/MediaStore 录像真实可播放，MediaStore 非 pending、非空，私有残片跨 Core 恢复及拍照后有序关闭通过；65 秒／3 段短耐久逐段验证、删除，fd 无持续增长。首次两小时请求在第 29 次即时 fd 采样时失败，不能计为通过；严格静默窗口短复现也在第 4 段由 135 升至 170，超过原上限 32。临时十二段生命周期诊断显示空闲 fd 在 164–217 间波动，关闭 10 秒后回落至 110（打开后为 108），但诊断不代替正式断言。现改为停止前的活跃编码阶段采样、关闭后有界等待回收，保留原预算；新观测点的 240 秒／7 段定向复测通过，活跃 fd 为 186–192，关闭后为 110（打开后为 107）。随后完整 7200 秒重跑完成 192 段，全部轨道验证并删除；活跃 fd 为 283–302（首段 301），关闭后为 210（打开后为 218），实际输出均为 720×1280、7–12 fps。同次 6 项设备测试 0 失败、0 跳过，两小时模拟器开发阻断通过；8 小时耐久和实体机验收仍未完成。
- **2026-11-17 会话设备验收**：`P0SessionDeviceTest` 的并发 `open/switchLens/open`、打开中同步 `close()` 和录像中拒绝重绑 3 个场景通过，成品可播放；公开门面的已验证范围不再只是拍照后有序关闭。
- **2026-11-20 Provider 故障验收**：`P0ProviderDeviceTest` 使用独立进程测试 `DocumentsProvider` 注入打开拒绝和有界阻塞，验证 `PermissionMissing`、10 秒分配软超时、文档回滚、迟到 fd 关闭及同一 Core 恢复可播放录像；测试仅覆盖该夹具，不代表系统 SAF 持久授权真实撤销。
- **仍未完成**：系统 SAF 持久授权真实撤销、满盘、存储拔出、MediaStore pending/发布更新故障注入、跨应用/实体机相机抢占、录像中进程死亡/真实断电及实体机可播放性仍需验收，详见 `docs/CAMERA-CORE-QUALITY-PERFORMANCE-REPORT.md` §2.1、§2.3、§2.8。照片侧私有文件、MediaStore 和独立测试 Provider 的 SAF“已发布未清账”恢复窗口已完成模拟器进程死亡验证，不扩大为系统 SAF 授权撤销或录像恢复结论。

### A5 照片 `.part` 生命周期闭环（核心改造已落地，真机待验收）

- **已完成**：拍摄失败与同步 `takePicture` 抛错统一清理临时文件、journal 和配额；保存失败保留可重试证据，达到 3 次上限后明确报错并清理。启动时在 IO worker 迁移旧目录，只删除不被有效 journal 引用的 `.part` 孤儿。
- **已完成**：新照片中间文件和 journal 均位于 `noBackupFilesDir/camera-core`，避免 Auto Backup/设备迁移把未完成照片带到新设备。
- **回归测试**：`PhotoSaveQueueTest` 覆盖拍摄失败、保存重试上限、失败配额、孤儿清理和旧目录迁移。
- **仍未完成**：人为满盘、存储卸载和真实备份/恢复仍需 instrumentation/真机验收；被有效记录引用的 `.part` 应保留重投，不以“目录清零”为正确目标。

### A6 让 journal 具备所有权，消灭 rebind 双写（核心改造已落地，真机待验收）

- **已完成**：保存队列由每个 `CameraCore` 持有并跨重绑存活，重绑只替换轻量 `PhotoCaptureController`，不再重新启动恢复 worker。该实现不是跨多个 `CameraCore` 的全局单例。重绑在解绑前等待已接受的传感器回调，保存队列继续 draining。
- **已完成**：journal 按路径在进程内共享，capture ID 的进程内认领阻止其他队列接管活跃任务；稳定 UUID、原目的地和 attempts 持久化，恢复先查询已发布成品，命中只补清理而不重复 `store()`。语义是至少一次处理 + 持久化去重，不是跨进程 exactly-once。
- **回归测试**：`PhotoSaveQueueTest` 10 例覆盖跨 owner 去重、发布后 journal 未清理窗口、关闭超时接管及目录枚举期间新拍照不被孤儿清理误删的竞态；`PhotoCaptureControllerTest` 4 例覆盖传感器 draining、失败、超时和取消。
- **2026-11-16 模拟器验证**：`P0CaptureRebindTest` 每组 5 张立即重绑，共 50 张，按完整 capture UUID 核对成品、失败与 `.part`；额外连续三轮通过，并验证拍照后有序关闭。它不是进程死亡测试，不能把被拒绝的快门计入成功。
- **2026-11-24 进程死亡恢复验证**：`P0ProcessDeathTest` 分别在独立进程发布私有文件、MediaStore 和独立测试 Provider 的 SAF 照片后、journal 清账前 kill 进程，重启后的新 `CameraCore` 从真实磁盘 journal 恢复；同一显示名仅有一个可解码成品，MediaStore 结果为非 pending 的 `content://` URI，SAF 结果保留实际 16×12 宽高及字节数，`.part` 删除且 journal 清账。SAF 宽高恢复缺陷由设备回归先红后绿验证。该结果不覆盖真实传感器拍摄中进程死亡、真实系统 SAF 授权撤销、录像恢复或真实断电。

---

## M0.5 画质 / 运动模糊 / 快门效率（本批已落地）

用户反馈原话："画质我目前不太满意，还有拍照效率，反应灵敏度，性能，移动会模糊等等问题"。
这一批不改 API 形状（`PhotoConfig`/`VideoConfig` 字段未变），只改"同样的配置怎么落到相机请求上"。

### Q1 静态照片尺寸从"越大越好"改成"binning 上限"（已改）

- **证据**：原 `UseCaseFactory.kt` 用 `FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER` + 固定 4032×3024 目标。48/64/108 MP quad-bayer 传感器上报的"更大档"是**非 binning 读出**：单像素信噪比更差、ISP 降噪被绕过、编码耗时数倍，观感反而更软。
- **改法**：新增 `PhotoTargetSize.captureTarget(aspect, quality)`（`photo/PhotoTargetSize.kt:43-48`）：4:3 → 4032×3024，16:9 → 3840×2160，SPEED → 3264×2448 / 3264×1836；`imageCapture()` 的 fallback 改为 `FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER`（`internal/UseCaseFactory.kt:77-85`），永远不再向上摸到满分辨率档。
- **验收**：108 MP 机型出图长边 == 4032（或 3840），快门→回调耗时下降；`PhotoTargetSizeTest` 覆盖三种 quality × 两种比例。

### Q2 不再在静态请求上钉 `CONTROL_AF_MODE`（已改，画质收益最大的一条）

- **证据**：原 `UseCaseFactory.kt` 对 `ImageCapture` 设 `CONTROL_AF_MODE_CONTINUOUS_PICTURE`。拍摄请求带着这个模式，会在锁焦之后**重新进入连续扫描**；帧在中途采样 → 画面发虚，尤其室内/近摄。
- **改法**：整段删除，并把原因写进注释（`internal/UseCaseFactory.kt:102-106`）。3A 交回 CameraX 的 precapture 序列（它会做 AF/AE 预捕获 + 锁定）。
- **注意**：`CameraCapabilities.continuousAutoFocusSupported` 保留（宿主可读），`CaptureProfile.continuousAutoFocus` 字段已删。

### Q3 OIS 从"仅 SPEED"改为"所有静态模式"（已改）

- **证据**：原 `CaptureProfileFactory` 只在 `PhotoQuality.SPEED` 开 `LENS_OPTICAL_STABILIZATION_MODE_ON`。而 1/30 s 手持抖动就是 12 MP 帧糊掉的主因，BALANCED/QUALITY 反而最容易糊。
- **改法**：`CaptureProfile.opticalStabilization = !extensionActive && opticalStabilizationSupported`（`internal/CaptureProfile.kt`）。扩展（Night/HDR）管线自己管 3A，保持关闭。

### Q4 视频"移动就糊"：OIS + 曝光下限 + 码率（已改）

- **证据**：`VideoOutputFactory.createVideoCapture` 原来只设 `setVideoStabilizationEnabled`（EIS 只是裁剪 + 平移补偿，不解决运动模糊）；不设 `CONTROL_AE_TARGET_FPS_RANGE` 时 AE 可在 15..30 档里把曝光拉到 1/15 s；`createRecorder` 不设码率 → 用 CameraX 面向"发消息"的低码率。
- **改法**：
  - `createVideoCapture(...)` 新增 `opticalStabilizationSupported` / `frameRateRanges` 两个参数，用 `Camera2Interop` 设 `LENS_OPTICAL_STABILIZATION_MODE_ON`；`decision.frameRate == null` 时自动挑 `motionFrameRateRange(ranges)` 并设 `CONTROL_AE_TARGET_FPS_RANGE`（`video/VideoOutputFactory.kt:89-95`）。
  - `motionFrameRateRange`：只保留 `first >= MOTION_FPS_FLOOR(30)` 的档，取**最高上限**（上限越高，传感器可选的最长曝光越短），同上限取最窄区间。
  - `defaultBitRate(quality)`：LOWEST 4 / SD 6 / HD 12 / FHD 20 / UHD 45 Mbps（`video/VideoOutputFactory.kt:72-79`），`config.bitRate` 显式设置时优先。
- **验收**：`VideoCaptureQualityPolicyTest`；真机看 1080p 走动画面纹理（树叶、地砖）不再糊成一片，UHD 码率 ≈45 Mbps。

### Q5 journal 改 append-only（快门路径少一次全表重写）

- **证据**：`PendingPhotoJournal.record()` 原来每次 `writeText(全表)`，且在 `takePicture` **之前**于主线程执行（`PhotoCaptureController.kt:104-113`）→ 连拍 O(n²) 磁盘 IO，直接吃快门响应。
- **改法**：整文件重写为追加日志：`record`/`markSaving` 各追加一行，删除写 tombstone 行（`"-\t<id>"`），死行超过 `entries.size + 8` 时 compact（tmp + rename）；坏行跳过而不是删全表（`storage/PendingPhotoJournal.kt`）。
- **验收**：`PendingPhotoJournalTest` 全绿；连拍 20 张时主线程单次 `record` 为 O(1)。

> 仍未做（按 M1/M2 顺序）：`ImageCapture` 直写 MediaStore（B8，砍掉 filesDir→相册整文件拷贝）、postview（B9，按快门即出图）。视频 Finalize 核心改造见 A4，真机验收仍未完成。

---

## M0.6 API 契约（本批已落地）

目标不是"多几个方法"，而是让宿主能**在不重绑的前提下改配置**、能**用 `when` 处理失败**、能让 **Java 宿主按稳定名字调用**。

### P1 配置热更新：`updateConfig(config)`

- **原则**：只把真正在操作时读取的字段列为热更新；不能为了预览不中断而让配置永远不生效。
- **当前分类**：
  - **就地/下一次操作生效**：`photo.destination/mirrorFrontCamera`、`video.destination/audioEnabled/maxDurationMillis/maxFileBytes`、两个 timeout；`rotationSource` 替换活动来源并同步 Preview/ImageCapture 和空闲 VideoCapture。
  - **需要重绑**：`lens`、`extension`、`bindVideoUseCase`、`keepAnalysisStreamForAutofocus`、`photo.quality/aspectRatio/preferHardwareJpeg/jpegQualityOverride/maxPendingCaptures/maxPendingBytes`、标准管线 `photo.flashMode`、`video.quality/aspectRatio/bitRate/stabilization/frameRate`。
- **语义**：需要重绑且**正在录像**时返回 `InvalidState`，不打断录像；否则经 `sessionGate` 重绑。标准闪光变化必须重新计算 ZSL，扩展管线保持厂商闪光策略。`setFlashMode()` 为异步请求，不宣称返回时已经生效。
- **验收**：`ConfigDiffTest` 11 例覆盖码率、闪光/ZSL、旋转源及两类划分；真实管线应用效果仍需设备验证。

### P2 权限与可用性前置判断

- `CameraCore.requiredPermissions(audioEnabled)` / `missingPermissions(context, audioEnabled)` / `isSupported(context, lens)`，均 `@JvmStatic @JvmOverloads`：宿主可在渲染 UI 前就知道该不该申请权限、这台机器有没有前摄，而不是等 `BindFailed`。
- 内部也接上了：`open()` 先查 CAMERA（缺失直接 `PermissionMissing`，不再白等 provider 5 s），`startRecording()` 先查 RECORD_AUDIO（`audioEnabled=true` 时缺失直接失败，不再靠 `CameraX` 抛 ISE 崩溃）。

### P3 错误模型补齐可恢复性

- 新增 `InUse`（相机被别的 App 占用）、`Disconnected`（策略/物理断开）、`StorageInsufficient`；`Timeout` 增加 `cause`；降级链全失败时 `BindFailed.attempts` 保留真实尝试序号（`CameraBinder` 抛出即带 `attemptIndex`，门面的兜底包装只在非 `CameraError` 的意外异常时才回落为 0）。
- 新增 `CameraError.isRecoverable`（exhaustive `when`）：宿主可以据此决定"重试按钮"还是"去设置里授权"，不必自己维护错误清单。

### P4 变焦的线性位置

- `ZoomMath.ratioForFraction/fractionForRatio` 做**对数**映射：`1×` 在任何机型上都落在滑杆的同一位置，广角端不再"一动就跳"；
- 对外暴露 `setZoomFraction(0..1)`（带 clamp、范围退化时返回 `minRatio`）与 `state.linearZoom`（跟随程序化变焦与捏合手势）。

### P5 二进制稳定：`@JvmName` + `@JvmOverloads`

- 返回 `Result<Unit>` 的 6 个入口此前被 Kotlin 改写成 `capture-IoAF18A` 之类带值类后缀的 JVM 名，Java 反射拿不到、Java 宿主只能按混淆后的名字猜。现在显式 `@JvmName("capture")` 等。
- 三个配置类加 `@JvmOverloads`，Java 侧出现逐级默认参数重载。
- `CameraCoreApiContractTest` 用反射锁定公开面（生命周期/拍照/录像/变焦对焦/手电/预览/静态助手/派生属性/错误可恢复性），成员被删或改名先在这里红。

> 本批验证：`assembleDebug`、`testDebugUnitTest`（92 例）、`lintDebug` 全绿（`--offline`）。仍未做：AAR 的 `binary-compatibility-validator` API dump（需要联网拉插件，等 `M4` 一起做）。

---

## M1 稳定性（P1，一周内）

| ID | 问题 | 证据 | 改法要点 |
|---|---|---|---|
| S1（核心已修复） | 原 `setFlashMode` 只改闪光而保留旧 ZSL | 初始证据：旧实现只改 `imageCapture.flashMode`；CameraX 1.5.3 无运行时 capture-mode setter | 标准管线经 sessionGate 异步重绑并重算 profile；扩展管线保持厂商闪光策略；`ConfigDiffTest` 锁定分类，真机待验收 |
| S2 | `CameraBinder` 的 use case 构建在 `try` 之外 | `CameraBinder.kt:74-108` 在 try(110) 外；抛出 → 逃出降级循环 → `CameraCore.kt:156` 包成 `BindFailed(0, …)` | 把构建挪进 `try`；`BindFailed(attempts, causes: List<Throwable>)` 保留每步原因 |
| S3（已修复） | 原 `close()` 的异步 unbind 读取已置空 provider | 初始证据：`CameraCore.kt:175-176` 先提交读取 nullable provider 的任务再置空 | `CameraCore.close()/finishClose()` 先使 generation 失效，捕获 provider 局部变量后异步解绑；同步入口保持非阻塞，公开 `closeAndAwait()` 统一等待照片与录像收尾 |
| S4 | `SimpleLifecycleOwner` DESTROYED 后 `resume()` 抛异常 | `SimpleLifecycleOwner.kt:23` `createUnsafe`、`:33` 直接赋 `RESUMED` | 改走 `handleLifecycleEvent(ON_RESUME/ON_PAUSE/ON_DESTROY)`；DESTROYED 后一律 no-op；加主线程断言 |
| S5（核心已修复） | 原 Focus 跨重绑缓存终态可能误完成新请求 | 初始证据：tracker 在主线程和相机线程共享，reset/attach 的会话边界不完整 | 回调携带接收时 generation 合流主线程；新绑定要求 AF 基线，缓存锁焦不能完成请求；`FocusControllerTest` 覆盖 |
| S6 | 变焦 ticker 不感知相机态 | `ZoomController.kt:116-125` 只看 `model.isAnimating`；`detach()` 只 `cancel()` | 循环条件加 `control != null`；`detach()` 里 `submittedRatio = NaN` |
| S7 | `MediaStore` 发布不校验 | `GalleryPhotoSink.kt:101-104` `openOutputStream` 为 null 时静默跳过；`:106-110` `update` 返回值不检查就 `source.delete()` | null → 删行抛错；`updated != 1` → 删行；发布前校验 `source.length() > 0`；补 `WIDTH/HEIGHT/DATE_ADDED` |
| S8 | API<29 扫描异步 + `discard` 不重扫 | `GalleryPhotoSink.kt:149-154` 回调为 null；`:168-183` 删除不通知 scanner | 用 `OnScanCompletedListener` + suspend 等待并返回 `content://`；删除后重扫 |
| S9 | 录像音频异常被吞 | `VideoRecordingController.kt:90-97` 只 catch `SecurityException` 且静默降级 | 用 `PendingRecording.withAudioEnabled(AudioConfig.Builder().setAudioSource(MediaRecorder.AudioSource.CAMCORDER).build())`；无权限时发 `VideoFailed(AudioPermissionMissing)` 而不是无声录制 |
| S10 | 自动停止只在 `Status` 到达时判断 | `VideoRecordingController.kt:181-205` | `Status` 粒度约 1 s，`maxDuration`/`maxFileBytes` 会超调；改用 `withFileSizeLimit()`（MediaStore 输出）或用高频计时器兜一层 |
| S11（已修复） | `retryFailedSaves` 绕过配额、无重试上限 | 初始实现重试重新取任务但没有预留配额与 attempts 上限 | `PhotoSaveQueue` 为失败任务保留原张数/字节配额，手动重试复用预留；journal 持久化 attempts，最多 3 次，最终失败明确上报并清理 |
| S12（已修复） | `close()` 后仍接受 `capture()` | 初始 `PhotoCaptureController` 没有 closed 状态 | 快门边界的 `@Volatile closed` 与保存队列关闭状态双重拒收，返回 `SessionClosed`；重绑只关闭旧 CameraX 快门边界，不中断 `CameraCore` 持有的保存队列 |
| S13 | 防抖能力"或"合并 → 绑定抛错 → **静默丢 video**（能预览、永远录不了） | `CameraCapabilitiesReader.kt:56-61,75` `stabilizationByCharacteristic \|\| stabilizationByRecorder`；`VideoOutputFactory.kt:70-72` 据此 `setVideoStabilizationEnabled(true)`；硬不支持时 `bindToLifecycle` 抛 `IllegalArgumentException`，被 `CameraBinder.kt:59-66` 第 3 步（去 video）吃掉 → 会话 Ready 但 `session.videoCapture == null`，`startRecording` 回 `NotReady`，`BindFailed` 还报告"降级成功" | 改 **AND**（characteristic && `Recorder.getVideoCapabilities().isStabilizationSupported`，Alibi 即如此）；只在 `enabled && supported` 时开；AUTO 降级发 `StabilizationDegraded` 事件而不是无声 |
| S14（核心已修复） | 原 AppPrivate/旧式相册输出未可靠创建父目录 | 初始证据：输出分配只构造 File | `StorageErrorPolicy.prepareFile()` 创建/验证父目录并检查挂载和基础空间；`StorageErrorPolicyTest` 覆盖，真实存储故障待验收 |
| S15 | 无 `RECORD_AUDIO` 自检：无声录制，或 `IllegalStateException` 穿透崩溃 | `VideoRecordingController.kt:89-97` 只 catch `SecurityException`；CameraX 随后 `checkState(recorder.isAudioSupported())` 抛 `IllegalStateException`，穿过 `CameraCore.kt:369-378`（无 try）；全库无 `checkSelfPermission` | 启动前 `ContextCompat.checkSelfPermission` + `recorder.isAudioSupported`；不可用则显式 `withAudioEnabled(false)` 并发 `VideoFailed(PermissionMissing(RECORD_AUDIO))` |
| S16（核心已修复） | 原固定帧率可能不是设备公布区间 | 初始证据：用目标 fps 构造 `Range(fps,fps)` | 仅返回实际公布区间，优先最窄，未命中时选最近区间；不硬退回未声明的 30..30；`VideoCaptureQualityPolicyTest` 覆盖 |
| S17（核心已修复） | 原防抖 QualitySelector 丢弃 decision.quality | 初始证据：固定 FHD/HD/SD 降级列表 | 从 decision.quality 向下、再向上回退，最高 FHD；完整 SessionConfig 组合预检仍留待独立依赖升级 |
| S18 | 无 `moov` 保护、无分段：进程被杀/断电 = 整段报废 | `VideoOutputFactory.kt:44-60` 未设任何 limit；CameraX 用 `MediaMuxer` 直写，`moov` 只在 finalize 追加 → 非正常终止留下只有 `mdat` 的文件（`ffprobe: moov atom not found`），且 `IS_PENDING=1` 连"可见但坏"都不是 | ① 分段：`setDurationLimitMillis(120_000)`，`ERROR_DURATION_LIMIT_REACHED` 视为成功并自动开下一段（对标 Alibi `IntervalRecorderService`）；② 启动时用 `MediaExtractor` + `MediaMuxer` 重封装残片（复制不重编码，顺带 `setOrientationHint` 解决 S19）；③ 升级 1.6.x 的 Media3 muxer（见 C1） |
| S19 | 录制中旋转无解：整段视频歪 90°，文档承诺"未实现" | `VideoOutputFactory.kt:63-64` `setTargetRotation` 只在 bind 时定；`CameraCore.kt:407-411` `updateRotation()` 只改 `imageCapture`；`VideoRecordingController.kt:45` `rotationSource` 参数 `@Suppress("unused")`；`MediaStoreOutput`（`:159-200`）不写 `ORIENTATION`（Q+ 该列只读） | ① `start()` 前用 `rotationSource.currentRotation()` 设 `videoCapture.targetRotation`，并在录制中让 `updateRotation()` 显式 no-op 而不是静默错改；② 停录后用 `MediaExtractor`+`MediaMuxer` 复制 sample + `setOrientationHint` 修正（S18 的修复器复用同一段代码）；③ 把实际 rotation 暴露给宿主做播放层旋转 |

---

## M2 速度（P1，两周内，按收益排序）

### B1 扩展解析惰性化 —— 每次 open 白付 120–400 ms（最坏 3 s）

- **证据**：`CameraCore.kt:197` `resolver.availableModes(...)` 在 `extension = OFF` 时也执行；`ExtensionsResolver.kt:36`/`:52` 各取一次 manager；`:72-76` `ExtensionsManager.getInstanceAsync(...).awaitValue(3000)`；`resolve()` 的 OFF 短路（`:48-50`）在 `availableModes` 之后。全部跑在 `Dispatchers.Main.immediate`（`CameraCore.kt:64`）。
- **改法**：`if (config.extension == OFF) { available = emptySet(); mode = OFF }`，`availableModes()` 移入 `resolve()` 且只在非 OFF 时调用；`(cameraId, lens)` 结果进程级缓存；manager 单例复用。整段 `withContext(Dispatchers.Default)`，bind 前回主线程。
- **验收**：默认配置（OFF）下 `open()` 不再触发任何 extensions binder 调用（打点断言）。

### B2 预热 `ProcessCameraProvider` + 限制可用相机

- **证据**：`CameraCore.kt:182-184` 每次 `open()` 都 `getInstance(appContext).awaitValue(5000)`（CameraX 内部是进程级 future，第二次≈0，但**首次** 300–700 ms 落在用户点击之后）。
- **改法**：宿主 `Application` 实现 `CameraXConfig.Provider`，配 `setAvailableCamerasLimiter(CameraSelector.DEFAULT_BACK_CAMERA)`（本库只用前/后摄；忽略无关摄像头可显著降低首次枚举成本）+ `setMinimumLoggingLevel`；提供 `CameraCore.warmUp(context)`（`Dispatchers.Default` 里 `ProcessCameraProvider.getInstance` + `availableCameraInfos`），建议宿主在 `onCreate` 调。
- **验收**：冷启 `open()` p50 下降 ≥50%；`warmUp` 之后首次 `open()` 无 provider 初始化打点。

### B3 重绑不要 `unbindAll()` —— 每次 +150–400 ms

- **证据**：`CameraCore.kt:144` 先 `unbindAll()` 再 bind；`unbindAll` 会让 CameraX 关闭 camera device，于是每次切镜头/改配置都多付一次 open + 一次 3A 收敛。
- **改法**：同一 selector + 同一 use case 集合 → 直接 `bindToLifecycle` 覆盖（CameraX 支持替换，不关设备）；确需清场用 `provider.unbind(preview, imageCapture, …)`。
- **验收**：`switchLens` p95 ≤200 ms；切镜头后首帧不黑屏。

### B4 能力读取进程级缓存 + 移出主线程

- **证据**：`CameraCapabilitiesReader.kt:50-54`/`:56-61`/`:72` 每次 bind 重算；`Recorder.getVideoCapabilities(cameraInfo)` 30–150 ms；`CameraCore.kt:199` `getCameraInfo` 是阻塞调用（10–80 ms）；`:201`/`:210` 还各算一次 `availableLenses` 与 `frameRateRanges`。
- **改法**：`ConcurrentHashMap<cameraId, CameraCapabilities>` 缓存（这些量是设备常量）；`getCameraInfo` + 能力读取挪到 `Dispatchers.Default`。
- **验收**：第二次 `open()` 的能力读取耗时 ≈0。

### B5 `open()` 加总超时；异步段可观测

- **证据**：`openTimeoutMillis` 只包 `:183` 的 provider future；`CameraBinder.kt:111` `bindToLifecycle` 无 deadline，设备卡在 surface 组合时 `open()` 永不返回。
- **改法**：`withTimeout(config.openTimeoutMillis) { bindSession(...) }`（bind 不可取消，但至少返回 `CameraError.Timeout("bind", ms)` 而不是挂死）；`BindFailed` 记每步耗时，`debugLogging` 下打出。

### B6 用能力预判替代"4 步试错"

- **证据**：`CameraBinder.kt:59-66` 四步只减 use case 数量，**从不降分辨率**（`:81-90` 四步共用同一 `imageCapture`）；第 4 步仅放松 preview。`UseCaseFactory.kt:139` `FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER` 会把 4032×3024 的目标**向上**选到 8000×6000/12000×9000（48/108 MP 传感器），内存与编码时间暴涨。
- **改法**：bind 前按 `INFO_SUPPORTED_HARDWARE_LEVEL` + `SCALER_STREAM_CONFIGURATION_MAP` 选组合（LEGACY 直接 3 路、不绑 analysis）；目标尺寸从 `getOutputSizes(JPEG)` 里挑真实存在的 ≤12 MP 4:3 尺寸，用 `CLOSEST_LOWER_THEN_HIGHER`；第 4 步改成"降 JPEG 到 8 MP"而不是只降 preview。（`availableConcurrentCameraInfos` 回答的是"多摄能否同时开"，与本问题无关，不要用它预判。）
- **验收**：中低端机首绑失败次数 = 0；高像素机拍出的 JPEG 不超过配置的目标像素。

### B7 journal IO 与保存链移出主线程

- **证据**：`PhotoCaptureController.kt:104` 在**快门按下前**同步 `journal.record`（一次全量读 + 解析 N 行 + 全量重写）；`:131-133` `takePicture(..., mainExecutor, ...)` 回调在主线程；`:206` `markSaving` 又一次全量重写；`PendingPhotoJournal.kt:34-37`。连拍时 O(n²)。
- **改法**：`takePicture(options, ioExecutor, cb)`（或回调里只 `scope.launch(Dispatchers.IO)`）；`markSaving` 直接删除（`Stage.SAVING` 无任何读取点）；journal 改 append-only（`FileOutputStream(file, true)` + 定期 compaction）+ 内存镜像，`load()` 只在启动时调一次；写路径加 `fd.sync()`（见 S-journal）。
- **验收**：单张快门主线程占用 ≤2 ms（StrictMode 无 `diskWrite` 命中）；连拍 20 张的总吞吐提升 ≥2×。

### B8 MediaStore 直写，砍掉 `filesDir → /sdcard` 全量拷贝

- **证据**：`GalleryPhotoSink.kt:90-110` 先把 JPEG 写进 `filesDir/pending`，再 `insert(IS_PENDING=1)` → `copyTo` → `update(IS_PENDING=0)`；一张 4–8 MB 的图等于写两遍。
- **改法**：`resolver.insert(... IS_PENDING=1)` 拿 uri → `ImageCapture.OutputFileOptions.Builder(resolver, uri, values)` 直接交给 `takePicture` → `onImageSaved` 里 `update(IS_PENDING=0)`，失败 `delete(uri)`。CameraX `ImageSaver` 已经处理好 `ERROR_FILE_IO` 与流关闭。journal 记录 uri 而非 path。
- **验收**：快门 → `PhotoSaved` p95 下降 ≥40%；`/sdcard` 写入量减半。

### B9 postview：按快门即出图

- **证据**：全库 `setPostviewEnabled` 0 命中；`PhotoCaptureController.kt:131-143` 只有 `OnImageSavedCallback`，而它的回调时机是"JPEG 完整落盘 + EXIF 写完"。
- **改法**：`ImageCapture.Builder().setPostviewEnabled(true).setPostviewResolutionSelector(…1280×960, CLOSEST_HIGHER_THEN_LOWER…)`；用 `takePicture(executor, OnImageCapturedCallback)` 拿 `onPostviewBitmapAvailable(Bitmap)`，立刻发 `PhotoState.PostviewReady`，最终 `PhotoSaved` 到达后替换。`onCaptureProcessProgressed(int)` 可驱动进度。
- **验收**：快门 → 缩略图 p95 ≤150 ms。

### B10 变焦跟手性三连修

- **证据**：`ZoomController.kt:118` `delay(16)`（非 vsync，120 Hz 屏上限 62.5 Hz）；`ZoomDispatcher.kt:83` 看门狗 150 ms，短于中低端机 `setZoomRatio` 的 p99（100–300 ms），导致"每个请求都判失败而硬件仍在顺序执行"；`ZoomController.kt:144` `submittedRatio` 提前推进 → 一次超时该比例永久静默失配；`grep zoomState` 只在 `CameraCapabilitiesReader.kt:35` 读一次，**从不回读设备真值**。
- **改法**：① ticker 改 `withFrameNanos`/`Choreographer.postFrameCallback`（vsync 对齐 + 跟随刷新率，`dt` 仍 `coerceIn(1f, 64f)`）；② 看门狗改 600 ms 且语义改为"延迟监控"而非"失败判定"（内层 `APPLY_TIMEOUT_MILLIS=2000` 是死代码，删）；③ `submittedRatio` 只在成功回调推进，失败置 `NaN` 并指数退避重试；④ 订阅 `cameraInfo.zoomState`（LiveData）作为 `state.zoomRatio` 的唯一权威；⑤ 动画域改用 `linearZoom` + `setLinearZoom`（`zoomRatio` 上等步长的视场变化非线性，导致广角端偏快、多摄切换跳变）。
- **验收**：60/120 Hz 上 pinch 视觉帧率 = 屏刷新率；`zoomState.zoomRatio` 与 `state.zoomRatio` 的偏差 ≤1%；连续 50 次变焦无一次超时。

### B11 旋转链路补齐

- **证据**：`CameraCore.kt:409-411` 只更新 `ImageCapture.targetRotation`；`WindowManagerRotationSource.kt:16-21` 用 `applicationContext` 的 `defaultDisplay`（API 30+ 多窗口/折叠屏错）；无 `DisplayListener`，只能靠宿主轮询 `updateRotation()`。
- **改法**：`updateRotation()` 同时设 `preview.targetRotation` + `imageCapture.targetRotation` + `videoCapture?.targetRotation`（1.5 允许运行时改）；旋转源改宿主 UI context 的 `display.rotation`（不可得时退回 `WindowMetrics`）；库内注册 `DisplayManager.DisplayListener` 并在 `close()` 注销；折叠屏可接 `WindowInfoTracker`。
- **验收**：横竖屏切换后取景方向与成片 EXIF 一致；录像中旋转不需要重绑。

---

## M3 能力与画质（P1–P2，一个月内）

### C1 升级 CameraX 1.5.3 → 1.6.2（本项收益最大且几乎零代码）

- **依据**：官方 release notes（2026-03-25 的 1.6.0、当前 stable 1.6.2；RC 线已到 1.7.0-rc01）。
- **能白拿的四件事**：
  1. **CameraPipe** 统一高性能栈（与 Pixel 相机同栈）——设备支持时自动更快的管线；
  2. **`VideoCapture` 默认集成 Media3 muxer** —— 修掉"进程被杀/意外中断导致 MP4 不可播"与 proxy FD 保存崩溃。对标车机场景这是**最关键的一条**；
  3. **Feature Group API**（`VIDEO_STABILIZATION` / `UHD_RECORDING` / `PREVIEW_STABILIZATION` / HDR / 60FPS）+ `isSessionConfigSupported` 预检 —— 直接替换 B6 的试错降级；
  4. **`SessionConfig` 转正**（含 `HighSpeedVideoSessionConfig`、`ExtensionSessionConfig`），`ExtensionsManager.getInstance` 挂起版。
- **迁移注意**：minSdk 默认 23（本项目 24，无碍）；1.5.3 已含 Android 17(API 37) dynamic-range 崩溃修复；`compileSdk 36` 足够。
- **验收**：录像中 `adb shell am force-stop <pkg>` 后 MP4 仍可播（或可被 `MediaExtractor` 打开）；现有 57 个单测 + lint 全绿。

### C2 用 `SessionConfig` / Feature Group 做"预检 + 一绑成功"

- **改法**：bind 前 `provider.isSessionConfigSupported(config)`（例如 `VIDEO_STABILIZATION + UHD + 60fps` 组合），不支持就直接走降质策略并**告知宿主**（`CameraCapabilities` 里暴露"最终生效组合"），不再靠 4 步 bind 试错。
- **验收**：日志里每次 `open()` 只有一次 `bindToLifecycle`（当前最坏 4 次）。

### C3 照片：尺寸真值、镜像、HEIF/UltraHDR 预研

- **尺寸真值**：bind 后读 `imageCapture.resolutionInfo?.resolution`，用它做预算估算、`fitsHardwareJpeg` 判断和 `SavedPhoto` 元数据（现在 `CameraBinder.kt:140-148` 的 `clampToHardware` 结果只用于一个布尔，实际下发尺寸仍是硬编码 4032×3024）。
- **镜像**：用 `setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)` 替代手写 `Metadata.isReversedHorizontal`（`PhotoCaptureController.kt:121-125`），少一次元数据分叉。
- **HEIF/UltraHDR**：1.6/1.7 已支持可查询的动态范围 profile；建议先做能力上报（`CameraCapabilities` 增 `dynamicRangeProfiles`），等宿主需求再启用拍摄。
- **ZSL 保持**：现有 `JpegPolicy.captureMode` 逻辑正确，唯一缺口是运行时 `setFlashMode` 破坏不变量（S1）。

### C4 视频：音频参数、编码格式、分段续录

- **音频**：当前没有 `AudioConfig`（`VideoRecordingController.kt:90-97`），默认走 MIC + 系统 AGC。行车场景建议 `MediaRecorder.AudioSource.CAMCORDER`（或 `UNPROCESSED`，若设备支持）以保留原始声压；1.7 后可调 `setTargetAudioChannelCount` / `setTargetAudioEncodingBitRate`。
- **编码格式**：1.7 起 `Recorder.getSupportedVideoMimeTypes()` / `setVideoMimeType()`；HEVC 在同码率下更清晰（但兼容性/解码开销需宿主可选）。
- **分段续录（loop recording）**：当前只有 `maxDurationMillis` / `maxFileBytes` 到点**停止**（`VideoRecordingController.kt:189-204`），命中即 `stop()`。行车记录仪的核心语义是"到点封一段、立刻开下一段"，建议在 `VideoConfig` 增 `segmentDurationMillis` / `segmentBytes`，由控制器在 `Finalize` 成功后自动 `start()` 下一段（并把上一段的 uri 连续发出），媒体索引由宿主维护。这是本库从"相机库"变成"行车记录仪内核"的关键一步，也是与 Alibi 上游最大的功能差异点。
- **验收**：设定 1 GB 分段，连续录 2 h，产生 ~N 段可播文件，段间丢帧 ≤1 帧。

### C5 `UseCaseGroup` + `ViewPort`：所见即所得

- **证据**：`CameraBinder.kt:110-111` 直接 `bindToLifecycle(…, *useCases)`，无 `UseCaseGroup`。分别选 crop 的 `Preview` 与 `ImageCapture` 在部分机型上 FOV 不一致（构图 ≠ 成片）。
- **改法**：`UseCaseGroup.Builder().addUseCase(preview).addUseCase(imageCapture).addUseCase(videoCapture).setViewPort(hostViewPort)`；`CameraCore` 增 `fun setViewPort(width, height, rotation)` 由宿主传入 `PreviewView.viewPort`。顺带减少 surface 组合搜索空间（bind 更快）。
- **验收**：预览框内的边缘与成片边缘像素级一致（±1%）。

### C6 逻辑相机与物理镜头

- **现状**：`CameraLens` 只有 `BACK/FRONT`（`Config.kt:15-22`），注释明确不做物理多摄，靠 logical multicam zoom 覆盖；未使用 `availableCameraInfos`。
- **改法**：短期在 `CameraCapabilities` 暴露 `physicalCameraInfos`（若有）与 `sensorRotationDegrees`；CameraX 1.7 支持 `getPhysicalCameraInfos()` + 物理相机 selector 后，增 `CameraCoreConfig.physicalCameraId: String?`（超广角/长焦直选）。另建议 `CameraLens` 增 `EXTERNAL`（USB/UVC，API 28+，运行时判定）。
- **验收**：宿主能列出"可用的逻辑/物理相机"并直连其中一台。

---

## M4 工程化与可观测（贯穿，持续）

| ID | 问题 | 现状 | 改法 |
|---|---|---|---|
| D1 | 尚未确定对外发布版本 | 已有 Git 仓库；构建脚本未声明库发布版本 | 由维护者确定首个版本及发布流程；不自行 commit、tag 或发布 |
| D2 | 没有 CI | 无 `.github/`；本地 153 个 JVM 单测、lint 0 error／16 warning 和 Debug/Release 已验证 | GitHub Actions 执行 `scripts/verify-p0.sh jvm`，不得把本地结果写成已有 CI |
| D3 | 没有 API 兼容性护栏 | 无 `binary-compatibility-validator`、无 api dump | 加 `apiValidation {}` 生成 `api/camera-core.api`，CI 校验；`CameraCoreConfig` 等 data class 的构造签名即二进制 ABI，加字段就是 breaking |
| D4 | 零日志 | `grep android.util.Log` → 0 命中；`runCatching{}.getOrNull()` 吞掉所有能力探测失败 | `CameraCoreConfig.debugLogging: Boolean` + 内部 `Logger` 接口；`runCatching` 改 `onFailure { log.w(...) }`；能力降级要能被宿主看到 |
| D5（照片已完成，视频待办） | 中间态放在 `filesDir` | 照片 `.part` 与 journal 已迁至 `noBackupFilesDir/camera-core` 并迁移旧记录；AppPrivate 录像输出仍按初始实现使用 `filesDir` | 照片侧已完成；后续独立迁移 AppPrivate 录像中间态，避免把本批完成范围扩大到视频 |
| D6（进行中） | 会话错误类型已补齐，其余分类待收敛 | 已有 `InUse` / `Disconnected` / `SessionLost` 及带 cause 的 `Timeout`；非 CameraX 异常仍可能归为 `BindFailed(attempts=0)` | 继续区分 provider 初始化和会话失败；调整 `BindFailed` 构造或新增公开分支前必须评估 JVM/源码兼容性 |
| D7 | Manifest 强制给宿主加权限 | `AndroidManifest.xml:8-9` 声明 `CAMERA` + `RECORD_AUDIO`（还有 `WRITE/READ_EXTERNAL_STORAGE`），会被 manifest merger 提升进宿主 | 库只保留 `uses-feature`（`camera.any` / `camera.autofocus` / `microphone`，全部 `required=false`），权限由宿主按需声明 |
| D8（进行中） | fake/契约与模拟器门面已覆盖，其余故障恢复和实体机仍需补齐 | 当前 153 个 JVM 单测；模拟器覆盖真实会话并发/关闭、同进程 Camera2 竞争客户端导致的中断与恢复、录像/存储、50 张重绑、有序关闭、私有文件、MediaStore 和独立测试 Provider 的 SAF 照片已发布未清账时的进程死亡恢复，以及独立进程测试 Provider 的打开拒绝/阻塞和迟到 fd 回收。录像中进程死亡、真实断电、跨应用/实体机相机抢占、系统 SAF 持久授权真实撤销、满盘、存储拔出、MediaStore 发布更新故障和厂商行为仍未覆盖 | 复用最小 gateway/fake 和共享测试调度器补门面编排；增加实体机及真实故障注入，不能用 JVM 或模拟器正常路径替代 |
| D9 | 无性能基准 | 无打点 | 加 `CameraTimings`：`providerReady / extensionsResolved / capabilitiesRead / bound / firstFrame / shutterToPostview / shutterToSaved`，`debugLogging` 下以事件发出；配 Macrobenchmark 或真机脚本跑 p50/p95 |

---

## 5. 明确不建议做的事

1. **不要为了"快"把 JPEG 质量推到 100**：`JpegPolicy` 里 `QUALITY_PRIORITY = 100` 在多数编码器上被 clamp，只增 30–50% 体积与 MediaStore 写入时间，没有任何画质收益，建议 98。
2. **不要退化成 Camera2 手写管线**：CameraX 1.6 的 CameraPipe 已经是 Pixel 相机同栈，自己写的 session 组合很难超过它，且会丢掉 1.6 的 muxer 兜底。
3. **不要回到"切模式就重绑"**：现有单会话多 use case 是本库相对 Alibi 的核心优势，B3 的正确方向是"重绑也别关设备"，不是"频繁重绑"。
4. **不要在库里做 UI**（本轮确认范围）：postview 只发 `Bitmap` 事件，不碰 `ImageView`；`ViewPort` 由宿主传入尺寸。
5. **不要用 `availableConcurrentCameraInfos` 预判单相机多路流**：它回答的是"多个相机能否同时打开"，与 surface 组合无关。

---

## 6. 建议排期

| 阶段 | 内容 | 工作量 | 退出标准 |
|---|---|---|---|
| **M0**（1–2 天） | A1–A6 | ~200 行 | 抢占/磁盘满/rebind 三类事故有回归测试 |
| **M1**（1 周） | S1–S12 | ~300 行 | lint 0 error；单测 ≥80 个；真机冒烟无崩溃 |
| **M2**（2 周） | B1–B11 | ~600 行 | `open()` p50 ≤300 ms；快门→缩略图 p95 ≤150 ms；pinch 满帧 |
| **M3**（1 个月） | C1–C6 | ~800 行 + 依赖升级 | 2 h 录像可播；一次 bind 成功；所见即所得 |
| **M4**（持续） | D1–D9 | — | CI 绿、api dump 稳定、有真机 p50/p95 报表 |

依赖顺序：C1（升级 CameraX）建议在 M2 之前完成——升级本身零代码，却能同时改善启动（CameraPipe）、录像可靠性（muxer）与降级策略（Feature Group），并让 B6 的改法有官方 API 支撑。

---

## 附录 A：本文引用的一手证据

- `camera-core/src/main/java/com/recordingcamera/core/CameraCore.kt:122-160, 182-297, 360-365, 409-411, 428-439`
- `.../internal/CameraBinder.kt:59-131, 140-149`；`.../internal/UseCaseFactory.kt:30-141`；`.../internal/ExtensionsResolver.kt:32-90`；`.../internal/CameraCapabilitiesReader.kt:35-91`
- `.../photo/PhotoCaptureController.kt:87-152, 158-191, 194-221, 242`；`.../photo/JpegPolicy.kt:15-34`；`.../photo/PendingCaptureBudget.kt:23-39`；`.../photo/PhotoTargetSize.kt:31-45`
- `.../storage/PendingPhotoJournal.kt:30-81, 108-109, 133-134`；`.../storage/GalleryPhotoSink.kt:90-115, 149-183, 194-203`；`.../storage/DocumentTreePhotoSink.kt:37-118`；`.../storage/PhotoSink.kt:40-52`
- `.../video/VideoRecordingController.kt:58-164, 181-205, 222-292`；`.../video/VideoOutputFactory.kt:39-113, 126-208`；`.../video/VideoStabilizationPolicy.kt`
- `.../zoom/ZoomController.kt:116-167`；`.../zoom/ZoomDispatcher.kt:48-83`；`.../focus/FocusController.kt:38-174`；`.../focus/FocusAfTracker.kt:17-44`；`.../util/Futures.kt:21-41`；`.../util/SimpleLifecycleOwner.kt:23-44`；`.../util/WindowManagerRotationSource.kt:16-24`；`.../util/MediaNaming.kt:41-44`
- `camera-core/src/main/AndroidManifest.xml:4-17`

## 附录 B：外部依据

- CameraX release notes（1.6.0 / 1.6.2 / 1.7.0-rc01）：CameraPipe、Media3 muxer、Feature Group、SessionConfig、`ExtensionsManager` 挂起版
- CameraX 配置文档：`CameraXConfig.setAvailableCamerasLimiter`、`UseCaseGroup` + `ViewPort`、`ImageCapture.targetRotation` 运行时可改、`CameraInfo.getZoomState()` 为 LiveData、postview（`setPostviewEnabled` / `onPostviewBitmapAvailable`）
- `github.com/android/camera-samples`、`github.com/GrapheneOS/Camera`、AOSP `Camera2Video`、AndroidX Media3
