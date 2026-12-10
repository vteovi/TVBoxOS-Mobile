package com.github.tvbox.osc.util;

import android.net.Uri;
import android.text.TextUtils;

import com.github.tvbox.osc.base.App;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import com.orhanobut.hawk.Hawk;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 订阅本地缓存簿记（订阅页「缓存该订阅 / 重新缓存」用）。
 *
 * <p>配置本身早就按 {@code filesDir/MD5(订阅地址)} 落盘了（{@code ApiConfig} 读写同一份文件），
 * 这里额外做两件事：</p>
 * <ul>
 *     <li>记下「哪份缓存是哪天缓存的、有多少个源、依赖哪个爬虫 jar」，好在卡片上写清楚；</li>
 *     <li>记下「这份订阅已经显式缓存过、切换时只读本地」（{@link Record#offline}），
 *     用户不点「重新缓存」就不再联网刷新 —— 既省流量，也不会因为源站临时挂掉直接打不开。</li>
 * </ul>
 *
 * <p><b>注意：配置文件路径必须与 {@code ApiConfig#loadConfig} 里完全一致，改一处要改两处。</b></p>
 */
public final class SubsCache {

    /** 一条订阅的缓存记录（Hawk 走 Gson，字段需要可读写） */
    public static class Record {
        public String url;
        /** 缓存时间 */
        public long cachedAt;
        /** 配置文件大小（字节） */
        public long bytes;
        /** 配置里的源数量（多线路记线路数、多仓记仓库数） */
        public int sourceCount;
        /** 该配置依赖的爬虫 jar 地址（没写则为空） */
        public String jarUrl;
        /** true = 切换/冷启动只读本地缓存，不再后台刷新 */
        public boolean offline;
    }

    private static final com.google.gson.reflect.TypeToken<List<Record>> TOKEN =
            new com.google.gson.reflect.TypeToken<List<Record>>() {
            };

    private static List<Record> records;

    private SubsCache() {
    }

    /** 与 ApiConfig 共用的配置缓存文件（不要改算法） */
    public static File configFile(String url) {
        return new File(App.getInstance().getFilesDir(), MD5.encode(url == null ? "" : url.trim()));
    }

    /** 与 ApiConfig 共用的缓存元数据文件 */
    public static File metaFile(String url) {
        return new File(App.getInstance().getFilesDir(), MD5.encode(url == null ? "" : url.trim()) + ".meta");
    }

    /** 只有 http(s) 的远程订阅才有「缓存」这回事 */
    public static boolean canCache(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String value = url.trim();
        if (!value.startsWith("http")) return false;
        try {
            Uri uri = Uri.parse(value);
            return !TextUtils.isEmpty(uri.getHost());
        } catch (Throwable th) {
            return false;
        }
    }

    private static synchronized List<Record> all() {
        if (records == null) {
            records = new ArrayList<>();
            try {
                String json = Hawk.get(HawkConfig.SUBS_CACHE, "");
                if (!TextUtils.isEmpty(json)) {
                    List<Record> saved = new Gson().fromJson(json, TOKEN.getType());
                    if (saved != null) {
                        for (Record record : saved) {
                            if (record == null || TextUtils.isEmpty(record.url)) continue;
                            records.add(record);
                        }
                    }
                }
            } catch (Throwable ignored) {
                // 旧格式/坏数据当没有，不能因此让订阅页起不来
            }
        }
        return records;
    }

    private static void save() {
        try {
            Hawk.put(HawkConfig.SUBS_CACHE, new Gson().toJson(all(), TOKEN.getType()));
        } catch (Throwable ignored) {
        }
    }

    /** 取某订阅的缓存记录，没有返回 null */
    public static synchronized Record get(String url) {
        if (TextUtils.isEmpty(url)) return null;
        String key = url.trim();
        for (Record record : all()) {
            if (key.equals(record.url)) return record;
        }
        return null;
    }

    private static boolean fileOk(String url) {
        File file = configFile(url);
        return file.exists() && file.length() > 0;
    }

    /** 本地是否存在这个订阅的可用配置缓存 */
    public static boolean isCached(String url) {
        return get(url) != null && fileOk(url);
    }

    /**
     * 该订阅是否「只读本地缓存」。
     * 缓存文件被清掉（清理缓存、写坏自动删除）时自动失效，回落到正常联网加载。
     */
    public static boolean isOffline(String url) {
        Record record = get(url);
        return record != null && record.offline && fileOk(url);
    }

    /**
     * 缓存下载成功后调用：读一遍落盘的配置，把源数量、jar 地址、时间记下来，并标记为只读本地。
     */
    public static synchronized void markCached(String url) {
        if (TextUtils.isEmpty(url)) return;
        String key = url.trim();
        File file = configFile(key);
        if (!file.exists() || file.length() <= 0) return;
        Record record = get(key);
        if (record == null) {
            record = new Record();
            record.url = key;
            all().add(record);
        }
        record.cachedAt = System.currentTimeMillis();
        record.bytes = file.length();
        record.sourceCount = 0;
        record.jarUrl = "";
        record.offline = true;
        try {
            JsonObject info = new Gson().fromJson(readText(file), JsonObject.class);
            if (info != null) {
                record.sourceCount = arraySize(info, "sites");
                if (record.sourceCount == 0) record.sourceCount = arraySize(info, "urls");
                if (record.sourceCount == 0) record.sourceCount = arraySize(info, "storeHouse");
                JsonElement spider = info.get("spider");
                if (spider != null && spider.isJsonPrimitive()) {
                    record.jarUrl = spider.getAsString().split(";md5;")[0].trim();
                }
            }
        } catch (Throwable ignored) {
        }
        save();
    }

    /**
     * 删掉某订阅的缓存（恢复成「切过来就联网刷新」）。
     *
     * <p>爬虫 jar 是多个订阅共用的（按 jar 地址做 key），只有当没有别的缓存记录还在用它时才删，
     * 否则会把别人的爬虫一起删掉、下次还要重下。</p>
     */
    public static synchronized void clear(String url) {
        if (TextUtils.isEmpty(url)) return;
        String key = url.trim();
        Record record = get(key);
        if (record == null) return;
        try {
            configFile(key).delete();
            metaFile(key).delete();
        } catch (Throwable ignored) {
        }
        all().remove(record);
        save();
        deleteJarIfUnused(record.jarUrl, key);
    }

    private static void deleteJarIfUnused(String jarUrl, String exceptUrl) {
        if (TextUtils.isEmpty(jarUrl) || !jarUrl.startsWith("http")) return;
        for (Record other : all()) {
            if (exceptUrl.equals(other.url)) continue;
            if (jarUrl.equals(other.jarUrl)) return;
        }
        try {
            new File(App.getInstance().getFilesDir(), "csp_" + MD5.encode(jarUrl) + ".jar").delete();
        } catch (Throwable ignored) {
        }
    }

    /** 卡片上的缓存说明；未缓存返回空串 */
    public static String describe(String url) {
        Record record = get(url);
        if (record == null || !fileOk(url)) return "";
        StringBuilder sb = new StringBuilder("已缓存");
        if (record.sourceCount > 0) sb.append(" · ").append(record.sourceCount).append(" 个源");
        if (record.jarUrl != null && !record.jarUrl.isEmpty()) sb.append(" · 含爬虫");
        if (record.cachedAt > 0) sb.append(" · ").append(formatTime(record.cachedAt));
        return sb.toString();
    }

    /** 短说明（只留源数量和时间），用于状态条那句提示 */
    public static String shortInfo(String url) {
        Record record = get(url);
        if (record == null) return "";
        StringBuilder sb = new StringBuilder();
        if (record.sourceCount > 0) sb.append(record.sourceCount).append(" 个源");
        if (record.cachedAt > 0) {
            if (sb.length() > 0) sb.append("，");
            sb.append("缓存于 ").append(formatTime(record.cachedAt));
        }
        return sb.toString();
    }

    public static String formatTime(long timestamp) {
        try {
            return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(timestamp));
        } catch (Throwable th) {
            return "";
        }
    }

    private static int arraySize(JsonObject info, String key) {
        JsonElement element = info.get(key);
        if (element == null || !element.isJsonArray()) return 0;
        JsonArray array = element.getAsJsonArray();
        return array == null ? 0 : array.size();
    }

    private static String readText(File file) {
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } catch (Throwable th) {
            return "";
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
