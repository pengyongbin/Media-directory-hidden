package com.example.mediahide.ui;

import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.example.mediahide.R;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 应用多选列表的 Adapter。
 *
 * <h3>三种行类型</h3>
 * <ol>
 *   <li>{@link #TYPE_HEADER}：「已选但当前被过滤隐藏」分组的标题；</li>
 *   <li>{@link #TYPE_HIDDEN}：已勾选进黑名单、但因为「显示系统应用」关着
 *       而出现在不了正常列表里的包名。<b>这一组的存在是为了保证勾选状态不丢失</b>：
 *       过滤只影响「显示哪些行」，绝不影响 {@code selected} 集合本身。
 *       放在列表<b>顶部</b>而不是底部——几百个应用滚到底才能取消一个误选项，体验太差。</li>
 *   <li>{@link #TYPE_APP}：正常应用行，图标 + 应用名 + 包名 + 复选框。</li>
 * </ol>
 *
 * <h3>图标异步加载</h3>
 * {@code getApplicationIcon()} 要解压读取 APK 里的资源，单个几毫秒到几十毫秒，
 * 在 {@code onBindViewHolder} 里同步做会让滑动明显掉帧。
 * 这里用「LruCache + 两线程池 + 主线程 Handler」：
 * 命中缓存直接设图；未命中先占位，后台加载完再 post 回主线程。
 * <b>post 回来时必须校验 {@code holder.boundPackage} 还是不是当初那个包名</b>——
 * RecyclerView 会复用 ViewHolder，不校验就会把 A 应用的图标贴到 B 应用行上。
 */
public class AppListAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

    private static final int TYPE_HEADER = 0;
    private static final int TYPE_HIDDEN = 1;
    private static final int TYPE_APP = 2;

    /** 勾选状态变更回调。参数是包名和变更后的勾选状态。 */
    public interface ToggleListener {
        void onToggle(String packageName, boolean checked);
    }

    private final PackageManager pm;
    /** 外部（Activity）持有的选中集合，Adapter 只读它来渲染复选框，不自己维护副本。 */
    private final Set<String> selected;
    private final ToggleListener listener;

    private List<AppEntry> visible = new ArrayList<>();
    private List<String> hiddenSelected = new ArrayList<>();

    private final LruCache<String, Drawable> iconCache = new LruCache<>(96);
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());

    public AppListAdapter(PackageManager pm, Set<String> selected, ToggleListener listener) {
        this.pm = pm;
        this.selected = selected;
        this.listener = listener;
    }

    /** 由 Activity 在过滤条件或选中集合变化后调用，随后自行 notifyDataSetChanged。 */
    public void setData(List<AppEntry> visible, List<String> hiddenSelected) {
        this.visible = visible;
        this.hiddenSelected = hiddenSelected;
    }

    /** 顶部「已选但被隐藏」分组占用的行数（含标题）。 */
    private int hiddenOffset() {
        return hiddenSelected.isEmpty() ? 0 : 1 + hiddenSelected.size();
    }

    @Override
    public int getItemCount() {
        return hiddenOffset() + visible.size();
    }

    @Override
    public int getItemViewType(int position) {
        int offset = hiddenOffset();
        if (offset == 0) return TYPE_APP;
        if (position == 0) return TYPE_HEADER;
        if (position < offset) return TYPE_HIDDEN;
        return TYPE_APP;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        LayoutInflater inf = LayoutInflater.from(parent.getContext());
        if (viewType == TYPE_HEADER) {
            return new HeaderHolder(inf.inflate(R.layout.item_hidden_header, parent, false));
        }
        if (viewType == TYPE_HIDDEN) {
            return new HiddenHolder(inf.inflate(R.layout.item_hidden_selected, parent, false));
        }
        return new AppHolder(inf.inflate(R.layout.item_app, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        int type = getItemViewType(position);
        if (type == TYPE_HEADER) return;

        if (type == TYPE_HIDDEN) {
            final String pkg = hiddenSelected.get(position - 1);
            HiddenHolder h = (HiddenHolder) holder;
            h.pkg.setText(pkg);
            // 先摘监听再设状态，避免 RecyclerView 复用时触发上一行的回调
            h.check.setOnCheckedChangeListener(null);
            h.check.setChecked(true);
            h.check.setOnCheckedChangeListener((b, isChecked) -> {
                if (!isChecked) listener.onToggle(pkg, false);
            });
            h.itemView.setOnClickListener(v -> h.check.toggle());
            return;
        }

        final AppEntry e = visible.get(position - hiddenOffset());
        AppHolder h = (AppHolder) holder;
        h.boundPackage = e.packageName;
        h.label.setText(e.system
                ? h.itemView.getResources().getString(R.string.picker_system_label, e.label)
                : e.label);
        h.pkg.setText(e.packageName);
        h.check.setOnCheckedChangeListener(null);
        h.check.setChecked(selected.contains(e.packageName));
        h.check.setOnCheckedChangeListener((b, isChecked) -> listener.onToggle(e.packageName, isChecked));
        h.itemView.setOnClickListener(v -> h.check.toggle());
        bindIcon(h, e.packageName);
    }

    private void bindIcon(final AppHolder h, final String pkg) {
        Drawable cached = iconCache.get(pkg);
        if (cached != null) {
            h.icon.setImageDrawable(cached);
            return;
        }
        h.icon.setImageResource(android.R.drawable.sym_def_app_icon);
        io.execute(() -> {
            Drawable d = null;
            try {
                d = pm.getApplicationIcon(pkg);
            } catch (Throwable ignored) {
                // 应用刚被卸载 / 资源读不出来，保持占位图
            }
            if (d == null) return;
            iconCache.put(pkg, d);
            final Drawable icon = d;
            main.post(() -> {
                // ViewHolder 可能已经被复用给别的应用了，必须校验
                if (pkg.equals(h.boundPackage)) {
                    h.icon.setImageDrawable(icon);
                }
            });
        });
    }

    /** Activity onDestroy 时调用，避免线程池泄漏。 */
    public void shutdown() {
        io.shutdownNow();
    }

    // =========================================================================
    // ViewHolder
    // =========================================================================

    private static final class HeaderHolder extends RecyclerView.ViewHolder {
        HeaderHolder(View v) { super(v); }
    }

    private static final class HiddenHolder extends RecyclerView.ViewHolder {
        final TextView pkg;
        final CheckBox check;

        HiddenHolder(View v) {
            super(v);
            pkg = v.findViewById(R.id.tv_hidden_pkg);
            check = v.findViewById(R.id.cb_hidden_pick);
        }
    }

    private static final class AppHolder extends RecyclerView.ViewHolder {
        final ImageView icon;
        final TextView label;
        final TextView pkg;
        final CheckBox check;
        /** 当前绑定的包名，用于异步图标回来时校验 ViewHolder 有没有被复用。 */
        String boundPackage;

        AppHolder(View v) {
            super(v);
            icon = v.findViewById(R.id.iv_app_icon);
            label = v.findViewById(R.id.tv_app_label);
            pkg = v.findViewById(R.id.tv_app_pkg);
            check = v.findViewById(R.id.cb_app_pick);
        }
    }
}
