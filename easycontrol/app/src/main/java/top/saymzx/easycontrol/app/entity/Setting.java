package top.saymzx.easycontrol.app.entity;

import android.content.SharedPreferences;

import java.util.UUID;

import top.saymzx.easycontrol.app.helper.AppLog;

public final class Setting {
    private final SharedPreferences sharedPreferences;

    private final SharedPreferences.Editor editor;

    public String getLocale() {
        return sharedPreferences.getString("locale", "");
    }

    public void setLocale(String value) {
        editor.putString("locale", value);
        editor.apply();
        AppLog.i("app", "设置变更：locale");
    }

    public boolean getAutoRotate() {
        return sharedPreferences.getBoolean("autoRotate", true);
    }

    public void setAutoRotate(boolean value) {
        editor.putBoolean("autoRotate", value);
        editor.apply();
        AppLog.i("app", "设置变更：autoRotate");
    }

    public String getLocalUUID() {
        if (!sharedPreferences.contains("UUID")) {
            editor.putString("UUID", UUID.randomUUID().toString());
            editor.apply();
        }
        return sharedPreferences.getString("UUID", "");
    }

    // 异常断开时自动重连（默认关闭）
    public boolean getShowReconnect() {
        return sharedPreferences.getBoolean("showReconnect", false);
    }

    public void setShowReconnect(boolean value) {
        editor.putBoolean("showReconnect", value);
        editor.apply();
        AppLog.i("app", "设置变更：showReconnect");
    }

    // 重连倒计时秒数
    public String getCountdownTime() {
        return sharedPreferences.getString("countdownTime", "5");
    }

    public void setCountdownTime(String value) {
        editor.putString("countdownTime", value);
        editor.apply();
        AppLog.i("app", "设置变更：countdownTime");
    }

    // 全屏拉伸填充
    public boolean getFillFull() {
        return sharedPreferences.getBoolean("fillFull", false);
    }

    public void setFillFull(boolean value) {
        editor.putBoolean("fillFull", value);
        editor.apply();
        AppLog.i("app", "设置变更：fillFull");
    }

    // 沉浸式全屏
    public boolean getSetFullScreen() {
        return sharedPreferences.getBoolean("setFullScreen", true);
    }

    public void setSetFullScreen(boolean value) {
        editor.putBoolean("setFullScreen", value);
        editor.apply();
        AppLog.i("app", "设置变更：setFullScreen");
    }

    // 音频输出声道
    public int getAudioChannel() {
        return sharedPreferences.getInt("audioChannel", 0);
    }

    public void setAudioChannel(int value) {
        editor.putInt("audioChannel", value);
        editor.apply();
        AppLog.i("app", "设置变更：audioChannel");
    }

    // 启用USB设备检测
    public boolean getEnableUSB() {
        return sharedPreferences.getBoolean("enableUSB", true);
    }

    public void setEnableUSB(boolean value) {
        editor.putBoolean("enableUSB", value);
        editor.apply();
        AppLog.i("app", "设置变更：enableUSB");
    }

    // 启用内嵌组网隧道（应用内用户态 Tailscale 节点）
    public boolean getTunnelEnabled() {
        return sharedPreferences.getBoolean("tunnelEnabled", false);
    }

    public void setTunnelEnabled(boolean value) {
        editor.putBoolean("tunnelEnabled", value);
        editor.apply();
        AppLog.i("app", "设置变更：tunnelEnabled");
    }

    // 隧道节点登录密钥（auth key），为空时走交互登录
    public String getTunnelAuthKey() {
        return sharedPreferences.getString("tunnelAuthKey", "");
    }

    public void setTunnelAuthKey(String value) {
        editor.putString("tunnelAuthKey", value);
        editor.apply();
        AppLog.i("app", "设置变更：tunnelAuthKey");
    }

    // 隧道节点名
    public String getTunnelHostname() {
        return sharedPreferences.getString("tunnelHostname", "easycontrol");
    }

    public void setTunnelHostname(String value) {
        editor.putString("tunnelHostname", value);
        editor.apply();
        AppLog.i("app", "设置变更：tunnelHostname");
    }


    // 隧道节点代理地址：auto 为自动探测 127.0.0.1:7890（FlClash 混合端口），
    // off 为关闭（直连），也可填写 host:port。节点连接控制面与 DERP 中继时
    // 经此代理，避免直连被网络拦截或超时。
    public String getTunnelProxy() {
        return sharedPreferences.getString("tunnelProxy", "auto");
    }

    public void setTunnelProxy(String value) {
        editor.putString("tunnelProxy", value);
        editor.apply();
        AppLog.i("app", "设置变更：tunnelProxy");
    }

    // 连接超时秒数（设置项可调；隧道模式默认更长，见 ClientStream）
    public int getConnectTimeoutSec() {
        return sharedPreferences.getInt("connectTimeoutSec", 0);
    }

    public void setConnectTimeoutSec(int value) {
        editor.putInt("connectTimeoutSec", value);
        editor.apply();
        AppLog.i("app", "设置变更：connectTimeoutSec");
    }

    public Setting(SharedPreferences sharedPreferences) {
        this.sharedPreferences = sharedPreferences;
        this.editor = sharedPreferences.edit();
    }
}
