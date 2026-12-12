package com.github.catvod.utils;

import android.content.Context;
import android.content.SharedPreferences;

import com.github.catvod.Init;
import com.google.gson.Gson;
import com.google.gson.internal.LazilyParsedNumber;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.util.Map;

public class Prefers {

    /** 等价于 androidx PreferenceManager.getDefaultSharedPreferences() 的文件名，
     *  本项目没引入 androidx.preference，这里直接用同名的 SP 文件。 */
    private static SharedPreferences getPrefers() {
        Context context = Init.context();
        return context.getSharedPreferences(context.getPackageName() + "_preferences", Context.MODE_PRIVATE);
    }

    public static String getString(String key) {
        return getString(key, "");
    }

    public static String getString(String key, String defaultValue) {
        try {
            return getPrefers().getString(key, defaultValue);
        } catch (Exception e) {
            return defaultValue;
        }
    }

    public static int getInt(String key) {
        return getInt(key, 0);
    }

    public static int getInt(String key, int defaultValue) {
        try {
            return getPrefers().getInt(key, defaultValue);
        } catch (Exception e) {
            return defaultValue;
        }
    }

    public static float getFloat(String key) {
        return getFloat(key, 0f);
    }

    public static float getFloat(String key, float defaultValue) {
        try {
            return getPrefers().getFloat(key, defaultValue);
        } catch (Exception e) {
            return defaultValue;
        }
    }

    public static boolean getBoolean(String key) {
        return getBoolean(key, false);
    }

    public static boolean getBoolean(String key, boolean defaultValue) {
        try {
            return getPrefers().getBoolean(key, defaultValue);
        } catch (Exception e) {
            return defaultValue;
        }
    }

    public static void put(String key, Object obj) {
        if (obj == null) return;
        if (obj instanceof String) {
            getPrefers().edit().putString(key, (String) obj).apply();
        } else if (obj instanceof Boolean) {
            getPrefers().edit().putBoolean(key, (Boolean) obj).apply();
        } else if (obj instanceof Float) {
            getPrefers().edit().putFloat(key, (Float) obj).apply();
        } else if (obj instanceof Integer) {
            getPrefers().edit().putInt(key, (Integer) obj).apply();
        } else if (obj instanceof Long) {
            getPrefers().edit().putLong(key, (Long) obj).apply();
        } else if (obj instanceof LazilyParsedNumber) {
            getPrefers().edit().putInt(key, ((LazilyParsedNumber) obj).intValue()).apply();
        }
    }

    public static void remove(String key) {
        getPrefers().edit().remove(key).apply();
    }

    public static void backup(File file) {
        Path.write(file, new Gson().toJson(getPrefers().getAll()).getBytes());
    }

    public static void restore(File file) {
        try {
            Map<String, Object> map = new Gson().fromJson(Path.read(file), new TypeToken<Map<String, Object>>() {}.getType());
            if (map == null) return;
            for (Map.Entry<String, Object> entry : map.entrySet()) Prefers.put(entry.getKey(), convert(entry.getValue()));
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /**
     * gson 2.8.7 没有 ToNumberPolicy，JSON 里的数字会解析成 Double。
     * 这里还原成整型（超出 int 范围用 long），保证 put() 能按原来的类型写回。
     */
    private static Object convert(Object value) {
        if (value instanceof Double) {
            double d = (Double) value;
            if (!Double.isNaN(d) && !Double.isInfinite(d) && d == Math.rint(d)) {
                if (d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) return (int) d;
                return (long) d;
            }
        }
        return value;
    }
}
