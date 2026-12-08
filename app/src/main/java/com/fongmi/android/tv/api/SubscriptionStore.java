package com.fongmi.android.tv.api;

import android.net.Uri;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Subscription;
import com.github.catvod.utils.Prefers;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 订阅列表的持久化（存在默认 SharedPreferences 里的一串 JSON，不占数据库表）。
 *
 * <p>选中状态不在这里存：当前用哪一条以 {@code VodConfig} 正在加载的配置地址为准，
 * 这样设置页里换配置、网页遥控推配置都不会和订阅列表对不上。</p>
 */
public final class SubscriptionStore {

    private static final String KEY = "subscriptions_v1";
    private static final Type TYPE = new TypeToken<List<Subscription>>() {
    }.getType();

    private static List<Subscription> cache;

    private SubscriptionStore() {
    }

    public static synchronized List<Subscription> getAll() {
        if (cache == null) cache = load();
        return new ArrayList<>(cache);
    }

    public static synchronized void save(List<Subscription> items) {
        cache = new ArrayList<>(items == null ? Collections.emptyList() : items);
        cache.removeIf(item -> TextUtils.isEmpty(item.getUrl()));
        Prefers.put(KEY, App.gson().toJson(cache, TYPE));
    }

    private static List<Subscription> load() {
        List<Subscription> items = new ArrayList<>();
        try {
            String json = Prefers.getString(KEY);
            if (!TextUtils.isEmpty(json)) {
                List<Subscription> saved = App.gson().fromJson(json, TYPE);
                if (saved != null) {
                    Set<String> keys = new HashSet<>();
                    for (Subscription item : saved) {
                        if (item == null || TextUtils.isEmpty(item.getUrl())) continue;
                        if (!keys.add(item.key())) continue;
                        items.add(item);
                    }
                }
            }
        } catch (Throwable ignored) {
            // 旧数据格式不对就当没有，别让订阅页起不来
        }
        return items;
    }

    /**
     * 列表里没有任何订阅时，把「当前正在用的配置地址」补成第一条订阅，
     * 这样打开订阅页就有一个可以缓存/检测的对象，而不是空列表。
     *
     * <p>只在用户从没动过订阅列表时补一次：用户主动把列表删空以后，
     * 不该每次进页面又把当前配置塞回来。</p>
     */
    public static synchronized void ensureSeed() {
        if (!TextUtils.isEmpty(Prefers.getString(KEY))) return;
        Config config = Config.vod();
        if (config.isEmpty()) return;
        Subscription item = new Subscription(config.getName(), config.getUrl());
        save(Collections.singletonList(item));
    }

    public static synchronized Subscription find(String url) {
        if (TextUtils.isEmpty(url)) return null;
        for (Subscription item : getAll()) if (item.equalsUrl(url)) return item;
        return null;
    }

    public static synchronized boolean contains(String url) {
        return find(url) != null;
    }

    public static synchronized void add(Subscription item) {
        if (item == null || TextUtils.isEmpty(item.getUrl())) return;
        if (contains(item.getUrl())) return;
        List<Subscription> items = getAll();
        items.add(item);
        save(items);
    }

    public static synchronized void remove(String url) {
        List<Subscription> items = getAll();
        items.removeIf(item -> item.equalsUrl(url));
        save(items);
    }

    /** 置顶的在上面；其余保持原有顺序（稳定排序） */
    public static List<Subscription> sort(List<Subscription> items) {
        List<Subscription> sorted = new ArrayList<>(items);
        sorted.sort((a, b) -> Boolean.compare(b.isTop(), a.isTop()));
        return sorted;
    }

    /** 只有 http(s) 的远程地址才有「联网加载」这回事 */
    public static boolean isRemote(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String value = url.trim().toLowerCase(Locale.ROOT);
        if (!value.startsWith("http://") && !value.startsWith("https://")) return false;
        try {
            return !TextUtils.isEmpty(Uri.parse(value).getHost());
        } catch (Throwable e) {
            return false;
        }
    }

    /** 本地配置：assets / file 这类不走网络，既不用缓存也检测不出真实可用性 */
    public static boolean isLocal(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String value = url.trim().toLowerCase(Locale.ROOT);
        return value.startsWith("assets://") || value.startsWith("file://") || value.startsWith("content://") || value.startsWith("/");
    }

    public static boolean isCheckable(String url) {
        return isRemote(url);
    }
}
