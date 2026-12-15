package utils.agent;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Objects;

/**
 * 鸿蒙设备端「低延迟输入代理」PC 侧客户端（验证版，无第三方依赖）。
 *
 * <p>包含三部分：
 * <ul>
 *   <li>{@link TouchFrame}  —— 8 字节 little-endian 帧的编解码；
 *   <li>{@link HosInputAgentClient} —— TCP 连接 / 发送 / 心跳线程 / 断线重连 / 状态回调
 *       （超时与退避参数全部可注入，便于测试缩短）；
 *   <li>{@link InputRouter} —— click / swipe / key / text 路由：
 *       agent 已连接且启用则走 agent，否则回退 {@link ShellExecutor} 执行 uitest 命令；
 *       text 永远走 uitest。
 * </ul>
 *
 * <p>协议事实（与设备端一致）：
 * <pre>
 *   u8 cmd | u8 slot | u16 x | u16 y | u16 reserved(压力)
 *   0x01 DOWN / 0x02 UP / 0x03 MOVE / 0x04 KEY(x=Linux键码) / 0x80 PING / 0x20 GET_INFO
 *   PING -&gt; 8 字节 0x81 PONG
 *   GET_INFO -&gt; [0x20, mode, fdValid, 0,0,0,0,0]  (mode 0 = uinput)
 *   坐标归一化 0..65535
 * </pre>
 */
public class HosInputAgentClient implements AutoCloseable {

    // ---------------------------------------------------------------------
    // 协议常量
    // ---------------------------------------------------------------------

    static final int CMD_TOUCH_DOWN = 0x01;
    static final int CMD_TOUCH_UP   = 0x02;
    static final int CMD_TOUCH_MOVE = 0x03;
    static final int CMD_KEY        = 0x04;
    static final int CMD_PING       = 0x80;
    static final int CMD_GET_INFO   = 0x20;
    static final int RSP_PONG       = 0x81;
    static final int FRAME_LEN      = 8;
    static final int COORD_MAX      = 65535;

    /** 默认端口：PC 侧经 hdc fport tcp:18711 -&gt; tcp:8711 隧道后的本地端口。 */
    public static final int DEFAULT_PORT = 18711;

    // ---------------------------------------------------------------------
    // 状态与回调
    // ---------------------------------------------------------------------

    /** 客户端连接状态。 */
    public enum State {
        /** 未连接 / 已断开（正在退避等待重连）。 */
        DISCONNECTED,
        /** 正在建立 TCP 连接。 */
        CONNECTING,
        /** 已连接（是否“活着”还要看心跳，见 {@link #isAlive()}）。 */
        CONNECTED
    }

    /** 状态变化回调。在客户端内部线程上触发，回调里不要做耗时操作。 */
    public interface StateListener {
        void onState(State state, String reason);
    }

    // ---------------------------------------------------------------------
    // 可注入参数
    // ---------------------------------------------------------------------

    /** 心跳与重连参数；全部字段可直接改写后注入客户端。 */
    public static final class Config {
        public String  host = "127.0.0.1";
        public int     port = DEFAULT_PORT;
        /** TCP connect 超时。 */
        public int     connectTimeoutMs = 1000;
        /** 心跳间隔：每 5s 发一次 PING。 */
        public long    heartbeatIntervalMs = 5000;
        /** 判死阈值：10s 无 PONG 判死并重连。 */
        public long    heartbeatTimeoutMs = 10000;
        /** 重连初始退避 200ms。 */
        public long    initialBackoffMs = 200;
        /** 退避倍率 ×2。 */
        public double  backoffFactor = 2.0;
        /** 退避上限 5s。 */
        public long    maxBackoffMs = 5000;

        public Config() {
        }

        public Config(String host, int port) {
            this.host = host;
            this.port = port;
        }

        Config copy() {
            Config c = new Config(host, port);
            c.connectTimeoutMs = connectTimeoutMs;
            c.heartbeatIntervalMs = heartbeatIntervalMs;
            c.heartbeatTimeoutMs = heartbeatTimeoutMs;
            c.initialBackoffMs = initialBackoffMs;
            c.backoffFactor = backoffFactor;
            c.maxBackoffMs = maxBackoffMs;
            return c;
        }
    }

    // ---------------------------------------------------------------------
    // 内部状态
    // ---------------------------------------------------------------------

    private final Config cfg;
    private final Object writeLock = new Object();
    private final Object pongLock = new Object();
    private final Object infoLock = new Object();

    private volatile State state = State.DISCONNECTED;
    private volatile StateListener listener;
    private volatile boolean running = false;
    private Thread supervisor;
    private Socket socket;
    private InputStream in;
    private OutputStream out;

    private volatile long lastPongAt = 0L;
    private volatile int pongCount = 0;
    private volatile int[] lastInfo = null;
    private volatile int connectCount = 0;

    public HosInputAgentClient(Config config) {
        this.cfg = Objects.requireNonNull(config, "config").copy();
        if (this.cfg.heartbeatIntervalMs < 1) this.cfg.heartbeatIntervalMs = 1;
        if (this.cfg.heartbeatTimeoutMs < 1) this.cfg.heartbeatTimeoutMs = 1;
        if (this.cfg.initialBackoffMs < 0) this.cfg.initialBackoffMs = 0;
        if (this.cfg.maxBackoffMs < this.cfg.initialBackoffMs) this.cfg.maxBackoffMs = this.cfg.initialBackoffMs;
    }

    public HosInputAgentClient() {
        this(new Config());
    }

    /** 便捷构造：连接 127.0.0.1:port。 */
    public static HosInputAgentClient localhost(int port) {
        return new HosInputAgentClient(new Config("127.0.0.1", port));
    }

    public Config config() {
        return cfg;
    }

    public void setStateListener(StateListener l) {
        this.listener = l;
    }

    public State getState() {
        return state;
    }

    public boolean isConnected() {
        return state == State.CONNECTED;
    }

    /**
     * 是否“活着”：已连接且距最后一次 PONG 未超过 heartbeatTimeoutMs。
     * 连接刚建立时以连接时刻为起点，给一次心跳周期的宽限。
     */
    public boolean isAlive() {
        if (state != State.CONNECTED) return false;
        long silent = System.currentTimeMillis() - lastPongAt;
        return silent < cfg.heartbeatTimeoutMs;
    }

    public long getLastPongAt() {
        return lastPongAt;
    }

    public int getPongCount() {
        return pongCount;
    }

    /** 成功建立过的 TCP 连接次数（测试用：确认真的发生了重连）。 */
    public int getConnectCount() {
        return connectCount;
    }

    // ---------------------------------------------------------------------
    // 生命周期
    // ---------------------------------------------------------------------

    /** 启动后台守护线程（连接 + 心跳 + 重连），立即返回。 */
    public synchronized void start() {
        if (running) return;
        running = true;
        supervisor = new Thread(this::superviseLoop, "hos-input-agent-supervisor");
        supervisor.setDaemon(true);
        supervisor.start();
    }

    /** 停止客户端并关闭连接。 */
    @Override
    public synchronized void close() {
        if (!running && supervisor == null) {
            setState(State.DISCONNECTED, "closed");
            return;
        }
        running = false;
        closeQuietly(socket);
        socket = null;
        out = null;
        Thread t = supervisor;
        supervisor = null;
        if (t != null) {
            t.interrupt();
            try {
                t.join(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        setState(State.DISCONNECTED, "closed");
    }

    /** 测试便利：阻塞等待进入指定状态。 */
    public boolean awaitState(State want, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (state == want) return true;
            Thread.sleep(10);
        }
        return state == want;
    }

    // ---------------------------------------------------------------------
    // 主循环：连接 -> 会话(心跳/读帧) -> 断开 -> 退避 -> 重连
    // ---------------------------------------------------------------------

    private void superviseLoop() {
        long backoff = cfg.initialBackoffMs;

        while (running) {
            setState(State.CONNECTING, "connecting to " + cfg.host + ":" + cfg.port);

            Socket s = null;
            try {
                s = new Socket();
                s.setTcpNoDelay(true);
                s.connect(new InetSocketAddress(cfg.host, cfg.port), cfg.connectTimeoutMs);
                backoff = cfg.initialBackoffMs;   // 连接成功则重置退避
            } catch (IOException e) {
                closeQuietly(s);
                setState(State.DISCONNECTED, "connect failed: " + safeMsg(e));
                backoffSleep(backoff);
                backoff = nextBackoff(backoff);
                continue;
            }

            String endReason;
            try {
                endReason = runSession(s);
            } catch (IOException e) {
                endReason = safeMsg(e);
            } finally {
                closeQuietly(s);
                synchronized (writeLock) {
                    if (socket == s) {
                        socket = null;
                        out = null;
                    }
                }
            }

            if (!running) break;
            setState(State.DISCONNECTED, endReason);
            backoffSleep(backoff);
            backoff = nextBackoff(backoff);
        }
        setState(State.DISCONNECTED, "stopped");
    }

    /** 一次连接会话：立即 PING，之后按心跳间隔轮询，直到出错/判死/停止。 */
    private String runSession(Socket s) throws IOException {
        InputStream localIn = s.getInputStream();
        OutputStream localOut = s.getOutputStream();
        synchronized (writeLock) {
            this.socket = s;
            this.in = localIn;
            this.out = localOut;
        }
        connectCount++;
        lastPongAt = System.currentTimeMillis();      // 连接宽限期
        setState(State.CONNECTED, "connected to " + cfg.host + ":" + cfg.port);

        // 读超时 = min(心跳间隔, 判死阈值)：到点先判死，否则补发 PING
        long soTimeout = Math.min(cfg.heartbeatIntervalMs, cfg.heartbeatTimeoutMs);
        s.setSoTimeout((int) Math.max(1L, Math.min(soTimeout, Integer.MAX_VALUE)));

        send(TouchFrame.ping());

        byte[] buf = new byte[FRAME_LEN];
        while (running) {
            try {
                readFrame(localIn, buf, cfg.heartbeatTimeoutMs);
            } catch (SocketTimeoutException ste) {
                long silent = System.currentTimeMillis() - lastPongAt;
                if (silent >= cfg.heartbeatTimeoutMs) {
                    throw new IOException("heartbeat timeout: no PONG for " + silent
                            + "ms (limit " + cfg.heartbeatTimeoutMs + "ms)");
                }
                send(TouchFrame.ping());
                continue;
            }
            dispatch(buf);
        }
        return "client stopped";
    }

    private void dispatch(byte[] buf) {
        int cmd = buf[0] & 0xff;
        if (cmd == RSP_PONG) {
            lastPongAt = System.currentTimeMillis();
            synchronized (pongLock) {
                pongCount++;
                pongLock.notifyAll();
            }
        } else if (cmd == CMD_GET_INFO) {
            int[] info = new int[FRAME_LEN];
            for (int i = 0; i < FRAME_LEN; i++) info[i] = buf[i] & 0xff;
            lastInfo = info;
            synchronized (infoLock) {
                infoLock.notifyAll();
            }
        }
        // 其它字节：忽略（设备端只会回 PONG / GET_INFO 应答）
    }

    /** 精确读满 8 字节；0 字节读到 EOF。半帧超时超过 frameTimeoutMs 视为坏连接，避免永久卡在读循环里。 */
    private static void readFrame(InputStream in, byte[] buf, long frameTimeoutMs) throws IOException {
        int off = 0;
        long start = System.currentTimeMillis();
        while (off < FRAME_LEN) {
            try {
                int n = in.read(buf, off, FRAME_LEN - off);
                if (n < 0) throw new EOFException("connection closed by peer");
                off += n;
            } catch (SocketTimeoutException ste) {
                if (off == 0) throw ste;    // 整帧未到：交给心跳逻辑
                // 半帧超时：在预算内继续等剩余字节（保持字节流对齐）
                if (System.currentTimeMillis() - start >= frameTimeoutMs) {
                    throw new IOException("partial frame timeout: " + off + "/" + FRAME_LEN + " bytes");
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // 发送 / 请求-应答
    // ---------------------------------------------------------------------

    /** 发送一帧；未连接时抛 IOException。 */
    public void send(TouchFrame frame) throws IOException {
        byte[] data = frame.encode();
        synchronized (writeLock) {
            OutputStream o = out;
            if (o == null || state != State.CONNECTED) {
                throw new IOException("agent not connected (state=" + state + ")");
            }
            o.write(data);
            o.flush();
        }
    }

    /** 发一次 PING 并在 timeoutMs 内等到任意 PONG。 */
    public boolean ping(long timeoutMs) throws IOException {
        int before = pongCount;
        send(TouchFrame.ping());
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (pongLock) {
            while (running) {
                if (pongCount > before) return true;
                long wait = deadline - System.currentTimeMillis();
                if (wait <= 0) return false;
                try {
                    pongLock.wait(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return pongCount > before;
    }

    /** 发 GET_INFO 并等待应答；超时返回 null。应答为 8 字节：[0x20, mode, fdValid, 0...]。 */
    public int[] getInfo(long timeoutMs) throws IOException {
        lastInfo = null;
        send(TouchFrame.getInfo());
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (infoLock) {
            while (running) {
                int[] info = lastInfo;
                if (info != null) return info.clone();
                long wait = deadline - System.currentTimeMillis();
                if (wait <= 0) return null;
                try {
                    infoLock.wait(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------------
    // 小工具
    // ---------------------------------------------------------------------

    private long nextBackoff(long current) {
        double next = current * cfg.backoffFactor;
        if (next > cfg.maxBackoffMs) next = cfg.maxBackoffMs;
        return (long) Math.max(0, next);
    }

    private void backoffSleep(long ms) {
        if (ms <= 0) {
            return;
        }
        long end = System.currentTimeMillis() + ms;
        while (running) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) return;
            try {
                Thread.sleep(Math.min(left, 100));
            } catch (InterruptedException e) {
                return;     // close() 打断
            }
        }
    }

    private void setState(State s, String reason) {
        State old = this.state;
        this.state = s;
        StateListener l = this.listener;
        if (l != null && old != s) {
            try {
                l.onState(s, reason);
            } catch (RuntimeException ignore) {
                // 回调异常不能打挂连接线程
            }
        }
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignore) {
            // ignore
        }
    }

    private static String safeMsg(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.isEmpty()) m = t.getClass().getSimpleName();
        return t.getClass().getSimpleName() + ": " + m;
    }
}

// =====================================================================
// 8 字节帧
// =====================================================================

/** 8 字节 little-endian 输入帧：u8 cmd | u8 slot | u16 x | u16 y | u16 reserved(压力)。 */
final class TouchFrame {

    final int cmd;
    final int slot;
    final int x;
    final int y;
    final int pressure;

    private TouchFrame(int cmd, int slot, int x, int y, int pressure) {
        this.cmd = cmd;
        this.slot = slot;
        this.x = x;
        this.y = y;
        this.pressure = pressure;
    }

    private static void checkCoord(String name, int v) {
        if (v < 0 || v > HosInputAgentClient.COORD_MAX) {
            throw new IllegalArgumentException(name + " out of range 0..65535: " + v);
        }
    }

    static TouchFrame touchDown(int slot, int x, int y, int pressure) {
        checkCoord("x", x);
        checkCoord("y", y);
        checkCoord("pressure", pressure);
        if (slot < 0 || slot > 255) throw new IllegalArgumentException("slot: " + slot);
        return new TouchFrame(HosInputAgentClient.CMD_TOUCH_DOWN, slot, x, y, pressure);
    }

    static TouchFrame touchUp(int slot, int x, int y, int pressure) {
        checkCoord("x", x);
        checkCoord("y", y);
        checkCoord("pressure", pressure);
        if (slot < 0 || slot > 255) throw new IllegalArgumentException("slot: " + slot);
        return new TouchFrame(HosInputAgentClient.CMD_TOUCH_UP, slot, x, y, pressure);
    }

    static TouchFrame touchMove(int slot, int x, int y, int pressure) {
        checkCoord("x", x);
        checkCoord("y", y);
        checkCoord("pressure", pressure);
        if (slot < 0 || slot > 255) throw new IllegalArgumentException("slot: " + slot);
        return new TouchFrame(HosInputAgentClient.CMD_TOUCH_MOVE, slot, x, y, pressure);
    }

    /** KEY 帧：x = Linux 键码，y / reserved 置 0。 */
    static TouchFrame key(int linuxKeyCode) {
        checkCoord("linuxKeyCode", linuxKeyCode);
        return new TouchFrame(HosInputAgentClient.CMD_KEY, 0, linuxKeyCode, 0, 0);
    }

    static TouchFrame ping() {
        return new TouchFrame(HosInputAgentClient.CMD_PING, 0, 0, 0, 0);
    }

    static TouchFrame getInfo() {
        return new TouchFrame(HosInputAgentClient.CMD_GET_INFO, 0, 0, 0, 0);
    }

    byte[] encode() {
        return new byte[]{
                (byte) cmd,
                (byte) slot,
                (byte) (x & 0xff),
                (byte) ((x >> 8) & 0xff),
                (byte) (y & 0xff),
                (byte) ((y >> 8) & 0xff),
                (byte) (pressure & 0xff),
                (byte) ((pressure >> 8) & 0xff)
        };
    }

    /** 小写 hex，无分隔符，例如 "0100e803d0073200"。 */
    String encodeHex() {
        byte[] b = encode();
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte value : b) sb.append(String.format("%02x", value & 0xff));
        return sb.toString();
    }

    static TouchFrame decode(byte[] buf, int off) {
        if (buf == null || off < 0 || off + HosInputAgentClient.FRAME_LEN > buf.length) {
            throw new IllegalArgumentException("need 8 bytes at offset " + off);
        }
        int cmd = buf[off] & 0xff;
        int slot = buf[off + 1] & 0xff;
        int x = (buf[off + 2] & 0xff) | ((buf[off + 3] & 0xff) << 8);
        int y = (buf[off + 4] & 0xff) | ((buf[off + 5] & 0xff) << 8);
        int p = (buf[off + 6] & 0xff) | ((buf[off + 7] & 0xff) << 8);
        return new TouchFrame(cmd, slot, x, y, p);
    }

    static TouchFrame decode(byte[] buf) {
        return decode(buf, 0);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TouchFrame)) return false;
        TouchFrame f = (TouchFrame) o;
        return cmd == f.cmd && slot == f.slot && x == f.x && y == f.y && pressure == f.pressure;
    }

    @Override
    public int hashCode() {
        int h = cmd * 31 + slot;
        h = h * 31 + x;
        h = h * 31 + y;
        h = h * 31 + pressure;
        return h;
    }

    @Override
    public String toString() {
        return String.format("TouchFrame[cmd=0x%02x slot=%d x=%d y=%d pressure=%d]",
                cmd, slot, x, y, pressure);
    }
}

// =====================================================================
// ShellExecutor：回退通道（hdc shell 执行 uitest 命令）
// =====================================================================

/**
 * 回退执行通道：把一条完整命令交给底层 shell（现状实现是
 * {@code hdc shell "uitest uiInput ..."}）。可注入，便于测试用假实现断言命令串。
 */
interface ShellExecutor {
    /** 执行命令并返回输出；失败抛 IOException。 */
    String exec(String command) throws IOException;
}

// =====================================================================
// InputRouter：agent 优先 / uitest 回退
// =====================================================================

/**
 * 输入路由：
 * <ul>
 *   <li>{@link #click} / {@link #swipe} / {@link #key}：agent 已连接且启用
 *       （{@link #isAgentEnabled()} &amp;&amp; {@code client.isConnected()}）时走 agent 二进制帧；
 *       否则回退 {@link ShellExecutor} 执行 uitest 命令（行为与现状一致）；</li>
 *   <li>{@link #text}：永远走 uitest（agent 协议不定义文本注入帧）；</li>
 * </ul>
 * 坐标按屏幕宽高归一化到 0..65535。
 */
final class InputRouter {

    /** DOWN/MOVE 默认压力（协议 reserved 字段，0 会被设备端替换成该值）。 */
    static final int DEFAULT_PRESSURE = 50;
    /** click 时 DOWN 与 UP 之间的间隔（ms），真机上避免被合成一次事件。 */
    static final int DEFAULT_TAP_DELAY_MS = 8;
    /** swipe 相邻两步之间的目标间隔（ms），用于由时长推导步数。 */
    static final long DEFAULT_STEP_INTERVAL_MS = 16L;

    private final HosInputAgentClient agent;   // 可为 null（纯回退模式）
    private final ShellExecutor shell;
    private final int screenWidth;
    private final int screenHeight;

    private volatile boolean agentEnabled = true;
    private volatile int tapDelayMs = DEFAULT_TAP_DELAY_MS;
    private volatile int swipeStepsOverride = 0;   // 0 = 由时长推导
    private volatile long stepIntervalMs = DEFAULT_STEP_INTERVAL_MS;

    public InputRouter(HosInputAgentClient agent, ShellExecutor shell,
                       int screenWidth, int screenHeight) {
        if (shell == null) throw new IllegalArgumentException("shell executor required");
        if (screenWidth <= 0 || screenHeight <= 0) {
            throw new IllegalArgumentException("screen size must be positive");
        }
        this.agent = agent;
        this.shell = shell;
        this.screenWidth = screenWidth;
        this.screenHeight = screenHeight;
    }

    /** agent 通道总开关（不可用时自动回退 uitest）。 */
    public void setAgentEnabled(boolean enabled) {
        this.agentEnabled = enabled;
    }

    public boolean isAgentEnabled() {
        return agentEnabled;
    }

    /** 当前是否走 agent 通道。 */
    public boolean useAgent() {
        return agentEnabled && agent != null && agent.isConnected();
    }

    public void setTapDelayMs(int ms) {
        this.tapDelayMs = Math.max(0, ms);
    }

    /** 固定 swipe 步数（测试用）；0 表示按时长推导。 */
    public void setSwipeSteps(int steps) {
        this.swipeStepsOverride = Math.max(0, steps);
    }

    public void setStepIntervalMs(long ms) {
        this.stepIntervalMs = Math.max(1, ms);
    }

    /**
     * 单击。返回 true = 走了 agent；false = 走了 uinput 回退命令。
     * 回退命令：{@code uinput -T -c <x> <y>}（内核级注入，比 uitest 环快）
     */
    public boolean click(int x, int y) throws IOException {
        if (useAgent()) {
            int nx = normalize(x, screenWidth);
            int ny = normalize(y, screenHeight);
            agent.send(TouchFrame.touchDown(0, nx, ny, DEFAULT_PRESSURE));
            sleepQuiet(tapDelayMs);
            agent.send(TouchFrame.touchUp(0, nx, ny, 0));
            return true;
        }
        shell.exec("uinput -T -c " + x + " " + y);
        return false;
    }

    /**
     * 滑动。返回 true = 走了 agent；false = 走了 uinput 回退命令。
     *
     * <p>参考成熟做法：不再按 16ms 一节一节 sleep 发几十帧（800ms 的 swipe 会占住通道很久），
     * 而是 DOWN → 等一半时长（上限 200ms）→ 一个 MOVE 到终点 → 等一小段 → UP。
     * 回退命令：{@code uinput -T -m <x1> <y1> <x2> <y2> 0 <durationMs>}
     */
    public boolean swipe(int x1, int y1, int x2, int y2, long durationMs) throws IOException {
        if (useAgent()) {
            int sx = normalize(x1, screenWidth);
            int sy = normalize(y1, screenHeight);
            int ex = normalize(x2, screenWidth);
            int ey = normalize(y2, screenHeight);
            long hold = Math.max(0, Math.min(durationMs / 2, 200));

            agent.send(TouchFrame.touchDown(0, sx, sy, DEFAULT_PRESSURE));
            sleepQuiet(hold);
            agent.send(TouchFrame.touchMove(0, ex, ey, DEFAULT_PRESSURE));
            sleepQuiet(Math.min(hold, 120));
            agent.send(TouchFrame.touchUp(0, ex, ey, 0));
            return true;
        }
        shell.exec("uinput -T -m " + x1 + " " + y1 + " " + x2 + " " + y2 + " 0 " + durationMs);
        return false;
    }

    /** 流式触摸：按下。agent 已连接才走，返回 true 表示已发出（调用方不再走点击/滑动兜底）。 */
    public boolean touchDown(int x, int y) throws IOException {
        if (!useAgent()) return false;
        agent.send(TouchFrame.touchDown(0, normalize(x, screenWidth), normalize(y, screenHeight),
                DEFAULT_PRESSURE));
        return true;
    }

    /** 流式触摸：移动。返回 true 表示已发出。 */
    public boolean touchMove(int x, int y) throws IOException {
        if (!useAgent()) return false;
        agent.send(TouchFrame.touchMove(0, normalize(x, screenWidth), normalize(y, screenHeight),
                DEFAULT_PRESSURE));
        return true;
    }

    /** 流式触摸：抬起。返回 true 表示已发出。 */
    public boolean touchUp(int x, int y) throws IOException {
        if (!useAgent()) return false;
        agent.send(TouchFrame.touchUp(0, normalize(x, screenWidth), normalize(y, screenHeight), 0));
        return true;
    }

    /**
     * 按键（Linux 键码），agent 侧发一帧 KEY（设备端 down+up）。
     * 返回 true = 走了 agent；false = 走了 uitest shell。
     * uitest 命令：{@code uitest uiInput keyEvent <code>}
     */
    public boolean key(int linuxKeyCode) throws IOException {
        if (useAgent()) {
            agent.send(TouchFrame.key(linuxKeyCode));
            return true;
        }
        shell.exec("uitest uiInput keyEvent " + linuxKeyCode);
        return false;
    }

    /**
     * 文本注入：<b>永远走 uitest</b>（agent 协议没有文本帧）。
     * 恒返回 false（未走 agent）。uitest 命令：{@code uitest uiInput inputText "<text>"}
     */
    public boolean text(String text) throws IOException {
        if (text == null) text = "";
        shell.exec("uitest uiInput inputText \"" + text + "\"");
        return false;
    }

    /** 像素坐标 -> 0..65535 归一化（max 为屏幕该轴像素数）。 */
    static int normalize(int value, int max) {
        if (max <= 1) return 0;
        long n = Math.round(value * 65535.0 / (max - 1));
        if (n < 0) return 0;
        if (n > HosInputAgentClient.COORD_MAX) return HosInputAgentClient.COORD_MAX;
        return (int) n;
    }

    private int resolveSteps(long durationMs) {
        if (swipeStepsOverride > 0) return swipeStepsOverride;
        if (durationMs <= 0) return 1;
        return Math.max(1, (int) (durationMs / stepIntervalMs));
    }

    private static void sleepQuiet(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
