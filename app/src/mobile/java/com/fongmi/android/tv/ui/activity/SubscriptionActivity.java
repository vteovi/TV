package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.SubscriptionCache;
import com.fongmi.android.tv.api.SubscriptionChecker;
import com.fongmi.android.tv.api.SubscriptionStore;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Subscription;
import com.fongmi.android.tv.databinding.ActivitySubscriptionBinding;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.ui.adapter.SubscriptionAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

/**
 * 源管理页：点播源 / 直播源两个 Tab，能增删改、切换使用、检测可用性，
 * 也能把配置正文与爬虫 jar 提前缓存到手机里，断网或源站抽风时直接读本地。
 */
public class SubscriptionActivity extends BaseActivity implements SubscriptionAdapter.OnClickListener, SubscriptionChecker.Listener {

    private ActivitySubscriptionBinding mBinding;
    private SubscriptionAdapter mAdapter;
    private int type = Subscription.TYPE_VOD;

    public static void start(Activity activity) {
        activity.startActivity(new Intent(activity, SubscriptionActivity.class));
    }

    @Override
    protected ViewBinding getBinding() {
        return mBinding = ActivitySubscriptionBinding.inflate(getLayoutInflater());
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        SubscriptionStore.ensureSeed(Subscription.TYPE_VOD);
        SubscriptionStore.ensureSeed(Subscription.TYPE_LIVE);
        SubscriptionChecker.get().restore();
        mBinding.recycler.setLayoutManager(new LinearLayoutManager(this));
        mBinding.recycler.setAdapter(mAdapter = new SubscriptionAdapter(this));
        mAdapter.setType(type);
        load();
    }

    @Override
    protected void onResume() {
        super.onResume();
        SubscriptionChecker.get().addListener(this);
        load();
    }

    @Override
    protected void onPause() {
        super.onPause();
        SubscriptionChecker.get().removeListener(this);
    }

    @Override
    protected void initEvent() {
        mBinding.add.setOnClickListener(this::onAdd);
        mBinding.check.setOnClickListener(this::onCheckAll);
        mBinding.stop.setOnClickListener(this::onStop);
        mBinding.tabVod.setOnClickListener(v -> switchTab(Subscription.TYPE_VOD));
        mBinding.tabLive.setOnClickListener(v -> switchTab(Subscription.TYPE_LIVE));
    }

    private void switchTab(int target) {
        if (type == target) return;
        type = target;
        mAdapter.setType(type);
        load();
    }

    private void load() {
        List<Subscription> items = SubscriptionStore.sort(SubscriptionStore.getAll(type));
        List<String> urls = new ArrayList<>();
        for (Subscription item : items) urls.add(item.getUrl());
        SubscriptionChecker.get().retainResults(type, urls);
        mAdapter.setCurrent(currentUrl());
        mAdapter.addAll(items);
        setTabState();
        updateStatus();
    }

    private String currentUrl() {
        return type == Subscription.TYPE_LIVE ? LiveConfig.getUrl() : VodConfig.getUrl();
    }

    private void setTabState() {
        boolean vod = type == Subscription.TYPE_VOD;
        mBinding.tabVod.setAlpha(vod ? 1f : 0.5f);
        mBinding.tabLive.setAlpha(vod ? 0.5f : 1f);
    }

    private void updateStatus() {
        List<Subscription> items = SubscriptionStore.getAll(type);
        int cached = 0;
        for (Subscription item : items) if (SubscriptionCache.isCached(type, item.getUrl())) cached++;
        SubscriptionChecker checker = SubscriptionChecker.get();
        StringBuilder sb = new StringBuilder();
        sb.append(ResUtil.getString(type == Subscription.TYPE_LIVE ? R.string.subs_live_count : R.string.subs_site_count, items.size()));
        if (cached > 0) sb.append(" · ").append(ResUtil.getString(R.string.subs_cached_count, cached));
        if (checker.hasResult(type)) {
            int ok = checker.getOkCount(type);
            int fail = checker.getFailCount(type);
            if (ok + fail > 0) sb.append(" · ").append(ResUtil.getString(R.string.subs_check_result, ok, fail));
        }
        if (checker.isRunning()) {
            String name = checker.getCurrentName();
            if (!TextUtils.isEmpty(name)) sb.append(" · ").append(ResUtil.getString(R.string.subs_checking_name, name));
        }
        mBinding.status.setText(sb.toString());
    }

    private void onAdd(View view) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = ResUtil.dp2px(16);
        layout.setPadding(padding, ResUtil.dp2px(8), padding, 0);
        EditText name = createInput(layout, R.string.subs_hint_name, InputType.TYPE_CLASS_TEXT);
        EditText url = createInput(layout, R.string.subs_hint_url, InputType.TYPE_TEXT_VARIATION_URI);
        FrameLayout container = new FrameLayout(this);
        container.addView(layout, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new MaterialAlertDialogBuilder(this)
                .setTitle(type == Subscription.TYPE_LIVE ? R.string.subs_add_live : R.string.subs_add_vod)
                .setView(container)
                .setNegativeButton(R.string.dialog_negative, null)
                .setPositiveButton(R.string.dialog_positive, (dialog, which) -> {
                    String link = url.getText().toString().trim();
                    if (TextUtils.isEmpty(link)) {
                        Notify.show(R.string.subs_url_required);
                        return;
                    }
                    if (SubscriptionStore.contains(type, link)) {
                        Notify.show(R.string.subs_exist);
                        return;
                    }
                    SubscriptionStore.add(type, new Subscription(type, name.getText().toString().trim(), link));
                    load();
                })
                .show();
    }

    private EditText createInput(LinearLayout parent, int hint, int inputType) {
        EditText edit = new EditText(this);
        edit.setHint(hint);
        edit.setSingleLine(true);
        edit.setInputType(inputType);
        edit.setTextColor(ContextCompat.getColor(this, R.color.white));
        edit.setHintTextColor(ContextCompat.getColor(this, R.color.white_40));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = ResUtil.dp2px(8);
        parent.addView(edit, params);
        return edit;
    }

    @Override
    public void onUse(Subscription item) {
        Config config = Config.find(item.getUrl(), item.displayName(), type);
        Notify.progress(this);
        Callback callback = new Callback() {
            @Override
            public void success() {
                Notify.dismiss();
                RefreshEvent.config();
                RefreshEvent.video();
                load();
                Notify.show(R.string.subs_switched);
            }

            @Override
            public void error(String msg) {
                Notify.dismiss();
                Notify.show(TextUtils.isEmpty(msg) ? ResUtil.getString(R.string.subs_switch_failed) : msg);
            }
        };
        if (type == Subscription.TYPE_LIVE) LiveConfig.load(config, callback);
        else VodConfig.load(config, callback);
    }

    @Override
    public void onCache(Subscription item) {
        final boolean force = SubscriptionCache.isCached(type, item.getUrl());
        mBinding.status.setText(ResUtil.getString(R.string.subs_cache_fetching));
        SubscriptionCache.cache(type, item.getUrl(), force, new SubscriptionCache.Listener() {
            @Override
            public void onProgress(String stage) {
                mBinding.status.setText(stage);
            }

            @Override
            public void onDone(boolean success, String message) {
                load();
                if (success) Notify.show(ResUtil.getString(R.string.subs_cache_done, message));
                else Notify.show(ResUtil.getString(R.string.subs_cache_failed, message));
            }
        });
    }

    @Override
    public void onMenu(Subscription item) {
        boolean cached = SubscriptionCache.isCached(type, item.getUrl());
        List<String> actions = new ArrayList<>();
        actions.add(ResUtil.getString(R.string.subs_rename));
        actions.add(ResUtil.getString(item.isTop() ? R.string.subs_untop : R.string.subs_top));
        actions.add(ResUtil.getString(R.string.subs_check_one));
        if (cached) actions.add(ResUtil.getString(R.string.subs_clear_cache));
        actions.add(ResUtil.getString(R.string.subs_delete));
        new MaterialAlertDialogBuilder(this)
                .setTitle(item.displayName())
                .setItems(actions.toArray(new String[0]), (dialog, which) -> onMenuAction(item, actions.get(which), cached))
                .show();
    }

    private void onMenuAction(Subscription item, String action, boolean cached) {
        if (action.equals(ResUtil.getString(R.string.subs_rename))) rename(item);
        else if (action.equals(ResUtil.getString(R.string.subs_top)) || action.equals(ResUtil.getString(R.string.subs_untop))) toggleTop(item);
        else if (action.equals(ResUtil.getString(R.string.subs_check_one))) checkOne(item);
        else if (cached && action.equals(ResUtil.getString(R.string.subs_clear_cache))) clearCache(item);
        else if (action.equals(ResUtil.getString(R.string.subs_delete))) delete(item);
    }

    private void rename(Subscription item) {
        EditText edit = new EditText(this);
        edit.setSingleLine(true);
        edit.setText(item.getName());
        edit.setTextColor(ContextCompat.getColor(this, R.color.white));
        FrameLayout container = new FrameLayout(this);
        int padding = ResUtil.dp2px(16);
        container.setPadding(padding, ResUtil.dp2px(8), padding, 0);
        container.addView(edit, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.subs_rename)
                .setView(container)
                .setNegativeButton(R.string.dialog_negative, null)
                .setPositiveButton(R.string.dialog_positive, (dialog, which) -> {
                    List<Subscription> items = SubscriptionStore.getAll(type);
                    for (Subscription entry : items) if (entry.equalsUrl(item.getUrl())) entry.setName(edit.getText().toString().trim());
                    SubscriptionStore.save(type, items);
                    load();
                })
                .show();
    }

    private void toggleTop(Subscription item) {
        List<Subscription> items = SubscriptionStore.getAll(type);
        for (Subscription entry : items) if (entry.equalsUrl(item.getUrl())) entry.setTop(!entry.isTop());
        SubscriptionStore.save(type, items);
        load();
    }

    private void checkOne(Subscription item) {
        if (!SubscriptionChecker.get().checkSingle(type, item.displayName(), item.getUrl(), this::load)) {
            Notify.show(R.string.subs_check_busy);
        }
    }

    private void clearCache(Subscription item) {
        SubscriptionCache.clear(type, item.getUrl());
        load();
        Notify.show(R.string.subs_cache_cleared);
    }

    private void delete(Subscription item) {
        new MaterialAlertDialogBuilder(this)
                .setMessage(ResUtil.getString(R.string.subs_delete_confirm, item.displayName()))
                .setNegativeButton(R.string.dialog_negative, null)
                .setPositiveButton(R.string.dialog_positive, (dialog, which) -> {
                    SubscriptionStore.remove(type, item.getUrl());
                    load();
                })
                .show();
    }

    private void onCheckAll(View view) {
        List<Subscription> items = SubscriptionStore.getAll(type);
        if (!SubscriptionChecker.get().start(items)) Notify.show(R.string.subs_check_busy);
    }

    private void onStop(View view) {
        SubscriptionChecker.get().stop();
    }

    @Override
    public void onCheckChanged() {
        load();
    }

    @Override
    public void onCheckFinished() {
        load();
    }
}
