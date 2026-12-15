package utils.agent;

import java.io.IOException;
import java.util.function.Function;

/**
 * 输入代理门面（供 ui 层使用）。
 *
 * <p>设计约定：
 * <ul>
 *   <li>默认关闭（{@code -Dsun.agent} 未设置时为 false），关闭时所有方法立即返回 false，
 *       调用方继续走原有的 uitest 通道 —— <b>合并后默认行为与合并前完全一致</b>。</li>
 *   <li>开启后，若设备端代理已连接且心跳存活，click/swipe/key 走二进制帧（个位数 ms）；
 *       代理不可用时同样返回 false，由调用方回退 uitest，不存在“代理挂了就点不动”的情况。</li>
 *   <li>text 恒走 uitest（协议不定义文本帧），这里只为调用方便。</li>
 * </ul>
 *
 * <p>设备侧需要先部署代理并建好隧道（见 {@code device\deploy.ps1}：
 * {@code hdc fport tcp:18711 tcp:8711}）。本类只负责连接与收发，不做部署。
 */
public final class AgentInput {

    /** 系统属性：-Dsun.agent=true 开启代理输入。 */
    private static final String PROP_ENABLED = "sun.agent";
    /** 系统属性：-Dsun.agent.port=<本地隧道端口>，默认 18711。 */
    private static final String PROP_PORT = "sun.agent.port";

    private static final Object LOCK = new Object();

    private static volatile boolean initialized = false;
    private static volatile boolean enabled = false;
    private static volatile HosInputAgentClient client;
    private static volatile InputRouter router;
    private static volatile int routerScreenW = 0;
    private static volatile int routerScreenH = 0;

    private AgentInput() {
    }

    /** 是否开启（仅读系统属性/上次设置，不建连接）。 */
    public static boolean isEnabled() {
        if (!initialized) {
            synchronized (LOCK) {
                if (!initialized) {
                    enabled = Boolean.getBoolean(PROP_ENABLED);
                    initialized = true;
                }
            }
        }
        return enabled;
    }

    /** 运行期开关（例如菜单项）；关闭时立即停止代理通道，下次开启重新建连。 */
    public static void setEnabled(boolean on) {
        synchronized (LOCK) {
            initialized = true;   // ★ 防止之后 isEnabled() 再按系统属性把 enabled 覆盖回 false
            enabled = on;
            if (on) {
                InputRouter r = router;
                if (r != null) r.setAgentEnabled(true);
                return;
            }
            // 关闭：断开并清空，保证重新开启时按新配置重建（而不是复用已关闭的连接）
            InputRouter r = router;
            if (r != null) r.setAgentEnabled(false);
            router = null;
            routerScreenW = 0;
            routerScreenH = 0;
            HosInputAgentClient c = client;
            client = null;
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 配置（每次连上设备、拿到屏幕尺寸后调用；幂等）。
     *
     * @param shell    回退通道：把 uitest 命令行交给现有 hdc/shell 执行，返回输出
     * @param screenW  设备屏幕像素宽
     * @param screenH  设备屏幕像素高
     */
    public static void configure(Function<String, String> shell, int screenW, int screenH) {
        if (shell == null || screenW <= 0 || screenH <= 0) return;
        synchronized (LOCK) {
            if (!initialized) {
                enabled = Boolean.getBoolean(PROP_ENABLED);
                initialized = true;
            }
            if (!enabled) return;

            // 1) 先确保客户端存在并启动（顺序很重要：router 必须拿到已创建的 client）
            if (client == null) {
                int port = Integer.getInteger(PROP_PORT, HosInputAgentClient.DEFAULT_PORT);
                HosInputAgentClient.Config cfg = new HosInputAgentClient.Config("127.0.0.1", port);
                // 连接超时要短：代理没部署时最多拖住一次 connectTimeoutMs，之后回退 uitest
                cfg.connectTimeoutMs = 300;
                client = new HosInputAgentClient(cfg);
                client.start();
            }

            // 2) 再建路由；屏幕尺寸不变就复用，避免每次点击都 new
            if (router == null || routerScreenW != screenW || routerScreenH != screenH) {
                ShellExecutor adapter = shell::apply;
                InputRouter r = new InputRouter(client, adapter, screenW, screenH);
                r.setAgentEnabled(true);
                router = r;
                routerScreenW = screenW;
                routerScreenH = screenH;
            }
        }
    }

    /** 当前是否走 agent 通道（已启用且客户端已连接）。 */
    public static boolean isReady() {
        InputRouter r = router;
        return enabled && r != null && r.useAgent();
    }

    /** 流式触摸：按下。返回 true 表示已由代理发出。 */
    public static boolean touchDown(int x, int y) {
        InputRouter r = router;
        if (!enabled || r == null || !r.useAgent()) return false;
        try {
            return r.touchDown(x, y);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** 流式触摸：移动。返回 true 表示已由代理发出。 */
    public static boolean touchMove(int x, int y) {
        InputRouter r = router;
        if (!enabled || r == null || !r.useAgent()) return false;
        try {
            return r.touchMove(x, y);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** 流式触摸：抬起。返回 true 表示已由代理发出。 */
    public static boolean touchUp(int x, int y) {
        InputRouter r = router;
        if (!enabled || r == null || !r.useAgent()) return false;
        try {
            return r.touchUp(x, y);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** 单击；返回 true 表示已由代理发出，调用方应直接返回。 */
    public static boolean click(int x, int y) {
        InputRouter r = router;
        if (!enabled || r == null || !r.useAgent()) return false;
        try {
            return r.click(x, y);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** 滑动；返回 true 表示已由代理发出。 */
    public static boolean swipe(int x1, int y1, int x2, int y2, long durationMs) {
        InputRouter r = router;
        if (!enabled || r == null || !r.useAgent()) return false;
        try {
            return r.swipe(x1, y1, x2, y2, durationMs);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** 按键（Linux 键码）；返回 true 表示已由代理发出。 */
    public static boolean key(int linuxKeyCode) {
        InputRouter r = router;
        if (!enabled || r == null || !r.useAgent()) return false;
        try {
            return r.key(linuxKeyCode);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** 文本注入（恒走 uitest）；返回 false，仅为接口对称。 */
    public static boolean text(String text) {
        InputRouter r = router;
        if (!enabled || r == null) return false;
        try {
            r.text(text);
        } catch (IOException | RuntimeException e) {
            // 回退通道失败：调用方本来就有自己的 uitest 路径，这里不再抛
        }
        return false;
    }

    /** 关闭并释放（退出程序时调用）。 */
    public static void shutdown() {
        synchronized (LOCK) {
            HosInputAgentClient c = client;
            client = null;
            router = null;
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
