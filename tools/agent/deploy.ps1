# deploy.ps1 — 把设备端 agent 推上真机并建立 PC 侧隧道（真机就绪后使用）
#
# 步骤: hdc file send -> chmod +x -> 杀旧进程 -> 后台启动
#       -> hdc fport tcp:18711 tcp:8711
#       -> PowerShell TcpClient 发 PING(80 00*7) 验证收到 PONG(81 00*7)
#
# 用法:  powershell -ExecutionPolicy Bypass -File device\deploy.ps1
#        可选: -AgentPath build\hos_input_agent -LocalPort 18711 -RemotePort 8711

param(
    [string]$AgentPath   = "",
    [int]$LocalPort      = 18711,
    [int]$RemotePort     = 8711,
    [string]$DevicePath  = "/data/local/tmp/hos_input_agent",
    [int]$TimeoutMs      = 5000
)

$ErrorActionPreference = "Continue"

$deviceDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$itemDir   = Split-Path -Parent $deviceDir

if (-not $AgentPath) { $AgentPath = Join-Path $itemDir "build\hos_input_agent" }
$AgentPath = [System.IO.Path]::GetFullPath($AgentPath)

# hdc: 优先 PATH，其次工作区根目录的 hdc.exe
$hdcCmd = Get-Command "hdc" -ErrorAction SilentlyContinue
if ($hdcCmd) { $hdc = $hdcCmd.Source }
else {
    # 依次找: 工作区根 D:\HOScrcpy\hdc.exe (item1-input-agent\..\..\) 与 verify\ 下
    $candidates = @(
        (Join-Path (Split-Path -Parent (Split-Path -Parent $itemDir)) "hdc.exe"),
        (Join-Path (Split-Path -Parent $itemDir) "hdc.exe"),
        (Join-Path $itemDir "hdc.exe")
    )
    $hdc = "hdc"
    foreach ($cand in $candidates) {
        if (Test-Path $cand) { $hdc = $cand; break }
    }
}

function Invoke-Hdc {
    param([string[]]$HdcArgs)
    Write-Host "> hdc $($HdcArgs -join ' ')"
    & $hdc @HdcArgs | Out-Host     # stdout 不进管道，避免污染返回值
    return $LASTEXITCODE
}

function Fail([string]$msg) {
    Write-Host "[deploy] FAIL: $msg"
    exit 1
}

if (-not (Test-Path $AgentPath)) { Fail "agent binary not found: $AgentPath (run device\build.ps1 first)" }

Write-Host "[deploy] hdc       = $hdc"
Write-Host "[deploy] agent     = $AgentPath"
Write-Host "[deploy] tunnel    = tcp:$LocalPort -> tcp:$RemotePort"

# 0) 设备在线?
$code = Invoke-Hdc @("list", "targets")
if ($code -ne 0) { Fail "hdc list targets failed (exit=$code)" }
$targets = (& $hdc list targets | Out-String)
if ([string]::IsNullOrWhiteSpace($targets) -or $targets -match "\[Empty\]") {
    Fail "no device attached (hdc list targets = [Empty])"
}

# 1) 推送
$code = Invoke-Hdc @("file", "send", $AgentPath, $DevicePath)
if ($code -ne 0) { Fail "hdc file send failed" }

# 2) 可执行权限
$code = Invoke-Hdc @("shell", "chmod 755 $DevicePath")
if ($code -ne 0) { Fail "chmod +x failed" }

# 3) 杀旧进程（先 pidof/kill，再 pkill 兜底，失败不致命）
Write-Host "> hdc shell kill old agent (best effort)"
& $hdc shell "if pidof hos_input_agent >/dev/null 2>&1; then kill `$(pidof hos_input_agent); fi" 2>$null
& $hdc shell "pkill -f hos_input_agent" 2>$null
Start-Sleep -Milliseconds 300

# 4) 后台启动（日志写设备端 /data/local/tmp/hos_input_agent.log）
$code = Invoke-Hdc @("shell", "cd /data/local/tmp && (nohup ./hos_input_agent -v >./hos_input_agent.log 2>&1 &) ; sleep 1; pidof hos_input_agent")
if ($code -ne 0) { Write-Host "[deploy] warn: start returned $code, checking process..." }
$pidOut = (& $hdc shell "pidof hos_input_agent" 2>$null) -join ""
if (-not $pidOut.Trim()) { Fail "agent process not running on device (check /dev/uinput permission, see device/hos_input_agent.log)" }
Write-Host "[deploy] agent pid on device: $($pidOut.Trim())"

# 5) 建立 PC 隧道（先清旧规则）
Write-Host "> hdc fport rm tcp:$LocalPort (best effort)"
& $hdc fport "rm" "tcp:$LocalPort" 2>$null
$code = Invoke-Hdc @("fport", "tcp:$LocalPort", "tcp:$RemotePort")
if ($code -ne 0) { Fail "hdc fport failed" }

# 6) TcpClient 发 PING 验证 PONG
Write-Host "[deploy] verifying PING/PONG through tunnel 127.0.0.1:$LocalPort ..."
$client = New-Object System.Net.Sockets.TcpClient
try {
    if (-not $client.ConnectAsync("127.0.0.1", $LocalPort).Wait($TimeoutMs)) {
        Fail "connect to 127.0.0.1:$LocalPort timed out after ${TimeoutMs}ms"
    }
    $stream = $client.GetStream()
    $stream.ReadTimeout = $TimeoutMs
    $ping = [byte[]](0x80, 0, 0, 0, 0, 0, 0, 0)
    $stream.Write($ping, 0, $ping.Length)
    $stream.Flush()

    $rsp = New-Object byte[] 8
    $got = 0
    while ($got -lt 8) {
        $n = $stream.Read($rsp, $got, 8 - $got)
        if ($n -le 0) { break }
        $got += $n
    }
    if ($got -ne 8) { Fail "expected 8-byte PONG, got $got bytes" }
    $hex = ($rsp | ForEach-Object { $_.ToString("x2") }) -join " "
    Write-Host "[deploy] recv: $hex"
    if ($rsp[0] -ne 0x81) { Fail "bad PONG marker: first byte is 0x$($rsp[0].ToString('x2')), want 0x81" }

    # 顺带 GET_INFO 验证
    $gi = [byte[]](0x20, 0, 0, 0, 0, 0, 0, 0)
    $stream.Write($gi, 0, $gi.Length)
    $stream.Flush()
    $rsp2 = New-Object byte[] 8
    $got2 = 0
    while ($got2 -lt 8) {
        $n = $stream.Read($rsp2, $got2, 8 - $got2)
        if ($n -le 0) { break }
        $got2 += $n
    }
    if ($got2 -eq 8) {
        $hex2 = ($rsp2 | ForEach-Object { $_.ToString("x2") }) -join " "
        Write-Host "[deploy] GET_INFO recv: $hex2  (mode=$($rsp2[1]) fdValid=$($rsp2[2]))"
    }
    Write-Host "[deploy] PASS: PONG received, tunnel 127.0.0.1:$LocalPort -> device:$RemotePort is live"
    exit 0
} catch {
    Fail "verification error: $_"
} finally {
    $client.Close()
}
