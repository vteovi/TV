package com.fongmi.android.tv.ui.adapter;

import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.SubscriptionCache;
import com.fongmi.android.tv.api.SubscriptionChecker;
import com.fongmi.android.tv.bean.Subscription;
import com.fongmi.android.tv.databinding.AdapterSubscriptionBinding;
import com.fongmi.android.tv.utils.ResUtil;

import java.util.ArrayList;
import java.util.List;

public class SubscriptionAdapter extends RecyclerView.Adapter<SubscriptionAdapter.ViewHolder> {

    private final OnClickListener listener;
    private final List<Subscription> items = new ArrayList<>();
    private int type = Subscription.TYPE_VOD;
    private String current = "";

    public interface OnClickListener {

        void onUse(Subscription item);

        void onCache(Subscription item);

        void onMenu(Subscription item);
    }

    public SubscriptionAdapter(OnClickListener listener) {
        this.listener = listener;
    }

    public void setType(int type) {
        this.type = type;
    }

    public void setCurrent(String url) {
        this.current = Subscription.key(url);
        notifyDataSetChanged();
    }

    public void addAll(List<Subscription> data) {
        items.clear();
        if (data != null) items.addAll(data);
        notifyDataSetChanged();
    }

    public Subscription removeAt(int position) {
        if (position < 0 || position >= items.size()) return null;
        Subscription item = items.remove(position);
        notifyItemRemoved(position);
        return item;
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(AdapterSubscriptionBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        Subscription item = items.get(position);
        boolean active = !TextUtils.isEmpty(current) && current.equals(item.key());
        SubscriptionChecker.Item state = SubscriptionChecker.get().getItem(type, item.getUrl());
        holder.binding.name.setText(item.displayName());
        holder.binding.url.setText(item.getUrl());
        holder.binding.name.setTextColor(ContextCompat.getColor(holder.itemView.getContext(), active ? R.color.subs_blue : R.color.white));
        holder.binding.use.setText(ResUtil.getString(active ? R.string.subs_in_use : R.string.subs_use));
        holder.binding.cache.setText(ResUtil.getString(SubscriptionCache.isCached(type, item.getUrl()) ? R.string.subs_recache : R.string.subs_cache));

        String info = SubscriptionCache.describe(type, item.getUrl());
        String check = describeState(state);
        if (TextUtils.isEmpty(check)) holder.binding.info.setText(TextUtils.isEmpty(info) ? ResUtil.getString(R.string.subs_not_cached) : info);
        else holder.binding.info.setText(TextUtils.isEmpty(info) ? check : check + " · " + info);

        int color = R.color.subs_gray;
        if (state != null) {
            if (state.state == SubscriptionChecker.STATE_OK) color = R.color.subs_green;
            else if (state.state == SubscriptionChecker.STATE_FAIL) color = R.color.subs_red;
        }
        holder.binding.info.setTextColor(ContextCompat.getColor(holder.itemView.getContext(), color));

        holder.binding.use.setOnClickListener(v -> listener.onUse(item));
        holder.binding.cache.setOnClickListener(v -> listener.onCache(item));
        holder.binding.getRoot().setOnLongClickListener(v -> {
            listener.onMenu(item);
            return true;
        });
    }

    private String describeState(SubscriptionChecker.Item item) {
        if (item == null) return "";
        switch (item.state) {
            case SubscriptionChecker.STATE_OK:
                return TextUtils.isEmpty(item.detail) ? ResUtil.getString(R.string.subs_check_ok) : item.detail;
            case SubscriptionChecker.STATE_FAIL:
                return ResUtil.getString(R.string.subs_check_fail, item.detail);
            case SubscriptionChecker.STATE_RUNNING:
                return ResUtil.getString(R.string.subs_checking);
            case SubscriptionChecker.STATE_WAITING:
                return ResUtil.getString(R.string.subs_check_waiting);
            default:
                return "";
        }
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    public static class ViewHolder extends RecyclerView.ViewHolder {

        private final AdapterSubscriptionBinding binding;

        public ViewHolder(@NonNull AdapterSubscriptionBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}