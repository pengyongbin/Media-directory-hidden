package com.example.mediahide.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 路径匹配器：判断一个媒体文件的绝对路径是否落在「需要隐藏」的目录下。
 *
 * <p>为什么不能直接用 {@code String.startsWith} 就完事：
 *
 * <ol>
 *   <li><b>同一个目录有多种等价写法。</b>Android 上主存储的挂载点在不同版本、
 *       不同调用方看来可能是 {@code /sdcard}、{@code /storage/self/primary}、
 *       {@code /storage/emulated/0}、{@code /mnt/user/0/emulated/0}、
 *       {@code /mnt/runtime/write/emulated/0}……
 *       MediaProvider 返回的 {@code _data} 通常是 {@code /storage/emulated/0/...}，
 *       但用户在配置里很可能写 {@code /sdcard/SecretFolder}。
 *       不归一化就会漏判，等于没隐藏。</li>
 *   <li><b>底层文件系统大小写不敏感。</b>共享存储是 vfat/FUSE，
 *       {@code SecretFolder} 和 {@code secretfolder} 指向同一个目录。
 *       因此默认按不区分大小写比较。</li>
 *   <li><b>必须是「目录级」前缀匹配。</b>隐藏 {@code /a/b} 不能连带隐藏 {@code /a/bc}，
 *       所以比较时要在隐藏目录后面补一个 {@code '/'} 再判断前缀。</li>
 * </ol>
 */
public final class PathMatcher {

    /** 归一化 + （可选）转小写之后的隐藏目录，不带结尾斜杠。 */
    private final List<String> hiddenDirs;

    /** 原始配置值，仅用于日志展示，方便用户对照自己填了什么。 */
    private final List<String> hiddenDirsRaw;

    private final boolean caseInsensitive;

    public PathMatcher(List<String> hiddenPaths, boolean caseInsensitive) {
        this.caseInsensitive = caseInsensitive;
        List<String> normalized = new ArrayList<>(hiddenPaths == null ? 0 : hiddenPaths.size());
        List<String> raw = new ArrayList<>(normalized.size());

        if (hiddenPaths != null) {
            for (String p : hiddenPaths) {
                if (p == null) continue;
                String trimmed = p.trim();
                if (trimmed.isEmpty()) continue;

                String canonical = canonicalize(trimmed);
                // 去掉结尾斜杠，统一成 "/storage/emulated/0/SecretFolder" 形态
                while (canonical.length() > 1 && canonical.endsWith("/")) {
                    canonical = canonical.substring(0, canonical.length() - 1);
                }
                // 拒绝根目录这类无意义（且极度危险）的配置
                if (canonical.isEmpty() || canonical.equals("/")) continue;

                String key = caseInsensitive ? canonical.toLowerCase(Locale.ROOT) : canonical;
                if (!normalized.contains(key)) {
                    normalized.add(key);
                    raw.add(trimmed);
                }
            }
        }

        this.hiddenDirs = Collections.unmodifiableList(normalized);
        this.hiddenDirsRaw = Collections.unmodifiableList(raw);
    }

    /** 没有任何隐藏目录时，Hook 侧应当直接短路返回，不做任何 Cursor 遍历。 */
    public boolean isEmpty() {
        return hiddenDirs.isEmpty();
    }

    public List<String> getRawPaths() {
        return hiddenDirsRaw;
    }

    /**
     * 判断给定的绝对路径是否需要隐藏。
     *
     * @param path 媒体文件的绝对路径，通常是 {@code _data} 列的值；可为 null
     * @return true 表示该行数据应当从 Cursor 中剔除
     */
    public boolean isHidden(String path) {
        if (path == null || hiddenDirs.isEmpty()) return false;
        String p = canonicalize(path);
        if (p.isEmpty()) return false;
        if (caseInsensitive) p = p.toLowerCase(Locale.ROOT);

        for (String dir : hiddenDirs) {
            // 精确等于目录本身，或者是目录下的子文件/子目录
            if (p.equals(dir) || p.startsWith(dir + "/")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 由 {@code relative_path} + {@code _display_name} 拼出一个绝对路径。
     *
     * <p>Android 10 引入分区存储后，{@code MediaStore.MediaColumns.RELATIVE_PATH}
     * 形如 {@code "Pictures/Screenshots/"}（相对主存储根，且总是以 '/' 结尾）。
     * 当调用方的投影里没有 {@code _data} 但有 {@code relative_path} 时，
     * 用这个方法可以还原出等价路径来做匹配，省掉一次 {@code _id} 反查。
     *
     * @param relativePath {@code relative_path} 列的值，可为 null
     * @param displayName  {@code _display_name} 列的值，可为 null
     * @return 归一化后的绝对路径；无法还原时返回 null
     */
    public static String fromRelative(String relativePath, String displayName) {
        if (relativePath == null) return null;
        String rel = relativePath.trim();
        if (rel.isEmpty()) return null;
        if (rel.charAt(0) != '/') rel = "/" + rel;
        if (!rel.endsWith("/")) rel = rel + "/";
        String name = (displayName == null) ? "" : displayName.trim();
        return canonicalize("/storage/emulated/0" + rel + name);
    }

    // =========================================================================
    // 路径归一化
    // =========================================================================

    /** 各种指向主存储的等价前缀，统一替换成 /storage/emulated/<userId>。 */
    private static final String PRIMARY = "/storage/emulated/0";

    /**
     * 把任意写法的共享存储路径统一成 {@code /storage/emulated/<userId>/...} 形态，
     * 同时合并重复斜杠、去掉 {@code .} 与 {@code ..} 段。
     *
     * <p>注意这里做的是<b>字符串级</b>的规范化，不调用 {@code File.getCanonicalPath()}：
     * 在 MediaProvider 进程里对每一行数据都做真实文件系统解析会引入大量 syscall，
     * 而且 {@code ..} 穿越在 MediaStore 的 {@code _data} 里本来就不该出现。
     */
    public static String canonicalize(String path) {
        if (path == null) return "";
        String p = path.trim();
        if (p.isEmpty()) return "";

        // --- 1. 处理已知的等价挂载点前缀 ---
        // /mnt/user/<id>/emulated/<id>/... 与 /mnt/runtime/{default,read,write}/emulated/<id>/...
        // 都是同一个底层目录的不同视图。
        if (p.startsWith("/mnt/user/")) {
            int second = p.indexOf('/', "/mnt/user/".length());
            if (second > 0) {
                String userId = p.substring("/mnt/user/".length(), second);
                String rest = p.substring(second);
                if (rest.startsWith("/emulated/")) {
                    int third = rest.indexOf('/', "/emulated/".length());
                    rest = (third > 0) ? rest.substring(third) : "";
                } else if (rest.startsWith("/primary")) {
                    rest = rest.substring("/primary".length());
                    userId = "0";
                }
                p = "/storage/emulated/" + userId + rest;
            }
        } else if (p.startsWith("/mnt/runtime/")) {
            // /mnt/runtime/<mode>/emulated/<id>/...
            int second = p.indexOf('/', "/mnt/runtime/".length());
            if (second > 0) {
                String rest = p.substring(second);
                if (rest.startsWith("/emulated/")) {
                    int third = rest.indexOf('/', "/emulated/".length());
                    if (third > 0) {
                        String userId = rest.substring("/emulated/".length(), third);
                        p = "/storage/emulated/" + userId + rest.substring(third);
                    }
                }
            }
        } else if (p.equals("/sdcard") || p.startsWith("/sdcard/")) {
            p = PRIMARY + p.substring("/sdcard".length());
        } else if (p.equals("/storage/self/primary") || p.startsWith("/storage/self/primary/")) {
            p = PRIMARY + p.substring("/storage/self/primary".length());
        } else if (p.equals("/storage/emulated/legacy") || p.startsWith("/storage/emulated/legacy/")) {
            p = PRIMARY + p.substring("/storage/emulated/legacy".length());
        } else if (p.startsWith("/data/media/")) {
            // /data/media/<userId>/... 是共享存储的「下层真实路径」，
            // MediaProvider 自己（拥有 media_rw gid）扫描时就用这个路径。
            int second = p.indexOf('/', "/data/media/".length());
            if (second > 0) {
                String userId = p.substring("/data/media/".length(), second);
                p = "/storage/emulated/" + userId + p.substring(second);
            }
        }

        // --- 2. 合并重复斜杠、消解 "." 和 ".." ---
        String[] segments = p.split("/");
        StringBuilder sb = new StringBuilder(p.length());
        for (String seg : segments) {
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) {
                int slash = sb.lastIndexOf("/");
                if (slash > 0) {
                    sb.setLength(slash);
                } else {
                    sb.setLength(0);
                }
                continue;
            }
            sb.append('/').append(seg);
        }
        return sb.length() == 0 ? "/" : sb.toString();
    }

    @Override
    public String toString() {
        return "PathMatcher" + hiddenDirsRaw;
    }
}
