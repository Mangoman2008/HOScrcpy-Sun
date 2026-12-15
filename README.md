# HOScrcpy — HarmonyOS NEXT 投屏与控制工具

基于视频流的 HarmonyOS NEXT 设备投屏工具：实时投屏、设备控制、控件结构树查看、抓屏快照。
实测帧率基本持平真机，可用于远程真机 / 设备调试场景。

![主窗口（已连接并投屏）](docs/02-main-window.png)

![控件结构树](docs/03-widget-tree.png)

## 功能一览

| 功能 | 说明 |
|---|---|
| 实时投屏 | H.264 视频流，实测约 60fps（静止画面不刷帧，属协议固有行为） |
| 设备控制 | 触摸 / 滑动 / 鼠标事件 / 电源 / 重启 / 音量 / 返回 / 文本输入 |
| 控件结构树 | dump 控件树 + 属性查看 + 导入导出 |
| 抓屏快照 | `snapshot_display` + 拉回本地 |
| **F11 全屏 / 窗口切换** | 本仓库新增：一键真全屏，再按一次还原原窗口 |

> 本仓库**不提供**「关闭手机屏幕但保持投屏可见」的能力：设备侧原生代码的执行权由华为代码签名
> （内核 XPM）垄断，第三方无法扩展；系统侧相关开关也只对系统级进程开放。这是平台限制。

### 本仓库相对上游的增强

| 能力 | 说明 / 开关 |
|---|---|
| 纯享「多屏协同」窗口 | 单设备自动切纯享窗；☰ 菜单可切画质/输入模式/三大金刚/断开镜像 |
| 三种输入模式 | 触控（无指针）/ 鼠标（指针跟随）/ PC 点击；含滚轮与手势 |
| 三大金刚 | 手机手势导航优先走原生触摸手势（返回/桌面/最近任务）；☰ 菜单可切回系统按键 |
| 断开连接 | 主窗底部「断开连接」或纯享窗 ☰「断开镜像」：释放设备并停采集，无需退出程序 |
| 局域网发现与缓存 | 默认开启；`-Dsun.lanscan=false` 关闭、`-Dsun.lanscan.always=true` 强制扫、`-Dsun.lanscan.cidr=…` / `-Dsun.lanscan.ports=…` 指定网段与端口（默认 `38387,10178,43101`） |
| 设备端低延迟输入代理 | `-Dsun.agent=true`（默认关）、`-Dsun.agent.port=18711`；设备不支持时自动回退 uitest/uinput，源码见 `tools/agent/` |
| 画质与码率 | 默认 45fps 上限、10Mbps、2s 关键帧；码率下拉 `10M/20M/40M/默认`（SDK 单位 Mbps，切换即时生效）；`-Dsun.fps` / `-Dsun.bitrate` / `-Dsun.iframe` 可覆盖 |
| 20M 命名配置 | `-Dsun.profile=20M`：45fps + 20Mbps，标题追加「· 20M」 |
| 合规检查 | `tools/compliance/check_compliance.py`（GPL/复制污染/安全屏红线扫描） |
| 投屏链路实验 | `tools/cast/`（libscreen_casting gRPC→TCP 临时桥，未接入主程序，仅供验证） |

## 截图

| 纯享「多屏协同」窗口 | ☰ 菜单 |
|---|---|
| ![](docs/03-pure-window.png) | ![](docs/06-menu.png) |

![标题栏 + 三大金刚（局部放大）](docs/05-titlebar-nav.png)

> 截图为 v0.136.75 实际运行画面（HUAWEI Mate 70 RS，计算器界面作演示）；
> 设备地址/端口、手机状态栏通知等已打码（脱敏）。

---

## 一、致谢：引用的开源项目

本项目站在这些项目的肩膀上，在此致谢（许可证以各自仓库为准）：

| 项目 | 在本项目中的作用 | 许可证 | 链接 |
|---|---|---|---|
| **HOScrcpy（上游）** | 本仓库的起点：PC 端 Java 源码、工程骨架、文档 | MIT | https://gitcode.com/OpenHarmonyToolkitsPlaza/HOScrcpy |
| **OpenHarmony command-line-tools** | 提供 `hdc`（设备连接、端口转发、文件传输），运行期必需 | Apache-2.0 | https://gitcode.com/openharmony/docs |
| **JavaCPP / FFmpeg Java 绑定**（org.bytedeco） | 源码直接调用 `org.bytedeco.ffmpeg.*`（H.264 解码）与 `org.bytedeco.javacpp.*` | Apache-2.0 | https://github.com/bytedeco/javacpp-presets |
| **FFmpeg** | 解码/转码原生库（通过 bytedeco 平台包分发） | LGPL-2.1-or-later / GPL-2.0-or-later（取决于所选构建） | https://ffmpeg.org/ |
| **FlatLaf**（FormDev） | Swing 现代外观 | Apache-2.0 | https://github.com/JFormDesigner/FlatLaf |
| **IntelliJ IDEA GUI Designer 运行时**（`forms_rt`，经 `com.github.adedayo.intellij.sdk` 分发） | `.form` 生成的 `setupUI` 代码依赖 `GridLayoutManager` / `GridConstraints` / `Spacer` | Apache-2.0 | https://github.com/JetBrains/intellij-community |
| **Jackson**（FasterXML） | JSON 序列化 | Apache-2.0 | https://github.com/FasterXML/jackson |
| **Apache Commons Lang** | 通用工具 | Apache-2.0 | https://commons.apache.org/proper/commons-lang/ |
| **CFR**（反编译器） | 用于从上游官方发布包中恢复 GUI Designer 生成的 `setupUI` 方法（见第二节末） | MIT | https://github.com/leibnitz27/cfr |

> **注意**：`hosScrcpy-*-beta.jar`（设备侧 SDK）是**闭源**组件，版权归华为/上游作者所有。
> 它**不随源码仓库分发**（`.gitignore` 已忽略），从源码构建时需自行从上游发行版下载（见 2.3）。
> 作为便利，本项目的 **Release 提供预编译 jar**，其中已打包该 SDK。

---

## 二、编译期依赖与如何配置

### 2.1 前置工具

| 需要 | 版本 | 说明 |
|---|---|---|
| JDK | **8 及以上** | 编译目标为 Java 8 字节码（本项目实测用 JDK 17 构建） |
| Maven | 3.6+ | 实测 3.8.7 |

### 2.2 Maven 依赖清单（`pom.xml`）

| 依赖 | 版本 | 作用 | 许可证 |
|---|---|---|---|
| `com.huawei.hosscrcpy:hosscrcpy`（system scope） | 1.0.18-beta | **闭源设备侧 SDK** | 专有（版权归华为/上游） |
| `org.bytedeco:ffmpeg` | 6.0-1.5.9 | FFmpeg 的 **Java 绑定**（源码直接使用） | Apache-2.0 |
| `org.bytedeco:ffmpeg:<classifier>` | 6.0-1.5.9 | 平台相关的 **FFmpeg 原生库** | LGPL/GPL |
| `com.formdev:flatlaf` | 3.6 | Swing 外观 | Apache-2.0 |
| `com.fasterxml.jackson.core:jackson-databind` | 2.15.2 | JSON（`jackson-core` 由其传递引入，无需显式声明） | Apache-2.0 |
| `org.apache.commons:commons-lang3` | 3.12.0 | 工具类 | Apache-2.0 |
| `com.github.adedayo.intellij.sdk:forms_rt` | 142.1 | GUI Designer 运行时 | Apache-2.0 |

### 2.3 ⚠️ 必须手动准备的闭源 SDK

`hosScrcpy-*-beta.jar` 不在 Maven 中央仓库，**源码仓库也不包含它**（`.gitignore` 已忽略）。从源码构建时，使用前必须：

1. 到上游发行版页面下载，例如
   `https://gitcode.com/OpenHarmonyToolkitsPlaza/HOScrcpy/releases`
   → 选 `v1.0.16-beta` 对应 SDK **`hosScrcpy-1.0.18-beta.jar`**
   （发行版号与 SDK 号不是一一对应，请以发行版说明为准）
2. 放到：

```
src/main/resources/libs/hosScrcpy-1.0.18-beta.jar
```

**要换版本时改两个地方**（必须一致）：
- `pom.xml` 里 `<version>` 与 `<systemPath>` 的文件名
- 实际放进去的 jar 文件名

> `.gitignore` 已忽略 `src/main/resources/libs/*.jar` —— 请不要把这个 jar 提交进仓库。

### 2.4 按平台切换 FFmpeg 原生库（重要）

`pom.xml` 用 `ffmpeg.classifier` 属性选择平台原生库，**已按操作系统自动激活**，一般无需手动改：

| 平台 | classifier | 激活方式 |
|---|---|---|
| Linux x86_64 | `linux-x86_64` | 默认值 |
| Windows | `windows-x86_64` | profile `ffmpeg-windows`（`<os><family>windows`） |
| macOS Intel | `macosx-x86_64` | profile `ffmpeg-mac-x86_64` |
| macOS Apple Silicon | `macosx-arm64` | profile `ffmpeg-mac-arm64` |

手动强制指定（例如交叉构建）：

```bash
mvn clean package -Dffmpeg.classifier=windows-x86_64
```

**注意**：上游原始 `pom.xml` 把 classifier 写死为 `windows-x86_64`，所以在 Linux/macOS 上直接构建会失败——
本仓库改成属性 + profile 自动切换，这是新增的改动之一。

### 2.5 构建

```bash
mvn clean package
# 产物：target/HOScrcpy.jar（单文件胖包，含 SDK 类、依赖库、ffmpeg 原生库）
```

构建过程做了两件特殊的事（见 `pom.xml` 注释）：

1. `maven-dependency-plugin` 在 `generate-resources` 阶段把闭源 SDK **解包**进 `target/classes`
   —— 因为 shade 插件不会把 `system` scope 的依赖打进胖包；
2. `maven-shade-plugin` 打成可执行胖包，`Main-Class: Main`。

### 2.6 关于 IntelliJ GUI Designer 生成代码（构建须知）

上游源码**缺少** IntelliJ GUI Designer 自动生成的 `$$$setupUI$$$()` 方法（正常应由 IDE 的
`javac2` 在编译期织入）。直接编译会在 `MainForm` 构造函数里抛 `NullPointerException`。

本仓库的处理方式是：**从上游官方发布包中反编译恢复出`$$$setupUI$$$()`，并注入到各个 `forms/*.java`**
（源码中以 `/* ==== code generated from IntelliJ GUI Designer .form (recovered) ==== */` 标注）。

如果你用 IntelliJ IDEA 打开本工程并启用 GUI Designer，可以改为让 IDE 自己生成（把注入的块删掉即可）。

---

## 三、运行期依赖：PC 端

| 依赖 | 是否必需 | 说明 |
|---|---|---|
| **JRE / JDK 8+** | 必需 | 实测 17；字节码目标为 Java 8 |
| **`hdc`**（OpenHarmony command-line-tools） | **必需** | SDK 通过它连接设备、建立 `fport`、推文件。**必须在 `PATH` 中**，或让启动脚本注入 |
| **X11 图形环境** | Linux 下必需 | Swing 需要显示服务。远程/无头环境需 `DISPLAY` + `XAUTHORITY`（或 Xvfb） |
| FFmpeg 原生库 | 已内置 | 已打进 `target/HOScrcpy.jar`，无需单独安装 |
| 网络 | 视场景 | 连本机 USB 设备不需要；连远程设备需要可访问的 `hdc` 端口 |

### 启动

**A. 源码构建的产物**

```bash
bash run.sh                      # 自动定位 hdc，然后启动 target/HOScrcpy.jar
```

**B. Release 预编译包**

把 `run.sh` 与 `HOScrcpy-<版本>-<平台>.jar` 放在同一目录：

```bash
bash run.sh
# 或直接指定 jar
java -jar HOScrcpy-0.0.1-linux-x86_64.jar
```

`run.sh` 定位 `hdc` 的顺序：**① `PATH` 里已有 → ② `HDC_DIR` 指定 → ③ 常见安装位置自动搜索**。

### 预编译 Release（v0.0.1）

| 平台 | 文件 |
|---|---|
| Linux x86_64 | `HOScrcpy-0.0.1-linux-x86_64.jar` |
| Windows x86_64 | `HOScrcpy-0.0.1-windows-x86_64.jar` |
| macOS Apple Silicon | `HOScrcpy-0.0.1-macosx-arm64.jar` |
| macOS Intel | `HOScrcpy-0.0.1-macosx-x86_64.jar` |

> jar 内已打包**对应平台**的 FFmpeg 原生库与设备侧采集扩展，**必须选与自己系统匹配的那个**。
> 仍需要自备 **JRE 8+** 与 **`hdc`**（详见下文）。

---

## 四、运行期依赖：HarmonyOS NEXT 设备端

| 依赖 | 说明 |
|---|---|
| **设备系统** | HarmonyOS NEXT。实测机型 HUAWEI Mate 90（HLS-AL00），`OpenHarmony-7.0.0.109`，API 26，arm64-v8a |
| **开发者模式 + USB 调试** | 打开后设备需在弹窗中**授权**主机的 `hdc`（未授权时界面一直停在"画面初始化中"） |
| **系统自带 `/system/bin/uitest`** | SDK 用它承载设备侧采集扩展。**系统自带，无需安装** |
| **可写的 `/data/local/tmp`** | SDK 会把**它自己的（华为已签名）**设备侧扩展 `.so` 推到这里，再由 `uitest` 加载。**注意：自己编译的 `.so` 放进去也跑不起来**，原因见下 |
| **`hdc fport`（本地端口转发）** | SDK 自动建立，用于 gRPC 通道 |

### 不需要的东西（重要）

- ❌ **不需要 root**
- ❌ **不需要安装任何 App / HAP**
- ❌ **不需要签名材料 / 华为开发者账号**
- ❌ **不需要 DevEco Studio**

原因：设备侧采集能力由 SDK 自带的**华为已签名**扩展提供，借系统 `uitest` 进程的上下文运行，
所以无 root 也能投屏与控制。这也是本项目无法自行扩展设备侧的根本原因（设备侧要求华为签名）。

### 为什么不能自己写设备侧扩展

`/data/local/tmp` **可写 ≠ 可执行**。自己交叉编译的 `.so` 推上去后，`uitest` 的 `dlopen` 会失败，
撞的是两道各自独立的墙：

| 墙 | 机制 | 实测结果 |
|---|---|---|
| SELinux | 该目录所在的域不允许执行 | 把手机**自带的、华为签名**的 `/system/bin/snapshot_display` 拷进去执行，**同样** `Permission denied`（exit 126） |
| 内核 XPM（代码签名） | `dlopen` 时 musl 以 `MAP_PRIVATE + MAP_XPM` 标志映射 ELF 头，内核校验 ELF 尾部的 "elf sign block" | `Xpm check failed for <path>, errno for mmap is: 13` |

试过的签名材料：OpenHarmony release 证书、OpenHarmony debug 证书 + 真实 UDID profile、
**AGC 签发的华为开发者证书完整链 + 合法 debug profile** —— **全部被拒**。

根因在可信链：设备只信任华为**软件签名服务**链（SDK 的 `.so` 由 `Huawei CBG Software Signing
Service CA` 签发），而 AGC 开发者证书由 `Huawei CBG Developer Relations CA G2` 签发——它只授权
**安装应用**，不授权**执行原生代码**。

> 注：`ScreenManager::CreateVirtualScreen` / `SetVirtualScreenSurface` / `MakeMirror` 这些接口
> 就在 SDK 的设备侧 `.so` 里（从其符号表可读出），运行在 `uitest` 进程中。也就是说这条路本身是通的，
> 只是入口被签名把守，第三方进不去。

### 设备侧连接方式

- **USB**：直接插上，`hdc list targets` 能看到设备即可（界面右上角下拉框选择 SN）。
- **远程 IP**：菜单「管理远程IP」填写 `IP:端口`（需目标机上 hdc 可达），用于远程真机平台。

### 版本注意

- SDK 与设备系统版本**强相关**。系统较新时请用较新的 SDK（例如本仓库使用的 1.0.18-beta 才支持
  `OpenHarmony-7.0.0.109`；旧的 1.0.14 会一直不出画面）。
- 反复异常退出可能残留 `uitest` 进程与 `hdc fport` 转发，重连前可清理。

---

## 五、目录结构

```
.
├── src/main/java/            PC 端源码
│   ├── forms/                Swing 界面（MainForm 主窗口 / 各对话框）
│   ├── utils/                HdcUtil 等工具
│   ├── callbacks/ entity/    SDK 回调与数据模型
│   └── Main.java             入口
├── src/main/resources/
│   ├── libs/                 闭源 SDK jar 放这里（不从仓库分发）
│   └── pic/ META-INF/
├── docs/                     实测截图
├── pom.xml
├── run.sh                    一键启动
└── hoscrcpy API介绍.md       上游 SDK 的 API 说明
```

## 六、常见问题

| 现象 | 处理 |
|---|---|
| 一直"画面初始化中" | 设备未授权 `hdc`，看手机弹窗并允许 |
| 一直不出画面（有"视频流准备完成"提示） | SDK 版本与设备系统不匹配，换更新的 SDK jar |
| 静止时不刷新 | 协议固有行为：只在画面变化时发帧 |
| Linux 下起不来窗口 | 缺 `DISPLAY` / `XAUTHORITY` |
| 找不到 `hdc` | 走 `run.sh`，或手动把 toolchains 加进 `PATH` |

---

## 许可证与权利主张

本仓库是上游 **HOScrcpy** 的派生/修改版本，遵循仓库根目录的 `LICENSE`（MIT，Copyright (c) 2026）。

仓库中引用、依赖或参考的第三方组件的著作权与许可证，**各自归其原作者所有**，详见第一节的致谢表；
其中特别说明：

- **`hosScrcpy-*-beta.jar`（设备侧 SDK）为闭源组件**，版权与许可归华为/上游作者。源码仓库不包含它；
  **Release 里的预编译 jar 内已打包该 SDK**（Java 类 + 35 个设备侧 `.so`），版权同样归其原作者。
- 设备侧 `uitest` 与系统组件属设备系统的一部分，本仓库不包含其代码。

**除上述引用组件各自的许可证外，本项目不对任何权利作出主张（no rights claimed）。**
