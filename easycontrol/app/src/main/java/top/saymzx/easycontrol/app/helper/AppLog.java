package top.saymzx.easycontrol.app.helper;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * 全应用统一日志器（标准结构，不再有组网单独日志）。
 *
 * 条目格式：时间 级别 [模块标签] 内容
 * 例：2026-12-28 14:30:01.123 INFO  [tunnel] 内嵌组网节点已入网
 *
 * 级别：DEBUG / INFO / WARN / ERROR。
 * 标签：app（应用生命周期与设置）、tunnel（内嵌组网节点）、
 * stream（连接与音视频流）、hotfix（热更新）、client/controller/
 * player/recorder/server/ui 等其余模块。
 *
 * 存储：应用专属外部文件目录 logs/easycontrol.log，单文件上限 1MB，
 * 轮转保留最近 3 份（easycontrol.log、.1、.2）。此前写公共下载目录
 * 是为方便取文件，现已有应用内「运行日志」页查看与复制，按标准做法
 * 改回应用专属目录，避免公共目录被其他应用读取。
 *
 * 卫生：登录链接与 auth key 属于凭据，写入前统一脱敏，永不落盘；
 * 相同条目 60 秒内节流，避免高频重复行刷屏。
 */
public final class AppLog {
    public static final int DEBUG = 0;
    public static final int INFO = 1;
    public static final int WARN = 2;
    public static final int ERROR = 3;
    private static final String[] LEVEL_NAMES = {"DEBUG", "INFO ", "WARN ", "ERROR"};

    private static final long MAX_FILE_BYTES = 1024 * 1024;
    private static final int KEEP_FILES = 3;
    private static final String FILE_NAME = "easycontrol.log";

    private static final ExecutorService executor = Executors.newSingleThreadExecutor();
    private static volatile Context appContext;
    private static volatile boolean crashHandlerInstalled = false;

    private static final Pattern LOGIN_URL_PATTERN =
            Pattern.compile("https://login\\.tailscale\\.com/\\S+");
    private static final Pattern AUTH_KEY_PATTERN =
            Pattern.compile("tskey-[A-Za-z0-9\\-]+");

    private AppLog() {
    }

    /** 初始化：保存应用上下文并安装未捕获异常落盘处理。 */
    public static synchronized void init(Context context) {
        if (context != null) appContext = context.getApplicationContext();
        if (!crashHandlerInstalled) {
            crashHandlerInstalled = true;
            Thread.UncaughtExceptionHandler previous =
                    Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
                try {
                    StringWriter sw = new StringWriter();
                    throwable.printStackTrace(new PrintWriter(sw));
                    String stack = sw.toString();
                    if (stack.length() > 4000) stack = stack.substring(0, 4000) + "...(truncated)";
                    // 崩溃时进程即将退出，必须同步写盘，不能走异步队列
                    writeSync(ERROR, "app", "未捕获异常（线程 " + thread.getName() + "）：\n" + stack);
                } catch (Throwable ignored) {
                }
                if (previous != null) previous.uncaughtException(thread, throwable);
            });
        }
    }

    public static void d(String tag, String msg) {
        log(DEBUG, tag, msg);
    }

    public static void i(String tag, String msg) {
        log(INFO, tag, msg);
    }

    public static void w(String tag, String msg) {
        log(WARN, tag, msg);
    }

    public static void e(String tag, String msg) {
        log(ERROR, tag, msg);
    }

    public static void log(int level, String tag, String msg) {
        String clean = sanitize(msg);
        String throttled = throttle(level, tag, clean);
        if (throttled == null) return;
        String line = format(level, tag, throttled);
        switch (level) {
            case DEBUG:
                Log.d("Easycontrol_" + tag, throttled);
                break;
            case WARN:
                Log.w("Easycontrol_" + tag, throttled);
                break;
            case ERROR:
                Log.e("Easycontrol_" + tag, throttled);
                break;
            default:
                Log.i("Easycontrol_" + tag, throttled);
        }
        executor.execute(() -> appendLine(line));
    }

    /** 脱敏：登录链接与 auth key 永不进入日志文件与 logcat。 */
    public static String sanitize(String msg) {
        if (msg == null) return "";
        msg = LOGIN_URL_PATTERN.matcher(msg).replaceAll("[登录链接已脱敏]");
        msg = AUTH_KEY_PATTERN.matcher(msg).replaceAll("[auth key 已脱敏]");
        return msg;
    }

    // 相同条目节流：同一级别+标签+内容 60 秒内只落盘一次（如 tsnet
    // 登录提示约每 5 秒重复），抑制条数在下一次放行时标注。
    private static final ConcurrentHashMap<String, long[]> throttleMap =
            new ConcurrentHashMap<>();

    private static String throttle(int level, String tag, String msg) {
        String key = level + "\n" + tag + "\n" + msg;
        long now = System.currentTimeMillis();
        long[] rec = throttleMap.computeIfAbsent(key, k -> new long[]{0, 0});
        synchronized (rec) {
            if (now - rec[0] < 60_000) {
                rec[1]++;
                return null;
            }
            long suppressed = rec[1];
            rec[0] = now;
            rec[1] = 0;
            return suppressed > 0
                    ? msg + "（此前 60 秒内相同日志已抑制 " + suppressed + " 条）"
                    : msg;
        }
    }

    private static String format(int level, String tag, String msg) {
        String text = msg.length() > 2000 ? msg.substring(0, 2000) + "...(truncated)" : msg;
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date())
                + " " + LEVEL_NAMES[level] + " [" + tag + "] " + text + "\n";
    }

    private static File logDir() {
        Context context = appContext;
        if (context == null) return null;
        File base = context.getExternalFilesDir(null);
        if (base == null) base = context.getFilesDir();
        File dir = new File(base, "logs");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    private static synchronized void appendLine(String line) {
        try {
            File dir = logDir();
            if (dir == null) return;
            File file = new File(dir, FILE_NAME);
            if (file.length() > MAX_FILE_BYTES) rotate(dir);
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    private static void writeSync(int level, String tag, String msg) {
        appendLine(format(level, tag, sanitize(msg)));
    }

    /** 轮转：easycontrol.log -> .1 -> .2，更旧的删除，共保留 3 份。 */
    private static void rotate(File dir) {
        for (int i = KEEP_FILES - 1; i >= 1; i--) {
            File src = new File(dir, FILE_NAME + (i == 1 ? "" : "." + (i - 1)));
            File dst = new File(dir, FILE_NAME + "." + i);
            if (dst.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dst.delete();
            }
            if (src.exists()) {
                //noinspection ResultOfMethodCallIgnored
                src.renameTo(dst);
            }
        }
    }

    /** 读取日志尾部若干行（当前文件不足时向前拼上一份轮转文件）；须在后台线程调用。 */
    public static String readTail(int maxLines) {
        try {
            File dir = logDir();
            if (dir == null) return "";
            StringBuilder all = new StringBuilder();
            for (int i = KEEP_FILES - 1; i >= 0; i--) {
                File file = new File(dir, FILE_NAME + (i == 0 ? "" : "." + i));
                if (file.isFile()) {
                    all.append(new String(Files.readAllBytes(file.toPath()),
                            StandardCharsets.UTF_8));
                }
            }
            if (all.length() == 0) return "";
            String[] lines = all.toString().split("\n");
            int from = Math.max(0, lines.length - maxLines);
            StringBuilder sb = new StringBuilder();
            for (int i = from; i < lines.length; i++) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(lines[i]);
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 清空全部日志文件（保留一条清空记录）。 */
    public static void clear() {
        executor.execute(() -> {
            try {
                File dir = logDir();
                if (dir != null) {
                    for (int i = 0; i < KEEP_FILES; i++) {
                        File file = new File(dir, FILE_NAME + (i == 0 ? "" : "." + i));
                        if (file.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            file.delete();
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            i("app", "日志已清空");
        });
    }
}
