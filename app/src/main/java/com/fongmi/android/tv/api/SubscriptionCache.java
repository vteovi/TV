package com.fongmi.android.tv.api;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.net.Download;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Crypto;
import com.github.catvod.utils.Decoder;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Prefers;
import com.github.catvod.utils.Task;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.lang.reflect.Type;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 订阅本地缓存：把配置 JSON 与它依赖的爬虫 jar 提前落到 App 私有目录。
 *
 * <p>缓存过并留有记录的订阅会被当成「只读本地」：切过去时 {@code VodConfig} 直接读这份
 * JSON，不联网也不在后台刷新，源站临时抽风也能进得去。想更新采集站或爬虫，就再点一次
 * 「重新缓存」；点「清除缓存」则恢复成每次联网加载。</p>
 *
 * <p>jar 落在 {@code Path.jar(url)} 上，与 {@code JarLoader} 用的是同一个文件，
 * 所以这里只是提前把文件下好，正式加载时不用再等下载。</p>
 */
public final class SubscriptionCache {

    /** 缓存任务用的 OkHttp tag：清除缓存/退出页面时可以按它取消 */
    public static final String TAG = "subscription_cache";

    private static final String KEY = "subscriptions_cache_v1";
    private static final Type TYPE = new TypeToken<List<Record>>() {
    }.getType();

    public static class Record {
        public String url;
        public long cachedAt;
        public long bytes;
        public int sourceCount;
        public String jarUrl = "";
    }

    public interface Listener {
        /** 后台线程回调，切回主线程由调用方自己决定 */
        void onProgress(String stage);

        void onDone(boolean success, String message);
    }

    private static List<Record> records;

    private SubscriptionCache() {
    }

    public static File dir() {
        File dir = new File(Path.files(), "subscriptions");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File file(String url) {
        return new File(dir(), Crypto.md5(url == null ? "" : url.trim()) + ".json");
    }

    private static synchronized List<Record> all() {
        if (records == null) {
            records = new ArrayList<>();
            try {
                String json = Prefers.getString(KEY);
                if (!TextUtils.isEmpty(json)) {
                    List<Record> saved = App.gson().fromJson(json, TYPE);
                    if (saved != null) for (Record record : saved) {
                        if (record != null && !TextUtils.isEmpty(record.url)) records.add(record);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return records;
    }

    private static synchronized void save() {
        try {
            Prefers.put(KEY, App.gson().toJson(all(), TYPE));
        } catch (Throwable ignored) {
        }
    }

    public static synchronized Record get(String url) {
        if (TextUtils.isEmpty(url)) return null;
        String key = url.trim();
        for (Record record : all()) if (key.equals(record.url)) return record;
        return null;
    }

    /** 只有 http(s) 的远程订阅才有「缓存」这回事 */
    public static boolean canCache(String url) {
        return SubscriptionStore.isRemote(url) && !url.trim().toLowerCase(Locale.ROOT).startsWith("node:");
    }

    private static boolean fileOK(String url) {
        File file = file(url);
        return file.exists() && file.length() > 0;
    }

    public static boolean isCached(String url) {
        return get(url) != null && fileOK(url);
    }

    /**
     * 读缓存里的配置文本；没有缓存（或缓存文件被系统清掉）时返回 null，
     * 调用方据此回落到联网加载。
     */
    public static String readCached(String url) {
        if (!isCached(url)) return null;
        try {
            String text = Path.read(file(url));
            return TextUtils.isEmpty(text) ? null : text;
        } catch (Throwable e) {
            return null;
        }
    }

    public static synchronized void markCached(String url, String json) {
        if (TextUtils.isEmpty(url) || TextUtils.isEmpty(json)) return;
        String key = url.trim();
        Record record = get(key);
        if (record == null) {
            record = new Record();
            record.url = key;
            all().add(record);
        }
        record.cachedAt = System.currentTimeMillis();
        record.bytes = file(key).length();
        record.sourceCount = 0;
        record.jarUrl = "";
        try {
            JsonObject object = Json.parse(json).getAsJsonObject();
            record.sourceCount = size(object, "sites");
            if (record.sourceCount == 0) record.sourceCount = size(object, "urls");
            String spider = Json.safeString(object, "spider");
            if (!TextUtils.isEmpty(spider)) record.jarUrl = spider.split(";md5;")[0].trim();
        } catch (Throwable ignored) {
        }
        save();
    }

    /** 删掉某订阅的缓存（恢复成「切过来就联网刷新」） */
    public static synchronized void clear(String url) {
        if (TextUtils.isEmpty(url)) return;
        String key = url.trim();
        Record record = get(key);
        if (record == null) return;
        boolean delete = file(key).delete();
        if (!delete) file(key).deleteOnExit();
        all().remove(record);
        save();
        deleteJarIfUnused(record.jarUrl, key);
    }

    /** 爬虫 jar 是多个订阅共用的，只有在没人再用时才删 */
    private static void deleteJarIfUnused(String jarUrl, String exceptUrl) {
        if (TextUtils.isEmpty(jarUrl) || !SubscriptionStore.isRemote(jarUrl)) return;
        for (Record other : all()) {
            if (exceptUrl.equals(other.url)) continue;
            if (jarUrl.equals(other.jarUrl)) return;
        }
        try {
            File jar = Path.jar(jarUrl);
            if (jar.exists()) jar.delete();
        } catch (Throwable ignored) {
        }
    }

    /** 卡片上的缓存说明；未缓存返回空串 */
    public static String describe(String url) {
        Record record = get(url);
        if (record == null || !fileOK(url)) return "";
        StringBuilder sb = new StringBuilder(ResUtil.getString(R.string.subs_cached));
        if (record.sourceCount > 0) sb.append(" · ").append(ResUtil.getString(R.string.subs_site_count, record.sourceCount));
        if (!TextUtils.isEmpty(record.jarUrl)) sb.append(" · ").append(ResUtil.getString(R.string.subs_with_spider));
        if (record.cachedAt > 0) sb.append(" · ").append(formatTime(record.cachedAt));
        return sb.toString();
    }

    /** 短说明（只留站点数量和时间），用于状态条那句提示 */
    public static String shortInfo(String url) {
        Record record = get(url);
        if (record == null) return "";
        StringBuilder sb = new StringBuilder();
        if (record.sourceCount > 0) sb.append(ResUtil.getString(R.string.subs_site_count, record.sourceCount));
        if (record.cachedAt > 0) {
            if (sb.length() > 0) sb.append("，");
            sb.append(ResUtil.getString(R.string.subs_cached_at, formatTime(record.cachedAt)));
        }
        return sb.toString();
    }

    public static String formatTime(long timestamp) {
        try {
            return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(timestamp));
        } catch (Throwable e) {
            return "";
        }
    }

    /**
     * 下载并缓存一份订阅配置。
     *
     * @param force true = 重新下载并覆盖（重新缓存），false = 已缓存就不再重复下载
     */
    public static void cache(String url, boolean force, Listener listener) {
        if (!canCache(url)) {
            App.post(() -> listener.onDone(false, ResUtil.getString(R.string.subs_cache_not_supported)));
            return;
        }
        Task.execute(() -> {
            try {
                if (!force && isCached(url)) {
                    App.post(() -> listener.onDone(true, shortInfo(url)));
                    return;
                }
                App.post(() -> listener.onProgress(ResUtil.getString(R.string.subs_cache_fetching)));
                Decoder.Content content = Decoder.load(UrlUtil.convert(url), TAG);
                if (!content.successful()) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_http_error));
                String text = content.text();
                if (TextUtils.isEmpty(text)) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_empty));
                JsonElement element = Json.parse(text);
                if (element == null || !element.isJsonObject()) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_invalid));
                JsonObject object = element.getAsJsonObject();
                if (object.has("msg")) throw new IllegalStateException(ResUtil.getString(R.string.subs_config_msg, Json.safeString(object, "msg")));
                if (object.has("urls")) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_depot));
                File target = file(url);
                Path.write(target, text.getBytes("UTF-8"));
                if (!target.exists() || target.length() <= 0) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_write_failed));
                downloadJar(object, force);
                markCached(url, text);
                App.post(() -> listener.onDone(true, shortInfo(url)));
            } catch (Throwable e) {
                App.post(() -> listener.onDone(false, message(e)));
            }
        });
    }

    /** 提前把爬虫 jar 下到本地（与 JarLoader 共用同一个文件），失败不影响配置缓存 */
    private static void downloadJar(JsonObject object, boolean force) {
        String spider = Json.safeString(object, "spider");
        if (TextUtils.isEmpty(spider)) return;
        String base = spider.split(";md5;")[0].trim();
        if (!SubscriptionStore.isRemote(base)) return;
        try {
            File jar = Path.jar(base);
            if (force && jar.exists() && !jar.delete()) return;
            if (jar.exists() && jar.length() > 0) return;
            Download.create(base, jar).get();
        } catch (Throwable ignored) {
            // jar 下不下来不阻塞「配置已缓存」，正式加载时还会再试一次
        }
    }

    private static int size(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonArray() ? element.getAsJsonArray().size() : 0;
    }

    private static String message(Throwable e) {
        Throwable cause = e;
        while (cause.getCause() != null) cause = cause.getCause();
        String msg = cause.getMessage();
        if (TextUtils.isEmpty(msg)) msg = cause.getClass().getSimpleName();
        return msg;
    }

    /** 退出订阅页时取消还在跑的缓存请求（缓存任务本身不落库，取消无副作用） */
    public static void cancel() {
        OkHttp.cancel(TAG);
    }
}
