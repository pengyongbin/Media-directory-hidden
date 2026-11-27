package com.example.mediahide.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import com.example.mediahide.R;
import com.example.mediahide.core.ConfigFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 配置界面。
 *
 * <p>这个类<b>绝对不能引用任何 {@code de.robv.android.xposed.*} 的类</b>，
 * 哪怕是间接引用（比如加载一个 import 了 Xposed API 的工具类）。
 * Xposed API 在 build.gradle 里是 {@code compileOnly}，不会打进 APK，
 * 一旦在模块自己的进程里触发类加载就会抛 {@code NoClassDefFoundError}，
 * 表现为「一点开模块就闪退」。
 *
 * <p>因此本类只依赖 {@link ConfigFile}——那是一个纯 Java + org.json 的类，
 * XSharedPreferences 相关逻辑被隔离在 {@code core.XspSource} 里，
 * 只有 MediaProvider 进程会加载它。
 *
 * <h3>交互模型：纯黑名单</h3>
 * 用户不再手填包名，而是点「选择要隐藏的应用」打开 {@link AppPickerActivity}，
 * 从本机已安装应用列表里勾选。<b>勾中的应用看不到指定目录里的视频，
 * 没勾的一切照常</b>。一个都没勾时，模块对任何应用都不产生影响。
 *
 * <h3>保存到哪</h3>
 * 一次保存会写两处，对应 Hook 侧的两条读取通道：
 * <ol>
 *   <li>{@code getExternalMediaDirs()[0]/config.json}——主通道。
 *       物理位置是 {@code /data/media/<userId>/Android/media/<包名>/config.json}，
 *       MediaProvider 靠 {@code media_rw} GID 能直接读到，
 *       而第三方 App 因为 SELinux 读不到、改不了。</li>
 *   <li>{@code SharedPreferences("hide_config")} 的 {@code "json"} 键——
 *       XSharedPreferences 回退通道。</li>
 * </ol>
 * 写完之后<b>不需要重启 MediaProvider，也不需要重启手机</b>：
 * {@code HideConfig} 有 3 秒的 TTL 缓存 + 文件指纹检测，最多 3 秒自动生效。
 */
public class ConfigActivity extends Activity {

    private static final int REQ_PICK_APPS = 1001;

    private EditText etPaths;
    private CheckBox cbEnabled;
    private CheckBox cbAllowSystem;
    private CheckBox cbResolveId;
    private CheckBox cbFailClosed;
    private CheckBox cbVerbose;
    private TextView tvHideApps;
    private TextView tvStatus;

    /** 黑名单包名集合。由 AppPickerActivity 回填，是保存时写进 hideApps 的唯一来源。 */
    private final Set<String> hideApps = new LinkedHashSet<>();

    /**
     * 旧版白名单，原样带着走。
     * Hook 侧<b>不再用它做任何判定</b>，这里保留只是为了升级时不抹掉用户旧数据。
     */
    private Set<String> legacyWhitelist = new LinkedHashSet<>();

    /** 主配置文件（应用专属外部媒体目录下）。 */
    private File configFile;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_config);

        etPaths = findViewById(R.id.et_paths);
        cbEnabled = findViewById(R.id.cb_enabled);
        cbAllowSystem = findViewById(R.id.cb_allow_system);
        cbResolveId = findViewById(R.id.cb_resolve_id);
        cbFailClosed = findViewById(R.id.cb_fail_closed);
        cbVerbose = findViewById(R.id.cb_verbose);
        tvHideApps = findViewById(R.id.tv_hide_apps);
        tvStatus = findViewById(R.id.tv_status);

        File[] dirs = getExternalMediaDirs();
        configFile = (dirs != null && dirs.length > 0)
                ? new File(dirs[0], ConfigFile.CONFIG_FILE_NAME)
                : null;

        Button pick = findViewById(R.id.btn_pick_apps);
        pick.setOnClickListener(v -> openAppPicker());

        Button save = findViewById(R.id.btn_save);
        save.setOnClickListener(v -> save());

        Button rootCopy = findViewById(R.id.btn_root_copy);
        rootCopy.setOnClickListener(v -> copyToRootPath());

        loadIntoUi();
        refreshHideAppsLabel();
        refreshStatus("");
    }

    // =========================================================================
    // 应用选择
    // =========================================================================

    private void openAppPicker() {
        Intent i = new Intent(this, AppPickerActivity.class);
        i.putExtra(AppPickerActivity.EXTRA_SELECTED, hideApps.toArray(new String[0]));
        startActivityForResult(i, REQ_PICK_APPS);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_APPS || resultCode != RESULT_OK || data == null) return;

        ArrayList<String> picked = data.getStringArrayListExtra(AppPickerActivity.RESULT_SELECTED);
        hideApps.clear();
        if (picked != null) {
            for (String p : picked) {
                if (p != null && !p.trim().isEmpty()) hideApps.add(p.trim());
            }
        }
        refreshHideAppsLabel();
        toast(getString(R.string.toast_apps_picked, hideApps.size()));
    }

    private void refreshHideAppsLabel() {
        if (hideApps.isEmpty()) {
            tvHideApps.setText(R.string.hint_hide_apps_empty);
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(getString(R.string.hide_apps_summary, hideApps.size())).append('\n');
        int n = 0;
        for (String p : hideApps) {
            if (n++ > 0) sb.append('\n');
            sb.append(p);
        }
        tvHideApps.setText(sb.toString());
    }

    // =========================================================================
    // 读 / 写
    // =========================================================================

    /** 把已有配置回填到界面。优先读主文件，读不到再读 SharedPreferences。 */
    private void loadIntoUi() {
        String json = null;
        if (configFile != null) {
            json = ConfigFile.readFile(configFile);
        }
        if (json == null) {
            json = prefs().getString(ConfigFile.KEY_JSON, null);
        }
        if (json == null) return;

        try {
            ConfigFile.Snapshot s = ConfigFile.parse(json, "ui");
            cbEnabled.setChecked(s.enabled);
            cbAllowSystem.setChecked(s.allowSystemUid);
            cbResolveId.setChecked(s.resolveMissingData);
            cbFailClosed.setChecked(s.failClosed);
            cbVerbose.setChecked(s.verboseLog);
            etPaths.setText(join(s.hiddenPaths));
            hideApps.clear();
            hideApps.addAll(s.hideApps);
            legacyWhitelist = new LinkedHashSet<>(s.whitelistPackages);
        } catch (Throwable t) {
            toast(getString(R.string.err_parse_config, t.getMessage()));
        }
    }

    /** 从控件收集字段，构造草稿 → 快照。保存和 root 复制共用这一份，避免两处逻辑漂移。 */
    private ConfigFile.Snapshot collect() {
        ConfigFile.Draft d = new ConfigFile.Draft();
        d.enabled = cbEnabled.isChecked();
        d.caseInsensitive = true;              // 共享存储是 vfat，固定忽略大小写
        d.hiddenPaths = ConfigFile.splitLines(etPaths.getText().toString());
        d.hideApps = new LinkedHashSet<>(hideApps);
        // hiddenTypes 保持默认 ["video"]：当前需求是只隐藏视频，
        // image / audio 作为预留字段留在 JSON 里，需要时手改配置文件即可。
        d.hiddenTypes = new LinkedHashSet<>(java.util.Collections.singletonList(ConfigFile.TYPE_VIDEO));
        d.whitelistPackages = new LinkedHashSet<>(legacyWhitelist);
        d.allowSystemUid = cbAllowSystem.isChecked();
        d.resolveMissingData = cbResolveId.isChecked();
        d.failClosed = cbFailClosed.isChecked();
        d.verboseLog = cbVerbose.isChecked();
        d.source = "ui";
        return d.build();
    }

    private void save() {
        String json;
        try {
            json = ConfigFile.serialize(collect());
        } catch (Throwable t) {
            toast(getString(R.string.err_serialize, t));
            return;
        }

        StringBuilder report = new StringBuilder();

        // ---- 通道 1：应用专属外部媒体目录（MediaProvider 可直接读）----
        if (configFile != null) {
            if (writeFile(configFile, json)) {
                report.append(getString(R.string.report_main_ok, configFile.getAbsolutePath()));
            } else {
                report.append(getString(R.string.report_main_fail, configFile.getAbsolutePath()));
            }
        } else {
            report.append(getString(R.string.report_main_unavailable));
        }

        // ---- 通道 2：SharedPreferences，供 XSharedPreferences 回退 ----
        try {
            prefs().edit().putString(ConfigFile.KEY_JSON, json).apply();
            // 尽量把 xml 文件放开成全局可读。
            // 在 LSPosed 上真正的放权动作是由框架的 root 守护进程完成的
            // （Hook 侧会调 XSharedPreferences.makeWorldReadable()），
            // 这里先做一次 DAC 层的 chmod，能成一点是一点。
            File xml = prefsXmlFile();
            boolean chmod = xml.exists() && xml.setReadable(true, false);
            report.append(getString(R.string.report_prefs_ok, chmod));
        } catch (Throwable t) {
            report.append(getString(R.string.report_prefs_fail, t));
        }

        refreshStatus(report.toString());
        toast(getString(R.string.toast_saved));
    }

    /**
     * 把配置再复制一份到 {@code /data/local/tmp/mediahide/config.json}。
     *
     * <p>这是最后一条兜底通道，用于「模块 App 的目录因为某些 ROM 的
     * 存储策略读不到」的情况。需要 root，会弹出授权框，所以做成单独的按钮，
     * 不混在普通保存流程里。
     *
     * <p>{@code su} 是交互式阻塞调用，必须放到子线程，否则会 ANR。
     */
    private void copyToRootPath() {
        final String json;
        try {
            json = ConfigFile.serialize(collect());
        } catch (Throwable t) {
            toast(getString(R.string.err_serialize, t));
            return;
        }

        new Thread(() -> {
            final String result = execSu(json);
            runOnUiThread(() -> refreshStatus(result));
        }, "mediahide-root-copy").start();
    }

    /**
     * 通过 {@code su} 的标准输入喂一段 heredoc 进去写文件。
     *
     * <p>不用 {@code su -c "echo '...json...' > file"}：
     * JSON 里有引号、花括号和换行，拼进 shell 命令字符串极易被转义搞坏，
     * 也存在命令注入面。走 stdin + 带引号的 heredoc（{@code <<'EOF'}，
     * 引号能禁止 shell 对内容做任何展开）是最稳的写法。
     */
    private String execSu(String json) {
        String target = ConfigFile.TMP_CONFIG_PATH;
        Process p = null;
        try {
            p = new ProcessBuilder("su").redirectErrorStream(true).start();
            OutputStream os = p.getOutputStream();
            String script = "mkdir -p " + new File(target).getParent() + "\n"
                    + "cat > " + target + " <<'MEDIAHIDE_CFG_EOF'\n"
                    + json + "\n"
                    + "MEDIAHIDE_CFG_EOF\n"
                    + "chmod 644 " + target + "\n"
                    + "ls -lZ " + target + "\n"
                    + "exit\n";
            os.write(script.getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();

            byte[] buf = new byte[4096];
            StringBuilder out = new StringBuilder();
            int n;
            while ((n = p.getInputStream().read(buf)) > 0) {
                out.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
            int code = p.waitFor();
            return getString(R.string.report_su_result, code, out.toString());
        } catch (Throwable t) {
            return getString(R.string.report_su_fail, t);
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    // =========================================================================
    // 工具
    // =========================================================================

    private SharedPreferences prefs() {
        return getSharedPreferences(ConfigFile.PREFS_NAME, MODE_PRIVATE);
    }

    /**
     * prefs 对应的 xml 文件路径。
     * 注意：Context.getSharedPreferencesPath(String) 是 @hide 方法，公开 SDK 编译不到，
     * 这里按应用私有目录下 shared_prefs/<name>.xml 的固定布局拼出 File，仅用于诊断展示与 chmod。
     */
    private File prefsXmlFile() {
        return new File(new File(getFilesDir().getParentFile(), "shared_prefs"),
                ConfigFile.PREFS_NAME + ".xml");
    }

    private static boolean writeFile(File file, String content) {
        FileOutputStream fos = null;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                return false;
            }
            fos = new FileOutputStream(file, false);
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            // fsync 一下，避免掉电/进程被杀导致文件内容不完整
            fos.getFD().sync();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (fos != null) {
                try { fos.close(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * 拼装底部诊断区文本。
     *
     * <p>文案全部走 strings.xml，但<b>输出内容与原来逐字节一致</b>——
     * 这块诊断输出是排查「藏不掉」的依据，属于既有行为，不能因为资源化而改变。
     * 带前后导空格的字符串资源用双引号包住，避免 AAPT 裁掉空白。
     */
    private void refreshStatus(String report) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        StringBuilder sb = new StringBuilder();
        if (report != null && !report.isEmpty()) {
            sb.append(report).append('\n');
        }
        sb.append(getString(R.string.status_header_candidates));
        sb.append(ConfigFile.describeCandidates());
        sb.append(getString(R.string.status_header_prefs));
        try {
            File xml = prefsXmlFile();
            sb.append(xml.getAbsolutePath());
            if (xml.isFile()) {
                sb.append(getString(R.string.status_prefs_exists,
                        xml.length(), fmt.format(new Date(xml.lastModified())), xml.canRead()));
            } else {
                sb.append(getString(R.string.status_prefs_missing));
            }
        } catch (Throwable t) {
            sb.append(getString(R.string.status_prefs_error, t));
        }
        sb.append(getString(R.string.status_tip_ttl));
        sb.append(getString(R.string.status_tip_debug1));
        sb.append(getString(R.string.status_tip_debug2));
        tvStatus.setText(sb.toString());
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }
}
