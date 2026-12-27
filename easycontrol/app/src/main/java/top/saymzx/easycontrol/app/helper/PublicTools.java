package top.saymzx.easycontrol.app.helper;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.Pair;
import android.view.Display;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import top.saymzx.easycontrol.app.R;
import top.saymzx.easycontrol.app.adb.AdbBase64;
import top.saymzx.easycontrol.app.adb.AdbKeyPair;
import top.saymzx.easycontrol.app.entity.AppData;

public class PublicTools {

    // DP转PX
    public static int dp2px(Float dp) {
        return (int) (dp * getScreenSize().density);
    }

    // 解析地址
    public static String getIp(String address) throws IOException {
        if (address.contains("*")) {
            if (address.equals("*gateway*")) address = getGateway();
            if (address.contains("*netAddress*"))
                address = address.replace("*netAddress*", getNetAddress());
        } else address = InetAddress.getByName(address).getHostAddress();
        return address;
    }

    // 获取IP地址
    public static Pair<ArrayList<String>, ArrayList<String>> getLocalIp() {
        ArrayList<String> ipv4Addresses = new ArrayList<>();
        ArrayList<String> ipv6Addresses = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> networkInterfaces = NetworkInterface.getNetworkInterfaces();
            while (networkInterfaces.hasMoreElements()) {
                NetworkInterface networkInterface = networkInterfaces.nextElement();
                Enumeration<InetAddress> inetAddresses = networkInterface.getInetAddresses();
                while (inetAddresses.hasMoreElements()) {
                    InetAddress inetAddress = inetAddresses.nextElement();
                    if (!inetAddress.isLoopbackAddress()) {
                        if (inetAddress instanceof Inet4Address)
                            ipv4Addresses.add(inetAddress.getHostAddress());
                        else if (inetAddress instanceof Inet6Address && !inetAddress.isLinkLocalAddress())
                            ipv6Addresses.add("[" + inetAddress.getHostAddress() + "]");
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return new Pair<>(ipv4Addresses, ipv6Addresses);
    }

    // 获取网关地址
    public static String getGateway() {
        android.net.DhcpInfo dhcpInfo = AppData.wifiManager.getDhcpInfo();
        int ip = dhcpInfo == null ? 0 : dhcpInfo.gateway;
        // 没有wifi时，设置为1.1.1.1
        if (ip == 0) ip = 16843009;
        return decodeIntToIp(ip, 4);
    }

    // 获取子网地址
    public static String getNetAddress() {
        android.net.DhcpInfo dhcpInfo = AppData.wifiManager.getDhcpInfo();
        int ip = dhcpInfo == null ? 0 : dhcpInfo.gateway;
        // 没有wifi时，设置为1.1.1.1
        if (ip == 0) ip = 16843009;
        // 因为此标识符使用场景有限，为了节省资源，默认地址为24位掩码地址
        return decodeIntToIp(ip, 3);
    }

    // 解析地址
    private static String decodeIntToIp(int ip, int len) {
        if (len < 1 || len > 4) return "";
        StringBuilder builder = new StringBuilder();
        builder.append(ip & 0xff);
        if (len > 1) {
            builder.append(".");
            builder.append((ip >> 8) & 0xff);
            if (len > 2) {
                builder.append(".");
                builder.append((ip >> 16) & 0xff);
                if (len > 3) {
                    builder.append(".");
                    builder.append((ip >> 24) & 0xff);
                }
            }
        }
        return builder.toString();
    }

    // 浏览器打开
    public static void startUrl(Context context, String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.setData(Uri.parse(url));
            context.startActivity(intent);
        } catch (Exception ignored) {
            Toast.makeText(context, context.getString(R.string.toast_no_browser), Toast.LENGTH_SHORT).show();
        }
    }

    // 日志：同时写系统 logcat 与公共下载目录的 easycontrol.log，
    // 用户在文件管理器「下载」中直接可见，也可经 ADB 读取，
    // 不提供应用内导出界面。Android 10 及以上经 MediaStore 写入，
    // 失败时回退应用外部文件目录。文件超过 1MB 时截断保留后半部分。
    private static final ExecutorService logExecutor = Executors.newSingleThreadExecutor();
    private static Uri logFileUri = null;
    private static long logBytesWritten = 0;

    public static void logToast(String type, String msg, boolean showToast) {
        Log.e("Easycontrol_" + type, msg);
        writeLogFile(type, msg);
        if (showToast)
            AppData.uiHandler.post(() -> Toast.makeText(AppData.applicationContext, type + ":" + msg, Toast.LENGTH_SHORT).show());
    }

    private static Uri resolveLogFileUri(Context context) {
        if (logFileUri != null) return logFileUri;
        android.content.ContentResolver resolver = context.getContentResolver();
        // 先按文件名查找已有日志并复用同一条目，避免每次进程重启都新建
        // 导致 MediaStore 自动改名为 easycontrol.log (1).txt 等重名文件。
        // RELATIVE_PATH 的存储形式各版本不一（Download 与 Download/），
        // 故只按文件名查询，再校验路径前缀。
        String[] projection = {MediaStore.Downloads._ID, MediaStore.Downloads.RELATIVE_PATH,
                MediaStore.Downloads.SIZE};
        String selection = MediaStore.Downloads.DISPLAY_NAME + "=?";
        String[] args = {"easycontrol.log"};
        try (android.database.Cursor cursor = resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, null)) {
            if (cursor != null) {
                while (cursor.moveToNext()) {
                    String rel = cursor.getString(1);
                    if (rel != null && rel.startsWith(Environment.DIRECTORY_DOWNLOADS)) {
                        logFileUri = Uri.withAppendedPath(
                                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                String.valueOf(cursor.getLong(0)));
                        // 以已有文件大小初始化计数，滚动截断跨进程一致
                        logBytesWritten = cursor.getLong(2);
                        return logFileUri;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, "easycontrol.log");
        values.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        logFileUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        return logFileUri;
    }

    private static void writeLogFile(String type, String msg) {
        if (AppData.applicationContext == null) return;
        String text = msg.length() > 2000 ? msg.substring(0, 2000) + "...(truncated)" : msg;
        logExecutor.execute(() -> {
            String line = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS",
                    java.util.Locale.US).format(new java.util.Date())
                    + " [" + type + "] " + text + "\n";
            byte[] bytes = line.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try {
                Context context = AppData.applicationContext;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Uri uri = resolveLogFileUri(context);
                    if (uri != null) {
                        // 超过 1MB 时清空重写，避免无限增长
                        String mode = logBytesWritten > 1024 * 1024 ? "wt" : "wa";
                        if ("wt".equals(mode)) logBytesWritten = 0;
                        try (java.io.OutputStream out =
                                     context.getContentResolver().openOutputStream(uri, mode)) {
                            if (out != null) {
                                out.write(bytes);
                                logBytesWritten += bytes.length;
                                return;
                            }
                        }
                    }
                }
                File dir = context.getExternalFilesDir(null);
                if (dir == null) return;
                File file = new File(dir, "easycontrol.log");
                if (file.length() > 1024 * 1024) {
                    byte[] all = java.nio.file.Files.readAllBytes(file.toPath());
                    java.nio.file.Files.write(file.toPath(),
                            java.util.Arrays.copyOfRange(all, all.length / 2, all.length));
                }
                java.nio.file.Files.write(file.toPath(), bytes,
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } catch (Exception ignored) {
            }
        });
    }

    // 获取密钥文件
    public static Pair<File, File> getAdbKeyFile(Context context) {
        return new Pair<>(new File(context.getApplicationContext().getFilesDir(), "public.key"), new File(context.getApplicationContext().getFilesDir(), "private.key"));
    }

    // 读取密钥
    public static AdbKeyPair readAdbKeyPair() {
        try {
            AdbKeyPair.setAdbBase64(new AdbBase64() {
                @Override
                public String encodeToString(byte[] data) {
                    return Base64.encodeToString(data, Base64.DEFAULT);
                }

                @Override
                public byte[] decode(byte[] data) {
                    return Base64.decode(data, Base64.DEFAULT);
                }
            });
            Pair<File, File> adbKeyFile = PublicTools.getAdbKeyFile(AppData.applicationContext);
            if (!adbKeyFile.first.isFile() || !adbKeyFile.second.isFile())
                AdbKeyPair.generate(adbKeyFile.first, adbKeyFile.second);
            return AdbKeyPair.read(adbKeyFile.first, adbKeyFile.second);
        } catch (Exception ignored) {
            return reGenerateAdbKeyPair();
        }
    }

    // 生成密钥
    public static AdbKeyPair reGenerateAdbKeyPair() {
        try {
            Pair<File, File> adbKeyFile = PublicTools.getAdbKeyFile(AppData.applicationContext);
            AdbKeyPair.generate(adbKeyFile.first, adbKeyFile.second);
            return AdbKeyPair.read(adbKeyFile.first, adbKeyFile.second);
        } catch (Exception ignored) {
            return null;
        }
    }

    // 获取设备当前分辨率
    public static DisplayMetrics getScreenSize() {
        DisplayMetrics screenSize = new DisplayMetrics();
        Display display = AppData.windowManager.getDefaultDisplay();
        display.getRealMetrics(screenSize);
        return screenSize;
    }

    // 扫描局域网设备
    public static List<String> scanAddress() {
        List<String> scannedAddresses = Collections.synchronizedList(new ArrayList<>());
        ExecutorService executor = Executors.newFixedThreadPool(256);
        ArrayList<String> ipv4List = getLocalIp().first;
        for (String ipv4 : ipv4List) {
            Matcher matcher = Pattern.compile("(\\d+\\.\\d+\\.\\d+)").matcher(ipv4);
            if (matcher.find()) {
                String subnet = matcher.group(1);
                for (int i = 1; i <= 255; i++) {
                    String host = subnet + "." + i;
                    executor.execute(() -> {
                        try {
                            Socket socket = new Socket();
                            socket.connect(new InetSocketAddress(host, 5555), 800);
                            socket.close();
                            // 标注本机
                            scannedAddresses.add(host + (host.equals(ipv4) ? " (" + AppData.applicationContext.getString(R.string.main_scan_device_local) + ")" : ""));
                        } catch (Exception ignored) {
                        }
                    });
                }
            }
        }
        executor.shutdown();
        try {
            while (!executor.awaitTermination(1, TimeUnit.SECONDS)) {
            }
        } catch (InterruptedException ignored) {
        }
        return scannedAddresses;
    }

    // 检查悬浮窗权限（兼容安卓6以下部分国产ROM检测不准的问题）
    public static boolean checkOverlayPermission(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return Settings.canDrawOverlays(context);
        }
        // 安卓6以下通过AppOpsManager检测
        try {
            Object appOps = context.getSystemService(Context.APP_OPS_SERVICE);
            Class<?> appOpsClass = Class.forName("android.app.AppOpsManager");
            java.lang.reflect.Method checkOpNoThrow = appOpsClass.getMethod("checkOpNoThrow", int.class, int.class, String.class);
            // OP_SYSTEM_ALERT_WINDOW = 24
            int result = (int) checkOpNoThrow.invoke(appOps, 24, android.os.Process.myUid(), context.getPackageName());
            return result == 0; // MODE_ALLOWED = 0
        } catch (Exception ignored) {
            return true; // 检测失败默认允许
        }
    }

    // 检查设备是否支持指定解码器
    public static boolean isDecoderSupport(String mime) {
        try {
            android.media.MediaCodecList codecList = new android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS);
            for (android.media.MediaCodecInfo codecInfo : codecList.getCodecInfos()) {
                if (!codecInfo.isEncoder()) {
                    for (String type : codecInfo.getSupportedTypes()) {
                        if (type.equalsIgnoreCase(mime)) return true;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

}