package com.example.mediahide.core;

import java.io.File;

import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;

/**
 * XSharedPreferences 回退通道。
 *
 * <p><b>为什么要单独拆一个类：</b>ART 的类校验（verification）是按类进行的，
 * 只要 {@link HideConfig} 的方法体里出现 {@code XSharedPreferences}，
 * 在<b>模块自己的 App 进程</b>里加载 {@link HideConfig} 时就会因为找不到
 * {@code de.robv.android.xposed.*} 而抛 {@code NoClassDefFoundError}
 * （Xposed API 是 {@code compileOnly}，不会被打进 APK）。
 * 把它隔离到这个类里，ConfigActivity 只要不碰这个类就不会触发加载。
 *
 * <h3>关于 LSPosed 上 XSharedPreferences 能不能用</h3>
 * Android 9 以后 SELinux 禁止应用跨包读 {@code app_data_file}，
 * 经典 Xposed 的「把 prefs 文件 chmod 成 0666」做法在 DAC 层面可行、
 * 在 MAC（SELinux）层面会被拒。LSPosed 的实现里
 * {@link XSharedPreferences#makeWorldReadable()} 会走它自己的 root 守护进程
 * 去放宽权限，所以在 LSPosed 上通常是可用的，但结果与 ROM/框架版本强相关。
 *
 * <p>因此这里<b>不假设它一定成功</b>：每次都记录 {@code canRead()} 的结果，
 * 读不到就安静地让上层回退到 {@code /data/media} 方案。
 * 这也是为什么 {@link ConfigFile} 把文件方案排在 XSharedPreferences 前面。
 */
final class XspSource {

    private XspSource() {}

    /** 上一次 canRead() 的结果，用于诊断日志去重，避免每次 query 都刷一行。 */
    private static volatile Boolean sLastReadable = null;

    /**
     * 尝试从模块的 SharedPreferences 读配置。
     *
     * @return 成功返回快照；读不到或解析失败返回 null
     */
    static ConfigFile.Snapshot load() {
        try {
            XSharedPreferences xsp =
                    new XSharedPreferences(ConfigFile.MODULE_PACKAGE, ConfigFile.PREFS_NAME);

            // LSPosed 专用：请框架的 root 守护进程把文件放开成全局可读。
            // 在非 LSPosed 环境这是个 no-op，返回 false，不影响后续流程。
            boolean made = false;
            try {
                made = xsp.makeWorldReadable();
            } catch (Throwable ignored) {
                // 老版本 API 没有这个方法或者抛异常，忽略
            }

            xsp.reload();

            // api-82 的 XSharedPreferences 没有公开 canRead()，这里用底层 xml 文件是否可读做诊断。
            File xmlFile = new File("/data/data/" + ConfigFile.MODULE_PACKAGE
                    + "/shared_prefs/" + ConfigFile.PREFS_NAME + ".xml");
            boolean readable = xmlFile.exists() && xmlFile.canRead();

            if (!Boolean.valueOf(readable).equals(sLastReadable)) {
                sLastReadable = readable;
                XposedBridge.log("[MediaHide] XSharedPreferences readable=" + readable
                        + " makeWorldReadable=" + made
                        + " file=" + xmlFile.getAbsolutePath()
                        + " exists=" + xmlFile.exists() + " canRead=" + xmlFile.canRead());
            }

            if (!readable) return null;

            // 模块 App 会把完整 JSON 原样塞进 "json" 这个 key，
            // 这样 XSharedPreferences 通道和文件通道的语义完全一致，
            // 不用维护两套解析逻辑。
            String json = xsp.getString(ConfigFile.KEY_JSON, null);
            if (json == null || json.isEmpty()) return null;

            return ConfigFile.parse(json, "XSharedPreferences(" + ConfigFile.MODULE_PACKAGE + "/"
                    + ConfigFile.PREFS_NAME + ")");
        } catch (Throwable t) {
            XposedBridge.log("[MediaHide] XSharedPreferences 读取失败: " + t);
            return null;
        }
    }
}
