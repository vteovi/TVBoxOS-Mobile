package com.github.catvod.crawler;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.util.LOG;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Java 源（csp.jar）加载失败时的「可见性」出口。
 *
 * <p>原先失败原因只有两条路：{@code printStackTrace()} 进 logcat，或者一个 2 秒就消失的 toast。
 * 用户侧的实际体验是「点了源，什么都没发生」，反馈时也说不出原因。这里统一做三件事：</p>
 *
 * <ol>
 *     <li>写 logcat（{@code LOG.e}），排查时能 grep；</li>
 *     <li>追加到 {@code files/jar_fail.log}（超过 64KB 只留尾部），事后还能翻；</li>
 *     <li>把完整详情<b>复制到剪贴板</b>，并在 toast 里说明——用户直接把剪贴板内容贴过来即可，
 *         不用截屏、不用连接电脑抓 logcat。</li>
 * </ol>
 *
 * <p>去重：同一段内容 30 秒内只弹一次 toast / 只写一次剪贴板（首页并发加载多个源时会重复触发），
 * 但日志文件每次都写，保证不丢信息。</p>
 */
public final class JarFailReporter {

    private static final String TAG = "JarFail";
    private static final String LOG_NAME = "jar_fail.log";
    /** 日志文件上限，超了就只保留尾部，避免长期使用后无限增长 */
    private static final long LOG_MAX = 64 * 1024L;
    private static final long DEDUP_MS = 30_000L;

    /** 上次提示时间：key = 阶段 + 内容 */
    private static final Map<String, Long> lastShown = new ConcurrentHashMap<>();

    private JarFailReporter() {
    }

    /**
     * @param stage  一句话的失败阶段，会作为 toast 的第一行（如「Java 源加载失败」）
     * @param detail 完整详情（异常链、jar 地址、文件大小等），进日志与剪贴板
     */
    public static void report(String stage, String detail) {
        String body = detail == null ? "" : detail;
        String stamp = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
        String full = stamp + " " + stage + (body.isEmpty() ? "" : "\n" + body);

        try {
            LOG.e(TAG, full);
        } catch (Throwable ignored) {
        }
        appendFile(full);

        final String key = stage + "|" + body;
        long now = System.currentTimeMillis();
        Long last = lastShown.get(key);
        if (last != null && now - last < DEDUP_MS) return;
        lastShown.put(key, now);
        // 表本身很小，但切源久了会攒，超过 200 条清一次
        if (lastShown.size() > 200) lastShown.clear();

        final String clipText = full.length() > 4000 ? full.substring(0, 4000) : full;
        final String toastText = stage + "（详情已复制，可粘贴反馈）";
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    ClipboardManager cm = (ClipboardManager) App.getInstance()
                            .getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("jar load error", clipText));
                    }
                } catch (Throwable ignored) {
                }
                try {
                    Toast.makeText(App.getInstance(), toastText, Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** 追加写日志文件；失败一律吞掉（这里本身就在错误路径上，不能再抛） */
    private static void appendFile(String text) {
        try {
            File dir = App.getInstance().getFilesDir();
            File file = new File(dir, LOG_NAME);
            if (file.exists() && file.length() > LOG_MAX) {
                truncateTail(file);
            }
            FileOutputStream fos = new FileOutputStream(file, true);
            try {
                fos.write((text + "\n\n").getBytes("UTF-8"));
                fos.flush();
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 只保留文件后 32KB，前半截读进内存再整体重写 */
    private static void truncateTail(File file) {
        RandomAccessFile raf = null;
        try {
            long keep = 32 * 1024L;
            raf = new RandomAccessFile(file, "rw");
            long len = raf.length();
            long from = Math.max(0, len - keep);
            byte[] buf = new byte[(int) (len - from)];
            raf.seek(from);
            raf.readFully(buf);
            raf.setLength(0);
            raf.seek(0);
            raf.write(buf);
        } catch (Throwable ignored) {
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
