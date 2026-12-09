package com.fongmi.android.tv.api;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Depot;
import com.fongmi.android.tv.bean.Subscription;
import com.fongmi.android.tv.utils.ResUtil;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Prefers;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 源可用性检测器（应用级单例）：顺序检测，边检测边把结果丢回主线程。
 *
 * <p>检测没放在页面里，离开页面检测继续跑，回来还能看到进度和结果；
 * 点播源与直播源各维护一份结果表，互不覆盖。</p>
 *
 * <p>单条走的是与正式加载同一条链路：{@code Decoder.getJson()} 取配置正文
 * → 解析 → 点播看 sites、直播看 lives 或 txt/m3u 频道，能解析出来才算可用。</p>
 */
public class SubscriptionChecker {

    public static final int STATE_NONE = 0;
    public static final int STATE_WAITING = 1;
    public static final int STATE_RUNNING = 2;
    public static final int STATE_OK = 3;
    public static final int STATE_FAIL = 4;

    private static final String KEY_RESULT_VOD = "subscriptions_check_vod_v1";
    private static final String KEY_RESULT_LIVE = "subscriptions_check_live_v1";
    private static final Type TYPE = new TypeToken<List<Item>>() {
    }.getType();

    public interface Listener {
        /** 进度或某一项的状态发生变化 */
        void onCheckChanged();

        /** 整轮检测结束（完成或被用户停止） */
        void onCheckFinished();
    }

    public static class Item {
        public String name;
        public String url;
        public int type;
        public int state = STATE_WAITING;
        public String detail = "";

        public boolean ok() {
            return state == STATE_OK;
        }
    }

    private static final SubscriptionChecker INSTANCE = new SubscriptionChecker();

    public static SubscriptionChecker get() {
        return INSTANCE;
    }

    private final Map<Integer, LinkedHashMap<String, Item>> tables = new HashMap<>();
    private final List<Listener> listeners = new ArrayList<>();
    private volatile boolean running;
    private volatile boolean stopped;
    private volatile String current = "";
    private String activeName = "";

    private SubscriptionChecker() {
    }

    private static int normalize(int type) {
        return type == Subscription.TYPE_LIVE ? Subscription.TYPE_LIVE : Subscription.TYPE_VOD;
    }

    private LinkedHashMap<String, Item> table(int type) {
        LinkedHashMap<String, Item> map = tables.get(normalize(type));
        if (map == null) {
            map = new LinkedHashMap<>();
            tables.put(normalize(type), map);
        }
        return map;
    }

    private static String resultKey(int type) {
        return normalize(type) == Subscription.TYPE_LIVE ? KEY_RESULT_LIVE : KEY_RESULT_VOD;
    }

    /** 恢复上一次的检测结果（进程重启后打开页面也能看到） */
    public void restore() {
        for (int type : new int[]{Subscription.TYPE_VOD, Subscription.TYPE_LIVE}) restore(type);
    }

    private void restore(int type) {
        if (!table(type).isEmpty()) return;
        try {
            String json = Prefers.getString(resultKey(type));
            if (TextUtils.isEmpty(json)) return;
            List<Item> saved = App.gson().fromJson(json, TYPE);
            if (saved == null) return;
            for (Item item : saved) {
                if (item == null || TextUtils.isEmpty(item.url)) continue;
                if (table(type).containsKey(item.url)) continue;
                item.type = type;
                if (item.state != STATE_OK) item.state = STATE_FAIL;
                table(type).put(item.url, item);
            }
        } catch (Throwable ignored) {
        }
    }

    private void persist(int type) {
        try {
            List<Item> records = new ArrayList<>();
            for (Item item : table(type).values()) {
                if (item.state != STATE_OK && item.state != STATE_FAIL) continue;
                records.add(item);
            }
            Prefers.put(resultKey(type), App.gson().toJson(records, TYPE));
        } catch (Throwable ignored) {
        }
    }

    public void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    /** 开始一轮检测；已在检测中或没有可检测项时返回 false */
    public boolean start(List<Subscription> subscriptions) {
        if (running) return false;
        if (subscriptions == null || subscriptions.isEmpty()) return false;
        final int type = normalize(subscriptions.get(0).getType());
        LinkedHashMap<String, Item> map = table(type);
        map.clear();
        final List<Item> queue = new ArrayList<>();
        for (Subscription subscription : subscriptions) {
            if (subscription == null) continue;
            String url = subscription.getUrl();
            if (TextUtils.isEmpty(url) || !SubscriptionStore.isCheckable(url)) continue;
            if (map.containsKey(url)) continue;
            Item item = new Item();
            item.type = type;
            item.name = subscription.displayName();
            item.url = url;
            item.state = STATE_WAITING;
            map.put(url, item);
            queue.add(item);
        }
        if (queue.isEmpty()) return false;
        running = true;
        stopped = false;
        activeName = "";
        notifyChanged();
        App.execute(() -> {
            for (Item item : queue) {
                if (stopped) break;
                item.state = STATE_RUNNING;
                current = item.name;
                notifyChanged();
                check(item);
                notifyChanged();
            }
            running = false;
            current = "";
            persist(type);
            notifyChanged();
            notifyFinished();
        });
        return true;
    }

    /** 用户主动停止：未完成的项回到「未检测」 */
    public void stop() {
        if (!running) return;
        stopped = true;
        for (LinkedHashMap<String, Item> map : tables.values()) {
            for (Item item : map.values()) {
                if (item.state == STATE_WAITING || item.state == STATE_RUNNING) {
                    item.state = STATE_NONE;
                    item.detail = "";
                }
            }
        }
        notifyChanged();
    }

    /** 只检测一条源，完成后在主线程回调 */
    public boolean checkSingle(final int type, final String name, final String url, final Runnable onDone) {
        if (running) return false;
        if (!SubscriptionStore.isCheckable(url)) return false;
        final int key = normalize(type);
        Item item = table(key).get(url);
        if (item == null) {
            item = new Item();
            item.type = key;
            item.name = name == null ? "" : name;
            item.url = url;
            table(key).put(url, item);
        }
        final Item target = item;
        target.state = STATE_RUNNING;
        target.detail = "";
        notifyChanged();
        App.execute(() -> {
            check(target);
            App.post(() -> {
                persist(key);
                notifyChanged();
                if (onDone != null) onDone.run();
            });
        });
        return true;
    }

    /** 真正的检测：取配置正文并判断能不能解析出站点 / 直播源 */
    private void check(Item item) {
        try {
            String text = Decoder.getJson(item.url);
            if (TextUtils.isEmpty(text)) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_empty));
            if (item.type == Subscription.TYPE_LIVE && Json.invalid(text)) {
                int lines = countText(text);
                if (lines <= 0) throw new IllegalStateException(ResUtil.getString(R.string.subs_check_no_live));
                item.detail = ResUtil.getString(R.string.subs_check_text_count, lines);
                item.state = STATE_OK;
                return;
            }
            JsonElement element = Json.parse(text);
            if (element == null || !element.isJsonObject()) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_invalid));
            JsonObject object = element.getAsJsonObject();
            if (object.has("msg")) throw new IllegalStateException(Json.safeString(object, "msg"));
            if (object.has("urls")) {
                List<Depot> depots = Depot.arrayFrom(object.getAsJsonArray("urls").toString());
                if (depots.isEmpty()) throw new IllegalStateException(ResUtil.getString(R.string.subs_check_no_line));
                item.detail = ResUtil.getString(R.string.subs_check_line_count, depots.size());
                item.state = STATE_OK;
            } else if (item.type == Subscription.TYPE_LIVE) {
                int lives = countLives(object);
                if (lives <= 0) throw new IllegalStateException(ResUtil.getString(R.string.subs_check_no_live));
                item.detail = ResUtil.getString(R.string.subs_live_count, lives);
                item.state = STATE_OK;
            } else {
                int sites = countSites(object);
                if (sites <= 0) throw new IllegalStateException(ResUtil.getString(R.string.subs_check_no_site));
                item.detail = ResUtil.getString(R.string.subs_site_count, sites);
                item.state = STATE_OK;
            }
        } catch (Throwable e) {
            item.state = STATE_FAIL;
            item.detail = message(e);
        }
    }

    private static int countSites(JsonObject object) {
        JsonElement sites = object.get("sites");
        return sites != null && sites.isJsonArray() ? sites.getAsJsonArray().size() : 0;
    }

    private static int countLives(JsonObject object) {
        JsonElement lives = object.get("lives");
        if (lives != null && lives.isJsonArray()) return lives.getAsJsonArray().size();
        return countSites(object);
    }

    private static int countText(String text) {
        int count = 0;
        for (String line : text.split("\\r?\\n")) {
            String value = line.trim();
            if (value.isEmpty() || value.startsWith("#")) continue;
            count++;
        }
        return count;
    }

    private static String message(Throwable e) {
        Throwable cause = e;
        while (cause.getCause() != null) cause = cause.getCause();
        String msg = cause.getMessage();
        if (TextUtils.isEmpty(msg)) msg = cause.getClass().getSimpleName();
        return msg;
    }

    private void notifyChanged() {
        for (Listener listener : new ArrayList<>(listeners)) {
            try {
                listener.onCheckChanged();
            } catch (Throwable ignored) {
            }
        }
    }

    private void notifyFinished() {
        for (Listener listener : new ArrayList<>(listeners)) {
            try {
                listener.onCheckFinished();
            } catch (Throwable ignored) {
            }
        }
    }

    public boolean isRunning() {
        return running;
    }

    public boolean isStopped() {
        return stopped;
    }

    public String getCurrentName() {
        return current == null ? "" : current;
    }

    public int getOkCount(int type) {
        int ok = 0;
        for (Item item : table(type).values()) if (item.state == STATE_OK) ok++;
        return ok;
    }

    public int getFailCount(int type) {
        int fail = 0;
        for (Item item : table(type).values()) if (item.state == STATE_FAIL) fail++;
        return fail;
    }

    public boolean hasResult(int type) {
        return !table(type).isEmpty();
    }

    public Item getItem(int type, String url) {
        if (url == null) return null;
        return table(type).get(url);
    }

    /** 只保留仍在该类型列表里的记录，别让状态条数字与列表对不上 */
    public void retainResults(int type, List<String> validUrls) {
        if (running || validUrls == null) return;
        int key = normalize(type);
        LinkedHashMap<String, Item> map = table(key);
        boolean changed = map.keySet().retainAll(validUrls);
        if (changed) {
            persist(key);
            notifyChanged();
        }
    }

    public void removeResults(int type, List<String> urls) {
        if (urls == null || urls.isEmpty()) return;
        int key = normalize(type);
        LinkedHashMap<String, Item> map = table(key);
        for (String url : urls) map.remove(url);
        persist(key);
        notifyChanged();
    }
}