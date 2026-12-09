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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 源列表的持久化（存在默认 SharedPreferences 里的一串 JSON，不占数据库表）。
 *
 * <p>点播源与直播源各存一份：{@code subscriptions_vod_v1} / {@code subscriptions_live_v1}，
 * 两个列表互不影响，切 Tab 不会串数据。</p>
 *
 * <p>「当前用哪一条」不存在这里：以 {@code VodConfig} / {@code LiveConfig}
 * 正在加载的配置地址为准，这样设置页换配置、网页遥控推配置都不会和列表对不上。</p>
 */
public final class SubscriptionStore {

    private static final String KEY_VOD = "subscriptions_vod_v1";
    private static final String KEY_LIVE = "subscriptions_live_v1";
    private static final Type TYPE = new TypeToken<List<Subscription>>() {
    }.getType();

    private static final Map<Integer, List<Subscription>> cache = new HashMap<>();

    private SubscriptionStore() {
    }

    private static String key(int type) {
        return type == Subscription.TYPE_LIVE ? KEY_LIVE : KEY_VOD;
    }

    public static synchronized List<Subscription> getAll(int type) {
        int key = normalize(type);
        if (!cache.containsKey(key)) cache.put(key, load(key));
        return new ArrayList<>(cache.get(key));
    }

    public static synchronized void save(int type, List<Subscription> items) {
        int key = normalize(type);
        List<Subscription> saved = new ArrayList<>(items == null ? Collections.emptyList() : items);
        List<Subscription> valid = new ArrayList<>();
        for (Subscription item : saved) {
            if (item == null || TextUtils.isEmpty(item.getUrl())) continue;
            item.setType(key);
            valid.add(item);
        }
        cache.put(key, valid);
        Prefers.put(key(key), App.gson().toJson(valid, TYPE));
    }

    private static List<Subscription> load(int type) {
        List<Subscription> items = new ArrayList<>();
        try {
            String json = Prefers.getString(key(type));
            if (!TextUtils.isEmpty(json)) {
                List<Subscription> saved = App.gson().fromJson(json, TYPE);
                if (saved != null) {
                    Set<String> keys = new HashSet<>();
                    for (Subscription item : saved) {
                        if (item == null || TextUtils.isEmpty(item.getUrl())) continue;
                        if (!keys.add(item.key())) continue;
                        item.setType(type);
                        items.add(item);
                    }
                }
            }
        } catch (Throwable ignored) {
            // 旧数据格式不对就当没有，别让页面起不来
        }
        return items;
    }

    /**
     * 列表为空时把「当前正在用的配置地址」补成第一条，打开页面就有可以缓存的对象。
     * 只在用户从没动过这个列表时补一次，用户主动删空后不再自动塞回来。
     */
    public static synchronized void ensureSeed(int type) {
        int key = normalize(type);
        if (!TextUtils.isEmpty(Prefers.getString(key(key)))) return;
        Config config = key == Subscription.TYPE_LIVE ? Config.live() : Config.vod();
        if (config == null || config.isEmpty()) return;
        save(key, Collections.singletonList(new Subscription(key, config.getName(), config.getUrl())));
    }

    public static synchronized Subscription find(int type, String url) {
        if (TextUtils.isEmpty(url)) return null;
        for (Subscription item : getAll(type)) if (item.equalsUrl(url)) return item;
        return null;
    }

    public static synchronized boolean contains(int type, String url) {
        return find(type, url) != null;
    }

    public static synchronized void add(int type, Subscription item) {
        if (item == null || TextUtils.isEmpty(item.getUrl())) return;
        int key = normalize(type);
        if (contains(key, item.getUrl())) return;
        List<Subscription> items = getAll(key);
        item.setType(key);
        items.add(item);
        save(key, items);
    }

    public static synchronized void remove(int type, String url) {
        int key = normalize(type);
        List<Subscription> items = getAll(key);
        items.removeIf(item -> item.equalsUrl(url));
        save(key, items);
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

    private static int normalize(int type) {
        return type == Subscription.TYPE_LIVE ? Subscription.TYPE_LIVE : Subscription.TYPE_VOD;
    }
}