package com.fongmi.android.tv.api;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Subscription;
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 源本地缓存：把配置正文（点播 JSON / 直播 JSON 或 txt、m3u）与它依赖的爬虫 jar
 * 提前落到 App 私有目录，按点播、直播分开放。
 *
 * <p>缓存过并留有记录的源会被当成「只读本地」：切过去时 {@code VodConfig} /
 * {@code LiveConfig} 直接读这份文件，不联网也不在后台刷新，源站临时抽风也能进得去。
 * 想更新采集站、频道或爬虫，就再点一次「重新缓存」；点「清除缓存」则恢复成每次联网加载。</p>
 *
 * <p>jar 落在 {@code Path.jar(url)} 上，与 {@code JarLoader} 用的是同一个文件，
 * 所以这里只是提前把文件下好，正式加载时不用再等下载。</p>
 */
public final class SubscriptionCache {

    /** 缓存任务用的 OkHttp tag：清除缓存/退出页面时可以按它取消 */
    public static final String TAG = "subscription_cache";

    private static final String KEY_VOD = "subscriptions_cache_v1";
    private static final String KEY_LIVE = "subscriptions_cache_live_v1";
    private static final Type TYPE = new TypeToken<List<Record>>() {
    }.getType();

    public static class Record {
        public String url;
        public int type;
        public long cachedAt;
        public long bytes;
        public int sourceCount;
        public String jarUrl = "";
        /** true = 文本源（txt/m3u），没有 JSON 结构可解析 */
        public boolean text;
    }

    public interface Listener {
        /** 后台线程回调，切回主线程由调用方自己决定 */
        void onProgress(String stage);

        void onDone(boolean success, String message);
    }

    private static final Map<Integer, List<Record>> records = new HashMap<>();

    private SubscriptionCache() {
    }

    private static int normalize(int type) {
        return type == Subscription.TYPE_LIVE ? Subscription.TYPE_LIVE : Subscription.TYPE_VOD;
    }

    private static String key(int type) {
        return type == Subscription.TYPE_LIVE ? KEY_LIVE : KEY_VOD;
    }

    public static File dir(int type) {
        File dir = new File(new File(Path.files(), "subscriptions"), type == Subscription.TYPE_LIVE ? "live" : "vod");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File file(int type, String url) {
        return new File(dir(normalize(type)), Crypto.md5(url == null ? "" : url.trim()) + ".json");
    }

    private static synchronized List<Record> all(int type) {
        int key = normalize(type);
        List<Record> list = records.get(key);
        if (list != null) return list;
        list = new ArrayList<>();
        try {
            String json = Prefers.getString(key(key));
            if (!TextUtils.isEmpty(json)) {
                List<Record> saved = App.gson().fromJson(json, TYPE);
                if (saved != null) for (Record record : saved) {
                    if (record == null || TextUtils.isEmpty(record.url)) continue;
                    record.type = key;
                    list.add(record);
                }
            }
        } catch (Throwable ignored) {
        }
        records.put(key, list);
        return list;
    }

    private static synchronized void save(int type) {
        try {
            Prefers.put(key(type), App.gson().toJson(all(type), TYPE));
        } catch (Throwable ignored) {
        }
    }

    public static synchronized Record get(int type, String url) {
        if (TextUtils.isEmpty(url)) return null;
        String key = url.trim();
        for (Record record : all(type)) if (key.equals(record.url)) return record;
        return null;
    }

    /** 只有 http(s) 的远程源才有「缓存」这回事 */
    public static boolean canCache(int type, String url) {
        if (!SubscriptionStore.isRemote(url)) return false;
        return normalize(type) == Subscription.TYPE_LIVE || !url.trim().toLowerCase(Locale.ROOT).startsWith("node:");
    }

    private static boolean fileOK(int type, String url) {
        File file = file(type, url);
        return file.exists() && file.length() > 0;
    }

    public static boolean isCached(int type, String url) {
        return get(type, url) != null && fileOK(type, url);
    }

    /**
     * 读缓存里的配置正文；没有缓存（或缓存文件被系统清掉）时返回 null，
     * 调用方据此回落到联网加载。
     */
    public static String readCached(int type, String url) {
        if (!isCached(type, url)) return null;
        try {
            String text = Path.read(file(type, url));
            return TextUtils.isEmpty(text) ? null : text;
        } catch (Throwable e) {
            return null;
        }
    }

    public static synchronized void markCached(int type, String url, String text) {
        if (TextUtils.isEmpty(url) || TextUtils.isEmpty(text)) return;
        int key = normalize(type);
        String target = url.trim();
        Record record = get(key, target);
        if (record == null) {
            record = new Record();
            record.url = target;
            record.type = key;
            all(key).add(record);
        }
        record.cachedAt = System.currentTimeMillis();
        record.bytes = file(key, target).length();
        record.sourceCount = 0;
        record.jarUrl = "";
        record.text = !Json.isObj(text);
        try {
            if (!record.text) {
                JsonObject object = Json.parse(text).getAsJsonObject();
                record.sourceCount = countSources(key, object);
                String spider = Json.safeString(object, "spider");
                if (!TextUtils.isEmpty(spider)) record.jarUrl = spider.split(";md5;")[0].trim();
            } else {
                record.sourceCount = countText(text);
            }
        } catch (Throwable ignored) {
        }
        save(key);
    }

    /** 删掉某条源的缓存（恢复成「切过来就联网刷新」） */
    public static synchronized void clear(int type, String url) {
        if (TextUtils.isEmpty(url)) return;
        int key = normalize(type);
        String target = url.trim();
        Record record = get(key, target);
        if (record == null) return;
        File file = file(key, target);
        if (!file.delete() && file.exists()) file.deleteOnExit();
        all(key).remove(record);
        save(key);
        deleteJarIfUnused(record.jarUrl, key, target);
    }

    /** 爬虫 jar 是多个源共用的，只有在没人再用时才删 */
    private static void deleteJarIfUnused(String jarUrl, int type, String exceptUrl) {
        if (TextUtils.isEmpty(jarUrl) || !SubscriptionStore.isRemote(jarUrl)) return;
        for (Record other : all(type)) {
            if (exceptUrl.equals(other.url)) continue;
            if (jarUrl.equals(other.jarUrl)) return;
        }
        for (Record other : all(other(type))) if (jarUrl.equals(other.jarUrl)) return;
        try {
            File jar = Path.jar(jarUrl);
            if (jar.exists()) jar.delete();
        } catch (Throwable ignored) {
        }
    }

    private static int other(int type) {
        return type == Subscription.TYPE_LIVE ? Subscription.TYPE_VOD : Subscription.TYPE_LIVE;
    }

    /** 卡片上的缓存说明；未缓存返回空串 */
    public static String describe(int type, String url) {
        Record record = get(type, url);
        if (record == null || !fileOK(type, url)) return "";
        StringBuilder sb = new StringBuilder(ResUtil.getString(R.string.subs_cached));
        if (record.sourceCount > 0) sb.append(" · ").append(ResUtil.getString(countRes(type, record.text), record.sourceCount));
        if (!TextUtils.isEmpty(record.jarUrl)) sb.append(" · ").append(ResUtil.getString(R.string.subs_with_spider));
        if (record.cachedAt > 0) sb.append(" · ").append(formatTime(record.cachedAt));
        return sb.toString();
    }

    /** 短说明（只留数量和时间），用于状态条那句提示 */
    public static String shortInfo(int type, String url) {
        Record record = get(type, url);
        if (record == null) return "";
        StringBuilder sb = new StringBuilder();
        if (record.sourceCount > 0) sb.append(ResUtil.getString(countRes(type, record.text), record.sourceCount));
        if (record.cachedAt > 0) {
            if (sb.length() > 0) sb.append("，");
            sb.append(ResUtil.getString(R.string.subs_cached_at, formatTime(record.cachedAt)));
        }
        return sb.toString();
    }

    private static int countRes(int type, boolean text) {
        if (text) return R.string.subs_check_text;
        return type == Subscription.TYPE_LIVE ? R.string.subs_live_count : R.string.subs_site_count;
    }

    public static String formatTime(long timestamp) {
        try {
            return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(timestamp));
        } catch (Throwable e) {
            return "";
        }
    }

    /**
     * 下载并缓存一份源配置。
     *
     * @param force true = 重新下载并覆盖（重新缓存），false = 已缓存就不再重复下载
     */
    public static void cache(int type, String url, boolean force, Listener listener) {
        int key = normalize(type);
        if (!canCache(key, url)) {
            App.post(() -> listener.onDone(false, ResUtil.getString(R.string.subs_cache_not_supported)));
            return;
        }
        Task.execute(() -> {
            try {
                if (!force && isCached(key, url)) {
                    App.post(() -> listener.onDone(true, shortInfo(key, url)));
                    return;
                }
                App.post(() -> listener.onProgress(ResUtil.getString(R.string.subs_cache_fetching)));
                Decoder.Content content = Decoder.load(UrlUtil.convert(url), TAG);
                if (!content.successful()) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_http_error));
                String text = content.text();
                if (TextUtils.isEmpty(text)) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_empty));
                boolean json = Json.isObj(text);
                if (key == Subscription.TYPE_VOD && !json) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_invalid));
                if (json) {
                    JsonElement element = Json.parse(text);
                    if (element == null || !element.isJsonObject()) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_invalid));
                    JsonObject object = element.getAsJsonObject();
                    if (object.has("msg")) throw new IllegalStateException(ResUtil.getString(R.string.subs_config_msg, Json.safeString(object, "msg")));
                    if (object.has("urls")) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_depot));
                    if (key == Subscription.TYPE_LIVE && countSources(key, object) <= 0) throw new IllegalStateException(ResUtil.getString(R.string.subs_check_no_live));
                }
                File target = file(key, url);
                Path.write(target, text.getBytes("UTF-8"));
                if (!target.exists() || target.length() <= 0) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_write_failed));
                if (json) downloadJar(Json.parse(text).getAsJsonObject(), force);
                markCached(key, url, text);
                App.post(() -> listener.onDone(true, shortInfo(key, url)));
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

    /** 点播看 sites，直播看 lives；仓库配置看 urls */
    private static int countSources(int type, JsonObject object) {
        int lives = size(object, "lives");
        if (lives > 0) return lives;
        int sites = size(object, "sites");
        if (sites > 0) return sites;
        return size(object, "urls");
    }

    /** 文本源按非注释行数估个频道数，估不准也没关系 */
    private static int countText(String text) {
        int count = 0;
        for (String line : text.split("\\r?\\n")) {
            String value = line.trim();
            if (value.isEmpty() || value.startsWith("#")) continue;
            count++;
        }
        return count;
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

    /** 退出页面时取消还在跑的缓存请求（缓存任务本身不落库，取消无副作用） */
    public static void cancel() {
        OkHttp.cancel(TAG);
    }
}