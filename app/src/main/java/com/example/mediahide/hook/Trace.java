package com.example.mediahide.hook;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XposedBridge;

/**
 * 诊断日志。
 *
 * <h3>为什么不能复用原来的 logThrottled</h3>
 * 原来那个限流器是「每 500ms 最多一条」，为的是防止一次媒体扫描刷爆
 * LSPosed 的环形日志。但排查「为什么藏不掉」时，我们需要的是<b>一次查询的完整链路</b>：
 * 挂载 → 配置来源 → isNoop → UID/包名 → 黑名单命中 → 路径归一化 → 类型判定 → 剔除结果。
 * 这条链路有七八行，500ms 一条的限流会把中间环节全部丢掉，
 * 用户看到的永远是残缺的几行，根本定位不了断在哪一环。
 *
 * <p>所以这里分成两个通道：
 * <ul>
 *   <li>{@link #v(boolean, String)}：逐环诊断，<b>只在 verboseLog 打开时输出</b>，
 *       限流放宽到每秒 {@value #MAX_PER_SEC} 条——足够看清完整链路，
 *       又不至于把日志冲爆。超限时打一条「本秒已丢弃 N 条」而不是静默丢。</li>
 *   <li>{@link #always(String)}：关键事件（Hook 挂载结果、配置加载、真的剔除了行），
 *       不限流，任何时候都输出。这类事件本身频率就很低。</li>
 * </ul>
 */
public final class Trace {

    private Trace() {}

    public static final String TAG = "[MediaHide]";

    /** verbose 通道每秒上限。一次完整链路约 8 行，够看几十次查询。 */
    private static final int MAX_PER_SEC = 400;

    private static final AtomicLong sWindowStart = new AtomicLong(0);
    private static final AtomicInteger sCount = new AtomicInteger(0);
    private static final AtomicInteger sDropped = new AtomicInteger(0);

    /**
     * 逐环诊断日志。
     *
     * @param enabled 传 {@code cfg.verboseLog}；false 时直接返回，连字符串拼接都不做
     */
    public static void v(boolean enabled, String msg) {
        if (!enabled) return;
        long now = System.currentTimeMillis();
        long window = now / 1000L;
        if (sWindowStart.get() != window) {
            // 换秒了：把上一秒丢弃的条数补报一次，然后重置窗口
            sWindowStart.set(window);
            sCount.set(0);
            int dropped = sDropped.getAndSet(0);
            if (dropped > 0) {
                XposedBridge.log(TAG + " （上一秒 verbose 日志超限，丢弃 " + dropped + " 条）");
            }
        }
        if (sCount.incrementAndGet() > MAX_PER_SEC) {
            sDropped.incrementAndGet();
            return;
        }
        XposedBridge.log(TAG + " " + msg);
    }

    /** 关键事件，不限流。 */
    public static void always(String msg) {
        XposedBridge.log(TAG + " " + msg);
    }

    // ------------------------- 摘要事件限流 -------------------------
    /**
     * 「真的剔除了行」这类摘要事件用的通道：每 200ms 最多一条，
     * 被压掉的条数累计到下一条里。
     *
     * <p>为什么不直接用 {@link #always}：相册滑动时一秒可能发几十次 query，
     * 不限流会把 LSPosed 的环形日志冲掉，反而看不到别的关键信息。
     * 为什么不用 {@link #v} 的窗口：那个通道只在 verboseLog 打开时才输出，
     * 而「已隐藏」这条摘要在关掉 verbose 时也必须能看到，
     * 否则用户无法确认模块到底有没有在工作。
     */
    private static final AtomicLong sEventLastMs = new AtomicLong(0);
    private static final AtomicInteger sEventSuppressed = new AtomicInteger(0);

    public static void event(String msg) {
        long now = System.currentTimeMillis();
        long last = sEventLastMs.get();
        if (now - last < 200L) {
            sEventSuppressed.incrementAndGet();
            return;
        }
        if (!sEventLastMs.compareAndSet(last, now)) {
            // 并发下没抢到就丢弃这一条，不值得为日志再自旋
            return;
        }
        int suppressed = sEventSuppressed.getAndSet(0);
        XposedBridge.log(TAG + " " + msg + (suppressed > 0 ? "（另有 " + suppressed + " 条被限流）" : ""));
    }
}
