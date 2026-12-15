# FEASIBILITY —— 华为官方投屏扩展 libscreen_casting.z.so 链路替代 hosScrcpy SDK 的可行性评估

> 评估对象：`verify/item3-cast-eval/` 下的 clean-room 技术验证实现（`hos_cast_bridge.py`）。
> 本报告只依据**行为规格 + 本机可观察事实**下结论，未抓取任何现成仓库代码。

---

## 1. 结论（一句话）

**链路设计在纯 Python 侧全部可实现、可测（19 项测试 ALL PASS），但本机无法证明真机出流；
建议保持 hosScrcpy SDK 为默认通道，把 cast 链路做成 `-Dsun.cast=true` 的实验通道（共用 FfmpegDecoder 解码），
且两者互斥运行、逐项走完第 5 节真机 checklist 后再谈替换。**

---

## 2. 本机无法验证的部分清单

| # | 无法验证项 | 原因 | 需要的验证手段 |
|---|---|---|---|
| 1 | **真机 so 是否存在**：`/data/local/tmp/libscreen_casting.z.so` 是否已落到设备 | 本机无 HarmonyOS 设备；该 so 要**先用 DevEco Testing 投屏一次**才会落到设备 | 第 5 节 checklist 第 1 条 `hdc shell ls -l /data/local/tmp/libscreen_casting.z.so` |
| 2 | **DevEco Testing 的 proto 模块路径**：`devicetest.controllers.tools.recorder.proto` 对应的 `proto_pb2.py / proto_pb2_grpc.py` 实际位置 | 该模块只随 DevEco Testing 安装目录存在，本机未装；默认实现 `_default_stub_factory()` 里的 `importlib.import_module(...)` 从未被执行 | **Windows 下从 DevEco Testing 安装目录提取 `scrcpy_pb2*.py` 并放到可 import 的包路径**，或**安装 `grpcio-tools` 从 `.proto` 源文件重新生成**（`python -m grpc_tools.protoc ... --python_out --grpc_python_out`），再按 checklist 第 5 条核对 |
| 3 | **真 gRPC 流**：`onStop/onStart/onRequestIDRFrame` 的真实请求消息类型、`onStart` 响应里 H.264 载荷字段（`_extract_payload()` 的候选路径探测是启发式）、流是否真能持续出帧 | 测试全程走注入的 `FakeGrpcStub`；`z1_no_grpc_imported_during_tests` 断言整个测试过程 **没有 import 过 grpc**（与"测试环境不需要 grpc"的要求一致） | 装 grpcio + 拿到 pb2 模块后跑 `python hos_cast_bridge.py`，对照 checklist 第 6 条校准字段 |
| 4 | **`hdc fport ls` 的真实输出格式与 owner 字段**：本实现按 `tcp:9510 <remote> owner:<serial>` 解析（并容忍 `-->` 箭头分隔） | 规格只给了语义（owner 是本 serial 复用 / 是别人先 rm），没有原始输出样例 | checklist 第 4 条：真机执行一次 `hdc fport ls`，把样例贴回来校准 `probe_forward()` |
| 5 | **`uitest start-daemon` 各参数实际效果**：`-encodeType 0 -iFrameInterval 2000 -repeatInterval 33 -screenId 0` 在目标机型是否生效、码率/帧率是否如约 | 需要设备侧编码器实测 | checklist 第 2、7 条 |
| 6 | **设备 shell 的 kill 能力**：`ps -ef` 解析 pid 后 `kill -9` 是否可靠 | sun 源码实测 `pkill -f 'uitest start-daemon'` **在设备上不生效**（before=1/after=1），所以本实现走 `ps` 取 pid + `kill -9`，但未在本机验证 | checklist 第 3、9 条 |
| 7 | **60 帧回放窗口是否足以保住 SPS/PPS**（GOP=2000ms@60fps≈120 帧 > 60 帧回放窗口时，中途接入的消费者可能要等下一个 IDR） | 依赖真实码流的 GOP 结构 | checklist 第 7 条：中途接入消费者观察首帧可解码时间；必要时靠 `onRequestIDRFrame()` 强制 IDR |

---

## 3. 风险

### 3.1 与 sun 现有 uitest daemon / scrcpy 采集会话互踩（最高风险）

cast 链路用 **`uitest start-daemon singleness --extension-name ...`** 拉起设备端扩展，而 sun 现有的
SDK 采集会话**同样以 uitest 为宿主**（sun README：SDK 把自带的、**华为已签名**的设备侧 so 推到
`/data/local/tmp`，借系统 `uitest` 进程上下文 `dlopen` 运行）。两者争抢的是**同一批设备资源**：

1. **同一个 uitest 守护进程上下文**：cast 的 `start-daemon singleness` 可能顶掉/复用 SDK 已拉起的
   daemon；sun 源码里这套生命周期**已经很脆弱**，实测记录包括：
   - `pkill -f 'uitest start-daemon'` 在设备上**不生效**，只能 `pidof uitest` + `kill -9`
     （`sun/src/main/java/ui/SunFrame.java:2633` 附近注释）；
   - 反复异常退出会**残留 uitest 进程与 hdc fport 转发**，重连前要专门清理（sun README）；
   - **拆掉连接会让设备端 uitest 服务被销毁，之后再连 SDK 以为它还活着**
     （`SunFrame.java:4047`）；SDK 在缺库时还会**每 15 秒 kill 一次 uitest**
     （`sun/src/main/java/utils/HdcUtil.java:178`）。
2. **同一个抽象套接字名 `localabstract:scrcpy_grpc_socket`**：cast 规格与现有 SDK/Python 移植的
   gRPC 通道用的是**同名 socket**（`HOScrcpy-python-main/hos_scrcpy/bridge/native_stream.py` 头部
   明确写的是 uitest > 6.0.2.1 走 `localabstract:scrcpy_grpc_socket`），两套服务同时起会互相抢绑定。
3. **可能同一个 so 落点 `/data/local/tmp/libscreen_casting.z.so`**：DevEco Testing 落的 so 与
   SDK/移植版推送的 so 若同名，**md5 不一致时会互相覆盖**（需 checklist 第 1、8 条确认）。

> **结论：两套采集不可同时开。** cast 实验通道必须在 SDK 采集会话完全停止后启动，退出时清理
> uitest 进程与 fport（sun 已有 `daemonCleaned` 类清理逻辑可复用思路），且 `--skip-device-setup`
> 之外的每次启动都要先做 `ps` 探测，避免重复 `start-daemon` 叠加。

### 3.2 其它风险

| 风险 | 说明 | 缓解 |
|---|---|---|
| 扩展来源不可控 | 依赖"DevEco Testing 投屏一次"才落 so，换机器/换设备要重复该步骤，so 版本随 DevEco Testing 版本漂移 | 记录 md5；缺失时错误信息已带「先用 DevEco Testing 投屏一次」指引 |
| so 必须是已签名 | sun README 实测：自己编译的 so 推上去 `dlopen` 会失败 | 只能用 DevEco Testing 自带产物 |
| gRPC 明文无鉴权 | 127.0.0.1 明文通道，本机其它进程可连 | 仅监听回环；可加一次性 token（后续） |
| 重启策略副作用 | 连败≥2 就 kill+start-daemon+fport 重建，可能加剧 3.1 的互踩 | 实验通道与 SDK 互斥；退避序列 2/4/8/16、共 5 次封顶已实现 |
| 本实现为验证版 | 帧协议（`[u32BE][payload]`）、载荷字段、fport 解析格式均需真机校准 | 第 5 节 checklist |

---

## 4. 与现有 hosScrcpy SDK 的对比

| 维度 | 现有 hosScrcpy SDK（闭源，sun 当前默认） | 官方投屏扩展 cast 链路（本验证） |
|---|---|---|
| **出流方式** | SDK 内部推自带（华为已签名）so → `uitest` 承载 → `hdc fport` → 明文 gRPC `ScrcpyService/onStart` 服务端流出 H.264 | DevEco Testing 投屏一次落 so → `uitest start-daemon singleness --extension-name libscreen_casting.z.so ...` → `hdc fport`（localabstract 优先、tcp 回退）→ 同一 `ScrcpyService/onStart` gRPC 流 → 本桥转成 `127.0.0.1:18180` 上的 `[u32BE][H.264]` TCP 广播 |
| **依赖** | 闭源 SDK（JAR/Java API）、grpcio、hdc、SDK 自带签名 so | 系统自带 `/system/bin/uitest`、DevEco Testing 提供的设备 so、hdc、grpcio（仅默认路径；测试零依赖）、纯 Python 标准库（广播/缓冲/退出逻辑） |
| **稳定性** | 已在 sun 中长期打磨，但 uitest daemon 生命周期本身脆弱（pkill 无效、残留进程/转发、15s 强杀、拆连接后状态不一致），且 SDK 的 5s flush-repush 定时器历史上反复打断设备端服务 | **未经真机验证**。新增了规格化韧性：onStop 清场失败无害、onStart 失败按 2/4/8/16s 退避最多 5 次、连续失败≥2 强制重启服务并重建转发、无客户端缓冲 60 帧、空闲/父进程退出 |
| **编码控制** | 编码参数封装在 SDK 内部，外部只能间接影响 | 启动命令逐字可审计可改：`-scale 1 -frameRate 60 -bitRate 31457280 -screenId 0 -encodeType 0 -iFrameInterval 2000 -repeatInterval 33`；改动需重启扩展（重启策略已实现） |
| **接入点** | sun → hosScrcpy SDK API →（内部 gRPC）→ 现有解码管线 | 本桥 `127.0.0.1:18180`，帧格式 `[u32BE N][N 字节 H.264]`（新客户端回放最近 60 帧保 SPS/PPS）→ **直接喂现有 FfmpegDecoder**，解码侧零改动 |

### 建议

1. **保持 SDK 默认通道不动**（`sun.cast` 未开启时行为与现在完全一致）。
2. cast 作为 **`-Dsun.cast=true` 的实验通道**接入 sun：新增一个出流适配器连 `127.0.0.1:18180`、
   按 `[u32BE][payload]` 拆帧后**共用 FfmpegDecoder 解码**，不复制解码逻辑。
3. **两套采集互斥**：开启 cast 前确保 SDK 采集会话已停（含清理残留 uitest / fport），
   关闭 cast 时同样清理；任何时刻只允许一个 `uitest start-daemon` 会话存在。
4. 只有当第 5 节 checklist 全绿、且跑过长时间稳定性对比（帧率抖动、断流次数、设备发热）
   后，才评估把默认通道切到 cast。

---

## 5. 真机验证 checklist（逐条命令）

> 全部在 Windows PowerShell 执行；`hdc` 需在 PATH（工作区根目录已有 `hdc.exe`）。
> 顺序执行，任一步失败即停止并记录输出。

**1. 让 so 落到设备并记录指纹**
```powershell
# 先用 DevEco Testing 连接设备投屏一次（退出投屏）
hdc shell ls -l /data/local/tmp/libscreen_casting.z.so
hdc shell md5sum /data/local/tmp/libscreen_casting.z.so   # 记下来，供第 8 步对比
```

**2. 启动设备端服务（逐字规格串）**
```powershell
hdc shell "/system/bin/uitest start-daemon singleness --extension-name libscreen_casting.z.so -scale 1 -frameRate 60 -bitRate 31457280 -p 8710 -screenId 0 -encodeType 0 -iFrameInterval 2000 -repeatInterval 33"
```

**3. 确认在跑**
```powershell
hdc shell "ps -ef | grep libscreen_casting.z.so | grep -v grep"   # 有输出=在跑
```

**4. 建转发并记录 `fport ls` 原始输出（校准本实现的解析格式与 owner 字段）**
```powershell
hdc fport tcp:9510 localabstract:scrcpy_grpc_socket   # 首选
# 若失败：
hdc fport tcp:9510 tcp:8710                           # 回退
hdc fport ls                                          # ★ 把整段输出贴回验证目录，校准 probe_forward()
```

**5. 拿到 proto 模块（Windows，二选一）**
```powershell
# 方案 A：从 DevEco Testing 安装目录提取已生成的 scrcpy_pb2*.py / proto_pb2*.py，
#         放到 python 可 import 的位置，使其可按 devicetest.controllers.tools.recorder.proto 导入
# 方案 B：安装 grpcio-tools 从 .proto 重新生成
python -m pip install grpcio-tools
python -m grpc_tools.protoc -I "<DevEco Testing安装目录>\<proto所在目录>" `
    --python_out=. --grpc_python_out=. "<recorder.proto 的路径>"
```

**6. 真 gRPC 出流（走默认实现，首次会 import grpc）**
```powershell
python -m pip install grpcio
python hos_cast_bridge.py --idle-timeout 60
# 观察：onStop/onStart 是否建立、日志里 frames 是否持续增长；
# 若 PayloadNotFound：按第 2 项给出的字段候选校准 _extract_payload()，
# 并确认 Empty 填充请求是否被接受（不行就补真实请求类型）。
```

**7. 数据面消费（校验帧格式与回放）**
```powershell
# 另开一个控制台，连本机 18180，按 [u32BE N][N 字节] 拆帧（test/test_bridge.py 的 read_frame 可复用）
python -c "import socket,struct;s=socket.create_connection(('127.0.0.1',18180));\
f=lambda n:[b''.join([s.recv(n-len(b''))])][0];\
h=f(4);n=struct.unpack('>I',h)[0];print('first frame bytes',len(f(n)))"
# 再用 ffmpeg 剥长度前缀转储裸流验证可解码：
# python 消费端把 payload 写 out.h264 → ffplay -f h264 out.h264
```
验收：新接入客户端回放 ≤60 帧且含首帧（SPS/PPS）；中途接入能在下一个 IDR 后解码。

**8. 与 SDK 互斥性验证（风险 3.1 的实证）**
```powershell
# 先正常起 sun 的 SDK 采集会话，再执行第 2 步，观察：
hdc shell "ps -ef | grep uitest | grep -v grep"        # daemon 是否被顶掉/翻倍
hdc fport ls                                            # 转发 owner 是否易主
hdc shell md5sum /data/local/tmp/libscreen_casting.z.so # 是否被 SDK 覆盖
# 结论必须明确：两套采集能否共存（预期：不能共存）
```

**9. 故障与重启策略实证**
```powershell
# 杀掉本机桥进程持有流之后重新连接，或直接 kill 设备端扩展：
hdc shell "kill -9 $(hdc shell pidof uitest)"           # 观察桥是否按 2/4/8/16 退避并在连败≥2 后
                                                        # 自动 kill+start-daemon+重建 fport（test d1 已离线验证该逻辑）
```

**10. 退出条件**
```powershell
python hos_cast_bridge.py --idle-timeout 30   # 断开所有本机消费者 30s → 应自动退出
# 杀掉父进程 → 桥进程应随之退出（test e1/e2 已离线验证该逻辑）
```

**11. 长稳对比（切换默认通道的前置）**
```powershell
# 同一设备、同一直连条件下，SDK 通道与 cast 通道各跑 ≥2 小时：
# 记录帧率抖动、断流次数、重启次数、设备温度；给出量化对比后再谈替换。
```
