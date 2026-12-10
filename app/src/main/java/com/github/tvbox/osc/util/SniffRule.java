package com.github.tvbox.osc.util;

import android.text.TextUtils;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 订阅配置里 {@code rules} 的一条规则（Fongmi / CatVod 的新格式）。
 *
 * <p>老格式只有 {@code host + rule/filter}，作用仅是「判断拦到的地址算不算视频」。
 * 新格式多了两个字段，决定了 Fongmi 为什么能在网页里「点对」播放按钮：</p>
 *
 * <ul>
 *   <li>{@code click}：CSS 选择器数组。播放按钮到底在哪，由订阅作者写死，客户端照着点，
 *       不猜、不盲点。没有这条就一个都不点。</li>
 *   <li>{@code script}：JS 数组。进页面后先按顺序跑一遍，很多站点靠它解密或调起播放器。</li>
 * </ul>
 *
 * <p>另外 {@code regex} / {@code exclude} 用来判断某个请求地址是不是真正的视频流
 * （比看扩展名准得多，尤其是没有扩展名、或者带 {@code ?url=} 的跳转地址）。</p>
 */
public class SniffRule {

    private final String name;
    private final List<String> hosts = new ArrayList<>();
    private final List<String> regex = new ArrayList<>();
    private final List<String> exclude = new ArrayList<>();
    private final List<String> script = new ArrayList<>();
    private final List<String> click = new ArrayList<>();

    private SniffRule(String name) {
        this.name = name == null ? "" : name;
    }

    /**
     * 解析一条规则；完全没有可执行内容（没有 click/script/regex/exclude）时返回 null。
     *
     * <p>只写 {@code hosts} 的空壳规则对嗅探没有任何帮助，留着只会让人以为「配了规则」。</p>
     */
    public static SniffRule parse(JsonObject obj) {
        if (obj == null) return null;
        SniffRule rule = new SniffRule(optString(obj, "name"));
        readArray(obj, "hosts", rule.hosts);
        readArray(obj, "regex", rule.regex);
        readArray(obj, "exclude", rule.exclude);
        readArray(obj, "script", rule.script);
        readArray(obj, "click", rule.click);
        if (rule.hosts.isEmpty()) return null;
        if (rule.regex.isEmpty() && rule.exclude.isEmpty()
                && rule.script.isEmpty() && rule.click.isEmpty()) return null;
        return rule;
    }

    private static String optString(JsonObject obj, String key) {
        try {
            JsonElement e = obj.get(key);
            return e == null || e.isJsonNull() ? "" : e.getAsString();
        } catch (Throwable th) {
            return "";
        }
    }

    private static void readArray(JsonObject obj, String key, List<String> out) {
        try {
            JsonElement e = obj.get(key);
            if (e == null || !e.isJsonArray()) return;
            JsonArray arr = e.getAsJsonArray();
            for (JsonElement one : arr) {
                if (one == null || one.isJsonNull()) continue;
                String v = one.getAsString();
                if (!TextUtils.isEmpty(v)) out.add(v.trim());
            }
        } catch (Throwable ignored) {
        }
    }

    public String getName() {
        return name;
    }

    public List<String> getRegex() {
        return regex;
    }

    public List<String> getExclude() {
        return exclude;
    }

    public List<String> getScript() {
        return script;
    }

    public List<String> getClick() {
        return click;
    }

    public boolean hasAction() {
        return !script.isEmpty() || !click.isEmpty();
    }

    /** 这个规则管不管这个 host（写法与 Fongmi 一致：包含 或 正则整体匹配） */
    public boolean matchHost(String host) {
        if (TextUtils.isEmpty(host)) return false;
        for (String h : hosts) {
            if (TextUtils.isEmpty(h)) continue;
            if (host.contains(h)) return true;
            try {
                if (Pattern.matches(h, host)) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** 地址是不是这条规则认可的媒体流：先看 exclude（命中即否），再看 regex（命中即是） */
    public boolean matchesMediaUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        for (String one : exclude) {
            if (url.contains(one)) return false;
        }
        for (String one : regex) {
            if (url.contains(one)) return true;
            try {
                if (Pattern.compile(one).matcher(url).find()) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }
}
