package com.fongmi.android.tv.api;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.node.NodeRuntime;
import com.fongmi.android.tv.bean.Depot;
import com.fongmi.android.tv.bean.Subscription;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Decoder;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Prefers;
import com.github.catvod.utils.Task;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 源可用性检测器（应用级单例）。
 *
 * <p>检测没放在页面里，是为了三件事：</p>
 * <ul>
 *     <li>离开页面、切到别的页面时检测继续跑，回来还能接着看进度和结果；</li>
 *     <li>每一项的状态（排队 / 检测中 / 可用 / 不可用）随时可被列表读取，边检测边显示；</li>
 *     <li>只有用户点「停止」才中断，页面销毁不再顺手取消请求。</li>
 * </ul>
 *
 * <p>点播源与直播源各自维护一份结果表，互不覆盖；同一时刻只跑一轮检测。
 * 单条走的是与正式加载同一条链路：取配置文本（含解密与相对路径修正）→ 解析
 * → 点播看 sites、直播看 lives 或 txt/m3u 频道，能解析出来才算可用。</p>
 */
public class SubscriptionChecker {

    /** 未检测 */
    public static final int STATE_NONE = 0;
    /** 排队等待检测 */
    public static final int STATE_WAITING = 1;
    /** 正在检测 */
    public static final int STATE_RUNNING = 2;
    /** 可用 */
    public static final int STATE_OK = 3;
    /** 不可用 */
    public static final int STATE_FAIL = 4;

    /** 单条最长等待时间：网络自己会超时，这里再兜一层，防止回调彻底不来把队列卡死 */
    private static final long ITEM_TIMEOUT_MS = 20000L;

    private static final String KEY_RESULT_VOD = "subscriptions_check_v1";
    private static final String KEY_RESULT_LIVE = "subscriptions_check_live_v1";
    private static final String KEY_TIME_VOD = "subscriptions_check_time_v1";
    private static final String KEY_TIME_LIVE = "subscriptions_check_live_time_v1";
    private static final String TAG = "subscription_check";

    private static final Type TYPE = new TypeToken<List<Record>>() {
    }.getType();

    public interface Listener {
        /** 进度或某一项的状态发生变化 */
        void onCheckChanged();

        /** 整轮检测结束（完成或被用户停止） */
        void onCheckFinished();
    }

    /** 持久化用的精简结构 */
    public static class Record {
        public String name;
        public String url;
        public int type;
        public int state;
        public boolean ok;
        public String detail;
    }

    public static class Item {
        public final int type;
        public final String name;
        public final String url;
        public int state = STATE_WAITING;
        public boolean ok;
        public String detail = "";

        Item(int type, String name, String url) {
            this.type = type;
            this.name = name == null ? "" : name.trim();
            this.url = url;
        }
    }

    private static final SubscriptionChecker INSTANCE = new SubscriptionChecker();

    public static SubscriptionChecker get() {
        return INSTANCE;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Integer, LinkedHashMap<String, Item>> tables = new HashMap<>();
    private final Map<Integer, List<String>> queues = new HashMap<>();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private int activeType = Subscription.TYPE_VOD;
    private int cursor;
    private int round;
    private boolean running;
    private boolean stopped;
    private long startTime;
    private final Map<Integer, Long> costMap = new HashMap<>();
    /** 整轮完成但结果还没被页面消费（后台完成时用，回到页面再弹结果并重排） */
    private boolean resultPending;
    private Runnable timeoutTask;
    private boolean restored;
    /** 上一次完成检测的时间 */
    private final Map<Integer, Long> savedAtMap = new HashMap<>();

    private SubscriptionChecker() {
    }

    private static int normalize(int type) {
        return type == Subscription.TYPE_LIVE ? Subscription.TYPE_LIVE : Subscription.TYPE_VOD;
    }

    private LinkedHashMap<String, Item> table(int type) {
        return tables.computeIfAbsent(normalize(type), key -> new LinkedHashMap<>());
    }

    private List<String> queue(int type) {
        return queues.computeIfAbsent(normalize(type), key -> new ArrayList<>());
    }

    private static String resultKey(int type) {
        return normalize(type) == Subscription.TYPE_LIVE ? KEY_RESULT_LIVE : KEY_RESULT_VOD;
    }

    private static String timeKey(int type) {
        return normalize(type) == Subscription.TYPE_LIVE ? KEY_TIME_LIVE : KEY_TIME_VOD;
    }

    /**
     * 恢复上一次的检测结果（进程重启后打开页面也能看到）。
     * 幂等；正在检测或已有本轮结果时不覆盖。
     */
    public void restore() {
        if (restored) return;
        restored = true;
        if (running) return;
        for (int type : new int[]{Subscription.TYPE_VOD, Subscription.TYPE_LIVE}) restore(type);
    }

    private void restore(int type) {
        if (!table(type).isEmpty()) return;
        try {
            String json = Prefers.getString(resultKey(type));
            if (!TextUtils.isEmpty(json)) {
                List<Record> saved = App.gson().fromJson(json, TYPE);
                if (saved != null) for (Record record : saved) {
                    if (record == null || TextUtils.isEmpty(record.url)) continue;
                    if (table(type).containsKey(record.url)) continue;
                    Item item = new Item(type, record.name, record.url);
                    item.ok = record.ok;
                    item.state = record.state == STATE_OK ? STATE_OK : STATE_FAIL;
                    item.detail = record.detail == null ? "" : record.detail;
                    table(type).put(record.url, item);
                    queue(type).add(record.url);
                }
            }
            String meta = Prefers.getString(timeKey(type));
            if (!TextUtils.isEmpty(meta) && meta.contains(",")) {
                String[] parts = meta.split(",");
                savedAtMap.put(type, parseLong(parts[0]));
                costMap.put(type, parseLong(parts.length > 1 ? parts[1] : "0"));
            }
        } catch (Throwable ignored) {
            // 旧数据格式不对就当没有
        }
    }

    /** 把本轮（或清除后的剩余）结果写盘，下次打开页面直接可见 */
    private void persist(int type) {
        List<Record> records = new ArrayList<>();
        for (String url : queue(type)) {
            Item item = table(type).get(url);
            if (item == null) continue;
            if (item.state != STATE_OK && item.state != STATE_FAIL) continue;
            Record record = new Record();
            record.name = item.name;
            record.url = item.url;
            record.type = item.type;
            record.state = item.state;
            record.ok = item.ok;
            record.detail = item.detail;
            records.add(record);
        }
        try {
            Prefers.put(resultKey(type), App.gson().toJson(records, TYPE));
            Prefers.put(timeKey(type), savedAtMap.getOrDefault(type, 0L) + "," + costMap.getOrDefault(type, 0L));
        } catch (Throwable ignored) {
        }
    }

    /** 删掉指定源的检测记录（「清除不可用」之后调用） */
    public void removeResults(int type, List<String> urls) {
        if (urls == null || urls.isEmpty()) return;
        int key = normalize(type);
        for (String url : urls) {
            table(key).remove(url);
            queue(key).remove(url);
            if (key == activeType && cursor > 0) cursor = Math.min(cursor, queue(key).size());
        }
        savedAtMap.put(key, System.currentTimeMillis());
        persist(key);
        notifyChanged();
    }

    /** 只保留仍在该类型列表里的记录，别让状态条数字与列表对不上 */
    public void retainResults(int type, List<String> validUrls) {
        if (running || validUrls == null) return;
        int key = normalize(type);
        Set<String> keep = new HashSet<>(validUrls);
        boolean changed = false;
        for (String url : new ArrayList<>(queue(key))) {
            if (!keep.contains(url)) {
                table(key).remove(url);
                queue(key).remove(url);
                changed = true;
            }
        }
        if (changed) {
            persist(key);
            notifyChanged();
        }
    }

    public long getSavedAt(int type) {
        return savedAtMap.getOrDefault(normalize(type), 0L);
    }

    private static long parseLong(String text) {
        try {
            return Long.parseLong(text.trim());
        } catch (Throwable e) {
            return 0L;
        }
    }

    public void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    /**
     * 开始一轮检测（列表里所有项应当属于同一类型，按第一项的类型建表）。
     *
     * @return 已经在检测中，或没有可检测项时返回 false
     */
    public boolean start(List<Subscription> subscriptions) {
        if (running) return false;
        if (subscriptions == null || subscriptions.isEmpty()) return false;
        int type = subscriptions.get(0) == null ? Subscription.TYPE_VOD : subscriptions.get(0).getType();
        type = normalize(type);
        table(type).clear();
        queue(type).clear();
        for (Subscription subscription : subscriptions) {
            if (subscription == null) continue;
            String url = subscription.getUrl();
            if (TextUtils.isEmpty(url) || table(type).containsKey(url)) continue;
            table(type).put(url, new Item(type, subscription.getName(), url));
            queue(type).add(url);
        }
        if (queue(type).isEmpty()) return false;

        activeType = type;
        round++;
        cursor = 0;
        running = true;
        stopped = false;
        resultPending = false;
        costMap.put(type, 0L);
        startTime = System.currentTimeMillis();
        notifyChanged();
        checkNext(round);
        return true;
    }

    /** 用户主动停止：在途结果全部作废，未检测项回到「未检测」 */
    public void stop() {
        if (!running) return;
        round++;
        running = false;
        stopped = true;
        cancelTimeout();
        OkHttp.cancel(TAG);
        long cost = Math.max(0, System.currentTimeMillis() - startTime);
        costMap.put(activeType, cost);
        for (String url : queue(activeType)) {
            Item item = table(activeType).get(url);
            if (item != null && (item.state == STATE_WAITING || item.state == STATE_RUNNING)) {
                item.state = STATE_NONE;
                item.detail = "";
            }
        }
        resultPending = false;
        notifyChanged();
        notifyFinished();
    }

    /**
     * 只检测一条源（卡片上的「检测」）。
     *
     * @param onDone 该条出结果后在主线程回调（可为空）
     * @return false 表示整轮检测正在进行或参数无效
     */
    public boolean checkSingle(int type, String name, String url, Runnable onDone) {
        if (running) return false;
        if (!SubscriptionStore.isCheckable(url)) return false;
        int key = normalize(type);
        final String target = url;
        Item item = table(key).get(target);
        if (item == null) {
            item = new Item(key, name, target);
            table(key).put(target, item);
            queue(key).add(target);
        }
        item.state = STATE_RUNNING;
        item.ok = false;
        item.detail = "";
        notifyChanged();
        checkAsync(key, target, (ok, detail) -> App.post(() -> {
            Item current = table(key).get(target);
            // 整轮检测已经开始（会清空结果表）就不用再改状态了
            if (current != null && current.state == STATE_RUNNING) {
                current.ok = ok;
                current.state = ok ? STATE_OK : STATE_FAIL;
                current.detail = detail == null ? "" : detail;
                savedAtMap.put(key, System.currentTimeMillis());
                persist(key);
                notifyChanged();
            }
            if (onDone != null) onDone.run();
        }));
        return true;
    }

    private void checkNext(final int currentRound) {
        if (!running || currentRound != round) return;
        List<String> urls = queue(activeType);
        if (cursor >= urls.size()) {
            finish(currentRound);
            return;
        }
        final String url = urls.get(cursor);
        Item item = table(activeType).get(url);
        if (item == null) {
            cursor++;
            checkNext(currentRound);
            return;
        }
        item.state = STATE_RUNNING;
        notifyChanged();
        scheduleTimeout(currentRound, url);
        checkAsync(activeType, url, (ok, detail) -> main.post(() -> {
            if (!running || currentRound != round) return;
            Item target = table(activeType).get(url);
            // 已被超时逻辑判过，忽略迟到的回调
            if (target == null || target.state != STATE_RUNNING) return;
            cancelTimeout();
            target.ok = ok;
            target.state = ok ? STATE_OK : STATE_FAIL;
            target.detail = detail == null ? "" : detail;
            cursor++;
            notifyChanged();
            checkNext(currentRound);
        }));
    }

    private interface Result {
        void onResult(boolean ok, String detail);
    }

    /** 真正的检测：取配置文本并判断能不能解析出站点 / 直播源 */
    private void checkAsync(int type, String url, Result result) {
        Task.execute(() -> {
            boolean ok;
            String detail;
            try {
                if (NodeRuntime.isConfig(url)) {
                    ok = false;
                    detail = ResUtil.getString(R.string.subs_check_local_only);
                } else {
                    Decoder.Content content = Decoder.load(UrlUtil.convert(url), TAG);
                    if (!content.successful()) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_http_error));
                    String text = content.text();
                    if (TextUtils.isEmpty(text)) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_empty));
                    if (type == Subscription.TYPE_LIVE && !Json.isObj(text)) {
                        int lines = countText(text);
                        if (lines <= 0) throw new IllegalStateException(ResUtil.getString(R.string.subs_check_no_live));
                        ok = true;
                        detail = ResUtil.getString(R.string.subs_check_text_count, lines);
                    } else {
                        JsonElement element = Json.parse(text);
                        if (element == null || !element.isJsonObject()) throw new IllegalStateException(ResUtil.getString(R.string.subs_cache_invalid));
                        JsonObject object = element.getAsJsonObject();
                        if (object.has("msg")) throw new IllegalStateException(ResUtil.getString(R.string.subs_config_msg, Json.safeString(object, "msg")));
                        if (object.has("urls")) {
                            List<Depot> depots = Depot.arrayFrom(object.getAsJsonArray("urls").toString());
                            if (depots.isEmpty()) throw new IllegalStateException(ResUtil.getString(R.string.subs_check_no_line));
                            ok = true;
                            detail = ResUtil.getString(R.string.subs_check_line_count, depots.size());
                        } else if (type == Subscription.TYPE_LIVE) {
                            int lives = countLives(object);
                            if (lives <= 0) throw new IllegalStateException(ResUtil.getString(R.string.subs_check_no_live));
                            ok = true;
                            detail = ResUtil.getString(R.string.subs_live_count, lives);
                        } else {
                            int sites = countSites(object);
                            if (sites <= 0) throw new IllegalStateException(ResUtil.getString(R.string.subs_check_no_site));
                            ok = true;
                            detail = ResUtil.getString(R.string.subs_site_count, sites);
                        }
                    }
                }
            } catch (Throwable e) {
                ok = false;
                detail = message(e);
            }
            result.onResult(ok, detail);
        });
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

    private void scheduleTimeout(final int currentRound, final String url) {
        cancelTimeout();
        timeoutTask = () -> {
            if (!running || currentRound != round) return;
            Item item = table(activeType).get(url);
            if (item == null || item.state != STATE_RUNNING) return;
            item.ok = false;
            item.state = STATE_FAIL;
            item.detail = ResUtil.getString(R.string.subs_check_timeout);
            cursor++;
            notifyChanged();
            checkNext(currentRound);
        };
        main.postDelayed(timeoutTask, ITEM_TIMEOUT_MS);
    }

    private void cancelTimeout() {
        if (timeoutTask != null) {
            main.removeCallbacks(timeoutTask);
            timeoutTask = null;
        }
    }

    private void finish(int currentRound) {
        if (currentRound != round) return;
        running = false;
        cancelTimeout();
        long now = System.currentTimeMillis();
        costMap.put(activeType, Math.max(0, now - startTime));
        savedAtMap.put(activeType, now);
        resultPending = true;
        persist(activeType);
        notifyChanged();
        notifyFinished();
    }

    private void notifyChanged() {
        for (Listener listener : listeners) {
            try {
                listener.onCheckChanged();
            } catch (Throwable ignored) {
            }
        }
    }

    private void notifyFinished() {
        for (Listener listener : listeners) {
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

    public int getActiveType() {
        return activeType;
    }

    public int getTotal(int type) {
        return queue(type).size();
    }

    public int getDoneCount(int type) {
        int done = 0;
        for (String url : queue(type)) {
            Item item = table(type).get(url);
            if (item != null && (item.state == STATE_OK || item.state == STATE_FAIL)) done++;
        }
        return done;
    }

    public int getOkCount(int type) {
        int ok = 0;
        for (String url : queue(type)) {
            Item item = table(type).get(url);
            if (item != null && item.state == STATE_OK) ok++;
        }
        return ok;
    }

    public int getFailCount(int type) {
        int fail = 0;
        for (String url : queue(type)) {
            Item item = table(type).get(url);
            if (item != null && item.state == STATE_FAIL) fail++;
        }
        return fail;
    }

    /** 当前正在检测的源名（没有则返回空串） */
    public String getCurrentName() {
        if (!running) return "";
        List<String> urls = queue(activeType);
        if (cursor < 0 || cursor >= urls.size()) return "";
        Item item = table(activeType).get(urls.get(cursor));
        return item == null ? "" : item.name;
    }

    public long getCostMs(int type) {
        if (running && normalize(type) == activeType) return Math.max(0, System.currentTimeMillis() - startTime);
        return costMap.getOrDefault(normalize(type), 0L);
    }

    public boolean hasResult(int type) {
        return !table(type).isEmpty();
    }

    public boolean isResultPending() {
        return resultPending;
    }

    /** 页面把结果展示过之后调用，避免每次回到页面都弹一遍 */
    public void consumeResult() {
        resultPending = false;
    }

    public Item getItem(int type, String url) {
        if (url == null) return null;
        return table(type).get(url);
    }

    /** 该类型所有项的快照（顺序与检测队列一致） */
    public List<Item> snapshot(int type) {
        List<String> urls = queue(type);
        List<Item> list = new ArrayList<>(urls.size());
        for (String url : urls) {
            Item item = table(type).get(url);
            if (item != null) list.add(item);
        }
        return list;
    }
}