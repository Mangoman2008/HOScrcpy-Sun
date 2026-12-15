package utils.discovery;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 组合 {@link LanScanner} 与 {@link AddressCache} 的发现服务：
 *
 * <ol>
 *   <li>先探缓存里的历史地址（ranked() 顺序、并行、短超时）；</li>
 *   <li>再按注入的 CIDR 主动扫描；</li>
 *   <li>合并去重；</li>
 *   <li>把验证结果回写缓存（命中 markSuccess，历史里没探到的 markFailure）并 save()。</li>
 * </ol>
 *
 * <p>CIDR / 端口 / 超时 / 线程数全部由构造器注入。
 */
public class DiscoveryService {

    private final LanScanner scanner;
    private final AddressCache cache;
    private final List<String> cidrs;
    private final List<Integer> ports;
    private final int timeoutMs;
    private final int threads;

    /**
     * @param scanner   扫描器（可注入 EndpointValidator）
     * @param cache     历史地址缓存（调用方可先 load()）
     * @param cidrs     待扫描的 CIDR/主机列表，空则只探历史地址
     * @param ports     待扫描端口，空则不扫描
     * @param timeoutMs 单端点超时（&lt;=0 走 LanScanner 默认 300ms）
     * @param threads   线程数（&lt;=0 走 LanScanner 默认 64）
     */
    public DiscoveryService(LanScanner scanner, AddressCache cache,
                            List<String> cidrs, List<Integer> ports,
                            int timeoutMs, int threads) {
        if (scanner == null) {
            throw new IllegalArgumentException("scanner == null");
        }
        if (cache == null) {
            throw new IllegalArgumentException("cache == null");
        }
        this.scanner = scanner;
        this.cache = cache;
        this.cidrs = cidrs == null ? new ArrayList<>() : new ArrayList<>(cidrs);
        this.ports = ports == null ? new ArrayList<>() : new ArrayList<>(ports);
        this.timeoutMs = timeoutMs;
        this.threads = threads;
    }

    /** 执行一次发现：返回按 ip 排序去重的开放端点 ip:port 列表（验证失败的降级不剔除） */
    public List<String> discover() {
        Set<String> found = new HashSet<>();

        // 1. 历史地址优先：ranked() 顺序、并行、短超时
        List<String> history = cache.ranked();
        if (!history.isEmpty()) {
            List<String> hits = scanner.probeEndpoints(history, timeoutMs, threads);
            Set<String> hitSet = new HashSet<>(hits);
            found.addAll(hits);
            for (String ep : history) {
                if (!hitSet.contains(ep)) {
                    cache.markFailure(ep);   // 历史地址没探到 -> 记失败（会沉底）
                }
            }
        }

        // 2. CIDR 主动扫描
        if (!cidrs.isEmpty() && !ports.isEmpty()) {
            found.addAll(scanner.scan(cidrs, ports, timeoutMs, threads));
        }

        // 3. 回写缓存：命中的 markSuccess，随后落盘
        for (String ep : found) {
            cache.markSuccess(ep);
        }
        cache.save();

        // 4. 合并去重 + 按 ip 排序；验证失败的端点降级排序（不剔除）
        return scanner.rankLikelyTargets(LanScanner.sortEndpoints(found));
    }

    /** 当前历史地址顺序（ranked），便于调用方展示/排查 */
    public List<String> historyOrder() {
        return cache.ranked();
    }
}
