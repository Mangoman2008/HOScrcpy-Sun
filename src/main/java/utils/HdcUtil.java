package utils;

import org.apache.commons.lang3.StringUtils;
import utils.entity.Device;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

public class HdcUtil {
    private static final String TAG = "HdcUtil";
    /**
     * 从 hdc list targets 的一行输出中提取序列号。
     * 未授权/已连接时输出形如 "<你的设备SN>\tUnauthorized" 或 "SN\tUSB\tConnected"，
     * 需要截掉状态列，否则会把状态当成 SN 传给 -t 参数导致所有命令失败。
     */
    private static String extractSn(String line) {
        if (StringUtils.isEmpty(line)) {
            return "";
        }
        String trimmed = line.trim();
        if (StringUtils.isEmpty(trimmed) || trimmed.startsWith("[")) {
            return "";
        }
        String[] parts = trimmed.split("\\s+");
        return parts.length == 0 ? "" : parts[0];
    }

    public static List<Device> getRemoteDevice() {
        List<Device> list = new ArrayList<>();
        HashSet<String> remoteIp = SettingUtil.getRemoteIp();
        for (String ip : remoteIp) {
            ProcessExecutor processExecutor = new ProcessExecutor();
            String result = processExecutor.callProcess(new String[]{hdcBin(), "list", "targets"}, 10);
            Log.info(TAG, "hdc out: " + (result == null ? "null" : result.trim().replace("\n", " | ")));
            if (StringUtils.isNotEmpty(result) && !result.contains("Empty")) {
                if (result.contains("failed")) {
                    continue;
                }
                for (String line : result.split(System.lineSeparator())) {
                    // hdc list targets 输出可能带状态列（如 "SN\tUnauthorized"、"SN\tUSB\tConnected"），只取第一列作为 SN
                    String sn = extractSn(line);
                    if (StringUtils.isEmpty(sn)) {
                        continue;
                    }
                    Device device = new Device(ip, sn);
                    list.add(device);
                }
            }

        }
        // ★ 局域网主动扫描 + 历史成功地址缓存（默认开启；-Dsun.lanscan=false 关闭）。
        //   已有设备时默认不主动扫描（不拖慢列表刷新）；-Dsun.lanscan.always=true 强制总扫。
        appendLanScanDevices(list);
        return list;
    }

    /** 历史地址缓存目录：-Dsun.datadir 可覆盖；默认程序目录（沙箱/精简环境常写不了 user.home） */
    private static java.nio.file.Path cacheDir() {
        String dir = System.getProperty("sun.datadir", "");
        if (dir != null && !dir.trim().isEmpty()) {
            return java.nio.file.Paths.get(dir.trim());
        }
        return java.nio.file.Paths.get(System.getProperty("user.dir"), "sun-data");
    }

    /** 打开历史缓存；写不了程序目录时退回系统临时目录。 */
    private static utils.discovery.AddressCache openCache() {
        try {
            return new utils.discovery.AddressCache(cacheDir());
        } catch (Throwable t) {
            java.nio.file.Path tmp = java.nio.file.Paths.get(
                    System.getProperty("java.io.tmpdir", "."), "sun-data");
            Log.info(TAG, "cache dir " + cacheDir() + " unusable (" + t.getMessage()
                    + "), fallback to " + tmp);
            return new utils.discovery.AddressCache(tmp);
        }
    }

    /**
     * 局域网扫描增强：历史成功地址优先探测 + 本机网段多端口探测。
     * 只追加不替换 —— 原有"存过的 IP"结果集保持不变。
     * 任何异常都吞掉（扫描是锦上添花，不能拖垮设备列表）。
     */
    private static void appendLanScanDevices(List<Device> list) {
        if (!Boolean.parseBoolean(System.getProperty("sun.lanscan", "true"))) return;
        if (!list.isEmpty() && !Boolean.getBoolean("sun.lanscan.always")) return;
        try {
            utils.discovery.AddressCache cache = openCache();
            cache.load();
            java.util.List<String> cidrs = new java.util.ArrayList<>();
            String cidrProp = System.getProperty("sun.lanscan.cidr", "");
            if (cidrProp != null && !cidrProp.trim().isEmpty()) {
                for (String c : cidrProp.split("[,;\\s]+")) {
                    if (!c.trim().isEmpty()) cidrs.add(c.trim());
                }
            } else {
                cidrs.addAll(localSubnets());
            }
            java.util.List<Integer> ports = new java.util.ArrayList<>();
            String portsProp = System.getProperty("sun.lanscan.ports", "");
            if (portsProp != null && !portsProp.trim().isEmpty()) {
                for (String p : portsProp.split("[,;\\s]+")) {
                    try {
                        int v = Integer.parseInt(p.trim());
                        if (v > 0 && v < 65536) ports.add(v);
                    } catch (NumberFormatException ignored) { }
                }
            } else if (System.getProperty("sun.lanscan.port") != null) {
                ports.add(Integer.getInteger("sun.lanscan.port", 38387));   // 兼容旧参数
            } else {
                ports.addAll(utils.discovery.LanScanner.DEFAULT_PORTS);
            }
            if (ports.isEmpty()) ports.addAll(utils.discovery.LanScanner.DEFAULT_PORTS);
            Log.info(TAG, "lan scan: subnets=" + cidrs + " ports=" + ports
                    + " cached=" + cache.ranked().size());
            utils.discovery.DiscoveryService svc = new utils.discovery.DiscoveryService(
                    new utils.discovery.LanScanner(), cache, cidrs, ports, 300, 128);
            for (String ep : svc.discover()) {
                boolean exists = false;
                for (Device d : list) {
                    if (ep.equals(d.getIp()) || ep.equals(d.getSn())
                            || ep.startsWith(d.getIp() + ":")) {
                        exists = true;
                        break;
                    }
                }
                if (!exists) {
                    // ★ 扫描端点必须以 SN 形式存（Device(sn)）：本程序所有连接/去重/显示都按 getSn()
                    //   当地址用；用 Device(ep, "") 会让 SN 为空 → 多个扫描结果被按 "" 去重成一个，
                    //   且点连接时 tconn 目标为空。
                    list.add(new Device(ep));
                    Log.info(TAG, "lan scan discovered: " + ep);
                }
            }
        } catch (Throwable t) {
            Log.info(TAG, "lan scan skipped: " + t);
        }
    }

    /** 连接成功时把地址记入历史缓存（下次发现时优先探测）。 */
    public static void rememberAddress(String addr) {
        if (addr == null || addr.trim().isEmpty()) return;
        try {
            utils.discovery.AddressCache cache = openCache();
            cache.load();
            cache.markSuccess(addr.trim());
            cache.save();
        } catch (Throwable t) {
            Log.info(TAG, "remember address failed: " + t);
        }
    }

    /** 本机 IPv4 所在 /24 网段（排除回环/虚拟网卡）；拿不到返回空列表。 */
    private static java.util.List<String> localSubnets() {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    String nm = ni.getName().toLowerCase();
                    if (nm.startsWith("docker") || nm.startsWith("veth") || nm.startsWith("vm")
                            || nm.contains("virtual") || nm.contains("vethernet")
                            || nm.contains("vbox") || nm.contains("tun") || nm.contains("tap")) {
                        continue;
                    }
                    for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        java.net.InetAddress a = ia.getAddress();
                        if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                            String ip = a.getHostAddress();
                            int p = ip.lastIndexOf('.');
                            if (p > 0) {
                                String cidr = ip.substring(0, p) + ".0/24";
                                if (!out.contains(cidr)) out.add(cidr);
                            }
                        }
                    }
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        return out;
    }

    /** 找到可用的 hdc 可执行文件（优先工作目录 / target 下那个）
     *  所有 hdc 调用都必须走这里：PATH 里可能有别的版本（11.128 上就有 6 个），
     *  混用会出现"list targets 有设备，但 -t 查参数说找不到设备"。 */
    public static String hdcBin() {
        String[] dirs = {System.getProperty("user.dir"),
                System.getProperty("user.dir") + java.io.File.separator + "target"};
        for (String d : dirs) {
            for (String n : new String[]{"hdc.exe", "hdc"}) {
                java.io.File f = new java.io.File(d, n);
                if (f.isFile()) return f.getAbsolutePath();
            }
        }
        if (!hdcFallbackLogged) {
            hdcFallbackLogged = true;
            Log.info(TAG, "程序目录没有 hdc，改用 PATH 里的 hdc（版本可能与 SDK 不匹配）");
        }
        return "hdc";
    }

    private static volatile boolean hdcFallbackLogged = false;

    public static List<Device> getLocalDevices() {
        List<Device> list = new ArrayList<>();
        // ★ 不再用 -s 127.0.0.1:8710（那是老版本 HOScrcpy 的本地中转端口，
        //   现在 hdc 直接连设备端口，加了 -s 反而查不到设备 ✗）
        ProcessExecutor processExecutor = new ProcessExecutor();
        String result = processExecutor.callProcess(new String[]{hdcBin(), "list", "targets"}, 10);
        Log.info(TAG, "hdc out: " + (result == null ? "null" : result.trim().replace("\n", " | ")));
        if (StringUtils.isNotEmpty(result) && !result.contains("Empty")) {
            if (result.contains("failed")) {
                return list;
            }
            for (String line : result.split(System.lineSeparator())) {
                String sn = extractSn(line);
                if (StringUtils.isEmpty(sn)) {
                    continue;
                }
                Device device = new Device(sn);
                list.add(device);
            }
        }
        return list;
    }

    /** 缓存：SN -> 设备类型（phone/tablet/2in1/wearable/tv/car） */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> TYPE_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    /** 缓存：SN -> 产品名（如 HUAWEI MatePad Edge） */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> NAME_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /** 查询设备类型。失败返回空串。 */
    public static String queryDeviceType(String sn) {
        if (sn == null || sn.isEmpty()) return "";
        if (TYPE_CACHE.containsKey(sn)) return TYPE_CACHE.get(sn);
        String type = "";
        try {
            ProcessExecutor ex = new ProcessExecutor();
            String out = ex.callProcess(new String[]{hdcBin(), "-t", sn,
                    "shell", "param get const.product.devicetype"}, 6);
            if (StringUtils.isNotEmpty(out)) {
                type = out.trim().split("\\s+")[0];
            }
        } catch (Exception ignored) {
        }
        TYPE_CACHE.put(sn, type);
        return type;
    }

    /** 查询产品名。失败返回空串。 */
    /** 型号，如 PLU-AL10 */
    public static String queryDeviceModel(String sn) {
        return queryParam(sn, "const.product.model");
    }

    /** 品牌，如 HUAWEI */
    public static String queryDeviceBrand(String sn) {
        return queryParam(sn, "const.product.brand");
    }

    private static final java.util.Map<String, String> PARAM_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 通用：读取设备 param（带缓存、6 秒超时） */
    public static String queryParam(String sn, String key) {
        if (sn == null || sn.isEmpty()) return "";
        String ck = sn + "|" + key;
        if (PARAM_CACHE.containsKey(ck)) return PARAM_CACHE.get(ck);
        String val = "";
        try {
            ProcessExecutor ex = new ProcessExecutor();
            String out = ex.callProcess(new String[]{hdcBin(), "-t", sn,
                    "shell", "param get " + key}, 6);
            if (StringUtils.isNotEmpty(out)) val = out.trim().replace("\r", "");
        } catch (Exception ignored) {
        }
        PARAM_CACHE.put(ck, val);
        return val;
    }

    public static String queryDeviceName(String sn) {
        if (sn == null || sn.isEmpty()) return "";
        if (NAME_CACHE.containsKey(sn)) return NAME_CACHE.get(sn);
        String name = "";
        try {
            ProcessExecutor ex = new ProcessExecutor();
            String out = ex.callProcess(new String[]{hdcBin(), "-t", sn,
                    "shell", "param get const.product.name"}, 6);
            if (StringUtils.isNotEmpty(out)) {
                name = out.trim().replace("\r", "");
            }
        } catch (Exception ignored) {
        }
        NAME_CACHE.put(sn, name);
        return name;
    }


    /** 缓存：SN -> 是否具备 H.264 编码能力（设备需要有 libCPHMediaEngine.z.so） */
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> VIDEO_CAP_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 探测设备能否编码 H.264。
     * 依据：设备端 /system/lib64/libCPHMediaEngine.z.so 是否存在。
     * 缺这个库时视频流会"连上但一个字节都没有"，SDK 还会每 15 秒 kill 一次 uitest。
     */
    public static boolean canVideoStream(String sn) {
        if (sn == null || sn.isEmpty()) return false;
        Boolean cached = VIDEO_CAP_CACHE.get(sn);
        if (cached != null) return cached;
        boolean ok = false;
        try {
            ProcessExecutor ex = new ProcessExecutor();
            String out = ex.callProcess(new String[]{hdcBin(), "-t", sn,
                    "shell", "ls /system/lib64/libCPHMediaEngine.z.so"}, 6);
            ok = out != null && out.contains("libCPHMediaEngine");
        } catch (Exception ignored) {
        }
        VIDEO_CAP_CACHE.put(sn, ok);
        Log.info(TAG, "device " + sn + " canVideoStream=" + ok);
        return ok;
    }

}
