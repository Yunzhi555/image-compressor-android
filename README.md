# 图片压缩（Android 版）

用 Kotlin 重写的安卓版图片批量压缩工具，行为以桌面脚本 `compress_images.py` 为蓝图。
**原脚本 `E:\LSDDH\compress_images.py` 全程未做任何修改**，本工程仅把脚本副本放在
`blueprint/compress_images.py` 作为只读参考。

---

## 1. 目录结构

> 模块划分、数据流、并发模型与组件体系的完整说明见 **[ARCHITECTURE.md](ARCHITECTURE.md)**。

```
android_app/
├── ARCHITECTURE.md                       # 架构说明（分层、数据流、并发、组件体系、扩展点）
├── blueprint/compress_images.py          # 原脚本副本（仅参考，不参与编译）
├── keystore/lsddh-release.jks            # 发布签名（本地保存，不入库；口令见本机密码管理器）
├── app/src/main/
│   ├── AndroidManifest.xml
│   ├── assets/ffmpeg/component.json      # 内置 FFmpeg 组件描述（版本/来源/许可证/SHA-256）
│   ├── jniLibs/arm64-v8a/libffmpeg.so    # 内置 FFmpeg 8.0.1 可执行文件（15,309,144 字节）
│   ├── java/com/lsddh/imagecompressor/
│   │   ├── MainActivity.kt               # 主界面：选择目录、参数、开始/停止、日志
│   │   ├── AboutActivity.kt              # 关于页：FFmpeg 版本、检查/下载/校验/回滚/导出
│   │   ├── CompressEngine.kt             # 扫描 + 压缩引擎（对应脚本 run_compress / compress_pillow）
│   │   ├── DocumentTree.kt               # SAF 文档树操作
│   │   ├── FfmpegComponent.kt            # 组件定位/ELF 校验/启用指针
│   │   ├── FfmpegRunner.kt               # 以子进程方式调用 FFmpeg
│   │   └── ComponentUpdater.kt           # 组件清单/下载/SHA-256/安装/回滚
│   └── res/…
└── README.md
```

---

## 2. 内置 FFmpeg 组件

### 2.1 版本选择：FFmpeg 8.0.1

目标是「2026 年 2 月左右发布的稳定版本」，按官方时间线：

| 版本 | 发布时间 | 说明 |
| --- | --- | --- |
| 8.0 "Huffman" | 2025-08-23 | 8.0 分支从 master 切出于 2025-08-09 |
| **8.0.1** | **2025-11-20** | **2026 年 2 月时 8.0 分支的最新稳定版** |
| 8.1 "Hoare" | 2026-03-16 | 比目标时间点晚约一个月 |
| 8.0.2 / 8.0.3 | 2026-05-04 / 2026-06-18 | 目标时间点之后才发布 |
| 9.0.x | 2026-09 | 明显过新，未采用 |

因此选定 **FFmpeg 8.0.1（8.0 稳定分支）**，既贴近 2026 年 2 月的时间点，又不会引入
8.1/9.x 的新行为与新依赖。

### 2.2 为什么不是「官方 Android 二进制」

FFmpeg 官方只发布源码（ffmpeg.org/download.html），**不提供任何 Android 预编译产物**；
社区常见的 FFmpegKit（arthenica）已于 2025 年停止维护并下架二进制。本机也没有
MSYS2 / WSL / NDK 环境，无法在 Windows 上直接交叉编译 8.0.1。

因此在「时间最接近且确认兼容 Android」的约束下，选用预编译项目
**hzw1199/Android-FFmpeg-Prebuilt** 中与 **FFmpeg 8.0.1 完全对应**的构建（tag `n8.0.1`）。

与该项目的差异说明（相对"官方源码自编译"）：

- 构建方式为 NDK r28 + Clang，静态链接 7 个核心库后合并成**单一可执行文件**，直接推送到设备即可运行；
- 采用 `--disable-gpl --disable-nonfree`，因此**不含 libx264 / libx265 / libfdk-aac 等 GPL/非自由组件**，也没有 libwebp 编码器；
- 目标 ABI 仅 `arm64-v8a`，`minSdkVersion = 28`（Android 9）；已按 16KB page size 对齐，满足 Android 15+ 的页大小要求；
- 上述裁剪对本应用的用途（JPEG 重新编码）没有影响：mjpeg 编码器属于 FFmpeg 原生组件，始终可用。

### 2.3 来源与完整性

| 项目 | 值 |
| --- | --- |
| 版本 | 8.0.1（分支 8.0） |
| 上游源码 | https://ffmpeg.org/releases/ffmpeg-8.0.1.tar.xz |
| 二进制来源 | https://github.com/hzw1199/Android-FFmpeg-Prebuilt 的 `ffmpeg-8.0.1/bin/ffmpeg` |
| 文件大小 | 15,309,144 字节 |
| SHA-256 | `206e84cd597408bbfaf51e27c14b17085590e639e40d568c28735077a6b708b3` |
| ELF 校验 | 64 位 / 小端 / ET_DYN(PIE) / e_machine=0xB7(AArch64) ✅ |
| 依赖库 | 仅 Android 系统库：libc、libm、libdl、libz、libandroid、libmediandk、libcamera2ndk |

以上信息同时写入 `app/src/main/assets/ffmpeg/component.json`，应用运行时可随时读取并在
「关于页 → 校验当前组件」中重新比对 SHA-256。

### 2.4 许可证

- FFmpeg 本体：**LGPL-2.1-or-later**（该构建禁用了 GPL 与非自由组件）。
- 分发时需保留版权声明并提供对应源码获取方式；上表已给出上游源码地址。
- 本应用以**独立进程**方式调用 FFmpeg 可执行文件（非静态/动态链接进应用代码），
  属于进程间调用，LGPL 的"可替换性"要求天然满足：更换组件文件即可替换 FFmpeg，
  无需重新编译应用主体。

### 2.5 打包方式

1. 把可执行文件放入 `app/src/main/jniLibs/arm64-v8a/libffmpeg.so`（`.so` 命名是 AGP 的硬性要求）；
2. `app/build.gradle.kts` 中：

```kotlin
ndk { abiFilters += "arm64-v8a" }
packaging { jniLibs { useLegacyPackaging = true } }
```

3. `useLegacyPackaging = true` 让安装时把该文件**解压**到应用的 `nativeLibraryDir`
   （`/data/app/…/lib/arm64/libffmpeg.so`）。这是 Android 唯一允许应用执行自有二进制的位置
   （见 4.4 的 W^X 限制）。
4. APK 体积：FFmpeg 组件压缩后约 7.6 MB，整包约 12 MB。

### 2.6 应用如何调用 FFmpeg

`FfmpegComponent.resolve()` 决定使用哪个文件：

- 默认使用内置组件 `context.applicationInfo.nativeLibraryDir/libffmpeg.so`；
- 若「关于页」下载并启用了新组件，则改用 `filesDir/ffmpeg/components/<version>/ffmpeg`
  （targetSdk = 28 允许执行该路径，见 4.4）；文件损坏时自动回退内置组件。

`FfmpegRunner` 用 `ProcessBuilder` 启动子进程并读取 stdout/stderr（带 180s 超时）：

```
libffmpeg.so -hide_banner -loglevel error -y -i <输入临时文件> -frames:v 1 -q:v <1..31> <输出.jpg>
```

- SAF 的 `content://` URI 无法直接交给 FFmpeg，因此先把源图落到 `cacheDir` 临时文件，
  转码完成后再写回目标 `DocumentFile`，最后清理临时文件；
- 质量滑块 1–100 按桌面脚本 GPU 分支的映射换算为 `-q:v`：`q = 31 - (quality-1)*29/99`（1..31，越小越清晰）；
- 每次压缩开始前先执行一次 `-version` 实测，若无法运行则打印原因并**自动降级**为 Android
  原生 `Bitmap.compress(JPEG)`，压缩任务不会失败。

---

## 3. 各格式的压缩行为（与桌面脚本对照）

| 格式 | 桌面脚本 | Android 版 |
| --- | --- | --- |
| JPEG | Pillow / ffmpeg 按质量重编码 | **FFmpeg** `-q:v` 重编码（自动按 EXIF 旋转；失败降级 Bitmap） |
| PNG（默认） | oxipng 无损 → Pillow 回退 | Bitmap 无损重编码，**比原图大则保留原图**（等价 oxipng 的"只变小"意图） |
| PNG→JPG | 白底合成后单次 `save` | Canvas 白底合成后**单次** `compress(JPEG)`，直接输出 `.jpg` |
| WebP | Pillow quality | `Bitmap.compress(WEBP, quality)` |
| GIF | 单帧优化 / 多帧原样复制 | **一律原样复制**（Android 无 GIF 编码器） |
| BMP | Pillow 保存 | **原样复制**（Android 无 BMP 编码器） |
| 非图片 | 跳过 | 跳过 |

扫描逻辑与脚本 `find_image_dirs` 完全一致：

- 源目录**直接**含图片 → 整体作为 1 个任务（不递归）；
- 否则遍历每个一级子文件夹并**递归**找出所有含图片的目录（支持 3～4 层嵌套）；
- 输出结构：`<输出根>/<一级文件夹名><后缀>/<相对路径>/<文件名>`；
- 断点续传：输出文件已存在且 size > 0 则跳过。

---

## 4. 「仅更新 FFmpeg 组件」功能

### 4.1 入口

主界面右上角 **「FFmpeg 组件」** → 关于页，显示：

- 内置版本、分支、发布日期、ABI、最低系统、许可证、来源；
- 当前**实际生效**的组件及其执行路径；
- 已下载组件的版本以及它当前是否可用。

### 4.2 更新流程

1. **检查更新**：GET 更新源的 `manifest.json`（默认必须 HTTPS；勾选「允许 HTTP 调试源」后，
   仅 `127.0.0.1` / `localhost` 可走明文），按版本策略校验；
2. **下载并应用**：下载组件包（zip 或裸 ELF 均可）→ 校验大小与 SHA-256 → 解包到 `_staging`
   → ELF 结构校验 → **实际执行一次 `-version`** → 原子替换到
   `filesDir/ffmpeg/components/<version>/ffmpeg`；
3. 任一步失败都会清理临时文件、**保留原有可用组件**（不会出现"更新后不可用"）；
4. **回滚到内置版本**：一键清除启用指针，立即回到 APK 内置组件；
5. **导出组件包**：把已下载的组件导出为 zip（含 `ffmpeg` 与 `component.json`），可作为更新源分发。

> 「检查更新」只做提示：源端版本与当前相同或更低时也可以点「下载并应用」强制重装/降级，
> 是否替换由用户决定，策略校验（分支 / ABI / minSdk / SHA / 地址）始终生效。

校验项（全部通过才允许启用）：

| 校验 | 说明 |
| --- | --- |
| 版本策略 | 仅接受 `8.0.x` 分支；`8.1`/`9.x` 等超前分支默认拒绝（可手动勾选放开） |
| ABI | 必须为 `arm64-v8a` |
| 最低系统 | 清单 `minSdk` 不得高于设备 API |
| 传输 | 下载地址必须为 `https://`（勾选「允许 HTTP 调试源」后仅 `127.0.0.1` / `localhost` 例外） |
| 文件完整性 | 字节数一致 + **SHA-256 一致**，否则直接丢弃 |
| ELF 结构 | 64 位、小端、ET_DYN(PIE)、`e_machine=0xB7`（AArch64） |
| 运行级校验 | 安装前实际执行 `ffmpeg -version`，输出必须与清单版本一致；跑不起来直接丢弃（不会启用） |

### 4.3 更新清单（manifest.json）格式

```json
{
  "component": "ffmpeg",
  "version": "8.0.1",
  "branch": "8.0",
  "abi": "arm64-v8a",
  "minSdk": 28,
  "url": "https://example.com/ffmpeg-8.0.1-arm64-v8a.zip",
  "size": 15309144,
  "sha256": "206e84cd597408bbfaf51e27c14b17085590e639e40d568c28735077a6b708b3",
  "notes": "修复若干解码问题"
}
```

组件 zip 内只需一个名为 `ffmpeg`（或放在 `bin/ffmpeg`）的可执行文件。

> 版本策略写死在 `FfmpegComponent.PINNED_BRANCH = "8.0"`：即使源端发布了 8.1/9.x，
> 应用也**不会自动跳过去**，需要用户显式勾选「允许 8.1 / 9.x 等超前分支」。
> 更新源默认留空，请在关于页填写你托管 `manifest.json` 的地址。
> 本地联调可用第 10.2 节的方式（`adb reverse` + 本机 HTTP 服务 + 勾选「允许 HTTP 调试源」）。

### 4.4 为什么 targetSdk 锁在 28（运行时替换的关键）

Android 10（API 29）起引入 W^X 限制：**targetSdk ≥ 29** 的应用被 SELinux 禁止执行私有数据目录
（`filesDir` / `cacheDir`）中的可执行文件，唯一允许执行的位置是 `nativeLibraryDir`，
而该目录的内容只能由安装/更新 APK 写入。也就是说，targetSdk ≥ 29 时「下载新 FFmpeg 并立即启用」
在系统层面做不到，只能"下载保存 + 导出组件包"。

系统域是按 APK 声明的 `targetSdkVersion` 分配的，所以本应用把 **targetSdk 固定为 28**，
下载的组件就能被真正执行、真正替换（Termux 等需要运行自有二进制的应用也是同样做法）。

代价与取舍（如实说明）：

- 不满足 Google Play 当前的目标 API 要求，因此本应用**只适合侧载安装**，不能上架应用商店；
- `app/build.gradle.kts` 里刻意关闭了 lint 的 `ExpiredTargetSdkVersion` 检查；
- Android 14+ 仅拒绝安装 targetSdk < 23 的应用，28 不受影响；实测 Android 16 可正常安装并执行；
- 应用只用 SAF 选目录，不依赖 scoped storage 的新行为，降低目标 API 没有功能副作用。

实测结论（Android 16 / SDK 36）：整个下载 → 校验 → 安装 → 启用 → 压缩使用新组件的链路已跑通，
压缩日志显示 `JPEG 编码引擎：FFmpeg 8.0.1（已下载组件 v8.0.1）`，详见第 10 节。

---

## 5. 构建

```powershell
$env:JAVA_HOME="E:\Androidtools\jdk-17.0.20.1+1"
$env:ANDROID_HOME="E:\Androidtools\android-sdk"
E:\Androidtools\gradle-8.7\bin\gradle.bat assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`（已用 `keystore/lsddh-release.jks` 签名，可直接安装）。

> **签名口令不入库**：`keystore/lsddh-release.jks` 与 `keystore.properties` 已列入 `.gitignore`。
> 在仓库根目录放一份 `keystore.properties`（`storePassword` / `keyAlias` / `keyPassword`）再构建，
> 或改用环境变量 `LSDDH_STORE_PASSWORD` / `LSDDH_KEY_PASSWORD`。换机器克隆本仓库后，
> 需自行拷入 keystore 才能出 release 包，否则只能打 debug 包。

每次构建后会把成品复制到交付目录：
`E:\LSDDH\android_app\deliverables\图片压缩-v1.2-arm64.apk`

环境：JDK 17、Gradle 8.7、AGP 8.5.2、Kotlin 1.9.24、compileSdk 34 / targetSdk **28** / minSdk 24。

---

## 6. 已知限制

- 仅打包 `arm64-v8a`：不适用于 32 位 ARM 老设备与 x86 模拟器；
- FFmpeg 组件要求 Android 9+（API 28）才能运行，低于该版本会自动使用系统编码器；
- `targetSdk = 28` 是刻意选择（为了运行时替换组件），因此**不能上架 Google Play**，只能侧载；
- GIF/BMP 原样复制、WebP 与 PNG 使用 Android 原生编码器（FFmpeg 构建未含 libwebp）；
- 目录通过 SAF 选择，不需要任何存储权限；仅「检查更新 / 下载组件」用到网络（INTERNET）。

---

## 7. 安装包与安装说明

### 7.1 安装包位置

| 位置 | 说明 |
|---|---|
| `E:\LSDDH\android_app\deliverables\图片压缩-v1.2-arm64.apk` | **推荐分发用**，12,283,341 字节，SHA-256 `54581526A06E1ABB43F0A133972501D0D05D4700EA7B4F9DD90B50FEBD53F080` |
| `E:\LSDDH\android_app\deliverables\源码-v1.2.zip` | 完整源码（含 blueprint 副本、keystore、`jniLibs` 内置组件），不含构建缓存 |
| `app/build/outputs/apk/release/app-release.apk` | Gradle 原始产物（构建时生成，交付清理后不存在，重新构建即出现） |

- 包名：`com.lsddh.imagecompressor`
- 版本：versionName `1.2` / versionCode `3`（v1.0 / v1.1 已移除，请用 v1.2）
- 体积：约 12.3 MB（其中内置 FFmpeg 8.0.1 占 15.3 MB 未压缩、约 7.6 MB 压缩后）
- 签名：`keystore/lsddh-release.jks`（CN=LSDDH，自签名 release，非 Play 商店分发）
- ABI：`arm64-v8a`（打进 `lib/arm64-v8a/libffmpeg.so`）

### 7.2 适用 Android 版本

| 项目 | 值 | 含义 |
|---|---|---|
| minSdk | 24 | 最低 **Android 7.0** 可安装运行 |
| targetSdk | 28 | 刻意锁定（见 4.4），为的是运行时替换 FFmpeg 组件 |
| 实测设备 | Android 16 (SDK 36) | 小米 Redmi K70，arm64-v8a |

- 内置 FFmpeg 组件要 **Android 9（API 28）及以上** 才能执行；在 Android 7.0–8.1 上应用仍可安装，JPEG 会自动降级为 Android 原生编码器（功能可用，压缩率略低）。
- Android 14+ 只拒绝安装 targetSdk < 23 的应用，本包 targetSdk 28，安装不受影响（已在 Android 16 上实测）。
- 屏幕与分辨率无特殊要求；平板可用（布局为纵向自适应）。

### 7.3 安装注意事项

1. **只支持 64 位 ARM 手机**。2016 年以前的纯 32 位机型、Windows 上的 x86 模拟器会报 `INSTALL_FAILED_NO_MATCHING_ABIS`。
2. 首次安装需允许「安装未知来源应用」（各厂商文案不同：未知来源 / 外部来源应用）。
3. **小米 / Redmi / HyperOS**：用 adb 安装前必须打开开发者选项里的 **「USB 安装」**（部分机型还需登录小米账号并插卡）与 **「USB 调试（安全设置）」**，否则会报 `INSTALL_FAILED_USER_RESTRICTED`；实在装不上时，把 APK 拷到手机存储后手动点击安装即可。
4. 华为 / 荣耀 / OPPO / vivo 等机型通常只需在设置里允许该文件管理器「安装未知应用」。
5. 升级安装：保持相同签名即可直接覆盖（`adb install -r` 或手动点击安装），应用内已保存的源/输出目录会保留。
6. 首次进入应用不需要任何存储权限，只能通过系统目录选择器（SAF）选择文件夹；**不要选「下载」根目录或内部存储根目录**，Android 11+ 禁止选中这两个位置，会提示「无法使用此文件夹」，请进入其下的子文件夹再选。

---

## 8. 真机性能验证（已实测，非估算）

测试设备：小米 Redmi K70（`23113RKC6C`），Android 16 / SDK 36，arm64-v8a，8 核。
测试方式：`adb` 驱动 UI（`input tap` + `uiautomator dump`），同时在 PC 侧用 `top`/`/proc/meminfo`/`dumpsys battery` 每 1.5 秒采样一次，
记录 **应用主进程** 与 **FFmpeg 子进程（`libffmpeg.so`）** 的 CPU、RES，以及系统可用内存、电池温度、电量。
耗时取自应用内新增的「总耗时/平均张数」日志。

### 8.1 单张超大图片

| 用例 | 输入 | 输出 | 耗时 | CPU 峰值 | 内存峰值 (RES) | 可用内存最低 | 电量 | 电池温度 |
|---|---|---|---|---|---|---|---|---|
| 50 MB JPEG（8000×6000，48MP） | 52.7 MB | 23.1 MB（−54%） | **2.8 s** | FFmpeg 98%（单核） | FFmpeg 361 MB + 应用 161 MB | 3329 MB | 78%→78% | 28.4→28.9 ℃ |
| 24 MP PNG → JPG（带透明） | 3.3 MB | 177 KB | **0.6 s** | 应用 82% | 应用 351 MB | 3526 MB | 78%→78% | 28.4→28.9 ℃ |
| 24 MP PNG 无损重编码 | 3.3 MB | 1.69 MB（−49%） | **1.7 s** | 应用 103% | 应用 253 MB（结束回落到 163 MB） | 3531 MB | 78%→78% | 29.6 ℃ |

### 8.2 多张批量

40 张 1920×1080 JPEG，共 77.4 MB：

| 并发设置 | 耗时 | 吞吐 | CPU 峰值 | 内存峰值 | 产物 |
|---|---|---|---|---|---|
| 4 | **3.4 s** | 11.7 张/秒 | 29% | 176 MB | 74 MB → 38 MB |
| 8 | **2.8 s** | 14.2 张/秒 | 39% | 174 MB | 74 MB → 38 MB |

失败数均为 0，无 OOM、无 ANR、crash buffer 为空。

### 8.3 结论

- **CPU**：峰值约 1 个核心被跑满（98%–103%），8 核机器整体占用 12%–15%，批量时更低；不存在长时间多核满载。
- **内存**：常规批量 ≤ 180 MB；只有「单张 24MP 级别 PNG」这种极端场景会到 250–350 MB（位图本身固有），任务结束后回落到 163 MB 左右。
- **发热**：峰值 CPU 温度由 72 ℃ 级别小幅上升，电池温度最多 +1.5 ℃，肉眼无感。
- **耗电**：短任务（3 秒级）在 1% 的电池显示精度内**测不出变化**；按 CPU 占用折算属于轻负载，不会明显耗电。
- 结论：**不会过度占用性能**。批量建议保持并发 4（更省电、温度更低，只比 8 慢约 15%）。

---

## 9. 本次针对性能做的优化

| 问题（实测/代码审查发现） | 优化前 | 优化后 | 效果 |
|---|---|---|---|
| 并发失控：`chunked(workers*4)` 后整批 `async`，真实并发是设置值的 4 倍（设 4 → 16 个 FFmpeg 进程，设 8 → 32 个） | `async {}` 全量并发 | `Semaphore(workers)` 限流，真实并发严格等于滑块值 | 进程数/内存可预测，CPU 不再被瞬时拉满；批量 40 张在并发 4 下 3.4 s、峰值 CPU 仅 29% |
| PNG 无损重编码把整张 PNG 编码进 `ByteArrayOutputStream`，峰值额外多一份完整文件大小的内存 | 内存缓冲 | 编码结果直接流式写入 `cacheDir` 临时文件，再按大小决定回写或复制原图 | 去掉 O(n) 字节数组；24MP PNG 无损峰值 253 MB，任务结束回落到 163 MB |
| 位图路径（PNG/WebP）可能和并发数叠加，多个 24MP 解码同时进行 | 跟随总并发 | 单独的 `Semaphore(2)`，位图解码最多同时 2 张 | 避免多张大图同时解码导致的 OOM 风险 |
| 大位图容易触碰默认堆上限 | 默认 heap | `AndroidManifest` 增加 `android:largeHeap="true"` | 24MP PNG→JPG 峰值 351 MB 稳定通过，无 OOM |
| 无法量化每次运行的开销 | 无耗时信息 | 日志新增「总耗时 X 秒，平均 Y 张/秒（并发 N）」 | 用户可自行观察性能，本次测试数据即来自该日志 |

未采用/未验证的部分（如实说明）：

- **未对 32 位 ARM 设备与 x86 模拟器做任何验证**（APK 不含对应 ABI）。
- WebP 输入与 GIF 动图的路径本次未单独压测，只做了功能回归（原样复制/WebP 重编码）。
- 组件更新只在**本机 HTTP 调试源**上验证过；没有条件搭建公网 HTTPS 源，因此"真实 HTTPS 托管"
  这一步**未真机验证**（代码路径与 HTTP 相同，差别仅 TLS 与 network security config）。
- 没有做长稳测试（例如连续压缩数千张、跑 30 分钟观察温升曲线）；当前结论基于上述 5 次实测量。

---

## 10. 「仅更新 FFmpeg 组件」修复与实测

### 10.1 原来为什么不能用

| 问题 | 说明 | 修复 |
|---|---|---|
| 没有可用的更新源 | 默认地址是占位域名 `https://your-domain.example/...`，`检查更新` 必然失败；且只支持 HTTPS，本地无法联调 | 更新源改为留空待填；新增「允许 HTTP 调试源」勾选（仅 `127.0.0.1` / `localhost`），并加 `res/xml/network_security_config.xml` 只对回环地址放开明文 |
| 下载成功也无法启用 | `targetSdk = 34`，Android 10+ 的 W^X 禁止执行 `filesDir` 中的可执行文件，组件只能"保存" | `targetSdk` 改为 28（见 4.4），下载的组件可被真正执行、真正替换 |
| 只认 zip | 裸 ELF（直接指向 GitHub raw 上的 `ffmpeg` 可执行文件）会解析失败 | 组件包支持 zip **或** 裸 ELF，按文件头自动识别 |
| 跳转处理不可靠 | 依赖 `HttpURLConnection` 的自动跳转，跨协议/相对 Location 容易失败 | 手动跟进 3xx（最多 6 跳），支持相对 `Location` |
| 同版本无法重装 | 源端版本等于当前版本时直接拒绝 | 「检查更新」只给提示，同版本/降级也可点「下载并应用」强制替换 |
| 校验不够"实" | 旧逻辑只在 Android 9- 上跑 `-version`，10+ 只做 ELF 头 + 版本字符串截取 | 所有版本都在安装前**实际执行 `-version`**，版本必须与清单一致，跑不起来直接丢弃 |
| 覆盖安装有风险 | 先删旧文件再写新文件，中途失败会丢掉可用组件 | 改为 `_staging` 落盘 → 校验 → `ffmpeg.bak` 备份 → 原子换入；失败自动还原 |

### 10.2 复测方法（可自行复现）

```powershell
# 1) 组装一个组件包（用内置二进制即可），并算出 size / sha256
#    目录：E:\LSDDH\android_app\test_artifacts\update
#    manifest.json 里 url 指向 http://127.0.0.1:8099/ffmpeg-8.0.1-arm64-v8a.zip
python -m http.server 8099 --bind 127.0.0.1   # 在该目录启动

# 2) 把设备的 127.0.0.1:8099 转发到 PC
adb reverse tcp:8099 tcp:8099

# 3) 关于页填写 http://127.0.0.1:8099/manifest.json，勾选「允许 HTTP 调试源」
#    → 检查更新 → 下载并应用 → 压缩一张图看日志
```

### 10.3 实测结果（Redmi K70 / Android 16 / SDK 36）

| 步骤 | 结果 |
|---|---|
| 检查更新 | 读到清单 `v8.0.1 分支 8.0 ABI arm64-v8a minSdk 28`，提示版本与当前一致 |
| 下载并应用 | 7.6 MB 组件包下载完成，`SHA-256 校验通过`，安装到 `/data/user/0/com.lsddh.imagecompressor/files/ffmpeg/components/8.0.1/ffmpeg` |
| 安装时运行校验 | 实际执行 `-version` 成功，提示「组件 v8.0.1 已启用」 |
| 压缩使用新组件 | 日志：`JPEG 编码引擎：FFmpeg 8.0.1（已下载组件 v8.0.1）`，1 张图 1.0 s 完成 |
| 回滚 | 点「回滚到内置版本」后，执行路径恢复为 `…/lib/arm64/libffmpeg.so` |
| 错误 SHA-256（负向） | 提示「组件 SHA-256 校验失败，已丢弃该文件」，当前生效组件仍为内置组件，未被破坏 |

### 10.4 结论与未验证项

- 在 Android 16 上，「下载 → 校验 → 安装 → 启用 → 实际压缩使用」全链路**已真机跑通**，
  换组件不需要重装 APK；失败与回滚路径也已验证不会破坏现有组件。
- 未验证：公网 HTTPS 源（无自建服务器）、Android 7.0–9.0 上的实际表现、多版本并存回切
  （当前只保留一个启用指针，旧版本目录留在 `components/` 下但不自动清理）。

---

## 11. 5000 张极限压力测试

### 11.1 测试方案

| 项 | 内容 |
|---|---|
| 数据量 | 5000 张 JPEG，1600×1200，约 75 KB/张（合计约 380 MB） |
| 数据生成 | 设备端用内置 FFmpeg 单进程生成（`testsrc` 序列，比用 PC 逐张拷贝快得多，见 11.4） |
| 源目录 | `/sdcard/DCIM/TestSrc`（5000 个文件铺在同一层，最差情况：不做多级目录分层） |
| 输出目录 | `/sdcard/DCIM/TestDst`，产物落在 `TestSrc_compressed/` |
| 参数 | 质量 80、后缀 `_compressed`、并发 4、PNG→JPG 关闭 |
| 观察目标 | 稳定性（无崩溃/ANR/中断）、吞吐曲线、内存是否持续增长、CPU/并发是否失控、发热与耗电 |
| 采集方式 | PC 侧 `test_artifacts/stress/monitor.ps1` 每 ~3 秒采样一次，写 CSV |

### 11.2 监控方式与指标定义

`monitor.ps1` 每轮用 3 次 `adb shell` 抓取（不用管道，避免 Windows 下引号被吃掉）：

```powershell
adb shell "top -b -n 2 -d 1 -m 60"   # 只取第二轮的窗口（第一轮是开机以来均值）
adb shell "cat /proc/meminfo"        # MemAvailable
adb shell "dumpsys battery"          # level / temperature
# 每 15 个采样点（约 60 秒）额外抓一次
adb shell "dumpsys meminfo com.lsddh.imagecompressor"   # Java Heap / Native Heap / TOTAL PSS
```

指标含义：

| 列 | 含义 | 判定标准 |
|---|---|---|
| `app_cpu_pct` | 应用主进程 CPU（4 个并发线程 + SAF I/O） | 持续满载（>100%）说明并发过高 |
| `app_res_mb` | 应用主进程常驻内存 | 稳定或缓慢回落；持续单调上涨即为泄漏 |
| `ff_count` | `libffmpeg.so` 子进程数量 | 应 ≤ 并发设置值（4），超了就是并发失控 |
| `ff_cpu_pct` | 所有 FFmpeg 子进程 CPU 合计 | 单核 ~100% 属正常，多核打满说明并发过大 |
| `mem_avail_mb` | 系统可用内存 | 不应逼近 0，否则会触发系统杀进程 |
| `batt_level` / `batt_temp_c` | 电量 / 电池温度 | 温度 >45℃ 需降并发 |
| `java_heap_mb` / `native_heap_mb` / `total_pss_mb` | 堆与 PSS | 用于判断是否持续增长与 GC 频繁 |

**补充：FFmpeg 子进程的 CPU 与线程数如何统计**

每张图的 FFmpeg 子进程只存活百毫秒级，`top` 每 2–3 秒采样几乎命中不到（本次实测 `ff_count` 全程为 0，
并不代表 FFmpeg 没跑，而是采样窗口错过了）。因此另用内核计数统计整段累计占用，得到的是**平均值**而非瞬时值：

```powershell
& $adb shell "pidof com.lsddh.imagecompressor"        # 取 pid
& $adb shell "cat /proc/<pid>/stat"                   # 第 14/15 段=utime/stime（自身），16/17=cutime/cstime（已回收子进程）
& $adb shell "grep -E 'Threads|VmRSS' /proc/<pid>/status"
```

字段单位为 1/100 秒，两次采样相减即可算出「最近 N 秒内应用自身 / FFmpeg 子进程各消耗多少 CPU」，
换算成「占单核百分比 = 差值 / (N × 100)」。这比 `top` 的瞬时采样更能反映真实资源占用。

### 11.3 日志记录模板

CSV（`test_artifacts/stress/<Label>.csv`，脚本自动生成表头）：

```
ts,elapsed_s,app_cpu_pct,app_res_mb,ff_count,ff_cpu_pct,mem_avail_mb,batt_level,batt_temp_c,java_heap_mb,native_heap_mb,total_pss_mb
19:20:01,120.5,5,181,0,0,3812.4,77,36.1,11.4,15.1,100.8
```

应用内日志（长任务只按 200 张打点，避免刷屏）：

```
发现 1 个含图片的目录，共 5000 张图片
质量=80%，后缀=_compressed，并发=4，PNG→JPG=关
JPEG 编码引擎：FFmpeg 8.0.1（内置组件 v8.0.1）
进度 200 / 5000（失败 0，当前：img_0200.jpg）
...
处理完成：成功压缩 N 张，原样复制 0 张，跳过（已存在）0 张，失败 0 张
总耗时 X 秒，平均 Y 张/秒（并发 4）
失败记录已保存：<应用私有目录>/logs/failed_<时间戳>.txt（仅当有失败时出现）
```

失败记录文件格式（制表符分隔，便于直接用 Excel 打开）：

```
# 图片压缩失败记录
时间：2026-10-28 19:21:03    失败数：2    并发：4    耗时：612.4 秒
输出根：content://…
# 顶层输出目录 <TAB> 文件名 <TAB> 尝试次数 <TAB> 原因
TestSrc_compressed	img_4321.jpg	attempts=3	reason=图片解码失败
```

### 11.4 可执行测试步骤

```powershell
$adb = "E:\Androidtools\android-sdk\platform-tools\adb.exe"

# 1) 设备准备（保持亮屏，避免锁屏打断测试）
& $adb devices -l
& $adb shell svc power stayon true

# 2) 生成 5000 张测试图（设备端单个 FFmpeg 进程，约 50 秒）
& $adb push "E:\LSDDH\android_app\app\src\main\jniLibs\arm64-v8a\libffmpeg.so" /data/local/tmp/ffmpeg
& $adb shell "chmod 755 /data/local/tmp/ffmpeg; mkdir -p /sdcard/DCIM/TestSrc"
& $adb shell "rm -f /sdcard/DCIM/TestSrc/*"
& $adb shell "/data/local/tmp/ffmpeg -hide_banner -loglevel error -f lavfi -i testsrc=size=1600x1200:rate=25 -frames:v 5000 -q:v 3 /sdcard/DCIM/TestSrc/img_%04d.jpg"
& $adb shell "ls /sdcard/DCIM/TestSrc | wc -l"      # 应为 5000

# 3) 清空输出目录
& $adb shell "mkdir -p /sdcard/DCIM/TestDst; rm -rf /sdcard/DCIM/TestDst/*"

# 4) 启动监控（另开一个窗口，后台运行）
powershell -ExecutionPolicy Bypass -NoProfile -File "E:\LSDDH\android_app\test_artifacts\stress\monitor.ps1" -Label stress5000 -IntervalSec 2

# 5) 应用内：选择源/输出目录 → 并发设为 4 → 点「开始压缩」
& $adb shell am start -n com.lsddh.imagecompressor/.MainActivity

# 6) 判定结束：应用日志出现「处理完成」；或产物数量达到 5000
& $adb shell "ls /sdcard/DCIM/TestDst/TestSrc_compressed | wc -l"

# 7) 停止监控（脚本同目录建一个 stop.flag），读取 CSV 与汇总
New-Item -ItemType File -Path "E:\LSDDH\android_app\test_artifacts\stress\stop.flag" -Force
```

**中断/续跑验证**：压缩过程中点「停止」，再点「开始」——已完成的文件会按 `size > 0` 跳过，
日志里 `跳过（已存在）` 会增加，任务不会从头再来。

### 11.5 本轮新增的健壮性改进（配合 5000 张场景）

| 改进 | 目的 |
|---|---|
| 单张失败自动重试 2 次（共 3 次尝试，300/600ms 退避） | 抑制偶发 I/O 抖动造成的失败 |
| 失败明细落盘 `filesDir/logs/failed_<ts>.txt` | 事后定位/补跑；不污染用户输出目录 |
| 失败前删除半成品 | 否则下次续跑会把"写了一半但非空"的文件误判为已完成 |
| 进度日志改为 1 / 200 / 200 张一档 | 5000 张时避免日志刷屏拖慢 UI |
| 并发严格等于设置值 + 位图闸门 2 | 见第 9 节，5000 张场景同样生效 |

### 11.6 实测结果（部分完成，未验证项已明确标注）

> **重要：5000 张没有跑完。** 受系统外部存储 I/O 瓶颈拖累，处理到 **3688 / 5000（73.8%）** 时由用户手动停止，
> 因此「一次性连续跑完 5000 张」这一项 **未真机验证**。以下数字全部来自该次真机运行的实际采集，
> 不是估算；每张表都标注了完成度。

测试设备：Redmi K70（`23113RKC6C`），Android 16 / SDK 36，arm64-v8a，6 核可见。
被测 APK：v1.2（versionCode 3），JPEG 走内置 FFmpeg 8.0.1。

#### 执行概况

| 项 | 实测值 |
|---|---|
| 源图片 | 5000 张 1600×1200 JPEG（`/sdcard/DCIM/TestSrc`） |
| 已处理 | **3688 张（73.8%）**，剩余 1312 张未处理（用户手动停止） |
| 应用自报 | 成功压缩 **2596** 张、跳过（已存在）**1092** 张、原样复制 0 张、**失败 0 张** |
| 总耗时 | 1736.1 秒（约 28.9 分钟） |
| 平均吞吐 | 1.5 张/秒（并发 4），瓶颈不在 CPU，见下文 |
| 产出核对 | `TestSrc_compressed` 实际 3688 个文件 = 2596 + 1092，与进度日志完全一致，无丢失 |

#### 吞吐曲线（60 秒粒度实测）

| 阶段 | 速率 | 说明 |
|---|---|---|
| 启动后 ~20 秒 | ~55 张/秒 | 主要是**跳过已存在文件**（1092 张），只做目录索引 + size 校验，几乎不吃 CPU |
| 19:27–19:29 | ~2.1 张/秒 | 实际压缩阶段，FFmpeg 正常工作 |
| 19:31–19:41 | 1.1–1.2 张/秒 | 系统媒体扫描积压增长，越跑越慢 |
| 整段平均 | 1.5 张/秒 | 与应用日志「平均 1.5 张/秒」一致 |

按该速率外推，5000 张全量约需 **55–70 分钟**——这是**推算值，未实测完成**。

#### 资源占用（450 个采样点，覆盖 1681.9 秒）

| 指标 | 实测 | 判定 |
|---|---|---|
| 应用 CPU（`top` 瞬时采样） | 平均 4.5%，峰值 28% | 正常，远未占满 |
| 应用自身累计 CPU（`utime+stime`） | 78.0 s / 1736 s ≈ **4.5% 单核** | 正常 |
| FFmpeg 子进程累计 CPU（`cutime+cstime`） | 359.8 s / 1736 s ≈ **20.7% 单核**（约 0.1 s/张） | 正常 |
| 应用 + FFmpeg 合计 | ≈ **25% 单核** | 未无节制占用性能 |
| 内存 RES | 有值样本 309 个：154–229 MB，平均 187 MB | 平稳，随 GC 波动 |
| Java Heap | 5.2–47.5 MB（锯齿形） | GC 正常回收，无单调增长 |
| Native Heap | 11–18 MB | 平稳，无泄漏迹象 |
| TOTAL PSS | 84.9–138.7 MB（结束时 119.7 MB） | 平稳 |
| 系统可用内存 | 最低 3754.6 MB（平均 3856 MB） | 未逼近 0，无 OOM 风险 |
| 线程数 | 66（中途）/ 65（结束） | 没有增长，无并发失控 |
| FFmpeg 并发 | 设计上限 4（`Semaphore(4)`），位图闸门 2 | 未观察到超限 |
| 电池温度 | 34.9 → 37.0℃（峰值） | 无发热问题 |
| 电量 | 78% → 73%（28.9 分钟，含屏幕常亮） | 正常 |

> `ff_count` / `ff_cpu_pct` 两列全程为 0，因为每张的 FFmpeg 子进程只活百毫秒级，2 秒一次的 `top`
> 采样窗口根本命中不到；这不代表 FFmpeg 没跑——应用日志与 `cutime/cstime` 的持续增长都证明每张都在调用，
> 统计方法见 11.2 的补充说明。

#### 稳定性

| 检查项 | 结果 |
|---|---|
| 崩溃 / 闪退 | 无（进程 pid 全程未变） |
| ANR | 无（压测期间仍能响应界面上的「停止」） |
| 任务中断 | 无（除手动停止） |
| 结果丢失 | 无（3688 个产物与进度日志逐项吻合） |
| 失败张数 | 0（未生成 `failed_*.txt`） |
| 卡死 | 无（进度持续推进，无长时间原地不动） |

#### 断点续跑（已实测）

同一次任务先用旧版本跑了一段，升级到 v1.2 重启应用后再点「开始」：
日志出现 `跳过（已存在）1092 张`，随后继续压缩到 3688 张，**既没有重做已完成文件，也没有漏掉未完成文件**。
点「停止」后再点「开始」同样走这条跳过路径。

#### 瓶颈定位（本轮最重要的结论）

应用侧的并发、内存、CPU 都没问题，瓶颈在**系统外部存储与媒体扫描**：

- `dumpsys cpuinfo` 两次抓样分别是 `com.android.externalstorage` **158% CPU（100% kernel）**
  和 `com.android.providers.media.module` **148% CPU（58% user + 90% kernel）**；
- 系统 Load average 6.95（6 核），同时应用进程只有 4.5% CPU；
- 现象吻合：同一任务早期 2 张/秒，越跑越慢到 1.2 张/秒，与媒体扫描积压同步。

即 5000 个文件写进 `DCIM`（SAF → FUSE → MediaProvider 扫描索引）的 I/O 成本远大于 FFmpeg 编码成本。
**降低并发对本场景没有帮助**（I/O 已串行化），有效方向是减少写放大：

1. 先输出到应用私有目录（`getExternalFilesDir`），跑完再整体导出——绕开逐张媒体扫描；
2. 输出目录分层（每层 ≤ 500 个文件），降低单目录条目压力；
3. 批量 `createDocument` / 减少 binder 往返（需改 `DocumentTree`）。

以上 3 条均为**优化建议，本轮未实现、未验证**。

#### 明确标注的未真机验证项

- **「一次性连续跑完 5000 张」：未真机验证**（只跑到 3688/5000，用户手动停止）；
- 5000 张全量的耗时/耗电/温度曲线：**未真机验证**（55–70 分钟为推算，非实测）；
- 长时间（> 2 小时）连续运行稳定性：**未真机验证**；
- 上述 3 条 I/O 优化建议：**未实现、未验证**。


