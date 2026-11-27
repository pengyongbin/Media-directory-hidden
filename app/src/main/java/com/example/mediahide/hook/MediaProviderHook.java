package com.example.mediahide.hook;

import android.content.ContentProvider;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Process;
import android.provider.MediaStore;
import android.util.LruCache;

import com.example.mediahide.core.ConfigFile;
import com.example.mediahide.core.CursorFilter;
import com.example.mediahide.core.HideConfig;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * MediaProvider 查询拦截的核心实现。
 *
 * <h3>整体流程</h3>
 * <pre>
 *   App 调 ContentResolver.query(MediaStore...)
 *        │  Binder（跨进程）
 *        ▼
 *   MediaProvider 进程：ContentProvider.Transport.query(callingPkg, uri, ...)
 *        │  直接 Java 调用（同进程，不过 Binder）
 *        ▼
 *   MediaProvider.query(uri, projection, queryArgs, signal)   ← Hook 点 1
 *        ▼
 *   MediaProvider.queryInternal(...)                          ← Hook 点 2
 *        ▼
 *   SQLiteQueryBuilder → Cursor
 *        ▲
 *        └── afterHookedMethod：识别调用方 UID → <b>黑名单</b>判定 → Cursor 过滤
 * </pre>
 *
 * <h3>判定方向：纯黑名单，别理解反</h3>
 * <pre>
 *   调用方包名命中 hideApps  → 按「目录 AND 类型」剔除命中的行
 *   未命中 hideApps          → 直接放行，原样返回 Cursor，一行都不动
 * </pre>
 * 也就是说<b>默认所有 App 都不受影响</b>，只有用户在界面里勾选的那些 App 才会被过滤。
 * 这跟「白名单」是反的：白名单是默认全拦、少数放行；黑名单是默认全放、少数拦。
 * 连「反查不到包名」这种判定不了身份的情况也按放行处理——
 * 黑名单语义下，不确定就不该动手。
 *
 * <h3>为什么必须同时 Hook {@code query} 和 {@code queryInternal}</h3>
 * AOSP 从 Android 11 起把真正的实现放进了私有的 {@code queryInternal}，
 * 公开的 {@code query} 只是一层壳；不同版本上壳的层数还在变
 * （Android 14 起 {@code query} 里又多了一层按 SDK 版本分派的分支）。
 * 两个都挂可以保证「无论调用方走哪条路都拦得住」。
 *
 * <p>但这样会带来一个新问题：<b>同一次查询会被过滤两遍</b>。
 * 解决办法是下面的线程内嵌套计数 {@link #sDepth}——只在最外层那一次做过滤。
 *
 * <h3>为什么不用精确签名 {@code findAndHookMethod}</h3>
 * {@code queryInternal} 的参数列表在 Android 12 / 13 / 14 / 15 之间改过多次
 * （多一个 {@code boolean shouldIgnoreMediaStoreChanges}、多一个
 * {@code String callingFeatureId} 之类）。硬编码签名意味着每出一个新版本就要改代码。
 * 这里改用 {@link XposedHelpers#findMethodsByExactName} 拿到<b>所有同名重载</b>，
 * 再按「返回 Cursor + 参数里有 Uri」这两个稳定特征筛选，
 * 从而做到跨版本免维护。
 */
public final class MediaProviderHook {

    private MediaProviderHook() {}

    private static final String TAG = "[MediaHide]";

    /** AOSP MediaProvider 的实现类，从 Android 11 到 16 类名都没变过。 */
    private static final String CLASS_MEDIA_PROVIDER = "com.android.providers.media.MediaProvider";

    /** 需要 Hook 的方法名。 */
    private static final String[] HOOK_METHOD_NAMES = {"query", "queryInternal"};

    /**
     * 目标进程包名。
     * Android 11+ 上 MediaProvider 是 mainline（APEX）模块，包名带 {@code .module} 后缀；
     * Pixel 等机型可能被 Google 版替换。
     */
    private static final Set<String> TARGET_PACKAGES = new HashSet<>();
    static {
        TARGET_PACKAGES.add("com.android.providers.media.module");
        TARGET_PACKAGES.add("com.google.android.providers.media.module");
    }

    // ------------------------- 固定 UID 常量 -------------------------
    /**
     * 这里刻意不用 {@code Process.SYSTEM_UID} / {@code Process.SHELL_UID}：
     * 它们在公开 SDK 上是 {@code @hide} 的，编译期拿不到。
     * AID_ROOT / AID_SYSTEM / AID_SHELL 是 Android 从 1.0 起就固定的系统 UID，
     * 写死比反射安全。
     */
    private static final int UID_ROOT = 0;
    private static final int UID_SYSTEM = 1000;
    private static final int UID_SHELL = 2000;

    // ------------------------- 运行期状态 -------------------------

    /** MediaProvider 自己的 UID，在 Hook 安装时抓取。 */
    private static int sSelfUid = -1;

    /**
     * MediaProvider 的 Context（进程内单例）。
     *
     * <p>为什么不用 {@code ActivityThread.currentApplication()}：
     * 那需要反射 {@code @hide} 类。而 {@code param.thisObject} 就是
     * MediaProvider 实例，它继承自 {@link ContentProvider}，
     * {@code getContext()} 是公开 API，拿到的就是 Application Context。
     */
    private static volatile Context sContext;

    /**
     * 线程内嵌套深度计数器。
     *
     * <p>用 {@code int[1]} 而不是 {@code AtomicInteger} 或 {@code Integer}，
     * 是为了在热路径上避免装箱和对象分配——数组只创建一次，之后只是自增自减。
     *
     * <p>它同时承担两个职责：
     * <ol>
     *   <li>识别「最外层 query」，避免 query → queryInternal 双重过滤；</li>
     *   <li>标记「这次查询是模块自己发起的」，让 {@link #RESOLVER} 的
     *       {@code _id} 反查不会被自己再过滤一遍（否则反查结果里的隐藏行
     *       会被剔除，我们就永远拿不到它们的路径，过滤彻底失效）。</li>
     * </ol>
     *
     * <p>用 ThreadLocal 是成立的：进程内调用同一个 ContentProvider 时，
     * {@code ActivityThread.acquireProvider} 会直接返回本地的
     * {@code ContentProvider.Transport} 桩对象，
     * {@code IContentProvider.Stub.asInterface} 检测到是本地对象就不走 Binder，
     * 因此整个调用链在<b>同一个线程</b>上同步完成。
     */
    private static final ThreadLocal<int[]> sDepth = new ThreadLocal<int[]>() {
        @Override
        protected int[] initialValue() {
            return new int[]{0};
        }
    };

    /** XC_MethodHook 的 extra key。 */
    private static final String EXTRA_UID = "mh_uid";
    private static final String EXTRA_OUTER = "mh_outer";

    /**
     * UID → 是否需要过滤 的决策缓存。
     *
     * <p>注意缓存的是「<b>要不要拦</b>」，不是「要不要放」——黑名单语义下
     * 绝大多数 UID 的结果都是 false（不拦），缓存命中率很高。
     * 缓存必须在配置变更时整体失效——用 {@link #sDecisionConfig} 记录
     * 「这份缓存是基于哪个 Snapshot 对象算出来的」，
     * {@link HideConfig} 重新加载后 Snapshot 是新对象，引用不相等就清空。
     */
    private static final LruCache<Integer, Decision> sBlockCache = new LruCache<>(256);
    private static volatile ConfigFile.Snapshot sDecisionConfig;

    public static boolean isTargetPackage(String packageName) {
        return packageName != null && TARGET_PACKAGES.contains(packageName);
    }

    // =========================================================================
    // 安装 Hook
    // =========================================================================

    public static void hook(XC_LoadPackage.LoadPackageParam lpparam) {
        sSelfUid = Process.myUid();

        Class<?> clazz = XposedHelpers.findClassIfExists(CLASS_MEDIA_PROVIDER, lpparam.classLoader);
        if (clazz == null) {
            Trace.always("找不到 " + CLASS_MEDIA_PROVIDER
                    + "，当前进程=" + lpparam.packageName
                    + "。请确认 LSPosed 作用域里勾选了 MediaProvider，"
                    + "且 ROM 没有把这个类改名。");
            return;
        }

        Trace.always("找到目标类 " + clazz.getName()
                + " | 父类=" + clazz.getSuperclass()
                + " | classLoader=" + lpparam.classLoader);

        int hooked = hookDeclaredQueries(clazz);

        // 兜底：某些 ROM 把 query 实现放在了父类里，getDeclaredMethods() 取不到继承方法。
        // 一路向上找到 android.content.ContentProvider 为止。
        // MediaProvider 进程里只托管 MediaProvider 这一个 provider，
        // 所以即使挂到 ContentProvider.query 上也不会误伤别人。
        if (hooked == 0) {
            Trace.always("本类未匹配到 query 方法，尝试向父类查找。已声明方法名: "
                    + listMethodNames(clazz));
            for (Class<?> c = clazz.getSuperclass(); c != null && c != Object.class; c = c.getSuperclass()) {
                hooked += hookDeclaredQueries(c);
                if (hooked > 0) {
                    Trace.always("在父类 " + c.getName() + " 上挂载成功");
                    break;
                }
            }
        }

        if (hooked == 0) {
            Trace.always("警告：没有匹配到任何 query 方法！该 ROM 的 MediaProvider 可能改了实现结构。"
                    + "下面是全部返回 Cursor 的方法，请据此调整 HOOK_METHOD_NAMES: "
                    + listCursorMethods(clazz));
        } else {
            Trace.always("Hook 安装完成，共 " + hooked + " 个方法，selfUid=" + sSelfUid
                    + "，目标进程=" + lpparam.packageName);
        }

        // 安装完立刻把配置状态打一遍。
        // 这样即使一次 query 都还没发生，用户也能从日志确认
        // 「配置文件读到了没有、enabled 是不是 true、黑名单勾了没有」——
        // 这正是「完全藏不掉」最常见的三个断点。
        dumpConfigNow();
    }

    /** 在给定类上挂载所有符合特征的 query / queryInternal 重载，返回挂载数量。 */
    private static int hookDeclaredQueries(Class<?> clazz) {
        int hooked = 0;
        for (String methodName : HOOK_METHOD_NAMES) {
            // api-82 的 XposedHelpers 没有 findMethodsByExactName，直接反射取全部声明方法，
            // 再按方法名 + isQueryCandidate 的稳定特征筛选（跨版本免维护）。
            Method[] methods;
            try {
                methods = clazz.getDeclaredMethods();
            } catch (Throwable t) {
                Trace.always("读取 " + clazz.getName() + " 的方法列表失败: " + t);
                continue;
            }
            for (Method m : methods) {
                if (!methodName.equals(m.getName())) continue;
                if (!isQueryCandidate(m)) continue;
                XposedBridge.hookMethod(m, QUERY_CALLBACK);
                hooked++;
                Trace.always("已挂载 " + clazz.getSimpleName() + "." + describeMethod(m));
            }
        }
        return hooked;
    }

    /** 启动时打一次配置快照，不依赖任何 query 发生。 */
    private static void dumpConfigNow() {
        try {
            ConfigFile.Snapshot cfg = HideConfig.get();
            Trace.always("启动配置自检 ← " + cfg.source);
            Trace.always("  enabled=" + cfg.enabled
                    + " | hiddenPaths=" + cfg.hiddenPaths
                    + " | hiddenTypes=" + cfg.hiddenTypes
                    + " | hideApps=" + cfg.hideApps);
            Trace.always("  allowSystemUid=" + cfg.allowSystemUid
                    + " | resolveMissingData=" + cfg.resolveMissingData
                    + " | failClosed=" + cfg.failClosed
                    + " | verboseLog=" + cfg.verboseLog);
            if (cfg.isNoop()) {
                Trace.always("  ⚠ isNoop=true，当前不会过滤任何内容。逐项检查："
                        + "enabled=" + cfg.enabled
                        + "，目录数=" + cfg.matcher.getRawPaths().size()
                        + "，黑名单数=" + cfg.hideApps.size()
                        + "，类型数=" + cfg.hiddenTypes.size());
            }
        } catch (Throwable t) {
            Trace.always("启动配置自检失败: " + t);
        }
    }

    /**
     * 判断一个方法是不是我们要拦的查询方法。
     *
     * <p>条件刻意放宽到「返回 Cursor 且参数里带 Uri」，
     * 这样即使 AOSP 以后又加参数也不会漏挂。
     * 副作用是可能挂到一些不常走的查询重载上，但那些也会被
     * {@link #sDepth} 的嵌套计数正确去重，不会重复过滤。
     */
    private static boolean isQueryCandidate(Method m) {
        // 只挂实例方法：afterHookedMethod 要靠 param.thisObject 拿 MediaProvider 的 Context
        if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) return false;
        if (!Cursor.class.isAssignableFrom(m.getReturnType())) return false;
        for (Class<?> p : m.getParameterTypes()) {
            if (Uri.class.isAssignableFrom(p)) return true;
        }
        return false;
    }

    private static String describeMethod(Method m) {
        StringBuilder sb = new StringBuilder(m.getName()).append('(');
        Class<?>[] ps = m.getParameterTypes();
        for (int i = 0; i < ps.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(ps[i].getSimpleName());
        }
        return sb.append(')').toString();
    }

    private static String listMethodNames(Class<?> clazz) {
        Set<String> names = new HashSet<>();
        for (Method m : clazz.getDeclaredMethods()) names.add(m.getName());
        return names.toString();
    }

    /** 诊断用：列出所有返回 Cursor 的方法签名，方便在陌生 ROM 上找真正的查询入口。 */
    private static String listCursorMethods(Class<?> clazz) {
        List<String> out = new ArrayList<>();
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (Cursor.class.isAssignableFrom(m.getReturnType())) {
                        out.add(c.getSimpleName() + "." + describeMethod(m));
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return out.toString();
    }

    // =========================================================================
    // Hook 回调
    // =========================================================================

    private static final XC_MethodHook QUERY_CALLBACK = new XC_MethodHook() {

        /**
         * 前置：抓取调用方 UID。
         *
         * <p><b>必须在 before 里抓，不能在 after 里抓。</b>
         * MediaProvider 内部大量使用 {@code clearCallingIdentity()} /
         * {@code restoreCallingIdentity()}（扫描、跨 volume 查询、写数据库时都会用），
         * 等到 {@code afterHookedMethod} 执行时，线程的 Binder 身份很可能已经被
         * 清成了 MediaProvider 自己，那时 {@code getCallingUid()} 返回的是
         * {@link #sSelfUid}，所有调用方都会被误判成「自己人」而全部放行。
         */
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            int[] depth = sDepth.get();
            boolean outer = (depth[0] == 0);
            depth[0]++;

            // Boolean.TRUE / FALSE 是 JVM 缓存的单例，这里不产生装箱分配
            param.setObjectExtra(EXTRA_OUTER, outer ? Boolean.TRUE : Boolean.FALSE);
            if (outer) {
                // 只有最外层需要 UID；内层的 UID 用不上，省一次 syscall
                param.setObjectExtra(EXTRA_UID, Binder.getCallingUid());
            }
        }

        @Override
        protected void afterHookedMethod(MethodHookParam param) {
            int[] depth = sDepth.get();
            if (depth[0] > 0) depth[0]--;

            // after 里的任何异常都必须吞掉：这是系统关键进程，
            // 抛出去会让调用方的 query 直接失败，用户看到的是「相册打不开」。
            try {
                if (!Boolean.TRUE.equals(param.getObjectExtra(EXTRA_OUTER))) return;
                if (param.getThrowable() != null) return;

                Object result = param.getResult();
                if (!(result instanceof Cursor)) return;

                ConfigFile.Snapshot cfg = HideConfig.get();
                final boolean v = cfg.verboseLog;
                Uri uri = extractUri(param.args);
                Object uidBox = param.getObjectExtra(EXTRA_UID);
                int uid = (uidBox instanceof Integer) ? (Integer) uidBox : -1;

                // ---- 环节 ①：配置到底读到了什么 ----
                Trace.v(v, "① 配置 source=" + cfg.source
                        + " enabled=" + cfg.enabled
                        + " hiddenPaths=" + cfg.hiddenPaths
                        + " hiddenTypes=" + cfg.hiddenTypes
                        + " hideApps=" + cfg.hideApps);

                // ---- 环节 ②：是否被 isNoop 短路 ----
                // 这是「完全藏不掉」最常见的原因，四个条件缺一个就整体不生效，
                // 所以这里把四个值分别打出来，一眼能看出缺哪个。
                if (cfg.isNoop()) {
                    Trace.v(v, "② isNoop=true → 放行 [enabled=" + cfg.enabled
                            + " 目录数=" + cfg.matcher.getRawPaths().size()
                            + " 黑名单数=" + cfg.hideApps.size()
                            + " 类型数=" + cfg.hiddenTypes.size() + "] uri=" + uri);
                    return;
                }
                Trace.v(v, "② isNoop=false，进入身份判定 uri=" + uri);

                if (uid < 0) {
                    Trace.always("警告：before 阶段未抓到调用方 UID，按放行处理。uri=" + uri);
                    return;
                }

                Context ctx = resolveContext(param.thisObject);

                // ---- 环节 ③④：UID → 包名 → 黑名单判定 ----
                Decision d = decide(ctx, uid, cfg);
                Trace.v(v, "③ 身份 uid=" + uid
                        + " pkgs=" + java.util.Arrays.toString(d.packages)
                        + " context=" + (ctx != null ? "ok" : "null"));
                Trace.v(v, "④ 黑名单判定 → " + (d.filter ? "拦截" : "放行")
                        + "（" + d.reason + "）");

                if (!d.filter) {
                    // 未命中黑名单：原样返回，一行都不动。这是纯黑名单语义的核心。
                    return;
                }

                // ---- 环节 ⑤⑥：目录 + 类型过滤 ----
                CursorFilter.Outcome outcome =
                        CursorFilter.filter((Cursor) result, uri, cfg, RESOLVER);

                if (outcome.stats != null) {
                    Trace.v(v, "⑤ 过滤统计 " + outcome.stats);
                }
                if (outcome.note != null) {
                    Trace.always("注意[" + outcome.note + "] caller="
                            + CallerIdentity.describe(ctx, uid) + " uri=" + uri);
                }
                if (outcome.cursor != result) {
                    // 只有在真的替换了 Cursor 时才 setResult
                    param.setResult(outcome.cursor);
                }
                if (outcome.removed > 0) {
                    Trace.event("已隐藏 caller=" + CallerIdentity.describe(ctx, uid)
                            + " uri=" + uri
                            + " 剔除 " + outcome.removed + "/" + outcome.total + " 行");
                } else {
                    Trace.v(v, "⑥ 命中黑名单但无行被剔除（目录未命中或类型不符）uri=" + uri);
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + " afterHookedMethod 异常（已吞掉，不影响宿主）: " + t);
            }
        }
    };

    // =========================================================================
    // 黑名单判定
    // =========================================================================

    /** 一次身份判定的结果，带上原因和包名列表，供诊断日志一次性输出。 */
    private static final class Decision {
        /** true = 需要过滤（命中黑名单）；false = 原样放行。 */
        final boolean filter;
        final String reason;
        final String[] packages;

        Decision(boolean filter, String reason, String[] packages) {
            this.filter = filter;
            this.reason = reason;
            this.packages = packages;
        }
    }

    /**
     * 判断调用方是否需要被过滤。
     *
     * <p><b>默认放行</b>，只有命中黑名单才拦。以下情况无条件放行：
     * <ol>
     *   <li><b>MediaProvider 自己</b>。媒体扫描（MediaScanner）、空闲维护任务、
     *       以及模块自己发起的 {@code _id} 反查都跑在这个 UID 下，
     *       拦了会导致新文件永远进不了库。</li>
     *   <li><b>root / shell</b>。adb 调试时不该被自己的模块挡住
     *       （这也是为什么 {@code adb shell content query} 测不出效果）。</li>
     *   <li><b>system_server（UID 1000）</b>，可配置，默认放行。
     *       壁纸、系统图库选择器、存储统计都走这个 UID。</li>
     *   <li><b>本模块自己</b>。方便配置界面预览效果。</li>
     *   <li><b>反查不到包名</b>。黑名单语义下「不确定就不动手」，
     *       这跟白名单语义正好相反——白名单是判定不了就保守地拦。</li>
     * </ol>
     *
     * <p>共享 UID：{@code getPackagesForUid} 可能返回多个包名，
     * <b>任意一个命中黑名单即算命中</b>。它们本来就是同一个信任域、同一份数据沙箱。
     */
    private static Decision decide(Context ctx, int uid, ConfigFile.Snapshot cfg) {
        // 决策缓存：配置对象换了就整体失效
        if (sDecisionConfig != cfg) {
            sBlockCache.evictAll();
            sDecisionConfig = cfg;
        }
        Decision cached = sBlockCache.get(uid);
        if (cached != null) return cached;

        Decision d = computeDecision(ctx, uid, cfg);
        sBlockCache.put(uid, d);
        return d;
    }

    private static Decision computeDecision(Context ctx, int uid, ConfigFile.Snapshot cfg) {
        String[] none = new String[0];
        if (uid == sSelfUid) return new Decision(false, "MediaProvider 自身 UID", none);
        if (uid == UID_ROOT || uid == UID_SHELL) return new Decision(false, "root/shell UID", none);
        if (uid == UID_SYSTEM && cfg.allowSystemUid) {
            return new Decision(false, "system_server 且 allowSystemUid=true", none);
        }

        String[] pkgs = CallerIdentity.packagesForUid(ctx, uid);
        if (pkgs.length == 0) {
            return new Decision(false, "包名反查失败，黑名单语义下按放行处理", pkgs);
        }
        if (CallerIdentity.contains(pkgs, ConfigFile.MODULE_PACKAGE)) {
            return new Decision(false, "本模块自身", pkgs);
        }

        for (String p : pkgs) {
            if (cfg.isBlocked(p)) {
                return new Decision(true, "命中黑名单: " + p, pkgs);
            }
        }
        return new Decision(false, "未命中黑名单", pkgs);
    }

    // =========================================================================
    // _id → (_data, mime_type, media_type) 反查
    // =========================================================================

    /**
     * 当调用方的投影里缺少判定所需的列时，用这个 resolver 拿 {@code _id} 批量反查。
     *
     * <p>一次把 {@code _data}、{@code mime_type}、{@code media_type} 三列都查回来：
     * 路径用于目录匹配，后两列用于类型判定（只隐藏视频，图片音频要留着）。
     * 少查一列就得再发一次查询，代价翻倍。
     *
     * <p>实现要点：
     * <ul>
     *   <li>走 {@code context.getContentResolver().query(...)}。目标 provider 就在本进程，
     *       {@code ActivityThread.acquireProvider} 会直接返回本地 {@code Transport} 桩，
     *       是一次普通 Java 调用，<b>不产生 Binder 往返</b>，开销可控。</li>
     *   <li>用 {@code _id IN (?,?,...)} 一次查完，而不是每行查一次——
     *       一次 MediaStore 查询的固定开销（权限计算、SQL 拼装、CursorWindow 分配）
     *       远大于扫描几百行的成本。</li>
     *   <li>整个调用包在 {@link #runUnfiltered} 里，防止我们的 Hook 把反查结果
     *       又过滤一遍——那样隐藏行的路径就永远查不回来，过滤彻底失效。</li>
     *   <li>用 {@code MediaStore.Files} 而不是 {@code Images/Video/Audio}：
     *       MediaProvider 里所有媒体表都是 {@code files} 表上的视图，
     *       {@code _id} 在同一个 volume 内全局一致，用 Files 能覆盖所有类型。</li>
     * </ul>
     *
     * <p><b>风险提示：</b>这是一次对 MediaProvider 自身的重入调用。
     * AOSP 的普通 query 路径不会持有跨调用的排他锁（SQLite 读是并发的）；
     * 但如果某个 ROM 在 query 里加了自定义全局锁，理论上存在自死锁可能。
     * 因此受配置项 {@code resolveMissingData} 控制，出问题可以直接关掉。
     */
    private static final CursorFilter.RowResolver RESOLVER = new CursorFilter.RowResolver() {
        @Override
        public Map<Long, CursorFilter.RowInfo> resolve(String volumeName, Collection<Long> ids) {
            Map<Long, CursorFilter.RowInfo> out = new HashMap<>(ids.size() * 2);
            Context ctx = sContext;
            if (ctx == null || ids.isEmpty()) return out;

            Uri filesUri;
            try {
                filesUri = MediaStore.Files.getContentUri(volumeName);
            } catch (Throwable t) {
                return out;
            }

            List<Long> idList = new ArrayList<>(ids);
            StringBuilder placeholders = new StringBuilder(idList.size() * 3);
            String[] args = new String[idList.size()];
            for (int i = 0; i < idList.size(); i++) {
                if (i > 0) placeholders.append(',');
                placeholders.append('?');
                args[i] = String.valueOf(idList.get(i));
            }

            Cursor c = null;
            try {
                c = runUnfiltered(ctx, filesUri, "_id IN (" + placeholders + ")", args);
                if (c == null) return out;
                int idIdx = c.getColumnIndex("_id");
                int dataIdx = c.getColumnIndex("_data");
                int mimeIdx = c.getColumnIndex("mime_type");
                int typeIdx = c.getColumnIndex("media_type");
                if (idIdx < 0 || dataIdx < 0) return out;
                while (c.moveToNext()) {
                    String mime = mimeIdx >= 0 ? c.getString(mimeIdx) : null;
                    int type = CursorFilter.typeFromMime(mime);
                    if (type == CursorFilter.MediaType.UNKNOWN && typeIdx >= 0) {
                        int mt = c.getInt(typeIdx);
                        if (mt == CursorFilter.MediaType.IMAGE
                                || mt == CursorFilter.MediaType.AUDIO
                                || mt == CursorFilter.MediaType.VIDEO) {
                            type = mt;
                        }
                    }
                    out.put(c.getLong(idIdx), new CursorFilter.RowInfo(c.getString(dataIdx), type));
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + " _id 反查失败（" + idList.size() + " 个 id）: " + t);
            } finally {
                if (c != null) {
                    try { c.close(); } catch (Throwable ignored) {}
                }
            }
            return out;
        }
    };

    /**
     * 在「不参与过滤」的上下文里执行一次内部查询。
     *
     * <p>把线程内嵌套计数 +1，内层 query 的 {@code beforeHookedMethod} 就会看到
     * depth &gt; 0 从而认定自己不是最外层，{@code afterHookedMethod} 直接跳过过滤。
     */
    private static Cursor runUnfiltered(Context ctx, Uri uri, String selection, String[] args) {
        int[] depth = sDepth.get();
        depth[0]++;
        try {
            return ctx.getContentResolver().query(
                    uri,
                    new String[]{"_id", "_data", "mime_type", "media_type"},
                    selection,
                    args,
                    null);
        } finally {
            depth[0]--;
        }
    }

    // =========================================================================
    // 杂项工具
    // =========================================================================

    /**
     * 拿到 MediaProvider 的 Context 并缓存。
     *
     * <p>{@code param.thisObject} 是 MediaProvider 实例（我们只挂实例方法，
     * {@code isQueryCandidate} 已经排除了 static 方法的可能）。
     * query 一定发生在 {@code ContentProvider.onCreate()} 之后，
     * 所以 {@code getContext()} 不会是 null；即便如此还是做了兜底。
     */
    private static Context resolveContext(Object thisObject) {
        Context c = sContext;
        if (c != null) return c;
        if (thisObject instanceof ContentProvider) {
            c = ((ContentProvider) thisObject).getContext();
            if (c != null) {
                sContext = c.getApplicationContext() != null ? c.getApplicationContext() : c;
                return sContext;
            }
        }
        return null;
    }

    /** 从方法参数里找出 Uri。不同版本参数位置不一样，所以扫描而不是取下标。 */
    private static Uri extractUri(Object[] args) {
        if (args == null) return null;
        for (Object a : args) {
            if (a instanceof Uri) return (Uri) a;
        }
        return null;
    }
}
