# Xposed 模块必须 keep 入口类，assets/xposed_init 引用的是硬编码类名
-keep class com.example.mediahide.HookEntry { *; }

# 实现 IXposedHookLoadPackage / IXposedHookZygoteInit 的类都不能被混淆或裁剪
-keep class * implements de.robv.android.xposed.IXposedHookLoadPackage { *; }
-keep class * implements de.robv.android.xposed.IXposedHookZygoteInit { *; }

# Xposed API 本身是 compileOnly，不要试图打包它
-dontwarn de.robv.android.xposed.**
-dontwarn android.app.AndroidAppHelper
