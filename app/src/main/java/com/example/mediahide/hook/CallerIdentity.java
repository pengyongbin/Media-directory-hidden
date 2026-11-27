package com.example.mediahide.hook;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.LruCache;

/**
 * 调用方身份识别：UID → 包名。
 *
 * <h3>为什么不能直接用 {@code ContentProvider.getCallingPackage()}</h3>
 * 那个值来自 Binder 事务里客户端<b>自报</b>的包名
 * （{@code ContentProvider.Transport.query(callingPkg, ...)}），
 * 框架只做了 {@code validateIncomingAuthority} 这种很弱的校验，
 * 一个恶意 App 完全可以填别人的包名。
 * 用它来做安全决策是不成立的。
 *
 * <p>{@code Binder.getCallingUid()} 不一样：这个 UID 由内核 Binder 驱动在事务里
 * 直接从发送方进程的凭证（{@code struct cred}）取出并填入
 * {@code binder_transaction_data.sender_euid}，接收方读到的是内核给的值，
 * <b>用户态无法伪造</b>。所以正确姿势是：
 * <pre>
 *   Binder.getCallingUid()  →  PackageManager.getPackagesForUid(uid)  →  比对白名单
 * </pre>
 *
 * <h3>为什么返回的是数组</h3>
 * {@code getPackagesForUid} 返回 {@code String[]} 而不是单个包名，
 * 因为 Android 支持 {@code sharedUserId}：多个 APK 可以共享同一个 UID
 * （典型如 {@code com.google.android.gms} 系列、以及各家 ROM 的系统应用组）。
 * 判定规则是「<b>该 UID 下任意一个包在白名单里就放行</b>」——
 * 这符合共享 UID 的语义：它们本来就是同一个信任域、同一份数据沙箱。
 *
 * <h3>缓存</h3>
 * {@code getPackagesForUid} 是一次跨进程 Binder 调用（到 system_server 的
 * {@code IPackageManager}），在 query 热路径上每次调用都去做一遍是不可接受的。
 * UID → 包名 的映射在设备运行期几乎不变（只有安装/卸载/更新才会变），
 * 所以用 {@link LruCache} 缓存。<b>只缓存成功结果</b>：
 * 开机早期 PackageManager 可能还没就绪，返回空数组，
 * 如果把空结果也缓存下来，那个 UID 就永远查不到包名了。
 *
 * <p>{@link LruCache} 内部所有公开方法都是 {@code synchronized} 的，
 * 可以安全地被 MediaProvider 的多个 Binder 线程并发访问。
 */
public final class CallerIdentity {

    private CallerIdentity() {}

    /** UID 缓存容量。普通设备同时活跃的应用远小于这个数。 */
    private static final int CACHE_SIZE = 512;

    private static final String[] EMPTY = new String[0];

    private static final LruCache<Integer, String[]> sCache = new LruCache<>(CACHE_SIZE);

    /**
     * 反查 UID 对应的所有包名。
     *
     * @return 永不为 null；查不到时返回空数组
     */
    public static String[] packagesForUid(Context context, int uid) {
        String[] cached = sCache.get(uid);
        if (cached != null) return cached;

        String[] result = queryFromPm(context, uid);
        // 只缓存非空结果，理由见类注释
        if (result.length > 0) {
            sCache.put(uid, result);
        }
        return result;
    }

    private static String[] queryFromPm(Context context, int uid) {
        if (context == null) return EMPTY;
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) return EMPTY;
            String[] pkgs = pm.getPackagesForUid(uid);
            return pkgs == null ? EMPTY : pkgs;
        } catch (Throwable t) {
            // system_server 还没起来、或者 Binder 事务失败。
            // 返回空数组让上层按「非白名单」处理（保守，宁可多隐藏）。
            return EMPTY;
        }
    }

    /** 数组里是否包含指定包名。 */
    public static boolean contains(String[] packages, String target) {
        if (packages == null || target == null) return false;
        for (String p : packages) {
            if (target.equals(p)) return true;
        }
        return false;
    }

    /**
     * 生成用于日志的可读描述，形如 {@code "10234(com.miui.gallery)"}。
     * 查不到包名时形如 {@code "10234(<unknown>)"}——
     * 这种情况本身就是有用的诊断信息（说明 PackageManager 反查失败了）。
     */
    public static String describe(Context context, int uid) {
        String[] pkgs = packagesForUid(context, uid);
        if (pkgs.length == 0) return uid + "(<unknown>)";
        if (pkgs.length == 1) return uid + "(" + pkgs[0] + ")";
        StringBuilder sb = new StringBuilder().append(uid).append('(');
        for (int i = 0; i < pkgs.length; i++) {
            if (i > 0) sb.append('|');
            sb.append(pkgs[i]);
        }
        return sb.append(')').toString();
    }

    /** 安装/卸载应用后调用，避免缓存里留着过期的 UID→包名 映射。 */
    public static void invalidate() {
        sCache.evictAll();
    }
}
