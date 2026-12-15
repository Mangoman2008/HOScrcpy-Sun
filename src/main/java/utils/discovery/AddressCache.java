package utils.discovery;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * 「连接成功过的地址」持久化缓存（java.util.Properties，纯 JDK）。
 *
 * <p>每条记录：地址、上次成功时间戳、连续失败次数、备注(设备名)。
 * 全部方法线程安全；{@link #save()} 原子写（先写同目录临时文件再 move 覆盖）。
 * 配置目录由构造传入（测试传临时目录）。
 */
public class AddressCache {

    public static final String FILE_NAME = "address-cache.properties";
    /** 连续失败达到该次数的端点在 ranked() 里沉底（排最后） */
    public static final int DEMOTE_AFTER_FAILURES = 3;

    private static final class Entry {
        final String addr;
        long lastSuccessTs;
        int consecutiveFailures;
        String note = "";

        Entry(String addr) {
            this.addr = addr;
        }
    }

    private final Path file;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Object lock = new Object();

    /** 配置目录由构造传入（测试用临时目录）；目录不存在则创建 */
    public AddressCache(String configDir) {
        this(Paths.get(configDir));
    }

    public AddressCache(Path configDir) {
        if (configDir == null) {
            throw new IllegalArgumentException("configDir == null");
        }
        try {
            Files.createDirectories(configDir);
        } catch (IOException e) {
            throw new IllegalStateException("cannot create cache dir: " + configDir, e);
        }
        this.file = configDir.resolve(FILE_NAME);
    }

    /** 缓存文件的绝对路径 */
    public Path file() {
        return file;
    }

    /** 记录一次成功：刷新时间戳、清零连续失败，可选写备注(设备名) */
    public void markSuccess(String addr) {
        markSuccess(addr, null);
    }

    public void markSuccess(String addr, String note) {
        checkAddr(addr);
        synchronized (lock) {
            Entry e = entries.computeIfAbsent(addr, Entry::new);
            e.lastSuccessTs = System.currentTimeMillis();
            e.consecutiveFailures = 0;
            if (note != null && !note.isEmpty()) {
                e.note = note;
            }
        }
    }

    /** 记录一次失败：连续失败次数 +1（从未成功过的地址也会建档） */
    public void markFailure(String addr) {
        checkAddr(addr);
        synchronized (lock) {
            Entry e = entries.computeIfAbsent(addr, Entry::new);
            e.consecutiveFailures++;
        }
    }

    /** 设置备注(设备名) */
    public void setNote(String addr, String note) {
        checkAddr(addr);
        synchronized (lock) {
            Entry e = entries.computeIfAbsent(addr, Entry::new);
            e.note = note == null ? "" : note;
        }
    }

    public long lastSuccessTs(String addr) {
        synchronized (lock) {
            Entry e = entries.get(addr);
            return e == null ? 0L : e.lastSuccessTs;
        }
    }

    public int consecutiveFailures(String addr) {
        synchronized (lock) {
            Entry e = entries.get(addr);
            return e == null ? 0 : e.consecutiveFailures;
        }
    }

    /** 备注(设备名)；无记录返回 null */
    public String note(String addr) {
        synchronized (lock) {
            Entry e = entries.get(addr);
            return e == null ? null : e.note;
        }
    }

    public boolean contains(String addr) {
        synchronized (lock) {
            return entries.containsKey(addr);
        }
    }

    public int size() {
        synchronized (lock) {
            return entries.size();
        }
    }

    /**
     * 排序后的地址列表，用于「历史地址优先探测」：
     * <ol>
     *   <li>连续失败 &gt;= {@link #DEMOTE_AFTER_FAILURES} 的沉底；</li>
     *   <li>成功过的排前，按上次成功时间倒序；</li>
     *   <li>从未成功的按失败少的在前（失败多的沉底）；</li>
     *   <li>同分按地址字典序，保证顺序稳定。</li>
     * </ol>
     */
    public List<String> ranked() {
        synchronized (lock) {
            List<Entry> list = new ArrayList<>(entries.values());
            list.sort(AddressCache::compareEntries);
            List<String> out = new ArrayList<>(list.size());
            for (Entry e : list) {
                out.add(e.addr);
            }
            return out;
        }
    }

    private static int compareEntries(Entry a, Entry b) {
        boolean da = a.consecutiveFailures >= DEMOTE_AFTER_FAILURES;
        boolean db = b.consecutiveFailures >= DEMOTE_AFTER_FAILURES;
        if (da != db) {
            return da ? 1 : -1;              // 沉底
        }
        boolean sa = a.lastSuccessTs > 0;
        boolean sb = b.lastSuccessTs > 0;
        if (sa != sb) {
            return sa ? -1 : 1;              // 成功过的排前
        }
        if (sa) {
            if (a.lastSuccessTs != b.lastSuccessTs) {
                return Long.compare(b.lastSuccessTs, a.lastSuccessTs); // 时间倒序
            }
        } else {
            if (a.consecutiveFailures != b.consecutiveFailures) {
                return Integer.compare(a.consecutiveFailures, b.consecutiveFailures); // 失败多的沉底
            }
        }
        return a.addr.compareTo(b.addr);
    }

    /** 从配置文件读入；文件不存在视为空缓存，不报错 */
    public void load() {
        synchronized (lock) {
            entries.clear();
            if (!Files.exists(file)) {
                return;
            }
            Properties p = new Properties();
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                p.load(r);
            } catch (IOException e) {
                throw new IllegalStateException("load failed: " + file, e);
            }
            for (String addr : p.stringPropertyNames()) {
                String raw = p.getProperty(addr, "");
                String[] parts = raw.split("\\|", 3);
                Entry e = new Entry(addr);
                try {
                    e.lastSuccessTs = Long.parseLong(parts[0].trim());
                } catch (Exception ignore) {
                    e.lastSuccessTs = 0L;
                }
                if (parts.length >= 2) {
                    try {
                        e.consecutiveFailures = Integer.parseInt(parts[1].trim());
                    } catch (Exception ignore) {
                        e.consecutiveFailures = 0;
                    }
                }
                if (parts.length >= 3 && parts[2] != null) {
                    e.note = parts[2];
                }
                entries.put(addr, e);
            }
        }
    }

    /** 原子写：先写同目录临时文件，再 move 覆盖目标文件（失败清理临时文件） */
    public void save() {
        synchronized (lock) {
            Properties p = new Properties();
            for (Entry e : entries.values()) {
                p.setProperty(e.addr,
                        e.lastSuccessTs + "|" + e.consecutiveFailures + "|"
                                + (e.note == null ? "" : e.note));
            }
            Path dir = file.getParent();
            Path tmp = null;
            try {
                if (dir != null) {
                    Files.createDirectories(dir);
                }
                tmp = Files.createTempFile(dir != null ? dir : Paths.get("."), "address-cache", ".tmp");
                try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                    p.store(w, "HOScrcpy LAN discovery endpoint cache");
                }
                try {
                    Files.move(tmp, file,
                            StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
                tmp = null;
            } catch (IOException e) {
                throw new IllegalStateException("save failed: " + file, e);
            } finally {
                if (tmp != null) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException ignore) {
                        // 尽力清理
                    }
                }
            }
        }
    }

    private static void checkAddr(String addr) {
        if (addr == null || addr.trim().isEmpty()) {
            throw new IllegalArgumentException("addr is empty");
        }
    }
}
