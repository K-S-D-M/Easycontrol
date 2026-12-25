package top.saymzx.easycontrol.app.tunnel;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import java.io.File;

import top.saymzx.easycontrol.app.entity.AppData;
import top.saymzx.easycontrol.app.helper.PublicTools;
import top.saymzx.easycontrol.tailnet.bridge.Bridge;
import top.saymzx.easycontrol.tailnet.bridge.EventCallback;

/**
 * 内嵌组网隧道管理器：易控自身作为一个 Tailscale 节点入网（用户态，
 * 不占系统 VPN 槽位）。设备启用隧道模式时，ADB 连接改为连接本地回环
 * 转发端口，由 Go 桥接层经隧道转发到被控端私网地址。
 */
public final class TunnelManager {
    private static volatile boolean starting = false;

    private TunnelManager() {
    }

    public static boolean isEnabled() {
        return AppData.setting != null && AppData.setting.getTunnelEnabled();
    }

    public static String status() {
        try {
            return Bridge.status();
        } catch (Throwable e) {
            return "unavailable";
        }
    }

    /** 确保节点已启动并入网；阻塞调用，须在后台线程执行。 */
    public static synchronized void ensureStarted() throws Exception {
        if ("running".equals(status())) return;
        if (starting) {
            // 等待并发启动完成
            for (int i = 0; i < 90 && !"running".equals(status()); i++) Thread.sleep(1000);
            if ("running".equals(status())) return;
            throw new Exception("隧道节点启动超时，状态：" + status());
        }
        starting = true;
        try {
            Context context = AppData.applicationContext;
            Bridge.setCallback(new EventCallback() {
                @Override
                public void onAuthURL(String url) {
                    PublicTools.logToast("tunnel", "需要交互登录，登录链接：" + url, true);
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(intent);
                }

                @Override
                public void onState(String state) {
                    PublicTools.logToast("tunnel", "节点状态：" + state, false);
                }
            });
            File stateDir = new File(context.getFilesDir(), "tailscale");
            //noinspection ResultOfMethodCallIgnored
            stateDir.mkdirs();
            PublicTools.logToast("tunnel", "正在启动内嵌组网节点", false);
            Bridge.start(stateDir.getAbsolutePath(),
                    AppData.setting.getTunnelHostname(),
                    AppData.setting.getTunnelAuthKey());
            PublicTools.logToast("tunnel", "内嵌组网节点已入网", false);
        } finally {
            starting = false;
        }
    }

    public static void stop() {
        try {
            Bridge.stop();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 为被控端私网地址建立本地回环转发，返回本地端口。
     * Java 侧连接 127.0.0.1:该端口即等价于连接被控端私网 ADB 端口。
     */
    public static int forward(String address, int port) throws Exception {
        ensureStarted();
        long localPort = Bridge.forward(address + ":" + port);
        PublicTools.logToast("tunnel", "本地转发 127.0.0.1:" + localPort + " -> " + address + ":" + port, false);
        return (int) localPort;
    }
}
