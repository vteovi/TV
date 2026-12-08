package com.fongmi.android.tv.bean;

import android.net.Uri;
import android.text.TextUtils;

import com.google.gson.annotations.SerializedName;

import java.util.Locale;

/**
 * 订阅项：一条配置地址 + 展示名，外加「置顶 / 内置」两个标记。
 *
 * <p>只是列表数据，缓存状态与检测结果分别由
 * {@code SubscriptionCache}、{@code SubscriptionChecker} 按地址保存，
 * 免得一条订阅的临时状态混进持久化的列表里。</p>
 */
public class Subscription {

    @SerializedName("name")
    private String name;
    @SerializedName("url")
    private String url;
    @SerializedName("top")
    private boolean top;
    @SerializedName("builtIn")
    private boolean builtIn;

    public Subscription() {
    }

    public Subscription(String name, String url) {
        this.name = name;
        this.url = url;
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
