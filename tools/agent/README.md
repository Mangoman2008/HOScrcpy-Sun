# tools/agent —— 设备端低延迟输入代理

> 可选通道，**默认关闭**（`-Dsun.agent=false`）。开启方式：`-Dsun.agent=true`（端口默认 18711，`-Dsun.agent.port=` 可改）。
> 应用启动采集时会自动推送二进制、建隧道（`hdc fport tcp:18711 tcp:8711`）并做 PING/PONG 自检；
> 设备上起不来（例如 `/data/local/tmp` 禁止执行、SELinux 拦截）时**自动回退**到 uitest / uinput，不影响功能。

## 组成

| 文件 | 说明 |
|---|---|
| `hos_input_agent.c` | 设备端常驻进程（C，仅 aarch64 静态链接）：监听 127.0.0.1:8711，经 `/dev/uinput` 注入多点触控与按键 |
| `build.ps1` | 交叉编译（aarch64-linux-gnu-gcc / OHOS NDK clang），产物 `tools/build/hos_input_agent` |
| `deploy.ps1` | 手动部署 + 隧道 + PING/PONG 自检（应用内 `AgentDeploy` 已自动做同样的事） |

## 协议（TCP，8 字节小端帧）

| 类型 | 载荷 | 含义 |
|---|---|---|
| 0x01 | x(2) y(2) 0 0 | 触控 DOWN（归一化到 0–65535） |
| 0x02 | x(2) y(2) 0 0 | 触控 MOVE |
| 0x03 | x(2) y(2) 0 0 | 触控 UP |
| 0x04 | key(2) 0 0 0 0 | 按键（Linux keycode，EV_KEY down → SYN → up → SYN） |
| 0x20 | 0 0 0 0 0 0 | PING |
| 0x80 | 0 0 0 0 0 0 | PONG |

## 构建

```powershell
# 需要 aarch64 的 gcc（或设置 $env:OHOS_NDK）
powershell -ExecutionPolicy Bypass -File tools\agent\build.ps1
# 产物: tools\build\hos_input_agent
```

## 许可

本目录代码为本仓库原创实现（clean-room），遵循仓库根目录的 MIT LICENSE。
不含任何第三方项目源码；协议/行为为公开的输入注入方案自行设计。

## 已知限制

- 设备必须允许执行推入的二进制；HarmonyOS 新机型（如 Mate 70 RS / PLU-AL10）实测
  `/data/local/tmp/hos_input_agent` 执行被 SELinux/可执行策略拒绝，此时只能走回退通道
  （`uitest uiInput` / `uinput -T`），延迟会回到 0.4–0.7 秒量级。
- 该代理不绕过锁屏/授权，也不修改系统属性，仅做触摸/按键输入注入。
