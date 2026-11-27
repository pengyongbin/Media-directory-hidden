package com.example.mediahide.core;

import android.os.SystemClock;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XposedBridge;

/**
 * 配置加载器（Hook 侧唯一入口）。
 *
 * <h3>为什么必须有缓存</h3>
 * {@code MediaProvider.query()} 是 Android 上最热的 Binder 接口之一：
 * 相册首屏、后台媒体扫描、每个 App 的 {@code ContentObserver} 回调都会打进来，
 * 峰值可达每秒几百次。如果每次都去读文件、解析 JSON，
 * 会明显拖慢整机媒体访问，甚至触发 ANR。
 *
 * <p>所以这里用「<b>TTL 缓存 + 文件指纹</b>」两级判断：
 * <ul>
 *   <li>{@link #TTL_MS} 之内直接返回上一次的 volatile 快照，<b>零 IO</b>；</li>
 *   <li>超过 TTL 后先对所有候选文件做一次 {@code stat}（很便宜），
 *       算出一个 {@code size ^ mtime} 的指纹；指纹没变就复用已解析的快照，
 *       避免重复解析 JSON；</li>
 *   <li>指纹变了（用户在 App 里点了保存，或者 root 手动改了文件）才真正重新加载。</li>
 * </ul>
 *
 * <p>效果：改完配置最多 3 秒生效，<b>不需要重启 MediaProvider，也不需要重启手机</b>。
 * 这一点很重要——MediaProvider 是开机关键进程，杀它重启会连带影响存储挂载。
 *
 * <h3>线程安全</h3>
 * 读路径完全无锁（只有一个 volatile 读 + 一次时间比较）。
 * 重新加载用一把锁串行化，MediaProvider 的多个 Binder 线程同时过期时
 * 只会有一个线程真正去读文件，其余线程拿到旧快照立即返回
 * （{@code double-check} 之后直接复用，不阻塞）。
 */
public final class HideConfig {

    private HideConfig() {}

    /** 缓存有效期。3 秒在「配置实时性」和「IO 开销」之间是个合适的折中。 */
    private static final long TTL_MS = 3_000L;

    private static final Object sLock = new Object();

    /** 候选文件列表只在第一次加载时枚举，之后复用（挂载点不会变）。 */
    private static volatile List<File> sCandidates;

    private static volatile CacheEntry sEntry =
            new CacheEntry(ConfigFile.defaults("builtin-default"), 0L, -1L, null);

    /** 上一次打印过的来源，用于「来源变化时才打日志」，避免刷屏。 */
    private static volatile String sLoggedSource = null;

    /** 「没找到配置文件」这条提示只打一次。 */
    private static volatile boolean sLoggedMissing = false;

    /**
     * 候选路径可读性全表只在首次加载时打一次。
     *
     * <p>这是定位「配置读不到」的第一手证据：{@code exists=true canRead=false}
     * 说明 MediaProvider 进程没权限读那个文件（属主/属组或 SELinux），
     * {@code exists=false} 说明模块 App 没写进来或者 userId 不是 0。
     * 放在首次加载而不是 verboseLog 里，是因为「配置读不到」时
     * verboseLog 本身也读不到——鸡生蛋问题，必须无条件打。
     */
    private static volatile boolean sLoggedCandidates = false;

    private static final class CacheEntry {
        final ConfigFile.Snapshot snapshot;
        final long loadedAt;      // SystemClock.elapsedRealtime()
        final long fingerprint;   // 候选文件集合的指纹
        final File sourceFile;    // 命中的文件（XSP / 内置默认时为 null）

        CacheEntry(ConfigFile.Snapshot snapshot, long loadedAt, long fingerprint, File sourceFile) {
            this.snapshot = snapshot;
            this.loadedAt = loadedAt;
            this.fingerprint = fingerprint;
            this.sourceFile = sourceFile;
        }
    }

    /**
     * 取当前生效的配置快照。<b>永远不返回 null，也永远不抛异常</b>——
     * 调用方在 Binder 线程的热路径上，任何异常都会变成用户可感知的媒体访问失败。
     */
    public static ConfigFile.Snapshot get() {
        CacheEntry e = sEntry;
        long now = SystemClock.elapsedRealtime();
        if (now - e.loadedAt < TTL_MS) {
            return e.snapshot;
        }

        // 过期了，先做一次便宜的 stat 指纹检查
        long fp = fingerprintOf(candidates());
        if (fp == e.fingerprint && e.sourceFile != null && e.sourceFile.isFile()) {
            // 文件没变，只刷新时间戳，不重新解析
            sEntry = new CacheEntry(e.snapshot, now, fp, e.sourceFile);
            return e.snapshot;
        }

        synchronized (sLock) {
            // double-check：可能已经有别的线程加载完了
            CacheEntry cur = sEntry;
            if (now - cur.loadedAt < TTL_MS) {
                return cur.snapshot;
            }
            CacheEntry loaded = loadNow();
            sEntry = loaded;
            logIfSourceChanged(loaded);
            return loaded.snapshot;
        }
    }

    /** 主动失效，下一次 {@link #get()} 一定重新加载。调试或者收到配置变更广播时用。 */
    public static void invalidate() {
        synchronized (sLock) {
            sLoggedMissing = false;
            sLoggedCandidates = false;
            sEntry = new CacheEntry(sEntry.snapshot, 0L, -1L, null);
        }
    }

    // =========================================================================
    // 加载链
    // =========================================================================

    private static CacheEntry loadNow() {
        long now = SystemClock.elapsedRealtime();
        List<File> files = candidates();
        long fp = fingerprintOf(files);

        if (!sLoggedCandidates) {
            sLoggedCandidates = true;
            XposedBridge.log("[MediaHide] 配置文件候选路径可读性自检:"
                    + ConfigFile.describeCandidates());
        }

        // ---- 来源 1/2：共享存储里的 JSON 文件（首选，见 ConfigFile 类注释）----
        for (File f : files) {
            String text = ConfigFile.readFile(f);
            if (text == null || text.trim().isEmpty()) continue;
            try {
                ConfigFile.Snapshot snap = ConfigFile.parse(text, "file:" + f.getAbsolutePath());
                return new CacheEntry(snap, now, fp, f);
            } catch (Throwable t) {
                XposedBridge.log("[MediaHide] 配置文件解析失败 " + f.getAbsolutePath() + ": " + t);
                // 解析失败不直接放弃，继续尝试下一个来源
            }
        }

        // ---- 来源 3：XSharedPreferences ----
        try {
            ConfigFile.Snapshot snap = XspSource.load();
            if (snap != null) {
                // sourceFile 传 null，这样指纹变化时不会被误判为「文件还有效」
                return new CacheEntry(snap, now, fp, null);
            }
        } catch (Throwable t) {
            XposedBridge.log("[MediaHide] XSharedPreferences 通道异常: " + t);
        }

        // ---- 来源 4：内置默认（不隐藏任何东西）----
        // 这是「安全默认值」：找不到配置时宁可什么都不隐藏，
        // 也绝不能因为一份坏配置把用户整个相册清空。
        if (!sLoggedMissing) {
            sLoggedMissing = true;
            XposedBridge.log("[MediaHide] 未找到任何配置文件，使用内置默认（不隐藏）。候选路径:"
                    + ConfigFile.describeCandidates());
        }
        return new CacheEntry(ConfigFile.defaults("builtin-default"), now, fp, null);
    }

    private static List<File> candidates() {
        List<File> c = sCandidates;
        if (c == null) {
            synchronized (sLock) {
                c = sCandidates;
                if (c == null) {
                    c = new ArrayList<>(ConfigFile.candidateFiles());
                    sCandidates = c;
                }
            }
        }
        return c;
    }

    /**
     * 候选文件集合的指纹。
     *
     * <p>把每个文件的 {@code length} 和 {@code lastModified} 混进一个 long。
     * 不存在的文件贡献 0。这样任何一次「新建 / 覆盖 / 追加」都会让指纹变化。
     * 注意 {@code lastModified} 的粒度在部分文件系统上是秒级，
     * 所以配合 {@code length} 一起用，减少「同一秒内改回同样长度」的漏判。
     */
    private static long fingerprintOf(List<File> files) {
        long h = 1125899906842597L; // 一个质数种子
        for (File f : files) {
            try {
                if (f.isFile()) {
                    h = h * 31 + f.length();
                    h = h * 31 + f.lastModified();
                } else {
                    h = h * 31 + 1;
                }
            } catch (Throwable ignored) {
                h = h * 31 + 2;
            }
        }
        return h;
    }

    private static void logIfSourceChanged(CacheEntry entry) {
        String src = entry.snapshot.source;
        if (!src.equals(sLoggedSource)) {
            sLoggedSource = src;
            ConfigFile.Snapshot s = entry.snapshot;
            XposedBridge.log("[MediaHide] 配置已加载 ← " + src
                    + " | enabled=" + s.enabled
                    + " | hiddenPaths=" + s.hiddenPaths
                    + " | hiddenTypes=" + s.hiddenTypes
                    + " | hideApps=" + s.hideApps
                    + " | allowSystemUid=" + s.allowSystemUid
                    + " | resolveMissingData=" + s.resolveMissingData
                    + " | failClosed=" + s.failClosed
                    + " | verboseLog=" + s.verboseLog
                    + " | isNoop=" + s.isNoop());
        }
    }
}
