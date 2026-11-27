package com.example.mediahide.ui;

/**
 * 应用列表的一行数据。
 *
 * <p>只存「包名 / 应用名 / 是否系统应用」这三个轻量字段，
 * <b>图标不在这里持有</b>——{@code PackageManager.getApplicationIcon()} 要读 APK 资源，
 * 几百个应用一次性全加载会明显卡顿甚至 OOM，所以图标由 Adapter 按需异步加载 + LruCache 缓存。
 */
public final class AppEntry {

    public final String packageName;
    public final String label;

    /**
     * 是否按「系统应用」处理。
     * 判定同时看 {@code FLAG_SYSTEM} 和 {@code FLAG_UPDATED_SYSTEM_APP}：
     * 后者是「出厂自带、但被应用商店更新过」的应用（比如更新过的 Chrome / 相册），
     * 它的 {@code FLAG_SYSTEM} 位会被清掉，只查前者会把这类应用漏成第三方应用。
     */
    public final boolean system;

    public AppEntry(String packageName, String label, boolean system) {
        this.packageName = packageName;
        this.label = label;
        this.system = system;
    }
}
