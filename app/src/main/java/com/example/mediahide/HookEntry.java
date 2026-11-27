package com.example.mediahide;

import com.example.mediahide.hook.MediaProviderHook;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed / Xposed 模块入口。
 *
 * <p>类名被硬编码在 {@code app/src/main/assets/xposed_init} 里，
 * 框架启动时读取该文件、反射实例化这里列出的每个类，
 * 然后回调它们实现的 {@code IXposedHook*} 接口。
 * <b>所以这个类名一旦改动，assets/xposed_init 必须同步改</b>，
 * 而且如果开启了代码混淆，必须 keep 住（见 proguard-rules.pro）。
 *
 * <h3>关于 {@code handleLoadPackage} 的调用时机</h3>
 * LSPosed 会对<b>作用域内的每一个应用进程</b>都回调一次，
 * 包括 Android 系统自己的一堆进程。因此第一件事就是按包名过滤，
 * 非目标进程立刻返回——在别的进程里做多余的事既浪费启动时间，
 * 也可能污染人家的类加载。
 *
 * <p>这里没有实现 {@code IXposedHookZygoteInit}：
 * 我们不需要在 zygote 阶段（所有进程 fork 之前）动手脚，
 * 也不需要替换系统资源，只需要在 MediaProvider 这一个进程里挂方法钩子，
 * {@code handleLoadPackage} 的时机已经足够（此时 MediaProvider 的
 * ClassLoader 已经建好，类可以被查找到）。
 */
public class HookEntry implements IXposedHookLoadPackage {

    private static final String TAG = "[MediaHide]";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        // 1) 只处理 MediaProvider 进程，其他进程一律直接返回
        if (!MediaProviderHook.isTargetPackage(lpparam.packageName)) {
            return;
        }

        XposedBridge.log(TAG + " ==================== 模块载入 ====================");
        XposedBridge.log(TAG + " 目标进程: " + lpparam.packageName
                + " | processName=" + lpparam.processName
                + " | isFirstApplication=" + lpparam.isFirstApplication
                + " | appInfo.flags=0x" + Integer.toHexString(
                        lpparam.appInfo != null ? lpparam.appInfo.flags : 0));

        try {
            // 2) 安装查询拦截
            MediaProviderHook.hook(lpparam);
        } catch (Throwable t) {
            // 入口这里必须兜住所有异常：如果让异常抛回框架，
            // LSPosed 会认为模块初始化失败，后续所有 Hook 都不生效，
            // 而用户只能看到一句模糊的报错。打全堆栈便于排查。
            XposedBridge.log(TAG + " Hook 安装失败: " + t);
            XposedBridge.log(t);
        }
    }
}
