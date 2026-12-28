package top.saymzx.easycontrol.app.hotfix;

import android.app.Activity;
import android.content.Intent;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.security.MessageDigest;

import dalvik.system.DexClassLoader;
import top.saymzx.easycontrol.app.BuildConfig;
import top.saymzx.easycontrol.app.R;
import top.saymzx.easycontrol.app.helper.AppLog;
import top.saymzx.easycontrol.app.tunnel.TunnelManager;

/**
 * 应用内热更新拉取：从固定预发布地址拉取模块清单 module.json 与
 * module.dex，校验 SHA-256 并试加载通过后替换本地模块，旧模块备份
 * 为 module.dex.bak，任一步失败保留旧模块不变（回滚）。重启进程后
 * 新模块生效。仅测试包（ENABLE_DEBUG_FEATURE）启用，正式版不带此通道。
 *
 * 发布侧：CI 每次构建后把 module.dex 与 module.json 覆盖发布到
 * 预发布标签 hotfix，清单含 marker、apiVersion、sha256、size。
 * 下载经隧道代理设置（auto 探测本地 127.0.0.1:7890），无代理时直连。
 */
public final class HotUpdateManager {
    private static final String BASE_URL =
            "https://github.com/K-S-D-M/Easycontrol/releases/download/hotfix/";
    private static final String MANIFEST_URL = BASE_URL + "module.json";
    private static final String DEX_URL = BASE_URL + "module.dex";

    private HotUpdateManager() {
    }

    /** 设置页入口：检查清单，有新标记时弹窗确认下载。 */
    public static void check(Activity activity) {
        if (!BuildConfig.ENABLE_DEBUG_FEATURE) return;
        String current = HotModuleLoader.marker(activity);
        Toast.makeText(activity, R.string.hotfix_checking, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                JSONObject manifest = new JSONObject(new String(
                        fetch(MANIFEST_URL), "UTF-8"));
                String marker = manifest.getString("marker");
                int apiVersion = manifest.optInt("apiVersion", 1);
                AppLog.i("hotfix", "热更新清单：标记=" + marker
                        + "，接口版本=" + apiVersion + "，当前标记=" + current);
                activity.runOnUiThread(() -> {
                    if (marker.equals(current)) {
                        Toast.makeText(activity,
                                activity.getString(R.string.hotfix_latest, current),
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (apiVersion > HotModule.API_VERSION) {
                        Toast.makeText(activity,
                                activity.getString(R.string.hotfix_api_too_new,
                                        apiVersion, HotModule.API_VERSION),
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    new AlertDialog.Builder(activity)
                            .setTitle(R.string.hotfix_available_title)
                            .setMessage(activity.getString(
                                    R.string.hotfix_available_msg, current, marker))
                            .setPositiveButton(R.string.hotfix_download,
                                    (d, w) -> download(activity, manifest))
                            .setNegativeButton(android.R.string.cancel, null)
                            .show();
                });
            } catch (Exception e) {
                AppLog.e("hotfix", "热更新检查失败：" + e);
                activity.runOnUiThread(() -> Toast.makeText(activity,
                        activity.getString(R.string.hotfix_check_failed, e.toString()),
                        Toast.LENGTH_LONG).show());
            }
        }, "hotfix-check").start();
    }

    private static void download(Activity activity, JSONObject manifest) {
        Toast.makeText(activity, R.string.hotfix_downloading, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            File dir = new File(activity.getExternalFilesDir(null), "hotfix");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File dex = new File(dir, "module.dex");
            File tmp = new File(dir, "module.dex.new");
            File bak = new File(dir, "module.dex.bak");
            try {
                String marker = manifest.getString("marker");
                String sha256 = manifest.getString("sha256");
                byte[] data = fetch(manifest.optString("url", DEX_URL));
                String actual = sha256Hex(data);
                if (!sha256.equalsIgnoreCase(actual))
                    throw new IllegalStateException("SHA-256 校验不一致");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(data);
                }
                // 试加载：标记一致才替换，坏模块不落地
                String trial = trialMarker(activity, tmp);
                if (!marker.equals(trial))
                    throw new IllegalStateException("试加载标记不一致：" + trial);
                if (dex.isFile()) copy(dex, bak);
                if (!tmp.renameTo(dex)) {
                    copy(tmp, dex);
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
                AppLog.i("hotfix", "热更新模块已下载并校验通过，标记=" + marker
                        + "，重启进程后生效");
                activity.runOnUiThread(() -> new AlertDialog.Builder(activity)
                        .setTitle(R.string.hotfix_done_title)
                        .setMessage(activity.getString(R.string.hotfix_done_msg, marker))
                        .setPositiveButton(R.string.hotfix_restart_now,
                                (d, w) -> restart(activity))
                        .setNegativeButton(R.string.hotfix_restart_later, null)
                        .setCancelable(false)
                        .show());
            } catch (Exception e) {
                // 失败回滚：删临时文件，旧模块原样保留
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                AppLog.e("hotfix", "热更新下载失败，已保留旧模块：" + e);
                activity.runOnUiThread(() -> Toast.makeText(activity,
                        activity.getString(R.string.hotfix_download_failed, e.toString()),
                        Toast.LENGTH_LONG).show());
            }
        }, "hotfix-download").start();
    }

    private static String trialMarker(Activity activity, File dex) throws Exception {
        File opt = new File(activity.getCacheDir(), "hotfix-trial");
        //noinspection ResultOfMethodCallIgnored
        opt.mkdirs();
        DexClassLoader loader = new DexClassLoader(dex.getAbsolutePath(),
                opt.getAbsolutePath(), null, activity.getClassLoader());
        Class<?> cls = Class.forName(
                "top.saymzx.easycontrol.hotfix.ModuleImpl", true, loader);
        HotModule module = (HotModule) cls.getDeclaredConstructor().newInstance();
        if (module.apiVersion() > HotModule.API_VERSION)
            throw new IllegalStateException("接口版本过新：" + module.apiVersion());
        return module.marker();
    }

    private static void restart(Activity activity) {
        Intent intent = activity.getPackageManager()
                .getLaunchIntentForPackage(activity.getPackageName());
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        }
        System.exit(0);
    }

    /** 拉取地址内容，自动跟随重定向，经隧道代理设置。后台线程调用。 */
    private static byte[] fetch(String url) throws Exception {
        String proxy = TunnelManager.resolveProxy();
        HttpURLConnection conn;
        if (proxy.isEmpty()) {
            conn = (HttpURLConnection) new URL(url).openConnection();
        } else {
            URL proxyUrl = new URL(proxy);
            conn = (HttpURLConnection) new URL(url).openConnection(new Proxy(
                    Proxy.Type.HTTP,
                    new InetSocketAddress(proxyUrl.getHost(), proxyUrl.getPort())));
        }
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "EasyControl-hotfix");
        try {
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK)
                throw new IllegalStateException("HTTP " + code);
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return out.toByteArray();
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static void copy(File from, File to) throws Exception {
        try (InputStream in = new FileInputStream(from);
             FileOutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }
}
