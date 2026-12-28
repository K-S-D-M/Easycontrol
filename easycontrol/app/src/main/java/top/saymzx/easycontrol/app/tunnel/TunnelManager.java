package top.saymzx.easycontrol.app.tunnel;

import android.content.Context;

import java.io.File;

import top.saymzx.easycontrol.app.entity.AppData;
import top.saymzx.easycontrol.app.helper.AppLog;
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
     * 节点状态详情（状态、自身私网地址、最近错误），供日志页展示。
     * 内容经脱敏，不含登录链接与 auth key。
     */
    public static String detail() {
        try {
            String raw = Bridge.detail();
            String state = status();
            String selfIPs = "";
            String lastError = "";
            for (String line : raw.split("\n")) {
                if (line.startsWith("selfIPs=")) selfIPs = line.substring(8);
                else if (line.startsWith("lastError=")) lastError = line.substring(10);
            }
            StringBuilder sb = new StringBuilder();
            sb.append("节点状态：").append(state);
            sb.append("\n自身私网地址：").append(selfIPs.isEmpty() ? "（未入网）" : selfIPs);
            sb.append("\n最近错误：").append(lastError.isEmpty() ? "（无）" : PublicTools.sanitizeLog(lastError));
            return sb.toString();
        } catch (Throwable e) {
            return "节点状态：" + status() + "\n自身私网地址：（不可用）\n最近错误：（不可用）";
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
        String st = status();
        AppLog.e("tunnel", "连接失败[节点未入网]：等待并发启动后节点仍未入网，状态=" + st
                + ("waiting-login".equals(st) ? "（交互登录尚未批准）" : ""));
        throw new Exception("隧道节点启动超时或失败，状态：" + st);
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
                AppLog.i("tunnel", "节点状态：" + state);
            }

            @Override
            public void onLog(String msg) {
                // Go 侧阶段日志统一归入 tunnel 标签：tsnet 原始行记 DEBUG，
                // 阶段行记 INFO，失败类记 WARN，日志页可按级别筛选
                if (msg.contains("失败") || msg.contains("error"))
                    AppLog.w("tunnel", msg);
                else if (msg.startsWith("tsnet:"))
                    AppLog.d("tunnel", msg);
                else
                    AppLog.i("tunnel", msg);
            }
        });
        File stateDir = new File(context.getFilesDir(), "tailscale");
        //noinspection ResultOfMethodCallIgnored
        stateDir.mkdirs();
        AppLog.i("tunnel", "正在启动内嵌组网节点");
        try {
            Bridge.start(stateDir.getAbsolutePath(),
                    AppData.setting.getTunnelHostname(),
                    AppData.setting.getTunnelAuthKey(),
                    resolveProxy());
        } catch (Exception e) {
            String st = status();
            AppLog.e("tunnel", "连接失败[节点未入网]：节点启动失败，状态=" + st
                    + ("waiting-login".equals(st) || "stopped".equals(st)
                            ? "（交互登录未在时限内批准或入网被拒）" : "")
                    + "，原因：" + e.getMessage());
            throw e;
        }
        AppLog.i("tunnel", "内嵌组网节点已入网");
    }


    /**
     * 解析节点代理设置，返回代理地址（http://host:port）或空串（直连）。
     * auto：探测 127.0.0.1:7890（FlClash 混合端口），可达则经代理，
     * 不可达则直连；off：直连；其余按 host:port 或完整地址使用，
     * 不可达时明确记录并回退直连，避免静默卡死。须在后台线程调用。
     */
    public static String resolveProxy() {
        String setting = AppData.setting == null ? "auto" : AppData.setting.getTunnelProxy();
        if (setting == null || setting.trim().isEmpty()) setting = "auto";
        setting = setting.trim();
        if ("off".equalsIgnoreCase(setting)) {
            AppLog.i("tunnel", "代理设置：关闭，节点直连");
            return "";
        }
        String hostPort = "auto".equalsIgnoreCase(setting) ? "127.0.0.1:7890" : setting;
        hostPort = hostPort.replaceFirst("^https?://", "").replaceAll("/+$", "");
        if (probeProxy(hostPort)) {
            AppLog.i("tunnel", "代理设置：" + setting + "，本地代理可达，经代理连接：" + hostPort);
            return "http://" + hostPort;
        }
        if ("auto".equalsIgnoreCase(setting))
            AppLog.i("tunnel", "代理设置：auto，未探测到本地代理（127.0.0.1:7890 不可达），节点直连");
        else
            AppLog.w("tunnel", "代理设置：" + setting + "，但代理不可达（" + hostPort
                    + "），回退直连；请确认代理工具已启动或修改代理地址");
        return "";
    }

    /** 代理设置摘要，供隧道设置页状态区显示。 */
    public static String proxySummary() {
        String setting = AppData.setting == null ? "auto" : AppData.setting.getTunnelProxy();
        if (setting == null || setting.trim().isEmpty()) setting = "auto";
        return setting.trim();
    }

    private static boolean probeProxy(String hostPort) {
        int idx = hostPort.lastIndexOf(':');
        if (idx <= 0) return false;
        String host = hostPort.substring(0, idx);
        int port;
        try {
            port = Integer.parseInt(hostPort.substring(idx + 1));
        } catch (NumberFormatException e) {
            return false;
        }
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(host, port), 500);
            return true;
        } catch (Exception e) {
            return false;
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
        AppLog.i("tunnel", "隧道转发准备：目标=" + address + ":" + port
                + "，节点状态=" + status());
        ensureStarted();
        try {
            long localPort = Bridge.forward(address + ":" + port);
            AppLog.i("tunnel", "本地转发已建立：127.0.0.1:" + localPort
                    + " -> " + address + ":" + port + "，节点状态=" + status());
            return (int) localPort;
        } catch (Exception e) {
            AppLog.e("tunnel", "连接失败[隧道转发]：目标=" + address + ":" + port
                    + "，节点状态=" + status() + "，原因：" + e.getMessage());
            throw e;
        }
    }
}
