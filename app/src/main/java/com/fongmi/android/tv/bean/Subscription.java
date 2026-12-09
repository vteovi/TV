package com.fongmi.android.tv.bean;

import android.net.Uri;
import android.text.TextUtils;

import com.google.gson.annotations.SerializedName;

import java.util.Locale;

/**
 * 源项：一条配置地址 + 展示名，外加「类型 / 置顶 / 内置」三个标记。
 *
 * <p>{@code type} 区分点播源与直播源：同一份配置地址可以同时出现在两个列表里，
 * 但两边的配置结构、加载器（{@code VodConfig} / {@code LiveConfig}）都不一样，
 * 所以缓存、检测结果也按类型分开存，互不覆盖。</p>
 *
 * <p>只是列表数据，缓存状态与检测结果分别由
 * {@code SubscriptionCache}、{@code SubscriptionChecker} 按「类型 + 地址」保存，
 * 免得一条源的临时状态混进持久化的列表里。</p>
 */
public class Subscription {

    /** 点播源：sites/parses，由 VodConfig 加载 */
    public static final int TYPE_VOD = 0;
    /** 直播源：lives，由 LiveConfig 加载；也支持 txt/m3u 文本源 */
    public static final int TYPE_LIVE = 1;

    @SerializedName("name")
    private String name;
    @SerializedName("url")
    private String url;
    @SerializedName("type")
    private int type;
    @SerializedName("top")
    private boolean top;
    @SerializedName("builtIn")
    private boolean builtIn;

    public Subscription() {
    }

    public Subscription(String name, String url) {
        this(TYPE_VOD, name, url);
    }

    public Subscription(int type, String name, String url) {
        this.type = type;
        this.name = name;
        this.url = url;
    }

    public int getType() {
        return type == TYPE_LIVE ? TYPE_LIVE : TYPE_VOD;
    }

    public boolean isLive() {
        return getType() == TYPE_LIVE;
    }

    public Subscription setType(int type) {
        this.type = type;
        return this;
    }

    /**
     * 比较用的规整地址：去掉首尾空白，http(s) 忽略大小写并把末尾的 / 去掉，
     * 避免同一个订阅因为多打一个斜杠被当成两条。
     */
    public static String key(String url) {
        if (TextUtils.isEmpty(url)) return "";
        String value = url.trim();
        try {
            Uri uri = Uri.parse(value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) return value;
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (TextUtils.isEmpty(host)) return value;
            String port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
            String path = uri.getEncodedPath() == null ? "" : uri.getEncodedPath();
            while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
            String query = TextUtils.isEmpty(uri.getEncodedQuery()) ? "" : "?" + uri.getEncodedQuery();
            return scheme + "://" + host + port + path + query;
        } catch (Throwable e) {
            return value;
        }
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getUrl() {
        return url == null ? "" : url.trim();
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public boolean isTop() {
        return top;
    }

    public void setTop(boolean top) {
        this.top = top;
    }

    public boolean isBuiltIn() {
        return builtIn;
    }

    public Subscription setBuiltIn(boolean builtIn) {
        this.builtIn = builtIn;
        return this;
    }

    public String key() {
        return key(getUrl());
    }

    /** 卡片上显示的名字：没起名就退回地址里的域名 */
    public String displayName() {
        String value = name == null ? "" : name.trim();
        if (!TextUtils.isEmpty(value)) return value;
        String link = getUrl();
        try {
            String host = Uri.parse(link).getHost();
            if (!TextUtils.isEmpty(host)) return host;
        } catch (Throwable ignored) {
        }
        return link;
    }

    public boolean equalsUrl(String target) {
        return !TextUtils.isEmpty(target) && key().equals(key(target));
    }
}
