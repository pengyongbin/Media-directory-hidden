# MediaFolderHide — MediaProvider 视频隐藏模块（LSPosed）

Hook `com.android.providers.media.module`（Android 11+ 的 mainline MediaProvider），
在 `MediaStore` 查询结果返回给调用方之前，把**指定目录里的视频**剔除掉。

## 交互模型：纯黑名单（不是白名单，别理解反）

```
用户在界面里从本机应用列表勾选「要隐藏哪些软件」 → hideApps

调用方包名命中 hideApps  → 剔除 hiddenPaths 目录内、类型为 video 的行
未命中 hideApps          → 原样返回 Cursor，一行都不动
```

**默认所有 App 都不受影响。** 只有被勾选的那些 App 看不到指定目录里的视频；
同目录的图片、音频对它们也依然可见。一个都没勾时，模块对任何应用都不产生作用。

身份识别：`Binder.getCallingUid()` → `PackageManager.getPackagesForUid()` 反查包名。
不用 `getCallingPackage()`（客户端自报、可伪造）。共享 UID 下任意一个包名命中即算命中。

---

## 1. 目录结构

```
.
├── settings.gradle                     # 仓库声明（阿里云/腾讯云镜像 + 官方兜底）
├── build.gradle                        # 根工程，只声明 AGP 版本
├── gradle.properties
├── gradle/wrapper/                     # wrapper 已生成
└── app/
    ├── build.gradle                    # compileOnly xposed:api:82 + recyclerview
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml         # xposedmodule / xposedscope / QUERY_ALL_PACKAGES
        ├── assets/xposed_init          # com.example.mediahide.HookEntry
        ├── res/{values,layout}/...
        └── java/com/example/mediahide/
            ├── HookEntry.java          # IXposedHookLoadPackage 入口
            ├── core/
            │   ├── ConfigFile.java     # 配置数据结构 + JSON 读写（无 Xposed 依赖）
            │   ├── HideConfig.java     # 分层加载 + TTL/指纹缓存 + 候选路径可读性自检
            │   ├── XspSource.java      # XSharedPreferences 通道（隔离，避免 App 侧类加载失败）
            │   ├── PathMatcher.java    # 路径归一化 + 目录级前缀匹配
            │   └── CursorFilter.java   # 目录 AND 类型 双重判定 + MatrixCursor 重建
            ├── hook/
            │   ├── MediaProviderHook.java  # Hook 安装、黑名单判定、_id 反查
            │   ├── CallerIdentity.java     # Binder UID → PackageManager 包名（带 LruCache）
            │   └── Trace.java              # 逐环诊断日志 / 摘要事件限流
            └── ui/
                ├── ConfigActivity.java     # 主配置界面
                ├── AppPickerActivity.java  # 应用多选列表
                ├── AppListAdapter.java     # RecyclerView Adapter（异步图标）
                └── AppEntry.java           # 列表行模型
```

## 2. 构建

需要 JDK 17 + Android SDK（compileSdk 34，build-tools 34.0.0）。

本机环境（已就绪）：

| 组件 | 路径 / 版本 |
|---|---|
| JDK | Temurin 17.0.21.1，`D:\env\jdk17`（已写入用户级 `JAVA_HOME`） |
| Android SDK | `D:\sdk`（platforms `android-34`、build-tools `34.0.0`、platform-tools），已写入 `ANDROID_HOME` |
| Gradle | 8.7，wrapper 已生成（`gradlew.bat`），distribution 走腾讯镜像 |
| 本地配置 | `local.properties` 里 `sdk.dir=D:\\sdk`（已被 `.gitignore` 忽略） |

```bash
# 在工程根目录直接用 wrapper 编译（无需单独装 gradle）
./gradlew :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

> 关键点：`de.robv.android.xposed:api:82` 必须是 `compileOnly`。
> 打进 APK 会和框架注入的实现冲突，导致模块加载即失败。
> 唯一的运行时依赖是 `androidx.recyclerview:recyclerview:1.3.2`（应用选择列表用）。

> 备注：工程路径含中文目录名，已在 `gradle.properties` 里加
> `android.overridePathCheck=true` 关闭 AGP 的非 ASCII 路径检查；
> `settings.gradle` 已配置阿里云/腾讯云镜像加速依赖下载，官方仓库兜底。

## 3. 安装与启用

### 下载地址

预编译好的 `app-debug.apk`（也可按第 2 节在本地自行编译）：

- **夸克网盘**：https://pan.quark.cn/s/8507b69534e4?pwd=TA6B
  - 提取码：`TA6B`
  - 复制链接后打开「夸克 APP」即可获取。
- **GitHub Actions 产物**：在 [Actions 页面](https://github.com/pengyongbin/Media-directory-hidden/actions) 最新一次运行记录的 Artifacts 区下载 `app-debug-apk`。

1. 安装 APK。
2. 打开 **LSPosed 管理器 → 模块 → 媒体目录隐藏 → 启用**。
3. **作用域**里勾选 `MediaProvider`（包名 `com.android.providers.media.module`）。
   清单里已经写了 `xposedscope` 元数据，LSPosed 会自动预勾选。
4. **重启手机**。MediaProvider 是开机关键进程，必须重启才能让 Hook 生效
   （`adb shell killall com.android.providers.media.module` 也可以，但开机首帧的查询会漏）。
5. 打开模块 App：
   - 勾「启用隐藏」
   - 填隐藏目录，例如 `/storage/emulated/0/SecretFolder`
   - 点「选择要隐藏的应用…」，勾选目标相册
   - 点「保存并写入配置」

配置修改**不需要再重启**——`HideConfig` 有 3 秒 TTL + 文件指纹检测，最多 3 秒生效。

> ⚠️ **从旧版升级注意**：旧版的 `whitelistPackages` 已不再参与判定（仅作兼容保留在 JSON 里）。
> 升级后必须重新在界面里勾选黑名单应用，否则 `hideApps` 为空 → `isNoop()=true` → 什么都不隐藏。
> 这是语义反转的必然结果，不是 bug。

## 4. 应用选择界面

- 数据源 `PackageManager.getInstalledApplications(0)`，每行显示图标 + 应用名 + 包名，
  按应用名排序（中文用 `Collator` 走拼音序而不是 Unicode 码点序）。
- 图标异步加载（LruCache + 两线程池），回到主线程时校验 ViewHolder 是否已被复用，避免贴错图。
- **「显示系统应用」开关，默认关闭**：
  - 关闭时过滤掉 `FLAG_SYSTEM` **和 `FLAG_UPDATED_SYSTEM_APP`** 的应用
    （后者是「出厂自带但被商店更新过」的应用，`FLAG_SYSTEM` 位会被清掉，只查前者会漏判）；
  - 打开后显示全部，系统应用在名称后标注「（系统）」；
  - 切换开关即时刷新列表。
- **勾选状态与「显示哪些行」严格解耦**：`selected` 集合只被勾选动作修改，过滤开关碰不到它。
  已勾选但被过滤隐藏的应用（含已卸载的）会出现在**列表顶部**的
  「以下应用已勾选进黑名单，但被开关过滤隐藏」分组里，随时可取消。
  放顶部而不是底部，是因为几百个应用滚到底才能取消一个误选项体验太差。
- 点确定返回完整的 `selected`，写回 `hideApps`，复用主界面同一套保存逻辑
  （同时写主配置文件和 SharedPreferences）。

**包可见性坑**：targetSdk 34 下 `getInstalledApplications()` 默认只返回极少数应用。
清单已声明 `android.permission.QUERY_ALL_PACKAGES`。本模块侧载、不走 Play 审核，
用这个权限没有合规问题。如果列表仍然异常空，界面会直接提示
「只读到 N 个应用，可能是包可见性受限」，而不是让用户对着空列表发懵。

## 5. 配置文件

### 5.1 放在哪（这是本模块最重要的工程决策）

Hook 代码跑在 MediaProvider 进程里，它**读不到**本模块 App 的 `/data/data/...`
（SELinux 的 `app_data_file` 跨应用隔离）。所以采用分层回退：

| 优先级 | 路径 | 说明 |
|---|---|---|
| 1 | `/data/media/<userId>/Android/media/com.example.mediahide/config.json` | **主通道**。共享存储的下层真实路径，即 `getExternalMediaDirs()` 的物理位置。MediaProvider 通过 `WRITE_MEDIA_STORAGE` 拿到 `media_rw` 这个 supplementary GID（见 AOSP `frameworks/base/data/etc/platform.xml` 的权限→GID 映射），可以绕过 FUSE 直接读。而第三方 App 的 SELinux 域对 `media_rw_data_file` 没有任何访问权——**别的 App 既看不到也改不了这份黑名单**，否则任意 App 都能把自己从黑名单里摘出去。写入侧不需要任何存储权限，也不依赖 FUSE 就绪，开机早期可用。 |
| 2 | `/storage/emulated/<userId>/Android/media/com.example.mediahide/config.json` | 同一文件的 FUSE 视图，兜底。 |
| 3 | `XSharedPreferences("com.example.mediahide", "hide_config")` 的 `json` 键 | 经典 Xposed 通道。Android 9+ 上依赖 LSPosed 的 root 守护进程放宽 DAC/SELinux，成功率与 ROM 强相关，日志里会打印真实结果。 |
| 4 | `/data/local/tmp/mediahide/config.json` | root 手动通道，界面里有单独按钮写入。 |

模块 App 每次保存会同时写 1 和 3。生效的是哪一层，日志里会明确打印：

```
[MediaHide] 配置已加载 ← file:/data/media/0/Android/media/com.example.mediahide/config.json | enabled=true | hiddenPaths=[...] | hiddenTypes=[video] | hideApps=[...] | isNoop=false
```

### 5.2 JSON 格式

```json
{
  "enabled": true,
  "caseInsensitive": true,
  "hiddenPaths": [
    "/storage/emulated/0/SecretFolder",
    "/sdcard/DCIM/Private"
  ],
  "hideApps": [
    "com.miui.gallery",
    "com.google.android.apps.photos"
  ],
  "hiddenTypes": ["video"],
  "whitelistPackages": [],
  "allowSystemUid": true,
  "resolveMissingData": true,
  "failClosed": false,
  "verboseLog": false
}
```

| 字段 | 默认 | 含义 |
|---|---|---|
| `enabled` | `false` | 总开关。关掉时 Hook 侧只做一次 volatile 读就返回。 |
| `caseInsensitive` | `true` | 共享存储底层是 vfat，大小写不敏感，一般别改。 |
| `hiddenPaths` | `[]` | 生效目录。支持 `/sdcard`、`/storage/self/primary`、`/mnt/user/0/...`、`/data/media/0/...` 等等价写法，会统一归一化。 |
| `hideApps` | `[]` | **黑名单**，界面勾选产生。为空则整体不生效。共享 UID 下任意一个包命中即算命中。 |
| `hiddenTypes` | `["video"]` | 要隐藏的类型。预留 `"image"` / `"audio"`，界面暂不暴露，需要时手改 JSON。 |
| `whitelistPackages` | `[]` | 旧字段，**仅兼容保留，不参与任何判定**。原样round-trip，升级时不抹掉用户旧数据。 |
| `allowSystemUid` | `true` | 是否放行 UID 1000。默认放行，因为壁纸、系统图库选择器、存储统计都走它。 |
| `resolveMissingData` | `true` | 投影缺列时是否用 `_id` 批量回查路径与类型。关掉可彻底避免对 MediaProvider 的重入调用。 |
| `failClosed` | `false` | 判不出路径时全丢还是全放。默认 fail-open。**只影响已命中黑名单的调用方**。 |
| `verboseLog` | `false` | 逐环诊断日志。排查完记得关。 |

`isNoop()` 短路条件（四个缺一不可）：`enabled` 为真、`hiddenPaths` 非空、
**`hideApps` 非空**、`hiddenTypes` 非空。

始终无条件放行：MediaProvider 自身（媒体扫描必须能写库）、root(0)、shell(2000)、本模块，
以及**反查不到包名的调用方**——黑名单语义下「不确定就不动手」，这跟白名单语义正好相反。

## 6. 隐藏范围与类型判定

一行被剔除必须**同时**满足：

```
PathMatcher.isHidden(_data) == true   &&   cfg.isTypeHidden(类型) == true
```

类型判定优先级：

1. `mime_type` 列，以 `video/` 开头 → 视频；`image/` → 图片；`audio/` → 音频
2. `media_type` 列，`MEDIA_TYPE_VIDEO == 3`
   （`CursorFilter.MediaType` 的常量值与 `MediaStore.Files.FileColumns.MEDIA_TYPE_*` 对齐，可直接用）
3. 两列都缺 → 走 `_id` 批量反查，一次把 `_data` / `mime_type` / `media_type` 三列都查回来

**类型判不出来（UNKNOWN）时一律保留**——宁可漏藏一个视频，也不能把同目录的图片误删，
那会让用户以为照片丢了。

反查只在需要时才做：路径不在隐藏目录里的行连类型都不判，直接跳过。
一次几千行的相册查询通常只需反查几十行。

## 7. 工作原理

```
App → ContentResolver.query(MediaStore...)
        │ Binder 跨进程
        ▼
MediaProvider 进程：ContentProvider.Transport.query(callingPkg, uri, ...)
        │ 同进程直接 Java 调用
        ▼
MediaProvider.query(uri, projection, queryArgs, signal)     ← Hook 点 1
        ▼
MediaProvider.queryInternal(...)                            ← Hook 点 2
        ▼
SQLiteQueryBuilder → Cursor
        ▲
        └── afterHookedMethod：
              ① 取 before 阶段缓存的 Binder.getCallingUid()
              ② PackageManager.getPackagesForUid(uid) 反查包名
              ③ 未命中黑名单 → 原样返回，一行不动
              ④ 命中黑名单 → 遍历 Cursor，「目录命中 AND 类型命中」的行剔除，
                 重建 MatrixCursor 后 param.setResult(...)
```

## 8. 排查「完全藏不掉」

打开「输出详细日志」，重启，然后看 LSPosed 日志（`adb logcat | grep MediaHide`）。
链路每一环都有输出，断在哪一环一眼可见。

### 8.1 启动阶段（不需要任何 query 发生）

```
[MediaHide] 找到目标类 com.android.providers.media.MediaProvider | 父类=... | classLoader=...
[MediaHide] 已挂载 MediaProvider.query(Uri, String[], Bundle, CancellationSignal)
[MediaHide] 已挂载 MediaProvider.queryInternal(Uri, String[], Bundle, CancellationSignal, boolean)
[MediaHide] Hook 安装完成，共 2 个方法，selfUid=10xxx
[MediaHide] 配置文件候选路径可读性自检:
  /data/media/0/Android/media/com.example.mediahide/config.json
      exists=true isFile=true canRead=true size=412B
  ...
[MediaHide] 启动配置自检 ← file:/data/media/0/...
[MediaHide]   enabled=true | hiddenPaths=[...] | hiddenTypes=[video] | hideApps=[...]
```

| 看到什么 | 说明 | 怎么修 |
|---|---|---|
| 完全没有 `[MediaHide]` | 模块没被加载 | LSPosed 里模块是否启用、作用域是否勾了 MediaProvider、是否重启过 |
| `找不到 com.android.providers.media.MediaProvider` | ROM 改了类名 | 按日志里的实际类名改 `CLASS_MEDIA_PROVIDER` |
| `没有匹配到任何 query 方法` | 实现结构不同 | 日志会列出全部返回 Cursor 的方法签名，据此调整 `HOOK_METHOD_NAMES`。已内置向父类查找的兜底 |
| `exists=false` | 模块 App 没写进来 | 在界面点过「保存」没有？多用户/工作资料场景 userId 是不是不是 0？ |
| **`exists=true canRead=false`** | **文件在但 MediaProvider 没权限读** | DAC 属主/属组不匹配或 SELinux 拒绝。用界面上的「复制到 root 兜底路径」按钮走 `/data/local/tmp` 通道 |
| `启动配置自检 ← builtin-default` | 所有通道都没读到 | 同上，看候选路径自检表 |
| `⚠ isNoop=true` | 配置读到了但不生效 | 日志逐项列出 `enabled` / 目录数 / **黑名单数** / 类型数，缺哪个补哪个。**从旧版升级后黑名单数=0 是最常见的情况** |

### 8.2 每次 query（verboseLog 打开时）

```
① 配置 source=... enabled=true hiddenPaths=[...] hiddenTypes=[video] hideApps=[...]
② isNoop=false，进入身份判定 uri=content://media/external/video/media
③ 身份 uid=10234 pkgs=[com.miui.gallery] context=ok
④ 黑名单判定 → 拦截（命中黑名单: com.miui.gallery）
  ├ 列: data=3 relative_path=-1 _id=0 mime_type=5 media_type=6 | 总行数=128 | 可反查=true
  │ 行0 目录命中 path=/storage/emulated/0/secretfolder/a.mp4 类型=视频 → 剔除
  │ 行1 目录命中 path=/storage/emulated/0/secretfolder/b.jpg 类型=图片 → 保留
  ├ 需反查 12 行（volume=external）
  ├ 反查返回 12/12 行
⑤ 过滤统计 总行=128 目录命中=20 视频=14 图片=5 音频=1 未知=0 反查=12(返回12) 剔除=14
[MediaHide] 已隐藏 caller=10234(com.miui.gallery) uri=... 剔除 14/128 行
```

| 断在哪 | 含义 |
|---|---|
| 只有 ① ②，没有 ③ | `isNoop=true`，看 ② 里四个值哪个缺 |
| ③ `pkgs=[]` | PackageManager 反查失败 → 按放行处理。检查是否同时出现 `context=null` |
| ④ `放行（未命中黑名单）` | 勾选的包名和实际调用方不一致。共享 UID 的话看 `pkgs=[a\|b]` 里有没有你勾的那个 |
| ④ `放行（system_server 且 allowSystemUid=true）` | 该相册跑在 UID 1000 下。关掉「放行 system_server」再试 |
| ⑤ `目录命中=0` | 路径归一化后没匹配上。对比日志里的 `path=` 和你填的 `hiddenPaths` |
| ⑤ `视频=0 未知=N` | 类型判不出来。看 `mime_type` / `media_type` 列下标是不是 -1，反查是否返回 |
| ⑤ `剔除=0` 但目录命中>0 | 命中的都是图片/音频，符合「只隐藏视频」的预期 |

诊断日志分两个通道：逐环诊断（`Trace.v`）只在 `verboseLog` 打开时输出，
限流放宽到每秒 400 条，够看清完整链路；「已隐藏」摘要（`Trace.event`）
任何时候都输出，每 200ms 一条并把被压掉的条数累计带出，
保证关掉 verbose 也能确认模块在工作。

### 8.3 验证时的坑

> ⚠️ **别用 `adb shell content query --uri content://media/external/video/media` 验证。**
> 它的调用方 UID 是 2000（shell），模块设计上无条件放行 shell 以便调试，
> 所以你永远能看到全部内容。**必须用一个已勾选进黑名单的真实 App 来验证。**

建议流程：

1. 隐藏目录填 `/storage/emulated/0/SecretFolder`，放几个 `.mp4` 和几个 `.jpg` 进去。
2. 黑名单先只勾一个第三方相册，`verboseLog=true`，保存，重启。
3. 打开该相册 → 视频消失、图片仍在；日志出现 `已隐藏 ... 剔除 N/M 行`。
4. 打开一个**没勾**的相册 → 视频图片全在；日志出现 `④ 黑名单判定 → 放行（未命中黑名单）`。
5. 把第一个相册从黑名单取消，保存，等 3 秒，重进 → 视频回来了。

## 9. 必须守住的工程约束（改代码时别回退）

- Xposed API 保持 `compileOnly 'de.robv.android.xposed:api:82'`，不打进 APK。
- **UID 必须在 `beforeHookedMethod` 抓取**：MediaProvider 内部会 `clearCallingIdentity()`，
  `after` 再取会变成它自己，导致全部误判放行。
- 同时挂 `query` 和 `queryInternal`，ThreadLocal 嵌套计数只在最外层过滤一遍；
  `_id` 反查也包在同一计数里防自过滤。
- 不硬编码方法签名：反射取同名重载，按「返回 Cursor + 参数含 Uri + 非 static」筛选。
  （api-82 的 `XposedHelpers` **没有** `findMethodsByExactName`，用 `getDeclaredMethods()`。）
- 原样返回原始 Cursor 前 `moveToPosition(-1)`；重建 MatrixCursor 后 `close()` 原始 Cursor；
  `copyRow` 用 `getType()` 分派列类型，不能一律 `getString`。
- `ConfigActivity` / `AppPickerActivity` / `AppListAdapter` 绝不引用 `de.robv.android.xposed.*`
  （compileOnly，App 进程会 `NoClassDefFoundError`）；XSP 逻辑隔离在 `XspSource`。
- `afterHookedMethod` 吞掉所有异常，不能让 MediaProvider 崩溃。

## 10. 已知局限（务必阅读，不承诺解决）

这个模块**只拦 MediaStore 查询**，它不是一个完整的隐藏/加密方案：

1. **不拦直接文件 IO。** 持有 `MANAGE_EXTERNAL_STORAGE`（「所有文件访问权限」）的 App、
   文件管理器、以及通过 SAF（`ACTION_OPEN_DOCUMENT_TREE`）拿到授权的 App，
   可以直接 `new File("/storage/emulated/0/SecretFolder").listFiles()`，
   完全不经过 MediaProvider，本模块看不到也拦不住。
2. **不拦 `openFile` / `openTypedAssetFile`。** 如果某个 App 已经缓存了 `_id` 或
   `content://media/external/video/media/123` 这样的 URI，它仍然能打开这个文件。
   要堵这个口子需要额外 Hook `MediaProvider.openFile*` 并做同样的黑名单判定
   —— 本模块没有实现，是一个明确的扩展点。
3. **不拦 `insert` / `update` / `delete`。**
4. **MIUI/小米相册有自己的本地索引数据库。** 它虽然从 MediaStore 取数，
   但会缓存到私有 DB 里。生效后可能要等它下次同步，或者
   `设置 → 应用管理 → 相册 → 清除数据` 才会立刻消失。
5. **已生成的缩略图还在。** `.thumbnails` / `.thumbdata` 下的缓存文件不会被本模块清理，
   需要手动删或者让相册重建缓存。
6. **默认 fail-open。** 判定链路出问题时选择放行而不是丢弃，
   优先保证相册不会莫名变空白。要隐私优先就把 `failClosed` 打开。
7. **类型 UNKNOWN 时保留。** 判不出类型的行不剔除，避免误删同目录图片。

如果目标是「真正不让别人看到」，正确做法是加密容器
（如系统自带的隐私保险箱、Cryptomator、或自建加密目录），
本模块解决的是「不出现在指定 App 的媒体列表里」这个具体场景。

另外，一个更轻量的替代方案是在目录里放一个空的 `.nomedia` 文件——
它能让 MediaProvider 干脆不把这个目录扫进库。区别是：`.nomedia` 对所有应用一视同仁，
无法做「只针对黑名单应用隐藏」，而且已经入库的条目要等重新扫描才会消失。
