# 架构说明（图片压缩 Android 版）

本文描述 v1.2 的模块划分、运行时数据流、并发与资源控制模型、FFmpeg 组件体系与容错设计。
面向「要改代码」或「要评估实现是否可靠」的读者；使用与测试细节见 [README.md](README.md)。

---

## 1. 定位与硬约束

| 项 | 内容 |
| --- | --- |
| 项目性质 | 桌面脚本 `compress_images.py` 的 Android 重写版；脚本仅作行为蓝图，只读副本在 `blueprint/` |
| 关键约束 | 不修改原脚本；全部实现放在独立目录；内置 FFmpeg，不依赖手机预装 |
| 技术栈 | Kotlin 1.9.24 / AGP 8.5.2 / Gradle 8.7 / JDK 17 |
| SDK | compileSdk 34、minSdk 24、**targetSdk 28（刻意锁定）** |
| ABI | 仅 `arm64-v8a` |
| 无第三方运行时依赖 | 除 AndroidX 基础库与 Kotlin 协程外，不引入图片/网络库 |

`targetSdk = 28` 是架构上的关键取舍：Android 10+ 按 targetSdk 分配 SELinux 域，
targetSdk ≥ 29 时应用**不能执行私有目录里的可执行文件**，运行时替换 FFmpeg 就无法实现。
锁定 28 后可执行 `filesDir` 下的下载组件，代价是不能上架 Google Play（详见 §7）。

---

## 2. 模块分层

```
com.lsddh.imagecompressor
├── MainActivity.kt          表现层：选目录、参数、开始/停止、进度与日志
├── AboutActivity.kt         表现层：内置版本、检查更新、下载应用、校验、回滚、导出
├── CompressEngine.kt        领域层：扫描 → 建任务 → 并发压缩 → 统计 / 失败记录
├── DocumentTree.kt          存储抽象：SAF 文档树查询与创建（唯一的存储访问出口）
├── FfmpegComponent.kt       组件层：定位当前生效的 FFmpeg、ELF 校验、启用指针
├── FfmpegRunner.kt          进程层：ProcessBuilder 调用可执行文件、超时与输出捕获
└── ComponentUpdater.kt      组件层：清单拉取、策略校验、下载、SHA-256、安装/替换
```

依赖方向（无环，表现层单向依赖领域层）：

```mermaid
graph TD
    MA[MainActivity] --> CE[CompressEngine]
    AA[AboutActivity] --> CU[ComponentUpdater]
    AA --> FC[FfmpegComponent]
    CE --> DT[DocumentTree]
    CE --> FC
    CE --> FR[FfmpegRunner]
    CU --> FR
    FC --> FR
    FR --> OS[(FFmpeg 可执行文件)]
    DT --> SAF[(SAF / DocumentsContract)]
```

| 模块 | 职责 | 关键设计点 |
| --- | --- | --- |
| `MainActivity` | 参数与生命周期 | 参数持久化到 SharedPreferences；`progressLive` 标志防止收尾状态被进度回调覆盖；日志缓冲上限 120,000 字符 |
| `AboutActivity` | 组件管理 UI | 所有下载/校验在协程中执行；失败只提示不改动现有组件 |
| `CompressEngine` | 压缩主流程 | 索引缓存的目录树 + `Semaphore` 严格限流 + 失败重试与失败记录 |
| `DocumentTree` | 存储读写 | 直接用 `DocumentsContract` 查询，避免 `DocumentFile` 的逐次 IPC 开销 |
| `FfmpegComponent` | 决定用哪个二进制 | 内置（`nativeLibraryDir`）与已下载组件（`filesDir`）二选一，损坏自动回退 |
| `FfmpegRunner` | 进程封装 | 独立进程调用、合并 stderr、180 s 超时、输出上限 200 KB |
| `ComponentUpdater` | 热更新链路 | manifest → 策略校验 → 下载 → SHA-256 → staging → ELF 校验 → 实跑 → 原子替换 |

---

## 3. 运行时数据流

```mermaid
sequenceDiagram
    participant U as 用户
    participant M as MainActivity
    participant E as CompressEngine
    participant D as DocumentTree(SAF)
    participant F as FfmpegRunner

    U->>M: 选择源/输出目录 + 参数
    U->>M: 点击「开始」
    M->>E: run(srcTree)  (lifecycleScope + Dispatchers.IO)
    E->>D: discover(): 逐层 children() 扫描
    Note over E: 源目录直接含图片 → 整体 1 个任务<br/>否则递归每个一级子目录
    E->>D: ensureDirChain(): 预创建输出目录
    E->>E: 生成 Job 列表 + 目录索引缓存
    loop 每个 chunk(workers × 4)
        E->>E: Semaphore(workers) 限流
        E->>D: 读取源图 / 写目标文件
        E->>F: FFmpeg 子进程重编码（JPEG）
        E-->>M: progress(已完成, 总数, 文件名)
    end
    E->>D: 写失败记录（若有）
    E-->>M: 汇总日志（成功/复制/跳过/失败/耗时/平均速率）
```

**扫描规则**（与脚本 `find_image_dirs` 对齐）
1. 源目录**直接**包含图片 → 整体作为 1 个任务，不递归；
2. 否则遍历每个一级子目录，递归找出所有含图片的目录，每个目录 1 个任务；
3. 输出路径为 `<输出根>/<一级目录名><后缀>/<相对路径>/<文件名>`。

**任务拆分**：先一次性建好 `Job` 列表（输出目录已预创建），再按 `workers × 4` 分块提交，
既保证并发上限，又避免 5000 个协程同时创建造成的调度开销。

---

## 4. 存储抽象：DocumentTree

应用不使用任何存储权限，全部读写通过 SAF 树 URI（`OpenDocumentTree` + `takePersistableUriPermission`）。

| 方法 | 作用 | 备注 |
| --- | --- | --- |
| `rootDocId` / `docUriOf` | 树 ID 与文档 URI 互转 | 所有子操作都挂在树权限下 |
| `children` | 列出直接子项（id/名称/MIME/大小） | 单次 `query`，异常时返回已取部分 |
| `createDir` / `createFile` | 建目录/文件 | **先查重**，同名已存在则复用，避免 `xxx (1)` |
| `existsNonEmpty` | 断点续传判据 | 存在且 `size > 0` 即视为已完成 |

`CompressEngine` 另维护 `dirIndex`（`docId → 文件名 → 节点`）缓存，避免每张图片都做一次全量
目录查询；写入新文件时同步更新缓存，失败时把条目移除（见 §6）。

> 存储层的已知代价：向 `DCIM` 这类被 MediaProvider 索引的目录写文件会触发媒体扫描，
> 大批量场景下这是主要瓶颈，见 §8。

---

## 5. 编码策略矩阵

| 输入格式 | 引擎 | 行为 |
| --- | --- | --- |
| JPEG | **FFmpeg**（优先）| `-q:v` 映射质量；先按 EXIF 方向纠正；失败自动降级 `Bitmap` |
| PNG（默认）| Bitmap | 无损重编码；**若比原图大则保留原图** |
| PNG→JPG | Bitmap | 白底 Canvas 合成后**单次** `compress(JPEG)`，直接输出 `.jpg` |
| WebP | Bitmap | `Bitmap.compress(WEBP, quality)` |
| GIF / BMP | 无编码器 | 原样复制（Android 无对应编码器） |
| 其他 | — | 跳过 |

质量映射（与脚本 GPU 分支一致）：`q = 31 - (quality - 1) * 29 / 99`，范围 1–31，越小越清晰。

FFmpeg 调用形态（`FfmpegRunner`）：

```
libffmpeg.so -hide_banner -loglevel error -y -i <cacheDir 临时文件> -frames:v 1 -q:v <1..31> <输出.jpg>
```

SAF 的 `content://` 无法直接交给 FFmpeg，因此先把源图落到 `cacheDir` 临时文件，
转码后再写回目标文档，最后清理临时文件。

---

## 6. 并发与资源控制模型

四层控制，共同保证「5000 张也不会一次全加载进内存」：

| 机制 | 取值 | 目的 |
| --- | --- | --- |
| 任务分块 | `chunked(workers × 4)` | 控制同时存活的协程数量 |
| 并发闸门 | `Semaphore(workers)`，`workers ∈ 1..8`，默认 4 | 真实并发严格等于设置值，FFmpeg 子进程数量随之受限 |
| 位图闸门 | `Semaphore(2)` | PNG/WebP 必须解码成 Bitmap，单张 24MP 约占 96 MB 堆，最多同时 2 张 |
| 流式读写 | 临时文件 + `copyTo` | 大文件不整块读入内存 |

UI 侧：进度与日志回调都切回主线程；日志按 1 / 每 200 张 / 最后一张打点，避免长任务刷屏拖慢界面。

---

## 7. FFmpeg 组件体系

### 7.1 两条来源

```mermaid
graph LR
    A[APK 内置<br/>jniLibs/arm64-v8a/libffmpeg.so<br/>安装后位于 nativeLibraryDir] --> R{FfmpegComponent.resolve}
    B[已下载组件<br/>filesDir/ffmpeg/components/&lt;ver&gt;/ffmpeg] --> R
    R -->|内置可用| A
    R -->|下载组件 ELF 校验通过| B
    R -->|下载组件损坏| A
```

- 内置组件通过 `useLegacyPackaging = true` 在安装时解压到 `nativeLibraryDir`，这是 Android 唯一
  保证可执行的目录；
- 下载组件放在 `filesDir`，**只有 targetSdk ≤ 28 才允许执行**（§1）。

### 7.2 更新链路（全部通过才启用）

```
manifest.json → 版本策略(8.0.x 分支) → ABI(arm64-v8a) → minSdk ≤ 设备 API
→ 传输(HTTPS；仅 127.0.0.1/localhost 可明文) → 下载到 cache
→ 字节数 + SHA-256 校验 → 解包/落盘到 _staging → ELF 结构校验(64 位/小端/PIE/e_machine=0xB7)
→ 实际执行 ffmpeg -version 并与清单版本比对 → 备份 ffmpeg.bak → 原子替换 → 写启用指针
```

任一步失败：清理临时文件，保留原组件，不改动启用状态。回滚只需删除指针，立即回到内置组件。

### 7.3 清单格式

```json
{
  "component": "ffmpeg",
  "version": "8.0.1",
  "branch": "8.0",
  "abi": "arm64-v8a",
  "minSdk": 28,
  "url": "https://example.com/ffmpeg-8.0.1-arm64-v8a.zip",
  "size": 15309144,
  "sha256": "206e84cd597408bbfaf51e27c14b17085590e639e40d568c28735077a6b708b3"
}
```

组件包可为 zip（内含 `ffmpeg` 或 `bin/ffmpeg`）或裸 ELF；版本策略写死在
`FfmpegComponent.PINNED_BRANCH = "8.0"`，默认不跨到 8.1/9.x。

---

## 8. 容错与状态

| 场景 | 处理 |
| --- | --- |
| 单张失败 | 重试 2 次（共 3 次尝试，300/600 ms 退避）；仍失败则记录并跳过，**不中断整批** |
| 失败明细 | 追加到内存列表，任务结束写 `filesDir/logs/failed_<ts>.txt`（制表符分隔），不污染用户输出目录 |
| 半成品 | 写入失败的输出文件立即删除，并把缓存索引项移除；否则续跑会把「写了一半但非空」误判为完成 |
| 中断续跑 | 已完成文件按 `size > 0` 跳过，重新点开始即从断点继续 |
| FFmpeg 不可用 | 启动时实跑 `-version`；失败则整批降级为 Android 原生编码器，任务照常完成 |
| 组件更新失败 | 保留原组件与启用状态，仅在 UI 提示原因 |

**已知瓶颈（实测）**：5000 张小图写入 `DCIM` 时，系统 `externalstorage` / `mediaprovider` 占用
100%+ CPU 内核态，应用侧 CPU 仅约 4.5%，吞吐从 2 张/秒降到 1.2 张/秒。瓶颈在 SAF→FUSE→媒体扫描
链路的写放大，不在并发或内存。演进方向：先写应用私有目录再整体导出、输出目录分层、
减少 `createDocument` 的 binder 往返（均未实现）。

---

## 9. 安全与权限

| 面 | 设计 |
| --- | --- |
| 存储权限 | 不申请任何存储权限，仅通过 SAF 树授权访问用户选定的目录 |
| 网络 | 仅组件更新使用 `INTERNET`；`network_security_config.xml` 默认禁明文，只对 `127.0.0.1` / `localhost` 开例外（调试源需手动勾选） |
| 组件完整性 | 大小 + SHA-256 + ELF 结构 + 实跑版本四重校验 |
| 签名 | 自签名 release（`keystore/lsddh-release.jks`）；**密钥与口令不入库**，构建时从 `keystore.properties` 或环境变量读取 |
| 上架限制 | targetSdk 28 不满足 Google Play 要求，仅侧载分发 |

---

## 10. 关键配置

| 常量 | 值 | 位置 |
| --- | --- | --- |
| 默认质量 / 后缀 | 80 / `_compressed` | `MainActivity` 偏好默认值 |
| 并发范围 / 默认 | 1–8 / 4 | `MainActivity` + `CompressEngine` |
| 任务分块 | `workers × 4` | `CompressEngine.run` |
| 位图并发 | 2 | `CompressEngine.bitmapGate` |
| 失败重试 | 2（共 3 次） | `CompressEngine.maxRetry` |
| FFmpeg 超时 | 180 s（版本探测 20 s） | `FfmpegRunner.run` |
| 日志上限 | 120,000 字符 | `MainActivity.LOG_LIMIT` |
| 进度打点 | 1 / 每 200 / 最后 | `CompressEngine.report` |
| 组件分支锁定 | `8.0` | `FfmpegComponent.PINNED_BRANCH` |

---

## 11. 构建与产物

```powershell
$env:JAVA_HOME="E:\Androidtools\jdk-17.0.20.1+1"
$env:ANDROID_HOME="E:\Androidtools\android-sdk"
E:\Androidtools\gradle-8.7\bin\gradle.bat assembleRelease
```

- 产物：`app/build/outputs/apk/release/app-release.apk`（约 12.3 MB，其中内置 FFmpeg 压缩后约 7.6 MB）
- 交付：`deliverables/图片压缩-vX.Y-arm64.apk`；Release 附件使用 ASCII 名 `image-compressor-vX.Y-arm64.apk`
- 签名：需要 `keystore/lsddh-release.jks` + `keystore.properties`（`storePassword` / `keyAlias` / `keyPassword`），
  或用环境变量 `LSDDH_STORE_PASSWORD` / `LSDDH_KEY_PASSWORD`

---

## 12. 扩展点

| 需求 | 建议改动位置 |
| --- | --- |
| 支持 32 位 / x86 | `abiFilters`、`jniLibs` 增加对应 ABI，组件清单增加 ABI 分支 |
| 支持 HEIC/AVIF | 走 Bitmap 解码分支（`CompressEngine.processFile`）或加 FFmpeg 分支 |
| 输出到私有目录再导出 | 新增导出策略，绕开媒体扫描（见 §8） |
| 断点任务持久化 | 将 `Job` 列表与完成状态落盘 SQLite，支持杀进程后恢复 |
| 更高吞吐 | 优先减少 SAF 写放大，而非提高并发（实测无收益） |
