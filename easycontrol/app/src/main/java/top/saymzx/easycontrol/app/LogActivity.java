package top.saymzx.easycontrol.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import top.saymzx.easycontrol.app.helper.PublicTools;
import top.saymzx.easycontrol.app.helper.ViewTools;
import top.saymzx.easycontrol.app.tunnel.TunnelManager;

/**
 * 运行日志页：显示节点状态详情与日志文件尾部内容，
 * 用户截图即可反馈问题，无需再发送日志文件。
 * 日志内容已脱敏，不含登录链接与 auth key。
 */
public class LogActivity extends AppCompatActivity {
    private static final int MAX_LINES = 300;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView detailView;
    private TextView logView;
    private ScrollView scrollView;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ViewTools.setStatusAndNavBar(this);
        ViewTools.setLocale(this);
        setContentView(buildUi());
        refresh();
    }

    // 使用应用自身颜色资源（浅色/深色两套），不用系统主题文字色：
    // 本应用主题下 android.R.attr.textColorPrimary 解析为白色，
    // 在浅色背景上不可见（SP300 实测）。
    private int textColor() {
        return getResources().getColor(R.color.onBackground);
    }

    private LinearLayout buildUi() {
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getResources().getColor(R.color.background));
        root.setPadding(pad, pad, pad, pad);

        // 标题行：返回 + 标题
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        Button back = new Button(this);
        back.setText(R.string.log_back);
        back.setOnClickListener(v -> finish());
        titleRow.addView(back);
        TextView title = new TextView(this);
        title.setText(R.string.set_log);
        title.setTextSize(20);
        title.setTextColor(textColor());
        title.setPadding(pad, 0, 0, 0);
        titleRow.addView(title);
        root.addView(titleRow);

        // 节点状态详情
        detailView = new TextView(this);
        detailView.setTextSize(14);
        detailView.setTextColor(textColor());
        detailView.setPadding(0, pad, 0, pad / 2);
        detailView.setTextIsSelectable(true);
        root.addView(detailView);

        // 操作按钮：刷新 / 复制
        LinearLayout buttonRow = new LinearLayout(this);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        Button refresh = new Button(this);
        refresh.setText(R.string.log_refresh);
        refresh.setOnClickListener(v -> refresh());
        buttonRow.addView(refresh);
        Button copy = new Button(this);
        copy.setText(R.string.log_copy);
        copy.setOnClickListener(v -> copyLog());
        buttonRow.addView(copy);
        root.addView(buttonRow);

        // 日志正文：等宽小字、可滚动、可选中
        scrollView = new ScrollView(this);
        logView = new TextView(this);
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(textColor());
        logView.setTextIsSelectable(true);
        logView.setPadding(0, pad / 2, 0, pad);
        scrollView.addView(logView);
        root.addView(scrollView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private void refresh() {
        detailView.setText(TunnelManager.detail());
        logView.setText(R.string.log_loading);
        new Thread(() -> {
            String tail = PublicTools.readLogTail(MAX_LINES);
            handler.post(() -> {
                logView.setText(tail.isEmpty()
                        ? getString(R.string.log_empty) : tail);
                // 滚到最底部，最新日志在截图中可见
                scrollView.post(() -> scrollView.fullScroll(ScrollView.FOCUS_DOWN));
            });
        }).start();
    }

    private void copyLog() {
        ClipboardManager clipboard =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) return;
        clipboard.setPrimaryClip(ClipData.newPlainText(
                getString(R.string.set_log),
                detailView.getText() + "\n\n" + logView.getText()));
        Toast.makeText(this, R.string.log_copied, Toast.LENGTH_SHORT).show();
    }
}
