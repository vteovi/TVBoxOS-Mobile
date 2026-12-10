package com.github.tvbox.osc.util;

import android.os.SystemClock;
import android.view.View;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * 点击防抖。
 *
 * <p>以前的做法是 {@code view.setClickable(false)} 等 0.5 秒再恢复。RecyclerView 的
 * itemView 是复用的：被禁用的那个 view 滚到新位置后，新卡片在剩下的时间里也点不动，
 * 表现就是「海报能正常加载、也能滑动，但点某几张卡片完全没反应」。</p>
 *
 * <p>改成按 view 记时间戳，不碰 clickable 状态。返回值表示这次点击是否该被处理，
 * 老调用点忽略返回值也不影响编译。</p>
 */
public class FastClickCheckUtil {

    private static final Map<View, Long> LAST_CLICK = new WeakHashMap<>();

    /** 相同视图点击必须间隔 0.3s 才能有效 */
    public static boolean check(View view) {
        return check(view, 300);
    }

    public static boolean check(View view, int mills) {
        if (view == null) return true;
        long now = SystemClock.elapsedRealtime();
        synchronized (LAST_CLICK) {
            Long last = LAST_CLICK.get(view);
            if (last != null && now - last < mills) return false;
            LAST_CLICK.put(view, now);
        }
        return true;
    }
}
