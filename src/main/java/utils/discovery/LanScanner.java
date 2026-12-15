package utils.discovery;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 局域网设备发现：并行 TCP connect 扫描 + CIDR 展开（纯 JDK，无第三方依赖）。
 *
 * <p>设计要点：
 * <ul>
 *   <li>{@link #scan} 固定线程池并行探测，默认 64 线程 / 300ms 超时，结果按 ip 数值排序去重；</li>
 *   <li>{@link #expandCidr} 是纯函数：/8 /16 /24 /30 等跳过网络号与广播地址，
 *       /31 /32 按 RFC 3021 处理，单次展开超过 {@link #MAX_EXPAND_ADDRESSES} 抛 IllegalArgumentException；</li>
 *   <li>{@link EndpointValidator} 可注入，供后续接 hdc tconn 验证；
 *       验证失败的端点只降级排序、不剔除。</li>
 * </ul>
 */
public class LanScanner {

    /** 默认线程数 */
    public static final int DEFAULT_THREADS = 64;
    /** 默认 TCP 连接超时（毫秒） */
    public static final int DEFAULT_TIMEOUT_MS = 300;
    /** 默认探测端口：hdc 无线调试常见端口（38387 为本机历史值；10178/43101 为 DevEco/hdc 常见端口） */
    public static final List<Integer> DEFAULT_PORTS =
            Collections.unmodifiableList(Arrays.asList(38387, 10178, 43101));
    /** 单次 CIDR 展开的地址数上限：超过抛 IllegalArgumentException（防止误扫大段拖死程序） */
    public static final int MAX_EXPAND_ADDRESSES = 65536;

    /** 可注入的端点验证器：生产实现可后续接 hdc tconn 验证 */
    @FunctionalInterface
    public interface EndpointValidator {
        boolean isLikelyTarget(String ip, int port);
    }

    private final EndpointValidator validator;

    public LanScanner() {
        this(null);
    }

    public LanScanner(EndpointValidator validator) {
        this.validator = validator;
    }

    /**
     * 预留：判断端点是否为鸿蒙(hdc)目标。
     * 未注入验证器时视为通过；验证器抛异常同样视为不通过（只影响排序，不影响存活判定）。
     */
    public boolean isLikelyHarmonyTarget(String ip, int port) {
        if (validator == null) {
            return true;
        }
        try {
            return validator.isLikelyTarget(ip, port);
        } catch (Exception e) {
            return false;
        }
    }

    /** 验证通过的端点排前，失败的降级到末尾（保持组内原顺序），不剔除任何端点 */
    public List<String> rankLikelyTargets(List<String> endpoints) {
        List<String> pass = new ArrayList<>();
        List<String> demote = new ArrayList<>();
        if (endpoints != null) {
            for (String ep : endpoints) {
                Endpoint e = parseEndpoint(ep);
                if (e != null && isLikelyHarmonyTarget(e.ip, e.port)) {
                    pass.add(ep);
                } else {
                    demote.add(ep);
                }
            }
        }
        pass.addAll(demote);
        return pass;
    }

    /** scan 默认参数重载：300ms 超时、64 线程 */
    public List<String> scan(List<String> cidrsOrHosts, List<Integer> ports) {
        return scan(cidrsOrHosts, ports, DEFAULT_TIMEOUT_MS, DEFAULT_THREADS);
    }

    /**
     * 展开所有 CIDR/主机 → 并行 TCP connect 探测 → 返回开放端点 ip:port（按 ip 数值排序、去重）。
     *
     * @param cidrsOrHosts CIDR（如 192.168.1.0/24）或裸 IP（如 127.0.0.1）
     * @param ports        待探测端口
     * @param timeoutMs    单端点连接超时，&lt;=0 用 {@link #DEFAULT_TIMEOUT_MS}
     * @param threads      线程数，&lt;=0 用 {@link #DEFAULT_THREADS}
     */
    public List<String> scan(List<String> cidrsOrHosts, List<Integer> ports, int timeoutMs, int threads) {
        if (cidrsOrHosts == null || cidrsOrHosts.isEmpty()
                || ports == null || ports.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> ips = new LinkedHashSet<>();
        for (String c : cidrsOrHosts) {
            ips.addAll(expandCidr(c));
        }
        Set<Integer> portSet = new LinkedHashSet<>();
        for (Integer p : ports) {
            if (p == null || p < 1 || p > 65535) {
                throw new IllegalArgumentException("bad port: " + p);
            }
            portSet.add(p);
        }
        List<String> endpoints = new ArrayList<>();
        for (String ip : ips) {
            for (int p : portSet) {
                endpoints.add(ip + ":" + p);
            }
        }
        return probeEndpoints(endpoints, timeoutMs, threads);
    }

    /** 并行 TCP connect 探测给定 ip:port 端点；返回开放端点（排序、去重） */
    public List<String> probeEndpoints(List<String> endpoints, int timeoutMs, int threads) {
        if (endpoints == null || endpoints.isEmpty()) {
            return new ArrayList<>();
        }
        int to = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        int th = threads > 0 ? threads : DEFAULT_THREADS;
        List<String> list = new ArrayList<>(new LinkedHashSet<>(endpoints));
        ExecutorService pool = Executors.newFixedThreadPool(
                Math.min(th, Math.max(1, list.size())),
                r -> {
                    Thread t = new Thread(r, "lan-scan-probe");
                    t.setDaemon(true);
                    return t;
                });
        try {
            List<Future<Boolean>> futures = new ArrayList<>(list.size());
            for (String ep : list) {
                final String endpoint = ep;
                futures.add(pool.submit(() -> probeOne(endpoint, to)));
            }
            List<String> open = new ArrayList<>();
            for (int i = 0; i < list.size(); i++) {
                try {
                    if (Boolean.TRUE.equals(futures.get(i).get(to + 2000L, TimeUnit.MILLISECONDS))) {
                        open.add(list.get(i));
                    }
                } catch (TimeoutException te) {
                    futures.get(i).cancel(true);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (ExecutionException ee) {
                    // 单点探测异常视为关闭，继续收集其余结果
                }
            }
            return sortEndpoints(open);
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // CIDR 展开（纯函数）
    // ------------------------------------------------------------------

    /**
     * 纯函数：把 CIDR（或单个 IP 主机）展开成主机 IP 列表。
     * <ul>
     *   <li>/8 /16 /24 /30 … 跳过网络号与广播地址；</li>
     *   <li>/31 按 RFC 3021 两个地址都可用；/32 返回唯一地址；裸 IP 按 /32 处理；</li>
     *   <li>展开结果超过 {@link #MAX_EXPAND_ADDRESSES} 或任何非法输入抛 IllegalArgumentException。</li>
     * </ul>
     */
    public static List<String> expandCidr(String cidr) {
        if (cidr == null) {
            throw new IllegalArgumentException("cidr is null");
        }
        String s = cidr.trim();
        if (s.isEmpty()) {
            throw new IllegalArgumentException("cidr is empty");
        }
        String ipPart;
        int prefix;
        int slash = s.indexOf('/');
        if (slash < 0) {
            ipPart = s;
            prefix = 32;
        } else {
            ipPart = s.substring(0, slash);
            String prefixPart = s.substring(slash + 1);
            try {
                prefix = Integer.parseInt(prefixPart.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("bad prefix in cidr: " + cidr);
            }
            if (prefix < 0 || prefix > 32) {
                throw new IllegalArgumentException("prefix out of range: " + cidr);
            }
        }
        Long ip = parseIpv4(ipPart.trim());
        if (ip == null) {
            throw new IllegalArgumentException("bad ip in cidr: " + cidr);
        }
        long size = 1L << (32 - prefix);             // 段内地址总数
        long hosts = prefix <= 30 ? size - 2 : size;  // /31 /32 按 RFC 全部可用
        if (hosts > MAX_EXPAND_ADDRESSES) {
            throw new IllegalArgumentException(
                    "cidr too large: " + cidr + " expands to " + hosts
                            + " addresses > " + MAX_EXPAND_ADDRESSES);
        }
        long network = prefix == 0 ? 0L : (ip & (0xFFFFFFFFL << (32 - prefix))) & 0xFFFFFFFFL;
        long first = prefix <= 30 ? network + 1 : network;
        long last = prefix <= 30 ? network + size - 2 : network + size - 1;
        List<String> out = new ArrayList<>((int) hosts);
        for (long a = first; a <= last; a++) {
            out.add(longToIpv4(a));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 排序 / 解析工具
    // ------------------------------------------------------------------

    /** 按 ip 数值、再按端口排序，同时去重（扫描结果的统一出口） */
    public static List<String> sortEndpoints(Collection<String> endpoints) {
        List<String> list = new ArrayList<>(new LinkedHashSet<>(endpoints));
        list.sort((a, b) -> {
            Endpoint ea = parseEndpoint(a);
            Endpoint eb = parseEndpoint(b);
            if (ea == null && eb == null) {
                return a.compareTo(b);
            }
            if (ea == null) {
                return 1;
            }
            if (eb == null) {
                return -1;
            }
            int c = Long.compare(ea.ipValue, eb.ipValue);
            if (c != 0) {
                return c;
            }
            return Integer.compare(ea.port, eb.port);
        });
        return list;
    }

    private static final class Endpoint {
        final String ip;
        final long ipValue;
        final int port;

        Endpoint(String ip, long ipValue, int port) {
            this.ip = ip;
            this.ipValue = ipValue;
            this.port = port;
        }
    }

    private static Endpoint parseEndpoint(String ep) {
        if (ep == null) {
            return null;
        }
        int idx = ep.lastIndexOf(':');
        if (idx <= 0 || idx == ep.length() - 1) {
            return null;
        }
        String ip = ep.substring(0, idx);
        Long v = parseIpv4(ip);
        if (v == null) {
            return null;
        }
        int port;
        try {
            port = Integer.parseInt(ep.substring(idx + 1));
        } catch (NumberFormatException e) {
            return null;
        }
        if (port < 1 || port > 65535) {
            return null;
        }
        return new Endpoint(ip, v, port);
    }

    /** 解析点分十进制 IPv4，非法返回 null */
    private static Long parseIpv4(String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        long v = 0;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) {
                return null;
            }
            for (int i = 0; i < p.length(); i++) {
                char ch = p.charAt(i);
                if (ch < '0' || ch > '9') {
                    return null;
                }
            }
            int n = Integer.parseInt(p);
            if (n > 255) {
                return null;
            }
            v = (v << 8) | n;
        }
        return v;
    }

    private static String longToIpv4(long v) {
        return ((v >> 24) & 0xFF) + "." + ((v >> 16) & 0xFF) + "."
                + ((v >> 8) & 0xFF) + "." + (v & 0xFF);
    }

    /** 单端点 TCP connect 探测（连接成功即视为开放） */
    private static boolean probeOne(String endpoint, int timeoutMs) {
        Endpoint e = parseEndpoint(endpoint);
        if (e == null) {
            return false;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(e.ip, e.port), timeoutMs);
            return true;
        } catch (IOException ex) {
            return false;
        }
    }
}
