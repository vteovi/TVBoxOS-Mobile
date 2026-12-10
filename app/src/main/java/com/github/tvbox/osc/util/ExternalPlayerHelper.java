package com.github.tvbox.osc.util;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.text.TextUtils;

import com.github.tvbox.osc.base.App;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 外部播放器：把视频地址交给设备上的其它播放器 App。
 *
 * <p>跟 PlayerHelper 里那套写死的 MX/Reex/Kodi/VLC 不同，这里按系统查询结果走：
 * 只要设备上装的应用能接住 {@code ACTION_VIEW + video/*}，就会出现在「设置 → 外部播放器」
 * 列表里（迅雷、nPlayer、Just Player、电视家等等都能选），并且按<b>包名</b>记住选择。</p>
 *
 * <p>状态码与设置页/播放页的提示一一对应：</p>
 * <ul>
 *   <li>{@link #STATUS_OK} 已打开</li>
 *   <li>{@link #STATUS_NO_PLAYER} 指定的播放器接不住这个地址（提示用户去设置里重选）</li>
 *   <li>{@link #STATUS_NO_APP} 设备上没有能播视频的应用</li>
 *   <li>{@link #STATUS_ERROR} 系统层失败</li>
 * </ul>
 */
public class ExternalPlayerHelper {

    public static final String STATUS_OK = "ok";
    public static final String STATUS_NO_PLAYER = "no_player";
    public static final String STATUS_NO_APP = "no_app";
    public static final String STATUS_ERROR = "error";

    /** 设备上能接住视频地址的一个应用。 */
    public static class Player {
        public final String packageName;
        public final String label;

        public Player(String packageName, String label) {
            this.packageName = packageName;
            this.label = label;
        }
    }

    private ExternalPlayerHelper() {
    }

    /**
     * 包名 → PlayerHelper 里的播放器类型。命中时走那套适配器（能带 Referer、能续播），
     * 否则走通用的 ACTION_VIEW + setPackage。
     */
    public static int knownPlayerType(String packageName) {
        if (TextUtils.isEmpty(packageName)) return 0;
        if (isMx(packageName)) return 10;
        if ("xyz.re.player.ex".equals(packageName)) return 11;
        if ("org.xbmc.kodi".equals(packageName)) return 12;
        if ("org.videolan.vlc".equals(packageName)) return 14;
        return 0;
    }

    private static boolean isMx(String pkg) {
        return "com.mxtech.videoplayer.pro".equals(pkg)
                || "com.mxtech.videoplayer.ad".equals(pkg)
                || "com.mxtech.videoplayer.beta".equals(pkg);
    }

    /**
     * 列出设备上能接住视频地址的应用（不含本 App），按应用名排序。
     *
     * <p>Android 11+ 的包可见性靠 AndroidManifest 里的 {@code <queries>} 放行，
     * 那边必须声明 video/*、x-mpegURL 与 http/https scheme，否则这里会返回空列表。</p>
     */
    public static List<Player> listVideoPlayers() {
        List<Player> result = new ArrayList<>();
        Context context = App.getInstance();
        if (context == null) return result;
        String self = context.getPackageName();
        // 用样例地址查询：正规播放器声明 video/*，m3u8 专用播放器只声明 x-mpegURL，
        // 浏览器之类只认 scheme，几种都试一遍再按包名去重
        String sample = "http://example.com/video.m3u8";
        Map<String, String> found = new LinkedHashMap<>();
        for (Intent intent : videoViewIntents(sample, "")) {
            List<ResolveInfo> matches;
            try {
                matches = context.getPackageManager().queryIntentActivities(intent, 0);
            } catch (Throwable th) {
                continue;
            }
            for (ResolveInfo info : matches) {
                if (info.activityInfo == null) continue;
                String pkg = info.activityInfo.packageName;
                if (TextUtils.isEmpty(pkg) || pkg.equals(self) || found.containsKey(pkg)) continue;
                String label;
                try {
                    label = info.loadLabel(context.getPackageManager()).toString();
                } catch (Throwable th) {
                    label = "";
                }
                found.put(pkg, TextUtils.isEmpty(label) ? pkg : label);
            }
        }
        for (Map.Entry<String, String> e : found.entrySet()) {
            result.add(new Player(e.getKey(), e.getValue()));
        }
        Collections.sort(result, new Comparator<Player>() {
            @Override
            public int compare(Player a, Player b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        return result;
    }

    /** 设备上是否还装着这个包（设置里选过、后来卸载了就会是 false）。 */
    public static boolean isInstalled(String packageName) {
        if (TextUtils.isEmpty(packageName)) return false;
        try {
            App.getInstance().getPackageManager().getApplicationInfo(packageName, 0);
            return true;
        } catch (Throwable th) {
            return false;
        }
    }

    /**
     * 直接调起指定包名的播放器；{@code packageName} 为空时弹系统选择器。
     *
     * @param headers 仅对内置适配过的播放器（MX/Reex/Kodi/VLC）生效，
     *                通用 ACTION_VIEW 无法携带自定义 HTTP 头
     */
    public static String open(Activity activity, String packageName, String url,
                              String title, String subtitle,
                              HashMap<String, String> headers, long progress) {
        if (activity == null || TextUtils.isEmpty(url)) return STATUS_ERROR;
        if (TextUtils.isEmpty(packageName)) return openWithChooser(activity, url, title);

        int knownType = knownPlayerType(packageName);
        if (knownType > 0) {
            boolean ok = PlayerHelper.runExternalPlayer(knownType, activity, url, title, subtitle, headers, progress);
            return ok ? STATUS_OK : STATUS_NO_PLAYER;
        }
        return openByPackage(activity, packageName, url, title);
    }

    /** 弹系统「用以下应用打开」面板，由用户挑一个。 */
    public static String openWithChooser(Activity activity, String url, String title) {
        List<Intent> intents = videoViewIntents(url, title);
        for (Intent intent : intents) {
            try {
                if (activity.getPackageManager().queryIntentActivities(intent, 0).isEmpty()) continue;
                activity.startActivity(Intent.createChooser(intent, "选择播放器"));
                return STATUS_OK;
            } catch (Throwable th) {
                // 继续试下一种 mime
            }
        }
        return STATUS_NO_APP;
    }

    /** 直接调起指定包名（通用 ACTION_VIEW，不带自定义头）。 */
    public static String openByPackage(Activity activity, String packageName, String url, String title) {
        if (!isInstalled(packageName)) return STATUS_NO_PLAYER;
        List<Intent> intents = videoViewIntents(url, title);
        for (Intent intent : intents) {
            boolean matched = false;
            try {
                for (ResolveInfo info : activity.getPackageManager().queryIntentActivities(intent, 0)) {
                    if (info.activityInfo != null && packageName.equals(info.activityInfo.packageName)) {
                        matched = true;
                        break;
                    }
                }
            } catch (Throwable th) {
                matched = false;
            }
            if (!matched) continue;
            try {
                activity.startActivity(new Intent(intent).setPackage(packageName));
                return STATUS_OK;
            } catch (Throwable th) {
                return STATUS_NO_PLAYER;
            }
        }
        // 指定了却接不住这个地址：明确告诉用户重选，不静默退回选择器
        return STATUS_NO_PLAYER;
    }

    /**
     * 多种 mime 组合：正规播放器声明 video 通配 mime，m3u8 播放器常只声明
     * application/x-mpegURL，浏览器之类只认 scheme，所以都试一遍。
     */
    private static List<Intent> videoViewIntents(String url, String title) {
        List<Intent> intents = new ArrayList<>();
        if (TextUtils.isEmpty(url)) return intents;
        Uri uri = Uri.parse(url);
        String[] mimes = new String[]{
                "video/*",
                "application/x-mpegURL",
                "application/vnd.apple.mpegurl",
                "*/*"
        };
        for (String mime : mimes) {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, mime);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (!TextUtils.isEmpty(title)) intent.putExtra("title", title);
            intents.add(intent);
        }
        Intent byScheme = new Intent(Intent.ACTION_VIEW);
        byScheme.setData(uri);
        byScheme.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (!TextUtils.isEmpty(title)) byScheme.putExtra("title", title);
        intents.add(byScheme);
        return intents;
    }

    /**
     * 设置里记住的播放器显示名：空包名 → 「系统选择器」；
     * 包名还在但列表里找不到时补一句「未找到」，避免用户以为设置没生效。
     */
    public static String displayName(String packageName, String label) {
        if (TextUtils.isEmpty(packageName)) return "系统选择器";
        String name = TextUtils.isEmpty(label) ? packageName : label;
        if (!isInstalled(packageName)) return name + "（未找到）";
        return name;
    }
}
