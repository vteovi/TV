package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.MenuItem;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.PopupMenu;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.SubscriptionCache;
import com.fongmi.android.tv.api.SubscriptionChecker;
import com.fongmi.android.tv.api.SubscriptionStore;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Depot;
import com.fongmi.android.tv.bean.Subscription;
import com.fongmi.android.tv.databinding.ActivitySubscriptionBinding;
import com.fongmi.android.tv.databinding.DialogSubscriptionBinding;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.ui.adapter.SubscriptionAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.utils.FileChooser;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.UrlUtil;
import com.fongmi.android.tv.utils.Util;
import com.github.catvod.utils.Decoder;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Task;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.tabs.TabLayout;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 源管理页：点播源与直播源分两个 Tab，各自管理配置地址，负责下载缓存、缓存直读与可用性检测。
 *
 * <p>三件事都围绕「一条源就是一个配置地址」展开：</p>
 * <ul>
 *     <li><b>缓存</b>：把配置内容（点播 JSON / 直播 JSON 或 txt、m3u）与它依赖的爬虫 jar
 *     提前落到本地，之后切过去直接读本地，不联网也不后台刷新；点「清除缓存」恢复联网加载。</li>
 *     <li><b>检测</b>：复用 App 自己的加载链路（取配置→解密→解析）逐条验证，
 *     整轮检测在应用级单例里串行跑，离开页面也继续。</li>
 *     <li><b>切换</b>：选中即交给 {@code VodConfig} / {@code LiveConfig} 正式加载，
 *     加载完成才更新“当前使用”，失败也不会把列表里的选择标记留在错误的位置。</li>
 * </ul>
 *
 * <p>两个 Tab 的列表、缓存记录、检测结果都按类型分开存，互不覆盖。</p>
 */
public class SubscriptionActivity extends BaseActivity implements SubscriptionChecker.Listener, SubscriptionAdapter.OnClickListener {

    private static final int MENU_PIN = 1;
    private static final int MENU_RENAME = 2;
    private static final int MENU_COPY = 3;
    private static final int MENU_CACHE = 4;
    private static final int MENU_CLEAR_CACHE = 5;
    private static final int MENU_DELETE = 6;

    private static final String TAG_ADD = "subscription_add";

    private ActivitySubscriptionBinding mBinding;
    private SubscriptionAdapter mAdapter;
    private DialogSubscriptionBinding mDialogBinding;

    private final SubscriptionChecker checker = SubscriptionChecker.get();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hideLoadTask = this::clearLoadStatus;

    private final List<Subscription> items = new ArrayList<>();
    private int type = Subscription.TYPE_VOD;
    private String selectedUrl = "";
    private String loadingUrl;
    private String cachingUrl;
    private int loadRound;

    public static void start(Activity activity) {
        activity.startActivity(new Intent(activity, SubscriptionActivity.class));
    }

    private final ActivityResultLauncher<Intent> launcher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> FileChooser.getFileUri(result, uri -> {
        if (uri == null || mDialogBinding == null) return;
        String local = UrlUtil.toLocalUrl(uri);
        mDialogBinding.url.setText(local);
        mDialogBinding.url.setSelection(local.length());
    }));

    @Override
    protected ViewBinding getBinding() {
        return mBinding = ActivitySubscriptionBinding.inflate(getLayoutInflater());
    }

    @Override
    public void setSupportActionBar(@Nullable Toolbar toolbar) {
        super.setSupportActionBar(toolbar);
        getSupportActionBar().setDisplayHomeAsUpEnabled(true);
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        setSupportActionBar(mBinding.toolbar);
        setRecyclerView();
        setTabs();
        mBinding.checkAction.setOnClickListener(view -> {
            if (checker.isRunning()) stopCheck();
            else confirmRemoveUnavailable();
        });
        mBinding.checkText.setOnClickListener(view -> {
            if (checker.isRunning()) Notify.show(R.string.subs_check_running_toast);
            else if (checker.hasResult(type)) showCheckResultDialog();
        });
        loadItems();
    }

    /** 两个 Tab：点播源 / 直播源。切换时换一份列表、缓存状态与检测结果 */
    private void setTabs() {
        mBinding.tabs.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override
            public void onTabSelected(TabLayout.Tab tab) {
                switchType(tab.getPosition() == 1 ? Subscription.TYPE_LIVE : Subscription.TYPE_VOD);
            }

            @Override
            public void onTabUnselected(TabLayout.Tab tab) {
            }

            @Override
            public void onTabReselected(TabLayout.Tab tab) {
            }
        });
    }

    private void switchType(int next) {
        if (next == type) return;
        type = next;
        // 上一类型还在进行的加载结果不要再回写到界面
        loadRound++;
        cachingUrl = null;
        mAdapter.setCachingUrl(null);
        clearLoadStatus();
        loadItems();
        refreshCheckStatus();
    }

    @Override
    protected void initEvent() {
    }

    private void setRecyclerView() {
        mBinding.recycler.setLayoutManager(new LinearLayoutManager(this));
        mBinding.recycler.setAdapter(mAdapter = new SubscriptionAdapter(this));
    }

    private void loadItems() {
        items.clear();
        SubscriptionStore.ensureSeed(type);
        items.addAll(SubscriptionStore.getAll(type));
        selectedUrl = currentUrl();
        mAdapter.setItems(items, selectedUrl);
        refreshEmpty();
    }

    /** 当前类型正在生效的配置地址：由真正的加载器决定，而不是列表里的高亮 */
    private String currentUrl() {
        return type == Subscription.TYPE_LIVE ? LiveConfig.getUrl() : VodConfig.getUrl();
    }

    private Config currentConfig() {
        return type == Subscription.TYPE_LIVE ? Config.live() : Config.vod();
    }

    /** 按类型交给对应加载器：点播走 VodConfig，直播走 LiveConfig */
    private void load(Subscription item, Callback callback) {
        Config config = Config.find(item.getUrl(), type);
        if (type == Subscription.TYPE_LIVE) LiveConfig.load(config, callback);
        else VodConfig.load(config, callback);
    }

    private void refreshEmpty() {
        boolean empty = items.isEmpty();
        mBinding.empty.setVisibility(empty ? View.VISIBLE : View.GONE);
        mBinding.recycler.setVisibility(empty ? View.GONE : View.VISIBLE);
    }

    private void persist() {
        SubscriptionStore.save(type, items);
    }

    private List<String> urls() {
        List<String> list = new ArrayList<>();
        for (Subscription item : items) list.add(item.getUrl());
        return list;
    }

    // region 添加订阅

    private void showAddDialog() {
        mDialogBinding = DialogSubscriptionBinding.inflate(getLayoutInflater());
        AlertDialog dialog = new MaterialAlertDialogBuilder(this).setTitle(R.string.subs_add_title).setView(mDialogBinding.getRoot()).setPositiveButton(R.string.subs_add, null).setNegativeButton(android.R.string.cancel, null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> onAdd(dialog)));
        mDialogBinding.urlLayout.setEndIconOnClickListener(v -> launcher.launch(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain"}).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)));
        dialog.show();
        mDialogBinding.name.requestFocus();
    }

    private void onAdd(AlertDialog dialog) {
        String url = mDialogBinding.url.getText() == null ? "" : mDialogBinding.url.getText().toString().trim();
        String name = mDialogBinding.name.getText() == null ? "" : mDialogBinding.name.getText().toString().trim();
        if (TextUtils.isEmpty(url)) {
            Notify.show(R.string.subs_add_required);
            return;
        }
        if (SubscriptionStore.contains(type, url)) {
            Notify.show(R.string.subs_add_duplicate);
            return;
        }
        if (SubscriptionStore.isLocal(url)) {
            dialog.dismiss();
            addSingle(name, url);
            return;
        }
        if (!SubscriptionStore.isRemote(url)) {
            Notify.show(R.string.subs_add_invalid);
            return;
        }
        dialog.dismiss();
        readSubscription(name, url);
    }

    /** 读一遍配置：仓库（多线路）就展开成多条订阅，单线路直接加 */
    private void readSubscription(String name, String url) {
        showLoadStatus(ResUtil.getString(R.string.subs_add_reading), true);
        Task.execute(() -> {
            List<Subscription> expanded = new ArrayList<>();
            String error = "";
            try {
                Decoder.Content content = Decoder.load(UrlUtil.convert(url), TAG_ADD);
                String text = content.text();
                if (TextUtils.isEmpty(text)) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_empty));
                JsonElement element = Json.parse(text);
                if (element == null || !element.isJsonObject()) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_invalid));
                JsonObject object = element.getAsJsonObject();
                if (object.has("msg")) throw new IllegalStateException(Json.safeString(object, "msg"));
                if (object.has("urls")) expanded.addAll(lines(object, name));
            } catch (Throwable e) {
                error = message(e);
            }
            String finalError = error;
            App.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (expanded.isEmpty()) {
                    addSingle(name, url);
                    if (!TextUtils.isEmpty(finalError)) Notify.show(ResUtil.getString(R.string.subs_add_read_failed, finalError));
                    return;
                }
                int added = importLines(expanded);
                clearLoadStatus();
                if (added == 0) Notify.show(R.string.subs_add_import_none);
                else Notify.show(ResUtil.getString(R.string.subs_add_imported, added));
            });
        });
    }

    /** 从仓库配置里取出线路，名字加上仓名前缀，免得多仓都有同名线路分不清 */
    private List<Subscription> lines(JsonObject object, String fallbackName) {
        List<Subscription> list = new ArrayList<>();
        JsonArray array = object.getAsJsonArray("urls");
        if (array == null) return list;
        String store = storeName(object, fallbackName);
        List<Depot> depots = Depot.arrayFrom(array.toString());
        for (Depot depot : depots) {
            String url = depot.getUrl().trim();
            if (TextUtils.isEmpty(url)) continue;
            list.add(new Subscription(type, decorate(store, depot.getName()), url));
        }
        return list;
    }

    private String storeName(JsonObject object, String fallback) {
        String fromJson = Json.safeString(object, "name").trim();
        if (!TextUtils.isEmpty(fromJson) && !fromJson.startsWith("http")) return fromJson;
        String name = fallback == null ? "" : fallback.trim();
        if (TextUtils.isEmpty(name) || name.startsWith("http")) return "";
        return name;
    }

    private String decorate(String store, String name) {
        String prefix = store == null ? "" : store.trim();
        String value = name == null ? "" : name.trim();
        if (TextUtils.isEmpty(prefix) || prefix.length() > 14 || prefix.startsWith("http")) return value;
        if (TextUtils.isEmpty(value)) return prefix;
        if (value.startsWith(prefix)) return value;
        return prefix + "·" + value;
    }

    private int importLines(List<Subscription> lines) {
        int added = 0;
        for (Subscription line : lines) {
            if (SubscriptionStore.contains(type, line.getUrl())) continue;
            SubscriptionStore.add(type, line);
            added++;
        }
        loadItems();
        return added;
    }

    private void addSingle(String name, String url) {
        Subscription item = new Subscription(type, name, url);
        SubscriptionStore.add(type, item);
        loadItems();
        clearLoadStatus();
        if (items.size() == 1) selectSubscription(item);
    }

    // endregion

    // region 切换订阅

    private void selectSubscription(Subscription item) {
        String url = item.getUrl();
        if (item.equalsUrl(selectedUrl) && item.equalsUrl(currentUrl())) return;
        int round = ++loadRound;
        boolean cached = SubscriptionCache.isCached(type, url);
        boolean remote = SubscriptionStore.isRemote(url);
        loadingUrl = remote && !cached ? url : null;
        mAdapter.setLoadingUrl(loadingUrl);
        mAdapter.setItems(items, url);
        if (cached) showLoadStatus(ResUtil.getString(R.string.subs_use_cache) + cacheSuffix(url), false);
        else if (!remote) clearLoadStatus();
        else showLoadStatus(ResUtil.getString(R.string.subs_loading, item.displayName()), true);
        load(item, new Callback() {
            @Override
            public void success() {
                if (round != loadRound || isFinishing() || isDestroyed()) return;
                loadingUrl = null;
                mAdapter.setLoadingUrl(null);
                selectedUrl = currentUrl();
                mAdapter.setItems(items, selectedUrl);
                showLoadStatus(ResUtil.getString(R.string.subs_loaded, item.displayName()), false);
            }

            @Override
            public void error(String msg) {
                if (round != loadRound || isFinishing() || isDestroyed()) return;
                loadingUrl = null;
                mAdapter.setLoadingUrl(null);
                // 失败时“当前使用”回到真正生效的那一条，避免高亮停在加载失败的项上
                selectedUrl = currentConfig().getUrl();
                mAdapter.setItems(items, selectedUrl);
                showLoadStatus(ResUtil.getString(R.string.subs_load_failed, item.displayName(), msg), false, true);
            }
        });
    }

    private String cacheSuffix(String url) {
        String info = SubscriptionCache.shortInfo(type, url);
        return TextUtils.isEmpty(info) ? "" : " (" + info + ")";
    }

    // endregion

    // region 缓存

    private void cacheSubscription(Subscription item, boolean force) {
        String url = item.getUrl();
        if (!SubscriptionCache.canCache(type, url)) {
            Notify.show(R.string.subs_cache_not_supported);
            return;
        }
        if (cachingUrl != null) {
            Notify.show(ResUtil.getString(R.string.subs_caching_busy, displayName(cachingUrl)));
            return;
        }
        String name = item.displayName();
        cachingUrl = url;
        mAdapter.setCachingUrl(url);
        mAdapter.notifyDataSetChanged();
        showLoadStatus(ResUtil.getString(R.string.subs_cache_progress, name, ResUtil.getString(R.string.subs_cache_fetching)), true);
        SubscriptionCache.cache(type, url, force, new SubscriptionCache.Listener() {
            @Override
            public void onProgress(String stage) {
                if (!url.equals(cachingUrl)) return;
                showLoadStatus(ResUtil.getString(R.string.subs_cache_progress, name, stage), true);
            }

            @Override
            public void onDone(boolean success, String message) {
                cachingUrl = null;
                mAdapter.setCachingUrl(null);
                mAdapter.notifyDataSetChanged();
                if (isFinishing() || isDestroyed()) return;
                if (success) {
                    String detail = TextUtils.isEmpty(message) ? "" : " (" + message + ")";
                    showLoadStatus(ResUtil.getString(R.string.subs_cached_done, name) + detail, false);
                    // 当前正在用的订阅被重新缓存了：按新缓存再解析一次，回首页就是新采集站
                    if (item.equalsUrl(selectedUrl)) reloadFromCache(item);
                } else {
                    showLoadStatus(ResUtil.getString(R.string.subs_cache_failed, name, message), false, true);
                }
            }
        });
    }

    private void reloadFromCache(Subscription item) {
        int round = ++loadRound;
        load(item, new Callback() {
            @Override
            public void success() {
                if (round != loadRound || isFinishing() || isDestroyed()) return;
                mAdapter.setItems(items, currentUrl());
            }

            @Override
            public void error(String msg) {
                if (round != loadRound || isFinishing() || isDestroyed()) return;
                showLoadStatus(ResUtil.getString(R.string.subs_load_failed, item.displayName(), msg), false, true);
            }
        });
    }

    private void confirmClearCache(Subscription item) {
        String name = item.displayName();
        new MaterialAlertDialogBuilder(this).setTitle(R.string.subs_clear_cache).setMessage(ResUtil.getString(R.string.subs_clear_cache_msg, name)).setPositiveButton(R.string.subs_delete, (dialog, which) -> {
            SubscriptionCache.clear(type, item.getUrl());
            if (item.equalsUrl(selectedUrl)) showLoadStatus(ResUtil.getString(R.string.subs_cache_cleared, name), false);
            else Notify.show(ResUtil.getString(R.string.subs_cache_cleared, name));
            mAdapter.notifyDataSetChanged();
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    // endregion

    // region 检测

    private void confirmCheckAll() {
        if (checker.isRunning()) {
            Notify.show(R.string.subs_check_running_toast);
            return;
        }
        List<Subscription> checkable = new ArrayList<>();
        for (Subscription item : items) if (SubscriptionStore.isCheckable(item.getUrl())) checkable.add(item);
        if (checkable.isEmpty()) {
            Notify.show(R.string.subs_check_none);
            return;
        }
        new MaterialAlertDialogBuilder(this).setTitle(R.string.subs_check_confirm_title).setMessage(ResUtil.getString(R.string.subs_check_confirm_msg, checkable.size())).setPositiveButton(R.string.subs_check_all, (dialog, which) -> {
            if (!checker.start(checkable)) Notify.show(R.string.subs_check_start_failed);
            else refreshCheckStatus();
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void checkSingle(Subscription item) {
        String url = item.getUrl();
        if (!SubscriptionStore.isCheckable(url)) {
            Notify.show(R.string.subs_check_local_only);
            return;
        }
        boolean started = checker.checkSingle(type, item.displayName(), url, () -> {
            if (isFinishing() || isDestroyed()) return;
            SubscriptionChecker.Item result = checker.getItem(type, url);
            boolean ok = result != null && result.ok;
            String detail = result == null ? "" : result.detail;
            String text;
            if (ok) text = TextUtils.isEmpty(detail) ? ResUtil.getString(R.string.subs_check_single_ok, item.displayName()) : ResUtil.getString(R.string.subs_check_single_detail, item.displayName(), detail);
            else text = TextUtils.isEmpty(detail) ? ResUtil.getString(R.string.subs_check_single_fail, item.displayName()) : ResUtil.getString(R.string.subs_check_single_fail_detail, item.displayName(), detail);
            showLoadStatus(text, false, !ok);
            refreshCheckStatus();
        });
        if (!started) Notify.show(R.string.subs_check_single_busy);
    }

    private void stopCheck() {
        if (!checker.isRunning()) return;
        checker.stop();
        Notify.show(R.string.subs_check_stopped);
    }

    /** 顶部检测状态条 + 每行的检测状态（只看当前 Tab 这一类型） */
    private void refreshCheckStatus() {
        if (isFinishing() || isDestroyed()) return;
        if (!checker.isRunning() && !checker.hasResult(type)) {
            mBinding.checkBar.setVisibility(View.GONE);
            return;
        }
        mBinding.checkBar.setVisibility(View.VISIBLE);
        // 另一类源正在检测：本页只给一句提示，不显示别的类型的进度数字
        if (checker.isRunning() && checker.getActiveType() != type) {
            mBinding.checkProgress.setVisibility(View.GONE);
            mBinding.checkAction.setVisibility(View.GONE);
            mBinding.checkText.setText(R.string.subs_check_other_running);
            return;
        }
        mBinding.checkProgress.setVisibility(View.VISIBLE);
        int total = checker.getTotal(type);
        int done = checker.getDoneCount(type);
        mBinding.checkProgress.setMax(total > 0 ? total : 1);
        mBinding.checkProgress.setProgress(done);
        if (checker.isRunning()) {
            mBinding.checkAction.setText(R.string.subs_check_stop);
            mBinding.checkAction.setVisibility(View.VISIBLE);
            String current = checker.getCurrentName();
            mBinding.checkText.setText(total > 0 ? ResUtil.getString(R.string.subs_check_progress, done, total, current) : ResUtil.getString(R.string.subs_check_running));
        } else {
            // 结束后按钮复用为「清除不可用」：有失败项才出现
            if (checker.getFailCount(type) > 0) {
                mBinding.checkAction.setText(R.string.subs_clear_unavailable);
                mBinding.checkAction.setVisibility(View.VISIBLE);
            } else {
                mBinding.checkAction.setVisibility(View.GONE);
            }
            long seconds = checker.getCostMs(type) / 1000;
            long savedAt = checker.getSavedAt(type);
            String head = savedAt > 0 ? ResUtil.getString(R.string.subs_last_check, formatTime(savedAt)) : "";
            String summary = ResUtil.getString(R.string.subs_check_summary, checker.getOkCount(type), checker.getFailCount(type));
            String cost = seconds > 0 ? " (" + seconds + "s)" : "";
            mBinding.checkText.setText(head + summary + cost + " · " + ResUtil.getString(R.string.subs_check_detail_hint));
        }
        mAdapter.notifyDataSetChanged();
    }

    @Override
    public void onCheckChanged() {
        refreshCheckStatus();
    }

    @Override
    public void onCheckFinished() {
        if (isFinishing() || isDestroyed()) return;
        // 用户手动停止的不弹结果，状态条上已经写明「已停止」
        if (checker.isStopped()) return;
        // 另一类源跑完了：只刷新界面，结果留给那一页自己弹
        if (checker.getActiveType() != type) {
            refreshCheckStatus();
            return;
        }
        checker.consumeResult();
        reorderByCheckResult();
        showCheckResultDialog();
    }

    /** 检测完把可用订阅排到前面，异常项沉到末尾；未检测的排在两者之间（组内保持原顺序） */
    private void reorderByCheckResult() {
        List<SubscriptionChecker.Item> results = checker.snapshot(type);
        if (results.isEmpty()) return;
        LinkedHashMap<String, Integer> status = new LinkedHashMap<>();
        for (SubscriptionChecker.Item item : results) {
            status.put(item.url, item.state == SubscriptionChecker.STATE_OK ? 0 : item.state == SubscriptionChecker.STATE_FAIL ? 2 : 1);
        }
        items.sort((a, b) -> {
            int left = status.getOrDefault(a.getUrl(), 1);
            int right = status.getOrDefault(b.getUrl(), 1);
            // 置顶的仍然留在最上面
            if (a.isTop() != b.isTop()) return a.isTop() ? -1 : 1;
            return Integer.compare(left, right);
        });
        persist();
        mAdapter.setItems(items, selectedUrl);
    }

    private void confirmRemoveUnavailable() {
        if (checker.isRunning()) {
            Notify.show(R.string.subs_check_running_toast);
            return;
        }
        Set<String> failed = new HashSet<>();
        for (SubscriptionChecker.Item item : checker.snapshot(type)) if (item.state == SubscriptionChecker.STATE_FAIL) failed.add(item.url);
        if (failed.isEmpty()) {
            Notify.show(R.string.subs_remove_none);
            return;
        }
        List<Subscription> targets = new ArrayList<>();
        for (Subscription item : items) {
            if (!failed.contains(item.getUrl())) continue;
            if (item.isBuiltIn() || item.equalsUrl(selectedUrl)) continue;
            targets.add(item);
        }
        if (targets.isEmpty()) {
            Notify.show(R.string.subs_remove_protected);
            return;
        }
        new MaterialAlertDialogBuilder(this).setTitle(R.string.subs_remove_title).setMessage(ResUtil.getString(R.string.subs_remove_msg, targets.size())).setPositiveButton(R.string.subs_delete, (dialog, which) -> removeSubscriptions(targets)).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void removeSubscriptions(List<Subscription> targets) {
        List<String> urls = new ArrayList<>();
        for (Subscription item : targets) {
            urls.add(item.getUrl());
            SubscriptionCache.clear(type, item.getUrl());
        }
        items.removeAll(targets);
        checker.removeResults(type, urls);
        checker.consumeResult();
        persist();
        mAdapter.setItems(items, selectedUrl);
        refreshEmpty();
        refreshCheckStatus();
        Notify.show(ResUtil.getString(R.string.subs_remove_done, targets.size()));
    }

    private void showCheckResultDialog() {
        List<SubscriptionChecker.Item> results = checker.snapshot(type);
        if (results.isEmpty()) {
            Notify.show(R.string.subs_check_result_none);
            return;
        }
        StringBuilder text = new StringBuilder();
        text.append(ResUtil.getString(R.string.subs_check_result_head, results.size()));
        String time = checker.getSavedAt(type) > 0 ? formatTime(checker.getSavedAt(type)) : "";
        if (!TextUtils.isEmpty(time)) text.append(" (").append(time).append(")");
        long seconds = checker.getCostMs(type) / 1000;
        text.append("\n").append(ResUtil.getString(R.string.subs_check_summary, checker.getOkCount(type), checker.getFailCount(type)));
        if (seconds > 0) text.append(" (").append(seconds).append("s)");
        List<SubscriptionChecker.Item> bad = new ArrayList<>();
        for (SubscriptionChecker.Item item : results) if (item.state == SubscriptionChecker.STATE_FAIL) bad.add(item);
        if (bad.isEmpty()) {
            text.append("\n\n").append(ResUtil.getString(R.string.subs_check_result_ok));
        } else {
            text.append("\n\n").append(ResUtil.getString(R.string.subs_check_result_bad));
            for (SubscriptionChecker.Item item : bad) text.append("\n× ").append(item.name).append("\n     ").append(item.detail);
            text.append("\n\n").append(ResUtil.getString(R.string.subs_check_result_note));
        }
        String body = text.toString();
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this).setTitle(R.string.subs_check_result_title).setMessage(body).setPositiveButton(R.string.subs_check_result_copy, (dialog, which) -> {
            Util.copy(body);
            Notify.show(R.string.subs_check_result_copied);
        }).setNegativeButton(android.R.string.cancel, null);
        if (!bad.isEmpty()) builder.setNeutralButton(R.string.subs_clear_unavailable, (dialog, which) -> confirmRemoveUnavailable());
        builder.show();
    }

    // endregion

    // region 清理

    private void confirmCleanup() {
        new MaterialAlertDialogBuilder(this).setTitle(R.string.subs_cleanup_title).setMessage(R.string.subs_cleanup_msg).setPositiveButton(R.string.subs_cleanup, (dialog, which) -> cleanup()).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void cleanup() {
        int removed = 0;
        Set<String> keys = new HashSet<>();
        List<Subscription> keep = new ArrayList<>();
        for (Subscription item : items) {
            String key = item.key();
            if (TextUtils.isEmpty(key)) {
                if (!isProtected(item)) {
                    removed++;
                    continue;
                }
            } else if (keys.contains(key)) {
                if (!isProtected(item)) {
                    removed++;
                    continue;
                }
            }
            if (!isProtected(item) && !SubscriptionStore.isLocal(item.getUrl()) && !SubscriptionStore.isRemote(item.getUrl())) {
                removed++;
                continue;
            }
            keys.add(key);
            keep.add(item);
        }
        items.clear();
        items.addAll(keep);
        List<Subscription> remote = new ArrayList<>();
        for (Subscription item : items) if (!isProtected(item) && SubscriptionStore.isRemote(item.getUrl())) remote.add(item);
        if (remote.isEmpty()) {
            finishCleanup(removed, 0);
            return;
        }
        showLoadStatus(ResUtil.getString(R.string.subs_cleanup_running, 0, remote.size()), true);
        scanRemote(remote, 0, removed, 0);
    }

    /** 逐个请求远程订阅，返回空内容的删掉；网络失败的一律保留，别把临时抽风的源删了 */
    private void scanRemote(List<Subscription> remote, int index, int removed, int unavailable) {
        if (index >= remote.size()) {
            finishCleanup(removed, unavailable);
            return;
        }
        Subscription item = remote.get(index);
        App.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            showLoadStatus(ResUtil.getString(R.string.subs_cleanup_running, index + 1, remote.size()), true);
        });
        Task.execute(() -> {
            boolean empty;
            try {
                Decoder.Content content = Decoder.load(UrlUtil.convert(item.getUrl()), TAG_ADD);
                empty = TextUtils.isEmpty(content.text());
            } catch (Throwable e) {
                // 网络失败：保留这条源，只记个数，并在结果里说明
                App.post(() -> scanRemote(remote, index + 1, removed, unavailable + 1));
                return;
            }
            boolean remove = empty;
            App.post(() -> {
                int removedNow = 0;
                if (remove && items.contains(item)) {
                    items.remove(item);
                    SubscriptionCache.clear(type, item.getUrl());
                    removedNow = 1;
                }
                scanRemote(remote, index + 1, removed + removedNow, unavailable);
            });
        });
    }

    private void finishCleanup(int removed, int unavailable) {
        persist();
        mAdapter.setItems(items, selectedUrl);
        refreshEmpty();
        clearLoadStatus();
        Notify.show(unavailable > 0 ? ResUtil.getString(R.string.subs_cleanup_kept, removed, unavailable) : ResUtil.getString(R.string.subs_cleanup_done, removed));
    }

    private boolean isProtected(Subscription item) {
        return item.isBuiltIn() || item.equalsUrl(selectedUrl) || item.equalsUrl(currentUrl());
    }

    // endregion

    // region 卡片菜单

    @Override
    public void onItemClick(Subscription item) {
        selectSubscription(item);
    }

    @Override
    public void onItemLongClick(Subscription item, View anchor) {
        showItemMenu(item, anchor);
    }

    @Override
    public void onMoreClick(Subscription item, View anchor) {
        showItemMenu(item, anchor);
    }

    @Override
    public void onCacheClick(Subscription item) {
        cacheSubscription(item, SubscriptionCache.isCached(type, item.getUrl()));
    }

    @Override
    public void onCheckClick(Subscription item) {
        checkSingle(item);
    }

    private void showItemMenu(Subscription item, View anchor) {
        PopupMenu popup = new PopupMenu(this, anchor);
        popup.getMenu().add(0, MENU_PIN, 0, item.isTop() ? R.string.subs_unpin : R.string.subs_pin);
        popup.getMenu().add(0, MENU_RENAME, 1, R.string.subs_rename);
        popup.getMenu().add(0, MENU_COPY, 2, R.string.subs_copy);
        if (SubscriptionCache.canCache(type, item.getUrl())) {
            popup.getMenu().add(0, MENU_CACHE, 3, SubscriptionCache.isCached(type, item.getUrl()) ? R.string.subs_cache_again : R.string.subs_cache);
            if (SubscriptionCache.isCached(type, item.getUrl())) popup.getMenu().add(0, MENU_CLEAR_CACHE, 4, R.string.subs_clear_cache);
        }
        popup.getMenu().add(0, MENU_DELETE, 5, R.string.subs_delete);
        popup.setOnMenuItemClickListener(menuItem -> {
            switch (menuItem.getItemId()) {
                case MENU_PIN -> toggleTop(item);
                case MENU_RENAME -> rename(item);
                case MENU_COPY -> {
                    Util.copy(item.getUrl());
                    Notify.show(R.string.subs_copied);
                }
                case MENU_CACHE -> cacheSubscription(item, SubscriptionCache.isCached(type, item.getUrl()));
                case MENU_CLEAR_CACHE -> confirmClearCache(item);
                case MENU_DELETE -> confirmDelete(item);
                default -> {
                    return false;
                }
            }
            return true;
        });
        popup.show();
    }

    private void toggleTop(Subscription item) {
        item.setTop(!item.isTop());
        persist();
        mAdapter.setItems(items, selectedUrl);
    }

    private void rename(Subscription item) {
        EditText edit = new EditText(this);
        edit.setText(item.getName());
        edit.setSingleLine(true);
        edit.setSelection(edit.getText().length());
        edit.setPadding(ResUtil.dp2px(24), ResUtil.dp2px(8), ResUtil.dp2px(24), ResUtil.dp2px(8));
        FrameLayout container = new FrameLayout(this);
        container.addView(edit, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        new MaterialAlertDialogBuilder(this).setTitle(R.string.subs_rename).setView(container).setPositiveButton(R.string.subs_rename, (dialog, which) -> {
            String text = edit.getText() == null ? "" : edit.getText().toString().trim();
            if (TextUtils.isEmpty(text)) return;
            if (text.length() > 16) {
                Notify.show(R.string.subs_rename_too_long);
                return;
            }
            item.setName(text);
            persist();
            mAdapter.setItems(items, selectedUrl);
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void confirmDelete(Subscription item) {
        if (item.isBuiltIn()) {
            Notify.show(R.string.subs_delete_builtin);
            return;
        }
        if (item.equalsUrl(selectedUrl) || item.equalsUrl(currentUrl())) {
            Notify.show(R.string.subs_delete_current);
            return;
        }
        new MaterialAlertDialogBuilder(this).setTitle(R.string.subs_delete_title).setMessage(R.string.subs_delete_msg).setPositiveButton(R.string.subs_delete, (dialog, which) -> {
            items.remove(item);
            SubscriptionStore.remove(type, item.getUrl());
            SubscriptionCache.clear(type, item.getUrl());
            checker.removeResults(type, List.of(item.getUrl()));
            persist();
            mAdapter.setItems(items, selectedUrl);
            refreshEmpty();
            refreshCheckStatus();
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    // endregion

    // region 状态条

    private void showLoadStatus(String text, boolean running) {
        showLoadStatus(text, running, false);
    }

    /** 刷新标题栏下方的加载状态条（running=true 显示滚动进度条，false 显示结果后自动收起） */
    private void showLoadStatus(String text, boolean running, boolean error) {
        if (isFinishing() || isDestroyed()) return;
        handler.removeCallbacks(hideLoadTask);
        mBinding.loadBar.setVisibility(View.VISIBLE);
        mBinding.loadProgress.setVisibility(running ? View.VISIBLE : View.GONE);
        mBinding.loadText.setText(text);
        int color = error ? MaterialColors.getColor(mBinding.loadText, com.google.android.material.R.attr.colorError) : running ? MaterialColors.getColor(mBinding.loadText, com.google.android.material.R.attr.colorOnSurfaceVariant) : MaterialColors.getColor(mBinding.loadText, com.google.android.material.R.attr.colorPrimary);
        mBinding.loadText.setTextColor(color);
        if (!running) handler.postDelayed(hideLoadTask, error ? 6000 : 2500);
    }

    private void clearLoadStatus() {
        handler.removeCallbacks(hideLoadTask);
        if (isFinishing() || isDestroyed()) return;
        mBinding.loadBar.setVisibility(View.GONE);
        mBinding.loadProgress.setVisibility(View.GONE);
    }

    private String displayName(String url) {
        Subscription item = SubscriptionStore.find(type, url);
        if (item != null) return item.displayName();
        return url == null ? "" : url;
    }

    private String formatTime(long timestamp) {
        try {
            return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(timestamp));
        } catch (Throwable e) {
            return "";
        }
    }

    private static String message(Throwable e) {
        Throwable cause = e;
        while (cause.getCause() != null) cause = cause.getCause();
        String msg = cause.getMessage();
        if (TextUtils.isEmpty(msg)) msg = cause.getClass().getSimpleName();
        return msg;
    }

    // endregion

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        if (id == android.R.id.home) {
            finish();
            return true;
        }
        if (id == R.id.add) {
            showAddDialog();
            return true;
        }
        if (id == R.id.check) {
            confirmCheckAll();
            return true;
        }
        if (id == R.id.cleanup) {
            confirmCleanup();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 上次的检测结果从本地恢复，进页面就能看到每行的可用状态
        checker.restore();
        checker.retainResults(type, urls());
        checker.addListener(this);
        refreshCheckStatus();
        // 检测在后台跑完、页面当时不在前台：回来后补上重排与结果
        if (!checker.isRunning() && checker.isResultPending()) {
            checker.consumeResult();
            reorderByCheckResult();
            showCheckResultDialog();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 只取消界面刷新，不断检测：检测本身在应用级单例里跑，切页面也继续
        checker.removeListener(this);
        persist();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacksAndMessages(null);
        // 缓存请求是点一次算一次，页面走了就取消；检测请求不取消，让它跑完
        SubscriptionCache.cancel();
    }
}
