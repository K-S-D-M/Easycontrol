package top.saymzx.easycontrol.app.client.tools;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

import top.saymzx.easycontrol.app.BuildConfig;
import top.saymzx.easycontrol.app.R;
import top.saymzx.easycontrol.app.adb.Adb;
import top.saymzx.easycontrol.app.buffer.BufferStream;
import top.saymzx.easycontrol.app.client.decode.DecodecTools;
import top.saymzx.easycontrol.app.entity.AppData;
import top.saymzx.easycontrol.app.entity.Device;
import top.saymzx.easycontrol.app.entity.MyInterface;
import top.saymzx.easycontrol.app.helper.PublicTools;
import top.saymzx.easycontrol.app.helper.AppLog;
import top.saymzx.easycontrol.app.tunnel.TunnelManager;

public class ClientStream {
    private volatile boolean isClose = false;
    // 当前连接阶段，供超时与失败日志定位卡在哪一步
    private volatile String connectStage = "初始化";
    private volatile boolean connectDirect = false;
    private Adb adb;
    private Socket mainSocket;
    private Socket videoSocket;
    private OutputStream mainOutputStream;
    private DataInputStream mainDataInputStream;
    private DataInputStream videoDataInputStream;
    private BufferStream mainBufferStream;
    private BufferStream videoBufferStream;
    private BufferStream shell;
    private Thread connectThread = null;
    private static final String serverName = "/data/local/tmp/easycontrol_server_" + BuildConfig.VERSION_CODE + ".jar";
    private static final boolean supportH265 = DecodecTools.isSupportH265();
    private static final boolean supportOpus = DecodecTools.isSupportOpus();

    // 连接超时：设置项可调（秒）；未设置时局域网直连默认 15 秒，
    // 隧道模式默认 60 秒（中继延迟高，握手与服务端启动耗时更长）
    private final int timeoutDelay;

    private static int resolveTimeoutDelay(Device device) {
        int sec = AppData.setting == null ? 0 : AppData.setting.getConnectTimeoutSec();
        if (sec > 0) return sec * 1000;
        return (device.useTunnel && TunnelManager.isEnabled()) ? 1000 * 60 : 1000 * 15;
    }

    public ClientStream(Device device, MyInterface.MyFunctionBoolean handle) {
        timeoutDelay = resolveTimeoutDelay(device);
        boolean useTunnel = device.useTunnel && TunnelManager.isEnabled() && !device.isLinkDevice();
        String dialMode = device.isLinkDevice() ? "USB 直连" : (useTunnel ? "经隧道" : "局域网直连");
        String target = device.name + " " + device.address + ":" + device.adbPort
                + "（服务端端口 " + device.serverPort + "）";
        long connectStartAt = System.currentTimeMillis();
        AppLog.i("stream", "发起连接：方式=" + dialMode + "，目标=" + target
                + "，节点状态=" + (useTunnel ? TunnelManager.status() : "不适用")
                + "，连接超时=" + (timeoutDelay / 1000) + " 秒");
        // 幂等保护：确保 handle 只被调用一次，避免超时后连接成功导致重复注册
        AtomicBoolean handleCalled = new AtomicBoolean(false);
        // 超时
        Thread timeOutThread = new Thread(() -> {
            try {
                Thread.sleep(timeoutDelay);
                // 仅在"连接未在时限内完成"时超时处理；连接已成功则绝不再 close，避免刚注册的会话被杀
                if (handleCalled.compareAndSet(false, true)) {
                    AppLog.e("stream", "连接失败[超时]：方式=" + dialMode + "，目标=" + target
                            + "，卡在阶段=" + connectStage
                            + "，节点状态=" + (useTunnel ? TunnelManager.status() : "不适用")
                            + "，已等待 " + ((System.currentTimeMillis() - connectStartAt) / 1000) + " 秒");
                    PublicTools.logToast("stream", AppData.applicationContext.getString(R.string.toast_timeout), true);
                    handle.run(false);
                    if (connectThread != null) connectThread.interrupt();
                    // 超时后关闭已建立的连接，避免资源泄漏和孤儿连接
                    close();
                }
            } catch (InterruptedException ignored) {
            }
        });
        // 连接
        connectThread = new Thread(() -> {
            try {
                // 隧道模式先确保节点入网（含交互登录，独立计时），
                // 节点就绪后才启动连接超时，避免登录耗时误触发连接超时
                if (useTunnel) {
                    connectStage = "等待隧道节点入网";
                    TunnelManager.ensureStarted();
                    AppLog.i("stream", "隧道节点已入网，开始拨号：目标=" + target);
                }
                timeOutThread.start();
                connectStage = "连接被控端 ADB";
                adb = AdbTools.connectADB(device);
                AppLog.i("stream", "ADB 已连接：方式=" + dialMode + "，目标=" + target);
                connectStage = "启动被控端服务端";
                startServer(device);
                connectStage = "连接音视频流";
                connectServer(device);
                connectStage = "已连接";
                AppLog.i("stream", "连接成功：方式=" + dialMode + "，目标=" + target
                        + "，耗时 " + ((System.currentTimeMillis() - connectStartAt) / 1000) + " 秒");
                if (handleCalled.compareAndSet(false, true)) handle.run(true);
            } catch (Exception e) {
                // 超时线程已处理时不再重复报失败，避免日志出现两条互相矛盾的结论
                if (handleCalled.compareAndSet(false, true)) {
                    AppLog.e("stream", "连接失败[" + categorizeConnectError(e, useTunnel) + "]：方式="
                            + dialMode + "，目标=" + target + "，阶段=" + connectStage
                            + "，节点状态=" + (useTunnel ? TunnelManager.status() : "不适用")
                            + "，原因：" + e);
                    PublicTools.logToast("stream", getConnectErrorMessage(e), true);
                    handle.run(false);
                }
            } finally {
                timeOutThread.interrupt();
            }
        });
        connectThread.start();
    }

    // 连接失败分类：写入日志供定位，不再只有「超时」二字
    private String categorizeConnectError(Exception e, boolean useTunnel) {
        String msg = String.valueOf(e.getMessage());
        if (useTunnel && !"running".equals(TunnelManager.status())) return "节点未入网";
        if (e instanceof SocketTimeoutException) return "超时";
        if (e instanceof ConnectException) return "连接拒绝（被控端端口未监听）";
        if (e instanceof UnknownHostException) return "地址解析失败";
        if (e instanceof NoRouteToHostException) return "地址不可达";
        if (msg.contains("ADB连接失败")) return "ADB 握手被拒绝（未授权或未开启网络调试）";
        if (msg.contains("隧道") || msg.contains("节点")) return "隧道节点异常";
        return "其他";
    }

    // 连接失败提示：区分「网络不通」与「被设备拒绝(未开网络调试/未授权)」，便于用户定位原因
    private String getConnectErrorMessage(Exception e) {
        if (e instanceof UnknownHostException || e instanceof NoRouteToHostException || e instanceof SocketTimeoutException)
            return AppData.applicationContext.getString(R.string.toast_connect_network_error);
        if (e instanceof ConnectException || String.valueOf(e.getMessage()).contains("ADB连接失败"))
            return AppData.applicationContext.getString(R.string.toast_connect_rejected);
        return e.toString();
    }

    // 启动Server
    private void startServer(Device device) throws Exception {
        // 先清理可能残留的旧server进程，避免端口占用
        adb.runAdbCmd("pkill -f easycontrol_server 2>/dev/null; sleep 0.2");
        // 服务端 jar 已存在且大小一致时跳过推送：隧道中继下重推约 650KB
        // 耗时十余秒，是连接超时的主要来源；大小不一致（新版本）才重推。
        long localSize;
        try (android.content.res.AssetFileDescriptor afd =
                     AppData.applicationContext.getResources().openRawResourceFd(R.raw.easycontrol_server)) {
            localSize = afd == null ? -1 : afd.getLength();
        } catch (Exception e) {
            localSize = -1;
        }
        String remoteSize = adb.runAdbCmd("stat -c %s " + serverName + " 2>/dev/null").trim();
        if (localSize <= 0 || !remoteSize.equals(String.valueOf(localSize))) {
            adb.runAdbCmd("rm /data/local/tmp/easycontrol_* ");
            adb.pushFile(AppData.applicationContext.getResources().openRawResource(R.raw.easycontrol_server), serverName, null);
            AppLog.i("stream", "服务端 jar 已推送：大小=" + localSize);
        } else {
            AppLog.i("stream", "服务端 jar 已存在且大小一致，跳过推送");
        }
        shell = adb.getShell();
        PublicTools.logToast("stream", "startServer isAudio=" + device.isAudio + " address=" + device.address + " serverPort=" + device.serverPort, false);
        shell.write(ByteBuffer.wrap(("app_process -Djava.class.path=" + serverName + " / top.saymzx.easycontrol.server.Server"
                + " serverPort=" + device.serverPort
                + " listenClip=" + (device.listenClip ? 1 : 0)
                + " isAudio=" + (device.isAudio ? 1 : 0)
                + " maxSize=" + device.maxSize
                + " maxFps=" + device.maxFps
                + " maxVideoBit=" + device.maxVideoBit
                + " keepAwake=" + (device.keepWakeOnRunning ? 1 : 0)
                + " supportH265=" + ((device.useH265 && supportH265) ? 1 : 0)
                + " supportOpus=" + (supportOpus ? 1 : 0)
                + " startApp=" + device.startApp + " \n").getBytes()));
    }

    private volatile Exception lastStreamError = null;

    // 连接Server
    private void connectServer(Device device) throws Exception {
        Thread.sleep(50);
        int reTry = 40;
        int reTryTime = timeoutDelay / reTry;
        boolean useTunnel = device.useTunnel && TunnelManager.isEnabled() && !device.isLinkDevice();
        if (!device.isLinkDevice()) {
            long startTime = System.currentTimeMillis();
            boolean mainConn = false;
            // 隧道模式音视频流也经隧道直连被控端入站转发端口，不再走 ADB 中转：
            // ADB 多路复用在中继抖动时打开流耗时长，易撞服务端等待时限。
            InetSocketAddress inetSocketAddress = useTunnel
                    ? new InetSocketAddress("127.0.0.1", TunnelManager.forward(device.address, device.serverPort))
                    : new InetSocketAddress(PublicTools.getIp(device.address), device.serverPort);
            for (int i = 0; i < reTry; i++) {
                try {
                    if (!mainConn) {
                        mainSocket = new Socket();
                        mainSocket.connect(inetSocketAddress, useTunnel ? 10000 : timeoutDelay / 2);
                        mainConn = true;
                    }
                    videoSocket = new Socket();
                    videoSocket.connect(inetSocketAddress, useTunnel ? 10000 : timeoutDelay / 2);
                    mainOutputStream = mainSocket.getOutputStream();
                    mainDataInputStream = new DataInputStream(mainSocket.getInputStream());
                    videoDataInputStream = new DataInputStream(videoSocket.getInputStream());
                    connectDirect = true;
                    PublicTools.logToast("stream", "音视频流已直连：目标=" + device.address + ":" + device.serverPort, false);
                    return;
                } catch (Exception e) {
                    lastStreamError = e;
                    if (mainSocket != null) mainSocket.close();
                    if (videoSocket != null) videoSocket.close();
                    mainSocket = null;
                    videoSocket = null;
                    mainConn = false;
                    // 如果超时，直接跳出循环（隧道模式用满整个连接超时窗口）
                    if (System.currentTimeMillis() - startTime >= (useTunnel ? timeoutDelay : timeoutDelay / 2) - 1000)
                        i = reTry;
                    else Thread.sleep(reTryTime);
                }
            }
        }
        // 直连失败尝试ADB中转
        PublicTools.logToast("stream", "音视频流经 ADB 中转连接：目标服务端端口=" + device.serverPort
                + (lastStreamError != null ? "，直连失败原因：" + lastStreamError : ""), false);
        for (int i = 0; i < reTry; i++) {
            try {
                if (mainBufferStream == null) mainBufferStream = adb.tcpForward(device.serverPort);
                // 为了减少adb同步阻塞的问题，此处分开音视频流
                if (videoBufferStream == null)
                    videoBufferStream = adb.tcpForward(device.serverPort);
                PublicTools.logToast("stream", "音视频流已连接（ADB 中转）：服务端端口=" + device.serverPort, false);
                return;
            } catch (Exception e) {
                lastStreamError = e;
                Thread.sleep(reTryTime);
            }
        }
        throw new Exception(AppData.applicationContext.getString(R.string.toast_connect_server)
                + (lastStreamError != null ? "（" + lastStreamError + "）" : ""));
    }

    public String runShell(String cmd) throws Exception {
        return adb.runAdbCmd(cmd);
    }

    public byte readByteFromMain() throws IOException, InterruptedException {
        if (connectDirect) return mainDataInputStream.readByte();
        else return mainBufferStream.readByte();
    }

    public byte readByteFromVideo() throws IOException, InterruptedException {
        if (connectDirect) return videoDataInputStream.readByte();
        else return videoBufferStream.readByte();
    }

    public int readIntFromMain() throws IOException, InterruptedException {
        if (connectDirect) return mainDataInputStream.readInt();
        else return mainBufferStream.readInt();
    }

    public int readIntFromVideo() throws IOException, InterruptedException {
        if (connectDirect) return videoDataInputStream.readInt();
        else return videoBufferStream.readInt();
    }

    public ByteBuffer readByteArrayFromMain(int size) throws IOException, InterruptedException {
        if (connectDirect) {
            byte[] buffer = new byte[size];
            mainDataInputStream.readFully(buffer);
            return ByteBuffer.wrap(buffer);
        } else return mainBufferStream.readByteArray(size);
    }

    public ByteBuffer readByteArrayFromVideo(int size) throws IOException, InterruptedException {
        if (connectDirect) {
            byte[] buffer = new byte[size];
            videoDataInputStream.readFully(buffer);
            return ByteBuffer.wrap(buffer);
        }
        return videoBufferStream.readByteArray(size);
    }

    public ByteBuffer readFrameFromMain() throws Exception {
        if (!connectDirect) mainBufferStream.flush();
        return readByteArrayFromMain(readIntFromMain());
    }

    public ByteBuffer readFrameFromVideo() throws Exception {
        if (!connectDirect) videoBufferStream.flush();
        int size = readIntFromVideo();
        return readByteArrayFromVideo(size);
    }

    public void writeToMain(ByteBuffer byteBuffer) throws Exception {
        if (connectDirect) mainOutputStream.write(byteBuffer.array());
        else mainBufferStream.write(byteBuffer);
    }

    public void close() {
        if (isClose) return;
        isClose = true;
        if (shell != null) {
            try {
                PublicTools.logToast("server", new String(shell.readByteArrayBeforeClose().array()), false);
            } catch (Exception ignored) {
            }
            try {
                shell.close();
            } catch (Exception ignored) {
            }
        }
        if (connectDirect) {
            try {
                mainOutputStream.close();
                videoDataInputStream.close();
                mainDataInputStream.close();
                mainSocket.close();
                videoSocket.close();
            } catch (Exception ignored) {
            }
        } else {
            try {
                mainBufferStream.close();
            } catch (Exception ignored) {
            }
            try {
                videoBufferStream.close();
            } catch (Exception ignored) {
            }
        }
    }
}
