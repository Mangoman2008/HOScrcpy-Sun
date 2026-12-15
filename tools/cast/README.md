# item3-cast-eval —— 华为官方投屏扩展 libscreen_casting.z.so 链路（技术验证版）

对「官方投屏扩展能否替代现有闭源 hosScrcpy SDK 出流」做**技术验证**的 clean-room 实现与测试。
全部代码依据行为规格原创编写，未抓取/复制任何现成仓库的代码结构、变量名或注释；
测试走**依赖注入**路径，**不需要 grpc 库、不连真机**。

> 行为规格参考：[lxiol-star/HarmonyMirror-macOS](https://github.com/lxiol-star/HarmonyMirror-macOS) 公开 README 与 `tools/deveco_cast_bridge.py` 所描述的 hdc/gRPC 调用顺序（仅作为功能性事实，实现为原创）。

## 目录

| 文件 | 说明 |
|---|---|
| `hos_cast_bridge.py` | 主体：设备服务启动/检测、hdc fport 转发管理（复用/rm 重建/tcp 回退）、gRPC onStop→onStart 流 + 退避重启、127.0.0.1:18180 TCP 帧广播与 60 帧回放、IDR 请求、空闲/父进程退出、CLI |
| `test/fakes.py` | `FakeHdc`（命令序列 + 脚本化返回：服务在跑/不在跑/so 缺失/转发成功/失败/owner 自己/别人）、`FakeGrpcStub`（N 条假帧、第 k 条后抛错、记录 onStop/onStart/onRequestIDRFrame）、`FakeLogger` |
| `test/test_bridge.py` | 纯 Python 断言（19 项），全过打印 `ALL PASS` |
| `FEASIBILITY.md` | 可行性评估：本机无法验证清单、uitest 互踩风险、与 SDK 对比表与建议、真机 checklist |
| `test_evidence.txt` | 真实运行输出（含 `ALL PASS`，exit code 0） |

## 运行测试

```powershell
cd D:\HOScrcpy\verify\item3-cast-eval
python test\test_bridge.py        # 全过打印 ALL PASS，退出码 0
```

测试覆盖（任务要求的 a–f + 补充）：

| 组 | 用例 | 验证点 |
|---|---|---|
| a | `a1` 启动命令逐字匹配规格串 / `a2` 已在跑不重复启动 / `a3` so 缺失抛「先用 DevEco Testing 投屏一次」指引错误 |
| b | `b1` 无转发→建 localabstract / `b2` 失败→回退 `tcp:8710` / `b3` owner=自己→复用不 rm / `b4` owner=别人→先 rm 再建 |
| c | `c1` 3 帧按 `[u32BE][payload]` 顺序到达 / `c2` 新客户端回放 ≤60 帧含首帧 / `c3` 首客户端 `onRequestIDRFrame` 恰好 1 次 / `c4` 无客户端期间的帧发给后接客户端 |
| d | `d1` 流第 2 条抛错 → 服务重启 + 转发重建，退避序列 `[2,4,8,16]`（注入 sleeper，不真 sleep） |
| e | `e1` idleTimeout=0.2s 无客户端→循环退出 / `e2` 父 pid 不存在→立即退出 |
| f | `f1` `--skip-device-setup` 完全不碰 FakeHdc 的设备命令 |
| g | `g1` 回放窗口封顶 60 帧 / `g2` 无客户端每 300 帧记一次日志 / `g3` H.264 载荷提取各路径 |
| z | `z1` 全程未 import grpc（测试环境不需要 grpc） |

## 依赖注入点

```python
CastBridge(
    hdc_runner=lambda args: (rc, out),   # 所有 hdc 命令的唯一出口
    grpc_stub_factory=lambda channel: stub,  # gRPC stub 构造口
    sleeper=recorder.append,             # 退避睡眠（测试不真 sleep）
    clock=..., logger=...,               # 时间源 / 日志
    parent_pid=..., idle_timeout=...,
)
```
真实 `import grpc` 只出现在默认实现函数体（`_open_channel` / `_default_stub_factory`）内，
注入 stub 后永远不会执行——`z1` 用 `sys.modules` 断言证明了这一点。

## 帧协议（本机 127.0.0.1:18180，两端都是自己人，格式自定）

```
[u32 BE 载荷长度 N][N 字节 H.264 裸流]
```
新客户端接入回放最近 60 帧（保 SPS/PPS）；无客户端时丢帧计数每 300 条记一次日志。

## 运行桥（需真机 + grpc，见 FEASIBILITY.md 第 5 节 checklist）

```powershell
python hos_cast_bridge.py                    # 完整链路：起服务 → fport → gRPC → 本地广播
python hos_cast_bridge.py --skip-device-setup  # 转发已手工建好时只跑数据面
python hos_cast_bridge.py --idle-timeout 60  # 无客户端 60s 自动退出
```

## 结论

见 `FEASIBILITY.md`：本机可验证部分全部通过；真机 so/proto/真 gRPC 流三项本机无法验证。
建议保持 SDK 默认通道，cast 作为 `-Dsun.cast=true` 实验通道、共用 FfmpegDecoder 解码，
且**两套采集互斥**（同用 uitest daemon 与 `scrcpy_grpc_socket`，互踩风险高）。
