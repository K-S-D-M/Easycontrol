package top.saymzx.easycontrol.app;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.util.ArrayList;
import java.util.List;

import top.saymzx.easycontrol.app.databinding.ActivityGeneralSetBinding;
import top.saymzx.easycontrol.app.entity.AppData;
import top.saymzx.easycontrol.app.helper.ViewTools;
import top.saymzx.easycontrol.app.tunnel.TunnelManager;

/**
 * 内嵌组网隧道设置：总开关、登录密钥、节点状态与连接超时。
 * 启用后，勾选「经隧道连接」的设备将经应用内用户态节点连接被控端私网地址。
 */
public class TunnelSetActivity extends AppCompatActivity {
    private ActivityGeneralSetBinding binding;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private android.widget.TextView statusView;
    private android.widget.TextView startView;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ViewTools.setStatusAndNavBar(this);
        ViewTools.setLocale(this);
        binding = ActivityGeneralSetBinding.inflate(this.getLayoutInflater());
        setContentView(binding.getRoot());
        drawUi();
        binding.backButton.setOnClickListener(v -> finish());
    }

    private void drawUi() {
        // 隧道总开关
        binding.setDisplay.addView(ViewTools.createSwitchCard(this,
                getString(R.string.set_tunnel), getString(R.string.set_tunnel_detail),
                AppData.setting.getTunnelEnabled(),
                checked -> {
                    AppData.setting.setTunnelEnabled(checked);
                    if (!checked) TunnelManager.stop();
                    refreshStatus();
                }).getRoot());
        // 节点状态常驻显示在总开关下方：状态、私网地址与最近错误随轮询自动刷新
        statusView = new android.widget.TextView(this);
        statusView.setPadding(0, 24, 0, 24);
        statusView.setTextSize(16);
        statusView.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.onCardBackground));
        binding.setDisplay.addView(statusView);
        // 登录密钥输入
        binding.setDisplay.addView(ViewTools.createTextCard(this,
                getString(R.string.set_tunnel_auth_key), this::editAuthKey).getRoot());
        // 节点名输入
        binding.setDisplay.addView(ViewTools.createTextCard(this,
                getString(R.string.set_tunnel_hostname), this::editHostname).getRoot());
        // 代理地址：节点连接控制面与 DERP 中继时使用，默认自动探测本地代理
        binding.setDisplay.addView(ViewTools.createTextCard(this,
                getString(R.string.set_tunnel_proxy), this::editProxy).getRoot());
        // 连接超时（秒），0 为自动：直连 15 秒、隧道 60 秒
        List<String> timeoutList = new ArrayList<>();
        timeoutList.add("0");
        for (int i = 15; i <= 120; i += 15) timeoutList.add(String.valueOf(i));
        ArrayAdapter<String> timeoutAdapter = new ArrayAdapter<>(this, R.layout.item_spinner_item, timeoutList);
        binding.setDisplay.addView(ViewTools.createSpinnerCard(this,
                getString(R.string.set_connect_timeout), getString(R.string.set_connect_timeout_detail),
                String.valueOf(AppData.setting.getConnectTimeoutSec()), timeoutAdapter,
                value -> AppData.setting.setConnectTimeoutSec(Integer.parseInt(value))).getRoot());
        // 启动节点
        top.saymzx.easycontrol.app.databinding.ItemTextBinding startCard = ViewTools.createTextCard(this,
                getString(R.string.set_tunnel_start), () -> {
                    Toast.makeText(this, R.string.set_tunnel_starting, Toast.LENGTH_SHORT).show();
                    new Thread(() -> {
                        try {
                            TunnelManager.ensureStarted();
                        } catch (Exception e) {
                            handler.post(() -> Toast.makeText(this,
                                    getString(R.string.set_tunnel_failed) + e.getMessage(),
                                    Toast.LENGTH_LONG).show());
                        }
                        handler.post(this::refreshStatus);
                    }).start();
                });
        startView = startCard.text;
        binding.setDisplay.addView(startCard.getRoot());
        // 运行日志入口：截图即可反馈，无需发送日志文件
        binding.setDisplay.addView(ViewTools.createTextCard(this,
                getString(R.string.set_log),
                () -> startActivity(new android.content.Intent(this, LogActivity.class))).getRoot());
        // 热更新动态 UI 挂载点（隧道设置）
        top.saymzx.easycontrol.app.hotfix.HotUiRenderer.render(this,
                binding.setDisplay,
                top.saymzx.easycontrol.app.hotfix.HotMount.TUNNEL_SET);
        refreshStatus();
    }

    private void refreshStatus() {
        String state = TunnelManager.status();
        if (statusView != null)
            statusView.setText(TunnelManager.detail()
                    + "\n" + getString(R.string.set_tunnel_proxy) + "：" + TunnelManager.proxySummary()
                    + "\n热更新模块：" + top.saymzx.easycontrol.app.hotfix.HotModuleLoader.marker(this));
        if (startView != null) {
            int textRes;
            switch (state) {
                case "running":
                    textRes = R.string.set_tunnel_running;
                    break;
                case "starting":
                    textRes = R.string.set_tunnel_starting;
                    break;
                case "waiting-login":
                    textRes = R.string.set_tunnel_waiting;
                    break;
                default:
                    textRes = R.string.set_tunnel_start;
                    break;
            }
            startView.setText(textRes);
        }
    }

    private final Runnable statusRefresher = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            handler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
        // 节点启动与等待登录期间状态变化较快，定时刷新显示
        handler.postDelayed(statusRefresher, 2000);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(statusRefresher);
    }

    private void editAuthKey() {
        EditText edit = new EditText(this);
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        edit.setText(AppData.setting.getTunnelAuthKey());
        edit.setHint(R.string.set_tunnel_auth_key_hint);
        new AlertDialog.Builder(this)
                .setTitle(R.string.set_tunnel_auth_key)
                .setView(edit)
                .setPositiveButton(android.R.string.ok, (d, w) ->
                        AppData.setting.setTunnelAuthKey(edit.getText().toString().trim()))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void editProxy() {
        EditText edit = new EditText(this);
        edit.setText(AppData.setting.getTunnelProxy());
        edit.setHint(R.string.set_tunnel_proxy_hint);
        new AlertDialog.Builder(this)
                .setTitle(R.string.set_tunnel_proxy)
                .setMessage(R.string.set_tunnel_proxy_detail)
                .setView(edit)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String value = edit.getText().toString().trim();
                    AppData.setting.setTunnelProxy(value.isEmpty() ? "auto" : value);
                    refreshStatus();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void editHostname() {
        EditText edit = new EditText(this);
        edit.setText(AppData.setting.getTunnelHostname());
        new AlertDialog.Builder(this)
                .setTitle(R.string.set_tunnel_hostname)
                .setView(edit)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String value = edit.getText().toString().trim();
                    if (!value.isEmpty()) AppData.setting.setTunnelHostname(value);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }
}
