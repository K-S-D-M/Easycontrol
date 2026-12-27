package top.saymzx.easycontrol.app.tunnel;

import android.content.Context;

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
    private static final Object LOCK = new Object();
    private static boolean starting = false;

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

    /**
     * 确保节点已启动并入网；阻塞调用，须在后台线程执行。
     * 交互登录独立计时（Go 侧 10 分钟），不占用后续连接超时；
     * 并发调用者等待启动完成，等待上限与登录超时一致。
     */
    public static void ensureStarted() throws Exception {
        if ("running".equals(status())) return;
        boolean starter;
        synchronized (LOCK) {
            starter = !starting;
            if (starter) starting = true;
        }
        if (starter) {
            try {
                startNode();
                return;
            } finally {
                synchronized (LOCK) {
                    starting = false;
                    LOCK.notifyAll();
                }
            }
        }
        // 等待并发启动完成：交互登录最长 10 分钟，等待上限取 11 分钟
        long deadline = System.currentTimeMillis() + 11 * 60 * 1000L;
        synchronized (LOCK) {
            while (starting && System.currentTimeMillis() < deadline) {
                LOCK.wait(1000);
            }
        }
        if ("running".equals(status())) return;
        throw new Exception("隧道节点启动超时或失败，状态：" + status());
    }

    private static void startNode() throws Exception {
        Context context = AppData.applicationContext;
        Bridge.setCallback(new EventCallback() {
            @Override
            public void onAuthURL(String url) {
                // 登录链接是临时授权凭据：只打开浏览器，不写入公共日志文件
                PublicTools.logToast("tunnel", "节点状态：waiting-login（已打开浏览器等待授权）", true);
                PublicTools.startUrl(context, url);
            }

            @Override
            public void onState(String state) {
                PublicTools.logToast("tunnel", "节点状态：" + state, false);
            }

            @Override
            public void onLog(String msg) {
                PublicTools.logToast("tunnel-stage", msg, false);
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
        PublicTools.logToast("tunnel", "本地转发已建立 -> 被控端 ADB 端口 " + port, false);
        return (int) localPort;
    }
}
