package com.example.mediahide.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 配置的<b>数据结构与序列化</b>。
 *
 * <p>这个类刻意<b>不引用任何 Xposed API</b>，因为它要同时被两侧使用：
 * <ul>
 *   <li>模块自己的 App 进程（{@code ConfigActivity}）——这里没有 Xposed 类，
 *       一旦引用就会在类校验阶段抛 {@code NoClassDefFoundError}；</li>
 *   <li>MediaProvider 进程里的 Hook 代码——这里有 Xposed 类。</li>
 * </ul>
 * XSharedPreferences 相关的逻辑单独放在 {@link XspSource} 里做隔离。
 *
 * <h3>配置文件放在哪？为什么？</h3>
 * 这是整个模块最关键的一个工程决策。Hook 代码运行在
 * {@code com.android.providers.media.module} 进程里，它读不到本模块 App 的
 * {@code /data/data/...}（SELinux 的 {@code app_data_file} 跨应用隔离），
 * 所以「模块私有目录下的配置文件」这个说法在现代 Android 上需要变通。
 *
 * <p>本模块采用<b>分层回退</b>，按可靠性从高到低依次尝试：
 * <ol>
 *   <li><b>{@code /data/media/<userId>/Android/media/<模块包名>/config.json}</b>（首选）<br>
 *       这是共享存储的「下层真实路径」，也就是
 *       {@code Context.getExternalMediaDirs()} 对应的物理位置。
 *       MediaProvider 通过 {@code WRITE_MEDIA_STORAGE} 权限拿到了
 *       {@code media_rw} 这个 supplementary GID（见 AOSP
 *       {@code frameworks/base/data/etc/platform.xml} 的权限-GID 映射），
 *       因此它可以绕过 FUSE 直接读写 {@code /data/media}。
 *       而普通第三方应用（SELinux 域 {@code untrusted_app}）对
 *       {@code media_rw_data_file} 没有任何访问权，
 *       所以<b>别的 App 既看不到也改不了这份黑名单</b>——这点很重要，
 *       否则任意 App 都能把自己从黑名单里摘出去，隐藏功能形同虚设。<br>
 *       另外它是本 App 的专属外部媒体目录，<b>写入不需要任何存储权限</b>，
 *       且不依赖 FUSE 是否已就绪，开机早期也能读。</li>
 *   <li><b>{@code /storage/emulated/<userId>/Android/media/<模块包名>/config.json}</b><br>
 *       同一个文件的 FUSE 视图，作为上一层失败时的兜底。</li>
 *   <li><b>XSharedPreferences</b><br>
 *       经典 Xposed 方案。在 LSPosed 上需要模块调用
 *       {@code XSharedPreferences.makeWorldReadable()}，由 LSPosed 守护进程
 *       （root 权限）代为放宽 DAC/SELinux。能不能读成功高度依赖框架与 ROM 版本，
 *       所以放在文件方案之后，并且会在日志里明确打印 {@code canRead()} 的结果。</li>
 *   <li><b>{@code /data/local/tmp/mediahide/config.json}</b><br>
 *       给已经 root 的用户留的手动通道，可以直接 {@code adb push} / {@code su -c} 写入，
 *       不依赖模块 App 是否能正常启动。</li>
 * </ol>
 *
 * <p>{@link HideConfig} 会在日志里打印最终生效的是哪一层，排查时一眼可见。
 */
public final class ConfigFile {

    private ConfigFile() {}

    /** 模块自身的包名。Hook 侧定位配置文件、XSharedPreferences 都要用。 */
    public static final String MODULE_PACKAGE = "com.example.mediahide";

    /** SharedPreferences 文件名（XSharedPreferences 回退通道用）。 */
    public static final String PREFS_NAME = "hide_config";

    /** JSON 配置文件名。 */
    public static final String CONFIG_FILE_NAME = "config.json";

    /** 模块在共享存储里的相对目录（应用专属外部媒体目录）。 */
    public static final String RELATIVE_MEDIA_DIR = "Android/media/" + MODULE_PACKAGE;

    /** root 用户手动放置配置的兜底路径。 */
    public static final String TMP_CONFIG_PATH = "/data/local/tmp/mediahide/" + CONFIG_FILE_NAME;

    // ---------------------------- JSON 字段名 ----------------------------
    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_CASE_INSENSITIVE = "caseInsensitive";
    public static final String KEY_HIDDEN_PATHS = "hiddenPaths";
    /** 黑名单：只有这些包名看不到指定目录里的目标类型文件。 */
    public static final String KEY_HIDE_APPS = "hideApps";
    /** 要隐藏的媒体类型，当前 ["video"]，预留 "image" / "audio"。 */
    public static final String KEY_HIDDEN_TYPES = "hiddenTypes";
    /**
     * 旧版白名单字段。<b>仅作兼容保留，不再参与任何判定</b>——
     * 现在的语义是「未命中黑名单即放行」，白名单如果还生效就会把语义反过来。
     * 解析和序列化都原样带着它走，避免升级时把用户旧数据抹掉。
     */
    public static final String KEY_WHITELIST = "whitelistPackages";
    public static final String KEY_ALLOW_SYSTEM_UID = "allowSystemUid";
    public static final String KEY_RESOLVE_MISSING_DATA = "resolveMissingData";
    public static final String KEY_FAIL_CLOSED = "failClosed";
    public static final String KEY_VERBOSE_LOG = "verboseLog";

    // ---------------------------- 媒体类型 ----------------------------
    public static final String TYPE_VIDEO = "video";
    public static final String TYPE_IMAGE = "image";
    public static final String TYPE_AUDIO = "audio";

    /**
     * 媒体类型数值常量，与 {@code MediaStore.Files.FileColumns.MEDIA_TYPE_*} 对齐
     * （IMAGE=1 / AUDIO=2 / VIDEO=3），这样 {@code media_type} 列的值可以直接当类型用。
     *
     * <p><b>为什么定义在这里而不是 {@code CursorFilter}：</b>
     * {@code CursorFilter} import 了 {@code XposedBridge}，而本类要被模块 App 进程加载。
     * 把常量放在 Xposed-free 的这一侧，{@code ConfigFile} 就不存在任何指向
     * {@code CursorFilter} 的依赖，从结构上杜绝了 App 进程触发
     * {@code NoClassDefFoundError} 的可能。{@code CursorFilter.MediaType} 反过来引用这里。
     */
    public static final int MEDIA_TYPE_UNKNOWN = 0;
    public static final int MEDIA_TYPE_IMAGE = 1;
    public static final int MEDIA_TYPE_AUDIO = 2;
    public static final int MEDIA_TYPE_VIDEO = 3;

    /**
     * XSharedPreferences 通道里存放整份 JSON 的 key。
     * 用「一个 key 装整份 JSON」而不是拆成多个 key，
     * 是为了让 XSP 通道和文件通道走同一个 {@link #parse} 解析器。
     */
    public static final String KEY_JSON = "json";

    // =========================================================================
    // 配置快照
    // =========================================================================

    /**
     * 不可变的配置快照。
     *
     * <p>用不可变对象 + volatile 引用的方式做「无锁读」：
     * MediaProvider 的 query 是极热的路径，可能每秒被调用成百上千次，
     * 读配置绝对不能加锁，也不能每次都解析 JSON。
     */
    public static final class Snapshot {

        /** 总开关。false 时 Hook 侧应当以最小代价立即返回。 */
        public final boolean enabled;

        /** 路径比较是否忽略大小写（共享存储底层是 vfat，默认 true）。 */
        public final boolean caseInsensitive;

        /** 需要隐藏的目录（用户原始写法）。 */
        public final List<String> hiddenPaths;

        /**
         * <b>黑名单</b>包名（界面勾选产生），小写化后存储以便比较。
         * 只有命中这里的调用方才会被过滤；<b>没命中的一律原样放行</b>。
         */
        public final Set<String> hideApps;

        /** 要隐藏的媒体类型集合，元素取值 {@link #TYPE_VIDEO} / {@link #TYPE_IMAGE} / {@link #TYPE_AUDIO}。 */
        public final Set<String> hiddenTypes;

        /** 旧版白名单，仅兼容保留，<b>不参与判定</b>。见 {@link #KEY_WHITELIST}。 */
        public final Set<String> whitelistPackages;

        /** 是否放行 UID 1000（system_server）。 */
        public final boolean allowSystemUid;

        /**
         * 当调用方的投影里缺少判定所需的列（{@code _data} / {@code relative_path} /
         * {@code mime_type} / {@code media_type}）时，
         * 是否允许用 {@code _id} 回查 MediaProvider 补齐。
         * 关掉可以彻底避免任何重入查询，代价是这类查询无法被过滤。
         */
        public final boolean resolveMissingData;

        /**
         * 无法判定路径时是「全丢」还是「全放」。
         * <ul>
         *   <li>false（默认，fail-open）：放行，保证相册不会因为模块出 bug 而变空白；</li>
         *   <li>true（fail-closed）：整批丢弃，隐私优先，但一旦判定链路失效，
         *       调用方会看到一个空 Cursor。</li>
         * </ul>
         * 注意：黑名单语义下这个开关只影响「已命中黑名单」的调用方，
         * 未命中黑名单的调用方永远不会走到这里。
         */
        public final boolean failClosed;

        /** 是否打印每一次 query 的逐环诊断日志（量大，默认关）。 */
        public final boolean verboseLog;

        /** 生效的配置来源，纯诊断用。 */
        public final String source;

        /** 由 hiddenPaths 预编译出来的匹配器，避免每次 query 重新构造。 */
        public final PathMatcher matcher;

        /** 由 hiddenTypes 预展开的三个布尔量，热路径上直接读，不做字符串比较。 */
        public final boolean hideVideo;
        public final boolean hideImage;
        public final boolean hideAudio;

        Snapshot(Draft d) {
            this.enabled = d.enabled;
            this.caseInsensitive = d.caseInsensitive;
            this.hiddenPaths = Collections.unmodifiableList(new ArrayList<>(d.hiddenPaths));
            this.hideApps = lowerSet(d.hideApps);
            this.hiddenTypes = lowerSet(d.hiddenTypes);
            this.whitelistPackages = lowerSet(d.whitelistPackages);
            this.allowSystemUid = d.allowSystemUid;
            this.resolveMissingData = d.resolveMissingData;
            this.failClosed = d.failClosed;
            this.verboseLog = d.verboseLog;
            this.source = d.source;
            this.matcher = new PathMatcher(this.hiddenPaths, d.caseInsensitive);
            this.hideVideo = this.hiddenTypes.contains(TYPE_VIDEO);
            this.hideImage = this.hiddenTypes.contains(TYPE_IMAGE);
            this.hideAudio = this.hiddenTypes.contains(TYPE_AUDIO);
        }

        /**
         * 这份配置实际上不需要做任何过滤。
         *
         * <p>四个条件缺一不可：开关打开、配了目录、<b>勾了黑名单应用</b>、选了要隐藏的类型。
         * 黑名单为空时直接短路——这是「纯黑名单」语义最重要的一条：
         * 没人被勾选，就谁都不该受影响。
         */
        public boolean isNoop() {
            return !enabled
                    || matcher.isEmpty()
                    || hideApps.isEmpty()
                    || (!hideVideo && !hideImage && !hideAudio);
        }

        /** 调用方包名是否命中黑名单。 */
        public boolean isBlocked(String packageName) {
            return packageName != null
                    && hideApps.contains(packageName.toLowerCase(java.util.Locale.ROOT));
        }

        /** 该媒体类型是否在隐藏范围内。type 取值见 {@link #MEDIA_TYPE_VIDEO} 等常量。 */
        public boolean isTypeHidden(int type) {
            switch (type) {
                case MEDIA_TYPE_VIDEO: return hideVideo;
                case MEDIA_TYPE_IMAGE: return hideImage;
                case MEDIA_TYPE_AUDIO: return hideAudio;
                default: return false;
            }
        }

        /** 供界面回填：把不可变快照转成可编辑草稿。 */
        public Draft toDraft() {
            Draft d = new Draft();
            d.enabled = enabled;
            d.caseInsensitive = caseInsensitive;
            d.hiddenPaths = new ArrayList<>(hiddenPaths);
            d.hideApps = new LinkedHashSet<>(hideApps);
            d.hiddenTypes = new LinkedHashSet<>(hiddenTypes);
            d.whitelistPackages = new LinkedHashSet<>(whitelistPackages);
            d.allowSystemUid = allowSystemUid;
            d.resolveMissingData = resolveMissingData;
            d.failClosed = failClosed;
            d.verboseLog = verboseLog;
            d.source = source;
            return d;
        }

        private static Set<String> lowerSet(Set<String> in) {
            Set<String> out = new LinkedHashSet<>();
            if (in != null) {
                for (String p : in) {
                    if (p != null && !p.trim().isEmpty()) {
                        out.add(p.trim().toLowerCase(java.util.Locale.ROOT));
                    }
                }
            }
            return Collections.unmodifiableSet(out);
        }
    }

    /**
     * 可编辑草稿。
     *
     * <p>存在的意义是<b>避免十几参数的构造函数和序列化方法</b>：
     * 界面从控件收集字段填进 Draft，{@link Draft#build()} 得到不可变 Snapshot，
     * Hook 侧只读 Snapshot。两侧共用同一份字段定义，不会漏字段。
     */
    public static final class Draft {
        public boolean enabled = false;
        public boolean caseInsensitive = true;
        public List<String> hiddenPaths = new ArrayList<>();
        public Set<String> hideApps = new LinkedHashSet<>();
        /** 默认只隐藏视频，符合当前需求；image / audio 预留。 */
        public Set<String> hiddenTypes = new LinkedHashSet<>(Collections.singletonList(TYPE_VIDEO));
        public Set<String> whitelistPackages = new LinkedHashSet<>();
        public boolean allowSystemUid = true;
        public boolean resolveMissingData = true;
        public boolean failClosed = false;
        public boolean verboseLog = false;
        public String source = "builtin-default";

        public Snapshot build() {
            return new Snapshot(this);
        }
    }

    /** 内置默认值：不隐藏任何东西，等用户配置。 */
    public static Snapshot defaults(String source) {
        Draft d = new Draft();
        d.source = source;
        return d.build();
    }

    // =========================================================================
    // 序列化 / 反序列化
    // =========================================================================

    /** 把 JSON 文本解析成快照。字段缺失时用默认值，解析失败抛异常由调用方决定回退。 */
    public static Snapshot parse(String json, String source) throws Exception {
        JSONObject o = new JSONObject(json);
        Draft d = new Draft();
        d.source = source;

        d.enabled = o.optBoolean(KEY_ENABLED, false);
        d.caseInsensitive = o.optBoolean(KEY_CASE_INSENSITIVE, true);
        d.allowSystemUid = o.optBoolean(KEY_ALLOW_SYSTEM_UID, true);
        d.resolveMissingData = o.optBoolean(KEY_RESOLVE_MISSING_DATA, true);
        d.failClosed = o.optBoolean(KEY_FAIL_CLOSED, false);
        d.verboseLog = o.optBoolean(KEY_VERBOSE_LOG, false);

        d.hiddenPaths = readStringList(o, KEY_HIDDEN_PATHS);
        d.hideApps = new LinkedHashSet<>(readStringList(o, KEY_HIDE_APPS));
        d.whitelistPackages = new LinkedHashSet<>(readStringList(o, KEY_WHITELIST));

        // hiddenTypes 缺失时默认只隐藏视频；显式给了空数组则尊重用户（等于不隐藏任何类型）
        if (o.has(KEY_HIDDEN_TYPES)) {
            d.hiddenTypes = new LinkedHashSet<>(readStringList(o, KEY_HIDDEN_TYPES));
        }

        return d.build();
    }

    private static List<String> readStringList(JSONObject o, String key) {
        List<String> out = new ArrayList<>();
        JSONArray arr = o.optJSONArray(key);
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, null);
                if (s != null && !s.trim().isEmpty()) out.add(s.trim());
            }
        }
        return out;
    }

    /**
     * 生成配置 JSON 文本。
     *
     * <p>入参直接用 {@link Snapshot} 而不是十几个散参数：界面把控件值收进
     * {@link Draft} → {@code build()} → 这里序列化，字段增删只改一处。
     */
    public static String serialize(Snapshot s) throws Exception {
        JSONObject o = new JSONObject();
        o.put(KEY_ENABLED, s.enabled);
        o.put(KEY_CASE_INSENSITIVE, s.caseInsensitive);
        o.put(KEY_HIDDEN_PATHS, new JSONArray(new ArrayList<>(s.hiddenPaths)));
        o.put(KEY_HIDE_APPS, new JSONArray(new ArrayList<>(s.hideApps)));
        o.put(KEY_HIDDEN_TYPES, new JSONArray(new ArrayList<>(s.hiddenTypes)));
        // 旧白名单原样带回，仅作兼容，Hook 侧不读它做判定
        o.put(KEY_WHITELIST, new JSONArray(new ArrayList<>(s.whitelistPackages)));
        o.put(KEY_ALLOW_SYSTEM_UID, s.allowSystemUid);
        o.put(KEY_RESOLVE_MISSING_DATA, s.resolveMissingData);
        o.put(KEY_FAIL_CLOSED, s.failClosed);
        o.put(KEY_VERBOSE_LOG, s.verboseLog);
        // 缩进 2 空格输出，方便用户直接 adb pull 下来手改
        return o.toString(2);
    }

    /** 读文件全文。文件不存在或读不了返回 null，不抛异常。 */
    public static String readFile(File file) {
        if (file == null || !file.isFile()) return null;
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder((int) Math.min(file.length(), 64 * 1024) + 64);
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (reader != null) {
                try { reader.close(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * 枚举候选配置文件路径（按优先级）。
     *
     * <p>多用户场景下 {@code /data/media/<userId>} 会有多份，
     * 这里直接把所有能列出来的 userId 目录都扫一遍，
     * 避免依赖 {@code Context.getUserId()} / {@code UserHandle.myUserId()}
     * 这类在不同版本上可见性不一致的 API。
     */
    public static List<File> candidateFiles() {
        List<File> out = new ArrayList<>(6);

        // 1) 下层真实路径：/data/media/<userId>/Android/media/<pkg>/config.json
        File[] lowerUsers = new File("/data/media").listFiles();
        Set<String> userIds = new LinkedHashSet<>();
        if (lowerUsers != null) {
            for (File f : lowerUsers) {
                if (f.isDirectory()) userIds.add(f.getName());
            }
        }
        if (userIds.isEmpty()) userIds.add("0");
        for (String uid : userIds) {
            out.add(new File("/data/media/" + uid + "/" + RELATIVE_MEDIA_DIR, CONFIG_FILE_NAME));
        }

        // 2) FUSE 视图：/storage/emulated/<userId>/Android/media/<pkg>/config.json
        for (String uid : userIds) {
            out.add(new File("/storage/emulated/" + uid + "/" + RELATIVE_MEDIA_DIR, CONFIG_FILE_NAME));
        }

        // 3) root 手动通道
        out.add(new File(TMP_CONFIG_PATH));

        return out;
    }

    /**
     * 仅供调试：把每个候选路径的<b>存在性 / 可读性 / 大小</b>都列出来。
     *
     * <p>为什么要区分 exists 和 canRead：这是定位「配置读不到」的关键。
     * {@code exists=true, canRead=false} 说明文件在、但 MediaProvider 进程
     * 没有权限读它（DAC 的属主/属组不匹配，或 SELinux 拒绝）；
     * {@code exists=false} 说明模块 App 根本没写进来，或者 userId 不是 0。
     * 两种情况的修法完全不同，混成一句「读不到」等于没诊断。
     */
    public static String describeCandidates() {
        StringBuilder sb = new StringBuilder();
        for (File f : candidateFiles()) {
            sb.append("\n  ").append(f.getAbsolutePath());
            boolean exists = f.exists();
            boolean isFile = f.isFile();
            boolean canRead = f.canRead();
            sb.append("\n      exists=").append(exists)
              .append(" isFile=").append(isFile)
              .append(" canRead=").append(canRead);
            if (isFile) {
                sb.append(" size=").append(f.length()).append("B");
                if (!canRead) {
                    sb.append("  ← 文件在但读不了：属主/属组或 SELinux 拒绝");
                }
            }
        }
        return sb.toString();
    }

    /** 工具：把换行分隔的输入框内容切成去重列表。 */
    public static List<String> splitLines(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        Set<String> seen = new HashSet<>();
        for (String line : text.split("\\r?\\n")) {
            String s = line.trim();
            // 顺手容忍用户用逗号分隔的写法
            for (String part : s.split(",")) {
                String p = part.trim();
                if (!p.isEmpty() && seen.add(p)) out.add(p);
            }
        }
        return out;
    }
}
