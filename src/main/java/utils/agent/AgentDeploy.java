package utils.agent;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

import utils.HdcUtil;
import utils.Log;
import utils.ProcessExecutor;

/**
 * 设备端输入代理自动部署：hdc file send → chmod → 后台启动 → fport 隧道 → PING/PONG 自检。
 *
 * <p>参考公开的部署流程思路（hdc 推二进制 + fport 建隧道），二进制是我们自己的
 * clean-room 实现（不含安全屏绕过）。本机找不到 {@code hos_input_agent} 二进制时直接跳过并记日志，
 * 由 {@code verify/item1-input-agent/device/build.ps1} 在有交叉工具链的机器上编译。
 *
 * <p>本类只做部署；连接/心跳/重连由 {@link HosInputAgentClient} 负责。
 */
public final class AgentDeploy {

    private static final String TAG = "AgentDeploy";
    private static final String REMOTE = "/data/local/tmp/hos_input_agent";
    private static final String BIN_NAME = "hos_input_agent";
    private static final int LOCAL_PORT = HosInputAgentClient.DEFAULT_PORT;   // 18711
    private static final int REMOTE_PORT = 8711;

    /** 本进程内已成功部署过的设备序列号（避免每次 startCapture 都跑一遍 hdc 检查）。 */
    private static volatile String deployedSerial;

    private AgentDeploy() {
    }

    /**
     * 确保设备端代理已部署并建好隧道。失败返回 false（调用方继续走 uitest，不影响正常使用）。
     */
    public static synchronized boolean ensure(String serial, String hdc) {
        if (serial == null || serial.trim().isEmpty()) return false;
        final String sn = serial.trim();
        if (hdc == null || hdc.trim().isEmpty()) hdc = HdcUtil.hdcBin();
        if (sn.equals(deployedSerial)) {
            if (verifyTunnel()) return true;
            // 缓存的"已部署"不可信（设备重启/代理被杀/隧道失效）→ 清缓存后重新部署
            deployedSerial = null;
            Log.info(TAG, "cached agent on " + sn + " unreachable -> redeploy");
        }
        try {
            if (isRunning(hdc, sn)) {
                forward(hdc, sn);
                if (verifyTunnel()) {
                    deployedSerial = sn;
                    Log.info(TAG, "device agent already running on " + sn);
                    return true;
                }
                // 进程在但隧道不通：先杀旧进程再覆盖部署，避免 file send 覆盖正在执行的二进制失败
                run(hdc, sn, 6, "shell", "kill $(pidof " + BIN_NAME + ") 2>/dev/null");
                Thread.sleep(300);
            }
            File bin = findLocalBinary();
            if (bin == null) {
                Log.info(TAG, "device agent binary not found (build it with "
                        + "verify/item1-input-agent/device/build.ps1); skip auto-deploy");
                return false;
            }
            run(hdc, sn, 20, "file", "send", bin.getAbsolutePath(), REMOTE);
            run(hdc, sn, 8, "shell", "chmod +x " + REMOTE);
            run(hdc, sn, 8, "shell", REMOTE + " -q &");
            Thread.sleep(500);
            forward(hdc, sn);
            if (!verifyTunnel()) {
                Log.info(TAG, "device agent deployed but PING/PONG check failed (tunnel not ready?)");
                return false;
            }
            deployedSerial = sn;
            Log.info(TAG, "device agent deployed on " + sn);
            return true;
        } catch (Throwable t) {
            Log.info(TAG, "agent auto-deploy failed: " + t);
            return false;
        }
    }

    /** 强制重新部署（设备重启后进程没了但本进程缓存还在时用）。 */
    public static synchronized void reset() {
        deployedSerial = null;
    }

    private static boolean isRunning(String hdc, String sn) {
        String out = run(hdc, sn, 6, "shell", "pidof " + BIN_NAME);
        if (out == null) return false;
        String t = out.trim();
        if (t.isEmpty()) return false;
        // 只认纯 PID 输出，避免把错误信息里的数字当进程存在
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c != ' ' && !Character.isDigit(c)) return false;
        }
        return true;
    }

    private static void forward(String hdc, String sn) {
        try {
            ProcessExecutor ex = new ProcessExecutor();
            String out = ex.callProcess(new String[]{hdc, "-t", sn, "fport",
                    "tcp:" + LOCAL_PORT, "tcp:" + REMOTE_PORT}, 8);
            Log.info(TAG, "fport tcp:" + LOCAL_PORT + " -> tcp:" + REMOTE_PORT
                    + " on " + sn + " -> " + (out == null ? "null" : out.trim()));
        } catch (Throwable t) {
            Log.info(TAG, "fport failed: " + t);
        }
    }

    /** 本地端口发 PING 等 PONG（0x81），确认 设备端代理 + fport 整条链路通。 */
    private static boolean verifyTunnel() {
        for (int attempt = 0; attempt < 3; attempt++) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", LOCAL_PORT), 400);
                s.setSoTimeout(600);
                OutputStream out = s.getOutputStream();
                InputStream in = s.getInputStream();
                out.write(new byte[]{(byte) 0x80, 0, 0, 0, 0, 0, 0, 0});
                out.flush();
                byte[] buf = new byte[8];
                int got = 0;
                while (got < 8) {
                    int n = in.read(buf, got, 8 - got);
                    if (n < 0) break;
                    got += n;
                }
                if (got == 8 && (buf[0] & 0xff) == 0x81) return true;
            } catch (Throwable ignored) { }
            try {
                Thread.sleep(300);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private static String run(String hdc, String sn, int timeoutSec, String... args) {
        try {
            String[] cmd = new String[args.length + 3];
            cmd[0] = hdc;
            cmd[1] = "-t";
            cmd[2] = sn;
            System.arraycopy(args, 0, cmd, 3, args.length);
            return new ProcessExecutor().callProcess(cmd, timeoutSec);
        } catch (Throwable t) {
            Log.info(TAG, "hdc cmd failed: " + t);
            return null;
        }
    }

    /** 在程序目录 / target 目录找 hos_input_agent（与 hdc 的查找规则一致）。 */
    private static File findLocalBinary() {
        String ud = System.getProperty("user.dir");
        String[] dirs = {ud, ud + File.separator + "target"};
        for (String d : dirs) {
            File f = new File(d, BIN_NAME);
            if (f.isFile()) return f;
        }
        return null;
    }
}
