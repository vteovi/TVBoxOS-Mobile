package com.github.tvbox.osc.util;

import java.util.ArrayList;
import java.util.List;

/**
 * 订阅配置里所有 {@code rules} 的集合，按 host 查。
 *
 * <p>切订阅时整体 {@link #clear()}，和 {@link VideoParseRuler} 的生命周期一致。</p>
 */
public class SniffRules {

    private static final List<SniffRule> RULES = new ArrayList<>();

    public static synchronized void clear() {
        RULES.clear();
    }

    public static synchronized void add(SniffRule rule) {
        if (rule != null) RULES.add(rule);
    }

    /** 命中第一条匹配 host 的规则；没有就返回 null（调用方据此决定「什么都不做」） */
    public static synchronized SniffRule forHost(String host) {
        for (SniffRule rule : RULES) {
            if (rule.matchHost(host)) return rule;
        }
        return null;
    }

    /** 所有规则里有没有 regex/exclude：用于判断「要不要拿规则去认媒体地址」 */
    public static synchronized boolean hasMediaPattern() {
        for (SniffRule rule : RULES) {
            if (!rule.getRegex().isEmpty() || !rule.getExclude().isEmpty()) return true;
        }
        return false;
    }

    public static synchronized int size() {
        return RULES.size();
    }
}
