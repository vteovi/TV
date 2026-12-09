package com.fongmi.android.tv.ui.adapter;

import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.SubscriptionCache;
import com.fongmi.android.tv.api.SubscriptionChecker;
import com.fongmi.android.tv.api.SubscriptionStore;
import com.fongmi.android.tv.bean.Subscription;
import com.fongmi.android.tv.databinding.ItemSubscriptionBinding;
import com.fongmi.android.tv.utils.ResUtil;
import com.google.android.material.color.MaterialColors;

import java.util.ArrayList;
import java.util.List;

/**
 * 订阅列表适配器：一张卡片一条订阅。
 *
 * <p>卡片上的「当前使用 / 已缓存 / 可用性」都不是订阅对象自己的字段，
 * 状态从缓存记录和检测器里现取，所以换缓存、跑检测之后只要 notifyDataSetChanged 就会跟着变。</p>
 */
public class SubscriptionAdapter extends RecyclerView.Adapter<SubscriptionAdapter.ViewHolder> {

    public interface OnClickListener {

        void onItemClick(Subscription item);

        void onItemLongClick(Subscription item, View anchor);

        void onCacheClick(Subscription item);

        void onCheckClick(Subscription item);

        void onMoreClick(Subscription item, View anchor);
    }

    private final List<Subscription> items = new ArrayList<>();
    private final OnClickListener listener;
    private String selectedUrl = "";
    private String loadingUrl;
    private String cachingUrl;

    public SubscriptionAdapter(OnClickListener listener) {
        this.listener = listener;
    }

    public void setItems(List<Subscription> data, String selectedUrl) {
        items.clear();
        if (data != null) items.addAll(SubscriptionStore.sort(data));
        this.selectedUrl = selectedUrl == null ? "" : selectedUrl;
        notifyDataSetChanged();
    }

    public void setLoadingUrl(String url) {
        loadingUrl = url;
    }

    public void setCachingUrl(String url) {
        cachingUrl = url;
    }

    public Subscription getItem(int position) {
        return items.get(position);
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(ItemSubscriptionBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        Subscription item = items.get(position);
        boolean selected = !TextUtils.isEmpty(selectedUrl) && item.equalsUrl(selectedUrl);
        holder.binding.name.setText(item.displayName());
        holder.binding.url.setText(item.getUrl());
        holder.binding.current.setVisibility(selected ? View.VISIBLE : View.GONE);
        holder.binding.pin.setVisibility(item.isTop() ? View.VISIBLE : View.GONE);

        boolean cached = SubscriptionCache.isCached(item.getType(), item.getUrl());
        boolean canCache = SubscriptionCache.canCache(item.getType(), item.getUrl());
        holder.binding.cache.setVisibility(canCache ? View.VISIBLE : View.GONE);
        holder.binding.cache.setText(cached ? R.string.subs_cache_again : R.string.subs_cache);
        holder.binding.cache.setEnabled(!item.getUrl().equals(cachingUrl));
        holder.binding.cacheInfo.setText(cached ? SubscriptionCache.describe(item.getType(), item.getUrl()) : "");

        bindStatus(holder, item, selected);
        holder.binding.card.setOnFocusChangeListener((view, focused) -> applyStroke(holder, selected, focused));
        applyStroke(holder, selected, holder.binding.card.isFocused());

        holder.binding.card.setOnClickListener(view -> listener.onItemClick(item));
        holder.binding.card.setOnLongClickListener(view -> {
            listener.onItemLongClick(item, view);
            return true;
        });
        holder.binding.more.setOnClickListener(view -> listener.onMoreClick(item, view));
        holder.binding.cache.setOnClickListener(view -> listener.onCacheClick(item));
        holder.binding.check.setOnClickListener(view -> listener.onCheckClick(item));
    }

    private void bindStatus(ViewHolder holder, Subscription item, boolean selected) {
        String url = item.getUrl();
        if (url.equals(cachingUrl) || url.equals(loadingUrl)) {
            holder.binding.status.setVisibility(View.VISIBLE);
            holder.binding.status.setTextColor(MaterialColors.getColor(holder.binding.status, com.google.android.material.R.attr.colorPrimary));
            holder.binding.status.setText(url.equals(cachingUrl) ? R.string.subs_caching : R.string.subs_loading_short);
            return;
        }
        SubscriptionChecker.Item check = SubscriptionChecker.get().getItem(item.getType(), url);
        if (check == null || check.state == SubscriptionChecker.STATE_NONE || check.state == SubscriptionChecker.STATE_WAITING) {
            holder.binding.status.setVisibility(View.GONE);
            return;
        }
        holder.binding.status.setVisibility(View.VISIBLE);
        if (check.state == SubscriptionChecker.STATE_RUNNING) {
            holder.binding.status.setTextColor(MaterialColors.getColor(holder.binding.status, com.google.android.material.R.attr.colorPrimary));
            holder.binding.status.setText(R.string.subs_check_running);
        } else if (check.ok) {
            holder.binding.status.setTextColor(MaterialColors.getColor(holder.binding.status, com.google.android.material.R.attr.colorPrimary));
            holder.binding.status.setText(TextUtils.isEmpty(check.detail) ? ResUtil.getString(R.string.subs_check_single_ok, item.displayName()) : check.detail);
        } else {
            holder.binding.status.setTextColor(MaterialColors.getColor(holder.binding.status, com.google.android.material.R.attr.colorError));
            holder.binding.status.setText(TextUtils.isEmpty(check.detail) ? ResUtil.getString(R.string.subs_check_single_fail, item.displayName()) : ResUtil.getString(R.string.subs_check_single_fail_detail, item.displayName(), check.detail));
        }
    }

    /** 当前使用 / 焦点状态用描边宽度和颜色区分，电视遥控器上也看得出来 */
    private void applyStroke(ViewHolder holder, boolean selected, boolean focused) {
        int width = selected || focused ? 2 : 1;
        int color = focused ? com.google.android.material.R.attr.colorPrimary : selected ? com.google.android.material.R.attr.colorPrimary : com.google.android.material.R.attr.colorOutlineVariant;
        holder.binding.card.setStrokeWidth(ResUtil.dp2px(width));
        holder.binding.card.setStrokeColor(MaterialColors.getColor(holder.binding.card, color));
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    public static class ViewHolder extends RecyclerView.ViewHolder {

        private final ItemSubscriptionBinding binding;

        public ViewHolder(@NonNull ItemSubscriptionBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
