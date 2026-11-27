package com.example.mediahide.core;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import de.robv.android.xposed.XposedBridge;

/**
 * Cursor 过滤器：把「命中隐藏目录 <b>且</b> 属于隐藏类型」的行从原始 Cursor 中剔除。
 *
 * <h3>判定是「目录 AND 类型」，两个条件缺一不可</h3>
 * 需求是「指定目录里只隐藏视频，同目录的图片、音频保留可见」。
 * 所以一行被剔除必须同时满足：
 * <pre>
 *   PathMatcher.isHidden(_data)  ==  true
 *   && cfg.isTypeHidden(类型)     ==  true
 * </pre>
 * 类型判定优先级：{@code mime_type}（以 {@code video/} 开头）→
 * {@code media_type}（{@code MEDIA_TYPE_VIDEO == 3}）→ {@code _id} 反查补齐。
 * <b>类型判不出来（UNKNOWN）时一律保留</b>——宁可漏藏一个视频，
 * 也不能把同目录的图片误删，那会让用户以为照片丢了。
 *
 * <h3>为什么是「后置过滤」而不是「改 SQL」</h3>
 * 更优雅的做法是往 MediaProvider 拼好的 SQL 里追加
 * {@code AND NOT (_data LIKE '.../%' AND media_type = 3)}。
 * 但那要求侵入 {@code MediaProvider.computeWhere()} / {@code SQLiteQueryBuilder}
 * 的内部实现，AOSP 每个大版本都在重构这块，维护成本极高。
 * 后置过滤只依赖 {@code Cursor} 这个稳定公开接口，代价是多一次行遍历。
 *
 * <h3>四条必须守住的工程约束</h3>
 * <ol>
 *   <li><b>没有命中任何行时，必须原样返回原始 Cursor。</b>
 *       绝大多数 query 根本不涉及隐藏目录，无脑拷贝成 MatrixCursor 会白白丢掉
 *       类型信息、extras 和 SQLiteCursor 的窗口惰性加载能力，还平添 GC 压力。</li>
 *   <li><b>返回原始 Cursor 前必须把位置复位到 -1。</b>
 *       {@code ContentProvider} 的契约是「返回一个位于第一行之前的新 Cursor」，
 *       调用方（以及框架的 {@code CursorToRemoteCursor}）会从 -1 开始
 *       {@code moveToNext()}。我们遍历过一遍，不复位就会少一行甚至全空。</li>
 *   <li><b>拷贝成 MatrixCursor 后必须 close 掉原始 Cursor。</b>
 *       否则 SQLiteCursor 持有的 CursorWindow 和数据库引用会泄漏。
 *       框架只会 close 我们通过 {@code setResult} 交回去的那个对象。</li>
 *   <li><b>copyRow 必须用 {@code getType()} 分派列类型</b>，不能一律 getString——
 *       {@code _id} / {@code media_type} / {@code size} / {@code date_added} 全是整型列。</li>
 * </ol>
 *
 * <h3>反查只在「需要」时才做</h3>
 * 路径不在隐藏目录里的行，连类型都不用判，直接跳过。
 * 只有「路径命中隐藏目录但缺类型列」和「连路径都判不出来」这两种行才进反查队列。
 * 这样一次几千行的相册查询，通常只需要反查几十行。
 */
public final class CursorFilter {

    private CursorFilter() {}

    private static final String COL_DATA = "_data";
    private static final String COL_ID = "_id";
    private static final String COL_RELATIVE_PATH = "relative_path";
    private static final String COL_DISPLAY_NAME = "_display_name";
    private static final String COL_MIME_TYPE = "mime_type";
    private static final String COL_MEDIA_TYPE = "media_type";

    /** 单次 {@code _id IN (...)} 反查的最大条数，超过就分批。 */
    private static final int RESOLVE_BATCH = 400;

    /** verbose 日志里最多打印几行逐行判定、几条被隐藏路径，避免日志爆炸。 */
    private static final int MAX_LOG_ROWS = 8;
    private static final int MAX_LOG_PATHS = 5;

    /**
     * 媒体类型常量。数值定义在 {@link ConfigFile}（Xposed-free 的那一侧），
     * 这里只做别名，保证单一真相来源。
     *
     * <p>都是 {@code static final int} 编译期常量，引用处会被 javac 直接内联，
     * 不会在字节码里留下跨类引用。
     */
    public static final class MediaType {
        private MediaType() {}
        public static final int UNKNOWN = ConfigFile.MEDIA_TYPE_UNKNOWN;
        public static final int IMAGE = ConfigFile.MEDIA_TYPE_IMAGE;
        public static final int AUDIO = ConfigFile.MEDIA_TYPE_AUDIO;
        public static final int VIDEO = ConfigFile.MEDIA_TYPE_VIDEO;

        public static String name(int t) {
            switch (t) {
                case IMAGE: return "图片";
                case AUDIO: return "音频";
                case VIDEO: return "视频";
                default: return "未知";
            }
        }
    }

    /** 反查得到的一行信息：路径 + 类型。 */
    public static final class RowInfo {
        public final String data;
        public final int type;

        public RowInfo(String data, int type) {
            this.data = data;
            this.type = type;
        }
    }

    /**
     * 行信息反查回调。由 Hook 层用 MediaProvider 自己的 ContentResolver 实现，
     * 一次把 {@code _data} / {@code mime_type} / {@code media_type} 都查回来。
     *
     * <p>实现必须自行吞掉所有异常并返回空 Map —— 过滤器运行在 Binder 线程的
     * 热路径上，任何异常上抛都会变成调用方的媒体访问失败。
     */
    public interface RowResolver {
        /**
         * @param volumeName {@code MediaStore.getVolumeName(uri)} 的结果，如 {@code "external"}
         * @param ids        需要反查的 {@code _id} 集合
         * @return {@code _id -> RowInfo} 的映射；查不到或出错时返回空 Map（不要返回 null）
         */
        Map<Long, RowInfo> resolve(String volumeName, Collection<Long> ids);
    }

    /** 过滤结果。 */
    public static final class Outcome {
        /** 应当交回给框架的 Cursor（可能是原对象，也可能是新建的 MatrixCursor）。 */
        public final Cursor cursor;
        /** 原始行数。 */
        public final int total;
        /** 被剔除的行数。 */
        public final int removed;
        /** 诊断说明；null 表示一切正常。用于日志，不影响功能。 */
        public final String note;
        /** 逐环统计（仅 verboseLog 时非 null），供 Hook 侧打一行汇总。 */
        public final String stats;

        Outcome(Cursor cursor, int total, int removed, String note, String stats) {
            this.cursor = cursor;
            this.total = total;
            this.removed = removed;
            this.note = note;
            this.stats = stats;
        }
    }

    /**
     * 执行过滤。<b>调用方必须已经确认命中黑名单</b>——本类不做身份判定。
     *
     * @param original MediaProvider 原始返回的 Cursor，可能为 null
     * @param uri      本次 query 的 Uri，用于取 volume 名（反查时需要）
     * @param cfg      当前配置快照
     * @param resolver 行信息反查实现，可为 null（表示不做反查）
     */
    public static Outcome filter(Cursor original,
                                 Uri uri,
                                 ConfigFile.Snapshot cfg,
                                 RowResolver resolver) {

        if (original == null) {
            return new Outcome(null, 0, 0, null, null);
        }

        final int total;
        try {
            total = original.getCount();
        } catch (Throwable t) {
            return new Outcome(original, 0, 0, "getCount 失败: " + t, null);
        }
        if (total <= 0) {
            return new Outcome(original, 0, 0, null, null);
        }

        final String[] columns = original.getColumnNames();
        final int dataIdx = indexOf(columns, COL_DATA);
        final int relIdx = indexOf(columns, COL_RELATIVE_PATH);
        final int nameIdx = indexOf(columns, COL_DISPLAY_NAME);
        final int idIdx = indexOf(columns, COL_ID);
        final int mimeIdx = indexOf(columns, COL_MIME_TYPE);
        final int typeIdx = indexOf(columns, COL_MEDIA_TYPE);

        final boolean verbose = cfg.verboseLog;
        final boolean canResolve = resolver != null && cfg.resolveMissingData && idIdx >= 0;

        if (verbose) {
            XposedBridge.log("[MediaHide]   ├ 列: data=" + dataIdx + " relative_path=" + relIdx
                    + " _id=" + idIdx + " mime_type=" + mimeIdx + " media_type=" + typeIdx
                    + " | 总行数=" + total + " | 可反查=" + canResolve);
        }

        // -------- 情况 A：连一行媒体数据都不含的元数据 Cursor --------
        // 典型是 volume 列表、MediaScanner 版本。永远原样放行，
        // 即使开了 failClosed 也不能清空，否则会把 MediaProvider 自身功能搞坏。
        if (dataIdx < 0 && relIdx < 0 && idIdx < 0) {
            safeReset(original);
            return new Outcome(original, 0, 0, null, null);
        }

        // -------- 情况 B：是媒体行查询，但判不出路径且无法反查 --------
        if (dataIdx < 0 && relIdx < 0 && !canResolve) {
            return undecidable(original, cfg, "投影缺 _data/relative_path，且无法按 _id 反查");
        }

        // -------- 情况 C：逐行判定 --------
        final boolean[] hidden = new boolean[total];
        final List<Integer> pendingRows = new ArrayList<>();
        final List<Long> pendingIds = new ArrayList<>();
        int removed = 0;
        // 统计量，仅用于诊断
        int inScope = 0, nVideo = 0, nImage = 0, nAudio = 0, nUnknown = 0, loggedRows = 0;
        final List<String> sampleHidden = verbose ? new ArrayList<String>(MAX_LOG_PATHS) : null;

        try {
            original.moveToPosition(-1);
            while (original.moveToNext()) {
                final int row = original.getPosition();
                if (row < 0 || row >= total) continue;

                // --- 第 1 步：确定路径 ---
                String path = null;
                if (dataIdx >= 0) {
                    path = original.getString(dataIdx);
                }
                if ((path == null || path.isEmpty()) && relIdx >= 0) {
                    path = PathMatcher.fromRelative(
                            original.getString(relIdx),
                            nameIdx >= 0 ? original.getString(nameIdx) : null);
                }

                // --- 第 2 步：路径不在隐藏目录里 → 直接保留，连类型都不用判 ---
                if (path != null && !path.isEmpty()) {
                    if (!cfg.matcher.isHidden(path)) {
                        continue;
                    }
                    inScope++;

                    // --- 第 3 步：路径命中，判类型 ---
                    int type = readType(original, mimeIdx, typeIdx);
                    switch (type) {
                        case MediaType.VIDEO: nVideo++; break;
                        case MediaType.IMAGE: nImage++; break;
                        case MediaType.AUDIO: nAudio++; break;
                        default: nUnknown++; break;
                    }

                    if (type == MediaType.UNKNOWN && canResolve) {
                        // 类型判不出来，交给反查补齐（mime_type/media_type 一起查回来）
                        pendingRows.add(row);
                        pendingIds.add(original.getLong(idIdx));
                    } else if (cfg.isTypeHidden(type)) {
                        hidden[row] = true;
                        removed++;
                        if (sampleHidden != null && sampleHidden.size() < MAX_LOG_PATHS) {
                            sampleHidden.add(path + " [" + MediaType.name(type) + "]");
                        }
                    }

                    if (verbose && loggedRows < MAX_LOG_ROWS) {
                        loggedRows++;
                        XposedBridge.log("[MediaHide]   │ 行" + row + " 目录命中 path="
                                + PathMatcher.canonicalize(path)
                                + " 类型=" + MediaType.name(type)
                                + " → " + (hidden[row] ? "剔除" : "保留"));
                    }
                    continue;
                }

                // --- 路径都判不出来：只能靠 _id 反查 ---
                if (canResolve) {
                    pendingRows.add(row);
                    pendingIds.add(original.getLong(idIdx));
                }
            }
        } catch (Throwable t) {
            // 遍历本身出错（例如 Cursor 被并发关闭），复位后放行，不让宿主崩
            safeReset(original);
            return new Outcome(original, total, 0, "遍历异常，已放行: " + t, null);
        }

        // -------- 情况 D：批量反查 --------
        int resolvedCount = 0;
        if (!pendingIds.isEmpty()) {
            String volume = safeVolume(uri);
            if (verbose) {
                XposedBridge.log("[MediaHide]   ├ 需反查 " + pendingIds.size()
                        + " 行（volume=" + volume + "）");
            }
            for (int from = 0; from < pendingIds.size(); from += RESOLVE_BATCH) {
                int to = Math.min(from + RESOLVE_BATCH, pendingIds.size());
                List<Long> batch = pendingIds.subList(from, to);
                Map<Long, RowInfo> resolved;
                try {
                    resolved = resolver.resolve(volume, batch);
                } catch (Throwable t) {
                    XposedBridge.log("[MediaHide] _id 反查异常: " + t);
                    resolved = Collections.emptyMap();
                }
                if (resolved == null || resolved.isEmpty()) continue;
                resolvedCount += resolved.size();

                for (int i = from; i < to; i++) {
                    RowInfo info = resolved.get(batch.get(i - from));
                    if (info == null) continue;
                    int row = pendingRows.get(i);
                    boolean pathHit = cfg.matcher.isHidden(info.data);
                    boolean typeHit = cfg.isTypeHidden(info.type);
                    if (verbose && loggedRows < MAX_LOG_ROWS) {
                        loggedRows++;
                        XposedBridge.log("[MediaHide]   │ 行" + row + " 反查 path="
                                + PathMatcher.canonicalize(info.data)
                                + " 类型=" + MediaType.name(info.type)
                                + " 目录命中=" + pathHit + " 类型命中=" + typeHit);
                    }
                    if (pathHit && typeHit && !hidden[row]) {
                        hidden[row] = true;
                        removed++;
                        if (sampleHidden != null && sampleHidden.size() < MAX_LOG_PATHS) {
                            sampleHidden.add(info.data + " [" + MediaType.name(info.type) + " via _id]");
                        }
                    }
                }
            }
            if (verbose) {
                XposedBridge.log("[MediaHide]   ├ 反查返回 " + resolvedCount + "/" + pendingIds.size() + " 行");
            }
        }

        String stats = verbose
                ? ("总行=" + total + " 目录命中=" + inScope
                   + " 视频=" + nVideo + " 图片=" + nImage + " 音频=" + nAudio + " 未知=" + nUnknown
                   + " 反查=" + pendingIds.size() + "(返回" + resolvedCount + ")"
                   + " 剔除=" + removed)
                : null;

        // -------- 情况 E：一行都没剔除 → 原样返回，零拷贝 --------
        if (removed == 0) {
            safeReset(original);
            return new Outcome(original, total, 0, null, stats);
        }

        // -------- 情况 F：构建过滤后的 MatrixCursor --------
        MatrixCursor mc = new MatrixCursor(columns, total - removed);
        try {
            original.moveToPosition(-1);
            while (original.moveToNext()) {
                int row = original.getPosition();
                if (row < 0 || row >= total || hidden[row]) continue;
                mc.addRow(copyRow(original, columns.length));
            }
        } catch (Throwable t) {
            // 拷贝中途失败：关掉半成品，把原始 Cursor 复位后放行，
            // 不能返回一个残缺的 Cursor 让调用方读到错乱的数据。
            XposedBridge.log("[MediaHide] MatrixCursor 构建失败，回退为放行: " + t);
            safeClose(mc);
            safeReset(original);
            return new Outcome(original, total, 0, "拷贝失败已放行: " + t, stats);
        } finally {
            safeReset(original);
        }

        // extras 必须在 close 原始 Cursor 之前拷
        copyExtras(original, mc);
        // 原始 Cursor 已经没用了，必须关掉，否则泄漏 CursorWindow / DB 引用
        safeClose(original);

        if (verbose && sampleHidden != null && !sampleHidden.isEmpty()) {
            XposedBridge.log("[MediaHide]   └ 剔除样例: " + sampleHidden);
        }

        return new Outcome(mc, total, removed, null, stats);
    }

    // =========================================================================
    // 类型判定
    // =========================================================================

    /**
     * 从当前行读媒体类型：{@code mime_type} 优先，{@code media_type} 兜底。
     *
     * <p>为什么 mime_type 优先：它是扫描时从文件内容/扩展名推断出来的原始值，
     * 而 {@code media_type} 是 MediaProvider 由 mime_type 派生出来的分类，
     * 某些 ROM 上会出现 media_type 为 0（NONE）但 mime_type 正常的情况。
     */
    private static int readType(Cursor c, int mimeIdx, int typeIdx) {
        if (mimeIdx >= 0) {
            int t = typeFromMime(c.getString(mimeIdx));
            if (t != MediaType.UNKNOWN) return t;
        }
        if (typeIdx >= 0) {
            try {
                int mt = c.getInt(typeIdx);
                if (mt == MediaType.IMAGE || mt == MediaType.AUDIO || mt == MediaType.VIDEO) {
                    return mt;
                }
            } catch (Throwable ignored) {
                // media_type 不是整型列（极罕见），当作判不出来
            }
        }
        return MediaType.UNKNOWN;
    }

    /** {@code video/xxx → VIDEO}，{@code image/xxx → IMAGE}，{@code audio/xxx → AUDIO}。 */
    public static int typeFromMime(String mime) {
        if (mime == null) return MediaType.UNKNOWN;
        String m = mime.trim().toLowerCase(Locale.ROOT);
        if (m.startsWith("video/")) return MediaType.VIDEO;
        if (m.startsWith("image/")) return MediaType.IMAGE;
        if (m.startsWith("audio/")) return MediaType.AUDIO;
        return MediaType.UNKNOWN;
    }

    // =========================================================================
    // 内部工具
    // =========================================================================

    /**
     * 无法判定路径时的兜底策略。
     *
     * <p>fail-open（默认）：原样放行。模块出问题时不应该把用户相册搞空——
     * 空 Cursor 会让相册 App 认为设备上没有照片，用户体感是数据丢失。<br>
     * fail-closed：返回空 Cursor，隐私优先，由配置项 {@code failClosed} 打开。
     *
     * <p>注意黑名单语义下，能走到这里的<b>只有已命中黑名单的调用方</b>，
     * 其他 App 根本不会进入过滤器。
     */
    private static Outcome undecidable(Cursor original, ConfigFile.Snapshot cfg, String why) {
        if (cfg.failClosed) {
            MatrixCursor empty = new MatrixCursor(original.getColumnNames(), 0);
            safeClose(original);
            return new Outcome(empty, 0, 0, "无法判定(" + why + ")，failClosed 已清空", null);
        }
        safeReset(original);
        return new Outcome(original, 0, 0, "无法判定(" + why + ")，已放行", null);
    }

    /**
     * 按列类型把当前行拷成 Object[]。
     * 必须用 {@link Cursor#getType(int)} 分派，不能一律 getString——
     * 那会把 INTEGER 列变成 String，导致调用方 {@code getLong()} 拿到的东西不对。
     */
    private static Object[] copyRow(Cursor c, int columnCount) {
        Object[] row = new Object[columnCount];
        for (int i = 0; i < columnCount; i++) {
            switch (c.getType(i)) {
                case Cursor.FIELD_TYPE_NULL:
                    row[i] = null;
                    break;
                case Cursor.FIELD_TYPE_INTEGER:
                    row[i] = c.getLong(i);
                    break;
                case Cursor.FIELD_TYPE_FLOAT:
                    row[i] = c.getDouble(i);
                    break;
                case Cursor.FIELD_TYPE_BLOB:
                    row[i] = c.getBlob(i);
                    break;
                case Cursor.FIELD_TYPE_STRING:
                default:
                    row[i] = c.getString(i);
                    break;
            }
        }
        return row;
    }

    private static int indexOf(String[] columns, String name) {
        if (columns == null) return -1;
        for (int i = 0; i < columns.length; i++) {
            if (name.equalsIgnoreCase(columns[i])) return i;
        }
        return -1;
    }

    private static String safeVolume(Uri uri) {
        try {
            String v = android.provider.MediaStore.getVolumeName(uri);
            return v == null ? "external" : v;
        } catch (Throwable t) {
            return "external";
        }
    }

    private static void safeReset(Cursor c) {
        try {
            c.moveToPosition(-1);
        } catch (Throwable ignored) {
        }
    }

    private static void safeClose(Cursor c) {
        try {
            c.close();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 把原始 Cursor 的 extras 复制到 MatrixCursor。
     *
     * <p>{@code AbstractCursor.setExtras(Bundle)} 在 AOSP 里是 {@code @hide} 方法，
     * 公开 SDK 编译不到，只能反射。LSPosed 在被 Hook 的进程里已放开 hidden API 限制，
     * 因此反射可以成功。失败也无所谓——extras 只影响附加统计信息，不影响数据行。
     */
    private static void copyExtras(Cursor from, MatrixCursor to) {
        try {
            Bundle extras = from.getExtras();
            if (extras == null || extras.isEmpty()) return;
            Method m = android.database.AbstractCursor.class
                    .getDeclaredMethod("setExtras", Bundle.class);
            m.setAccessible(true);
            m.invoke(to, extras);
        } catch (Throwable ignored) {
        }
    }
}
