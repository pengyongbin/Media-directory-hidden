# Media-directory-hidden
# MediaFolderHide（com.example.mediahide）  一个面向 Android 11+ 的 LSPosed / Xposed 模块，Hook mainline MediaProvider （com.android.providers.media.module），在 MediaStore 查询结果返回给调用方之前， 把指定目录内的视频行剔除。  采用纯黑名单模型：在本机应用列表里勾选要隐藏的 App，只有被勾选的那些看不到 这些视频；未勾选的应用一律照常读取，同目录的图片、音频也保留可见。一个都没勾时， 模块对任何应用都不生效。
