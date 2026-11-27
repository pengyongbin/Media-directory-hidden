package com.example.mediahide.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.example.mediahide.R;
import com.example.mediahide.core.ConfigFile;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 「选择要隐藏的应用」多选界面。
 *
 * <h3>这是黑名单，不是白名单</h3>
 * 勾中的应用<b>看不到</b>指定目录里的视频；没勾的一切照常。
 * 所以初始状态应该是「一个都没勾」，而不是「全都勾上」。
 *
 * <h3>勾选状态与「显示哪些行」严格解耦</h3>
 * {@link #selected} 是唯一的真相来源，它<b>只</b>被用户的勾选动作修改。
 * 「显示系统应用」开关和搜索关键词都只影响 {@link #refresh()} 里算出来的
 * {@code visible} 列表，绝不动 {@code selected}。这样：
 * <ul>
 *   <li>勾了一个系统应用 → 关掉开关 → 它从正常列表消失，但仍在 {@code selected} 里；</li>
 *   <li>勾了一个应用 → 搜别的关键词 → 它同样只是暂时不显示，不会被取消；</li>
 *   <li>这些「已选但当前显示不出来」的包名会出现在列表顶部的分组里，随时可以取消；</li>
 *   <li>点确定返回的是完整的 {@code selected}，不会因为暂时不显示就丢掉。</li>
 * </ul>
 *
 * <h3>搜索规则</h3>
 * 应用名 {@code label} 或包名 {@code packageName} 的 <b>contains 子串匹配</b>，
 * 两侧都 {@code toLowerCase(Locale.ROOT)} 后比较，即忽略大小写。
 * 关键词先 {@code trim()}，为空时显示全部。
 * 与「显示系统应用」开关<b>叠加</b>生效：先按 showSystem 过滤，再按关键词过滤。
 * 不做拼音首字母匹配——那需要引第三方库，本工程不允许新增依赖。
 *
 * <h3>包可见性（targetSdk 34 的坑）</h3>
 * Android 11+ 起 {@code getInstalledApplications()} 受包可见性限制，
 * 默认只能看到极少数应用。清单里声明了
 * {@code android.permission.QUERY_ALL_PACKAGES} 才能拿到完整列表。
 * 本模块是侧载的 Xposed 模块，不走 Play 审核，用这个权限没有合规问题。
 * 如果拿到的应用数异常少，界面会直接提示，而不是让用户对着一个空列表发懵。
 *
 * <p>本类同样<b>不引用任何 Xposed API</b>，理由见 {@link ConfigActivity} 类注释。
 */
public class AppPickerActivity extends Activity {

    /** 入参：当前已选的包名数组。 */
    public static final String EXTRA_SELECTED = "selected";
    /** 返回值：用户确认后的完整包名数组。 */
    public static final String RESULT_SELECTED = "selected";

    /** 唯一的真相来源。只被勾选动作修改，过滤开关和搜索都碰不到它。 */
    private final Set<String> selected = new LinkedHashSet<>();

    private List<AppEntry> all = new ArrayList<>();
    private boolean showSystem = false;
    private boolean loaded = false;

    /** 已 trim + 转小写的搜索关键词。空串表示不过滤。 */
    private String keyword = "";

    private AppListAdapter adapter;
    private TextView tvSummary;
    private TextView tvEmpty;
    private CheckBox cbShowSystem;
    private EditText etSearch;
    private ImageButton btnClear;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_app_picker);
        setTitle(R.string.picker_title);

        String[] initial = getIntent().getStringArrayExtra(EXTRA_SELECTED);
        if (initial != null) {
            for (String p : initial) {
                if (p != null && !p.trim().isEmpty()) selected.add(p.trim());
            }
        }

        tvSummary = findViewById(R.id.tv_picker_summary);
        tvEmpty = findViewById(R.id.tv_empty);
        cbShowSystem = findViewById(R.id.cb_show_system);
        etSearch = findViewById(R.id.et_search);
        btnClear = findViewById(R.id.btn_search_clear);
        RecyclerView rv = findViewById(R.id.rv_apps);
        rv.setLayoutManager(new LinearLayoutManager(this));

        adapter = new AppListAdapter(getPackageManager(), selected, this::onToggle);
        rv.setAdapter(adapter);

        // 默认关闭：只看第三方应用
        cbShowSystem.setChecked(false);
        cbShowSystem.setOnCheckedChangeListener((b, isChecked) -> {
            showSystem = isChecked;
            refresh();
        });

        // 输入即刷新。afterTextChanged 里拿到的是最终文本，
        // 比 onTextChanged 更适合做过滤（后者在文本替换中途也会回调）。
        etSearch.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                keyword = s.toString().trim().toLowerCase(Locale.ROOT);
                btnClear.setVisibility(keyword.isEmpty() ? View.GONE : View.VISIBLE);
                refresh();
            }
        });

        btnClear.setOnClickListener(v -> etSearch.setText(""));

        Button ok = findViewById(R.id.btn_picker_ok);
        ok.setOnClickListener(v -> {
            Intent data = new Intent();
            data.putStringArrayListExtra(RESULT_SELECTED, new ArrayList<>(selected));
            setResult(RESULT_OK, data);
            finish();
        });

        Button cancel = findViewById(R.id.btn_picker_cancel);
        cancel.setOnClickListener(v -> {
            setResult(RESULT_CANCELED);
            finish();
        });

        tvSummary.setText(R.string.picker_loading);
        loadAppsAsync();
    }

    @Override
    protected void onDestroy() {
        if (adapter != null) adapter.shutdown();
        super.onDestroy();
    }

    // =========================================================================
    // 加载应用列表
    // =========================================================================

    /**
     * 后台读取已安装应用。
     *
     * <p>{@code getInstalledApplications(0)} 本身是一次跨进程 Binder 调用，
     * 加上几百次 {@code loadLabel()}（每次都要读 APK 的资源表），
     * 在主线程做会直接 ANR。图标不在这里加载，留给 Adapter 按需异步取。
     */
    private void loadAppsAsync() {
        final PackageManager pm = getPackageManager();
        new Thread(() -> {
            final List<AppEntry> list = new ArrayList<>();
            String error = null;
            try {
                List<ApplicationInfo> infos = pm.getInstalledApplications(0);
                Set<String> seen = new HashSet<>();
                for (ApplicationInfo ai : infos) {
                    if (ai == null || ai.packageName == null) continue;
                    // 本模块自身在 Hook 侧无条件放行，列出来只会误导用户
                    if (ConfigFile.MODULE_PACKAGE.equals(ai.packageName)) continue;
                    if (!seen.add(ai.packageName)) continue;

                    String label;
                    try {
                        CharSequence cs = ai.loadLabel(pm);
                        label = (cs == null || cs.length() == 0) ? ai.packageName : cs.toString();
                    } catch (Throwable t) {
                        label = ai.packageName;
                    }
                    boolean system =
                            (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                            || (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
                    list.add(new AppEntry(ai.packageName, label, system));
                }
                // 按应用名排序，中文用 Collator 才是拼音序而不是 Unicode 码点序
                final Collator collator = Collator.getInstance(Locale.CHINA);
                Collections.sort(list, (a, b) -> {
                    int c = collator.compare(a.label, b.label);
                    return c != 0 ? c : a.packageName.compareTo(b.packageName);
                });
            } catch (Throwable t) {
                error = String.valueOf(t);
            }

            final String err = error;
            runOnUiThread(() -> {
                loaded = true;
                all = list;
                if (err != null) {
                    tvSummary.setText(getString(R.string.picker_load_failed, err));
                    return;
                }
                refresh();
                if (list.size() < 5) {
                    // 典型的包可见性被限制的症状，直接告诉用户原因
                    tvSummary.append("\n" + getString(R.string.picker_visibility_warning, list.size()));
                }
            });
        }, "mediahide-app-list").start();
    }

    // =========================================================================
    // 过滤与刷新
    // =========================================================================

    private void onToggle(String packageName, boolean checked) {
        if (checked) {
            selected.add(packageName);
        } else {
            selected.remove(packageName);
        }
        refresh();
    }

    /** 关键词匹配：应用名或包名的忽略大小写子串匹配。关键词为空时全部命中。 */
    private boolean matches(AppEntry e) {
        if (keyword.isEmpty()) return true;
        return e.label.toLowerCase(Locale.ROOT).contains(keyword)
                || e.packageName.toLowerCase(Locale.ROOT).contains(keyword);
    }

    /**
     * 重算「显示哪些行」和「已选但被隐藏」两组数据。
     * <b>注意这里绝不修改 {@link #selected}</b>——过滤只是视图层的事。
     */
    private void refresh() {
        if (!loaded) return;

        List<AppEntry> visible = new ArrayList<>();
        Set<String> visiblePkgs = new HashSet<>();
        for (AppEntry e : all) {
            // 两个过滤条件叠加：先系统开关，再搜索关键词
            if (!showSystem && e.system) continue;
            if (!matches(e)) continue;
            visible.add(e);
            visiblePkgs.add(e.packageName);
        }

        // 已勾选、但当前过滤条件下显示不出来的包名。
        // 也包含「已卸载但还留在黑名单里」的包名，方便用户清理。
        List<String> hidden = new ArrayList<>();
        for (String p : selected) {
            if (!visiblePkgs.contains(p)) hidden.add(p);
        }

        adapter.setData(visible, hidden);
        adapter.notifyDataSetChanged();

        // 空态只在「一行都没有」时出现。
        // 若关键词没匹配到应用、但顶部还有「已选但被过滤」分组，列表不算空，不盖空态。
        tvEmpty.setVisibility(adapter.getItemCount() == 0 ? View.VISIBLE : View.GONE);

        StringBuilder sb = new StringBuilder();
        sb.append(getString(R.string.picker_summary_selected, selected.size()));
        sb.append('\n').append(getString(R.string.picker_summary_visible, visible.size()));
        if (!hidden.isEmpty()) {
            sb.append(getString(R.string.picker_summary_hidden, hidden.size()));
        }
        tvSummary.setText(sb.toString());
    }
}
