package top.saymzx.easycontrol.app.helper;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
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
 * 轮转保留最近 3 份（easycontrol.log、.1、.2），总量上限 3MB。
 * 此前写公共下载目录是为方便取文件，现已有应用内「运行日志」页
 * 查看与复制，按标准做法改回应用专属目录，避免公共目录被其他
 * 应用读取；启动时自动清理下载目录遗留的重名副本（只保留最新
 * 1 份）与专属目录超份数、超总量的旧日志。
 *
 * 卫生：登录链接与 auth key 属于凭据，写入前统一脱敏，永不落盘；
 * 账号邮箱与公网 IP 端点同样脱敏，私网地址与 peer 短 ID 保留；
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
    private static final long MAX_TOTAL_BYTES = MAX_FILE_BYTES * KEEP_FILES;
    // 公共下载目录遗留副本（旧版本写入）只保留最新 1 份供取用
    private static final int KEEP_DOWNLOAD_COPIES = 1;
    private static final String FILE_NAME = "easycontrol.log";
    // 下载目录重名副本形态：easycontrol.log、easycontrol.log.txt、
    // easycontrol.log (1).txt、easycontrol.log.1 等
    private static final Pattern DOWNLOAD_COPY_PATTERN = Pattern.compile(
            "easycontrol\\.log( \\(\\d+\\))?(\\.txt|\\.\\d+)?");

    private static final ExecutorService executor = Executors.newSingleThreadExecutor();
    private static volatile Context appContext;
    private static volatile boolean crashHandlerInstalled = false;

    private static final Pattern LOGIN_URL_PATTERN =
            Pattern.compile("https://login\\.tailsc\\S*");
    private static final Pattern AUTH_KEY_PATTERN =
            Pattern.compile("tskey-[A-Za-z0-9\\-]+");
    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}");
    private static final Pattern IPV4_PATTERN =
            Pattern.compile("(?<![0-9.])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9.])");
    // 带 :: 的 IPv6（含 [地址]:端口 形态）；ULA/链路本地/回环保留
    private static final Pattern IPV6_PATTERN =
            Pattern.compile("(?<![0-9A-Fa-f:])(?:[0-9A-Fa-f]{0,4}:){2,7}[0-9A-Fa-f]{0,4}(?![0-9A-Fa-f:])");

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
        logPreviousExit();
        scheduleCleanup();
    }

    private static volatile boolean cleanupScheduled = false;

    /** 启动清理（每进程一次，后台执行）：旧日志与下载目录重名副本。 */
    private static void scheduleCleanup() {
        if (cleanupScheduled || appContext == null) return;
        cleanupScheduled = true;
        executor.execute(() -> {
            int removed = cleanupAppLogDir() + cleanupDownloadCopies();
            if (removed > 0) {
                i("app", "日志自动清理完成：删除旧日志与重名副本 " + removed + " 份");
            }
        });
    }

    /**
     * 应用专属日志目录清理：删除超出保留份数的轮转文件与未知后缀
     * 残留；总量超过上限时从最旧轮转文件起删除（当前文件不删）。
     *
     * @return 删除文件数
     */
    private static int cleanupAppLogDir() {
        int removed = 0;
        try {
            File dir = logDir();
            if (dir == null) return 0;
            File[] files = dir.listFiles();
            if (files == null) return 0;
            List<File> kept = new ArrayList<>();
            for (File file : files) {
                if (!file.isFile() || !file.getName().startsWith(FILE_NAME)) continue;
                String suffix = file.getName().substring(FILE_NAME.length());
                boolean valid = suffix.isEmpty();
                if (!valid && suffix.matches("\\.\\d+")) {
                    int index = Integer.parseInt(suffix.substring(1));
                    valid = index >= 1 && index < KEEP_FILES;
                }
                if (valid) {
                    kept.add(file);
                } else if (file.delete()) {
                    removed++;
                }
            }
            long total = 0;
            for (File file : kept) total += file.length();
            if (total > MAX_TOTAL_BYTES) {
                // 最旧优先：轮转序号大者更旧，当前文件排最后且不删
                kept.sort(Comparator.comparingLong(AppLog::rotationIndex).reversed());
                for (File file : kept) {
                    if (total <= MAX_TOTAL_BYTES) break;
                    if (file.getName().equals(FILE_NAME)) continue;
                    long length = file.length();
                    if (file.delete()) {
                        total -= length;
                        removed++;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return removed;
    }

    private static long rotationIndex(File file) {
        String suffix = file.getName().substring(FILE_NAME.length());
        if (suffix.isEmpty()) return 0;
        try {
            return Long.parseLong(suffix.substring(1));
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * 公共下载目录遗留副本清理：旧版本把日志写到下载目录，
     * MediaStore 重名自动生成「easycontrol.log (1).txt」等副本，
     * 只保留最新 1 份，其余删除。优先经 MediaStore 删除本应用
     * 条目（无需存储权限），再以直接文件方式兜底。
     *
     * @return 删除文件数
     */
    private static int cleanupDownloadCopies() {
        int removed = cleanupDownloadCopiesViaMediaStore();
        removed += cleanupDownloadCopiesViaFiles();
        return removed;
    }

    private static int cleanupDownloadCopiesViaMediaStore() {
        if (Build.VERSION.SDK_INT < 29 || appContext == null) return 0;
        int removed = 0;
        try {
            ContentResolver resolver = appContext.getContentResolver();
            Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            String[] projection = {
                    MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.DATE_MODIFIED};
            List<long[]> entries = new ArrayList<>(); // {id, dateModified}
            try (Cursor cursor = resolver.query(collection, projection,
                    MediaStore.Downloads.DISPLAY_NAME + " LIKE ?",
                    new String[]{FILE_NAME + "%"}, null)) {
                if (cursor == null) return 0;
                while (cursor.moveToNext()) {
                    String name = cursor.getString(1);
                    if (name == null
                            || !DOWNLOAD_COPY_PATTERN.matcher(name).matches()) {
                        continue;
                    }
                    entries.add(new long[]{cursor.getLong(0), cursor.getLong(2)});
                }
            }
            entries.sort(Comparator.comparingLong((long[] e) -> e[1]).reversed());
            for (int i = KEEP_DOWNLOAD_COPIES; i < entries.size(); i++) {
                Uri uri = ContentUris.withAppendedId(collection, entries.get(i)[0]);
                try {
                    if (resolver.delete(uri, null, null) > 0) removed++;
                } catch (Throwable ignored) {
                    // 非本应用条目或系统拒绝时跳过，不打扰用户授权
                }
            }
        } catch (Throwable ignored) {
        }
        return removed;
    }

    private static int cleanupDownloadCopiesViaFiles() {
        int removed = 0;
        try {
            File downloads = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            File[] files = downloads == null ? null : downloads.listFiles(
                    (dir, name) -> DOWNLOAD_COPY_PATTERN.matcher(name).matches());
            if (files == null || files.length <= KEEP_DOWNLOAD_COPIES) return 0;
            Arrays.sort(files,
                    Comparator.comparingLong(File::lastModified).reversed());
            for (int i = KEEP_DOWNLOAD_COPIES; i < files.length; i++) {
                if (files[i].delete()) removed++;
            }
        } catch (Throwable ignored) {
        }
        return removed;
    }

    private static volatile boolean exitInfoLogged = false;

    /**
     * 记录上一次进程退出原因（API 30+ 系统 ApplicationExitInfo）。
     * 原生层崩溃（Go panic/SIGSEGV）与系统杀进程不会触发 Java
     * 未捕获异常处理，只能靠系统记录区分；仅异常类原因落盘。
     */
    private static void logPreviousExit() {
        if (exitInfoLogged || Build.VERSION.SDK_INT < 30 || appContext == null) return;
        exitInfoLogged = true;
        try {
            ActivityManager am = (ActivityManager)
                    appContext.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            List<ApplicationExitInfo> exits = am.getHistoricalProcessExitReasons(
                    appContext.getPackageName(), 0, 1);
            if (exits.isEmpty()) return;
            ApplicationExitInfo info = exits.get(0);
            int reason = info.getReason();
            if (reason == ApplicationExitInfo.REASON_USER_REQUESTED
                    || reason == ApplicationExitInfo.REASON_USER_STOPPED
                    || reason == ApplicationExitInfo.REASON_EXIT_SELF
                    || reason == ApplicationExitInfo.REASON_OTHER) return;
            String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(new Date(info.getTimestamp()));
            i("app", "上次进程异常退出：时间=" + time + "，原因=" + exitReasonName(reason)
                    + "（" + reason + "），状态码=" + info.getStatus()
                    + "，重要性=" + info.getImportance()
                    + (info.getDescription() != null
                            ? "，说明=" + info.getDescription() : ""));
        } catch (Throwable ignored) {
        }
    }

    private static String exitReasonName(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_CRASH:
                return "Java 崩溃";
            case ApplicationExitInfo.REASON_CRASH_NATIVE:
                return "原生层崩溃";
            case ApplicationExitInfo.REASON_ANR:
                return "无响应";
            case ApplicationExitInfo.REASON_LOW_MEMORY:
                return "内存不足被杀";
            case ApplicationExitInfo.REASON_SIGNALED:
                return "收到终止信号";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE:
                return "初始化失败";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE:
                return "权限变更";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE:
                return "资源占用过高";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED:
                return "依赖进程死亡";
            default:
                return "其他";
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

    /**
     * 脱敏：登录链接、auth key、账号邮箱与公网 IP 永不进入日志
     * 文件与 logcat；私网/回环/链路本地地址与 peer 短 ID 保留，
     * 保证连接诊断信息完整。
     */
    public static String sanitize(String msg) {
        if (msg == null) return "";
        msg = LOGIN_URL_PATTERN.matcher(msg).replaceAll("[登录链接已脱敏]");
        msg = AUTH_KEY_PATTERN.matcher(msg).replaceAll("[auth key 已脱敏]");
        msg = EMAIL_PATTERN.matcher(msg).replaceAll("[邮箱已脱敏]");
        msg = maskPublicIpv4(msg);
        msg = maskPublicIpv6(msg);
        return msg;
    }

    private static String maskPublicIpv4(String msg) {
        Matcher m = IPV4_PATTERN.matcher(msg);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String ip = m.group();
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    isNonPublicIpv4(ip) ? ip : "[公网IP已脱敏]"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 私网、CGNAT（组网私网段）、回环、链路本地、基准测试段保留。 */
    private static boolean isNonPublicIpv4(String ip) {
        String[] parts = ip.split("\\.");
        int[] o = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                o[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return true;
            }
            if (o[i] > 255) return true;
        }
        if (o[0] == 10 || o[0] == 127 || o[0] == 0) return true;
        if (o[0] == 172 && o[1] >= 16 && o[1] <= 31) return true;
        if (o[0] == 192 && o[1] == 168) return true;
        if (o[0] == 100 && o[1] >= 64 && o[1] <= 127) return true;
        if (o[0] == 169 && o[1] == 254) return true;
        if (o[0] == 198 && (o[1] == 18 || o[1] == 19)) return true;
        if (o[0] >= 224) return true;
        return false;
    }

    private static String maskPublicIpv6(String msg) {
        Matcher m = IPV6_PATTERN.matcher(msg);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String ip = m.group();
            if (!ip.contains("::")) {
                m.appendReplacement(sb, Matcher.quoteReplacement(ip));
                continue;
            }
            String lower = ip.toLowerCase(Locale.US);
            boolean keep = lower.startsWith("fd") || lower.startsWith("fc")
                    || lower.startsWith("fe8") || lower.startsWith("fe9")
                    || lower.startsWith("fea") || lower.startsWith("feb")
                    || lower.equals("::1") || lower.equals("::");
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    keep ? ip : "[公网IP已脱敏]"));
        }
        m.appendTail(sb);
        return sb.toString();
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
            // 历史日志文件可能含脱敏规则补强前写入的邮箱与公网 IP，
            // 读取展示与复制前再脱敏一次
            String[] lines = sanitize(all.toString()).split("\n");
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
