package top.saymzx.easycontrol.app.hotfix;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.ViewGroup;
import android.widget.Toast;

import java.util.List;

import top.saymzx.easycontrol.app.helper.PublicTools;
import top.saymzx.easycontrol.app.helper.ViewTools;

/**
 * 热更新动态 UI 渲染器：把模块在挂载点声明的控件渲染为与内置
 * 设置项一致的卡片并追加到容器。模块缺失、未声明或声明异常时
 * 不添加任何视图，挂载点隐藏且不占位，页面与无模块时一致。
 */
public final class HotUiRenderer {
    private HotUiRenderer() {
    }

    /**
     * 渲染指定挂载点的动态控件。
     *
     * @return 实际渲染的控件数量
     */
    public static int render(Activity activity, ViewGroup container, String mountPoint) {
        HotModule module = HotModuleLoader.load(activity);
        if (module == null || container == null) return 0;
        List<HotUiItem> items;
        try {
            items = module.uiItems(mountPoint, new HostImpl(activity));
        } catch (Throwable e) {
            PublicTools.logToast("hotfix",
                    "挂载点 " + mountPoint + " 控件声明失败，已跳过：" + e, false);
            return 0;
        }
        if (items == null || items.isEmpty()) return 0;
        HotHost host = new HostImpl(activity);
        int rendered = 0;
        for (HotUiItem item : items) {
            if (item == null || item.title == null) continue;
            try {
                container.addView(createView(activity, host, mountPoint, item));
                rendered++;
            } catch (Throwable e) {
                PublicTools.logToast("hotfix",
                        "控件 " + item.id + " 渲染失败，已跳过：" + e, false);
            }
        }
        if (rendered > 0)
            PublicTools.logToast("hotfix",
                    "挂载点 " + mountPoint + " 已渲染动态控件 " + rendered + " 个", false);
        return rendered;
    }

    private static android.view.View createView(Activity activity, HotHost host,
                                                String mountPoint, HotUiItem item) {
        switch (item.type) {
            case SWITCH:
                return ViewTools.createSwitchCard(activity, item.title,
                        item.subtitle == null ? "" : item.subtitle, item.checked,
                        checked -> {
                            PublicTools.logToast("hotfix", "开关 " + item.id
                                    + "（" + mountPoint + "）切换为 " + checked, false);
                            if (item.onCheckedChange != null) {
                                try {
                                    item.onCheckedChange.onCheckedChange(host, checked);
                                } catch (Throwable e) {
                                    PublicTools.logToast("hotfix",
                                            "开关 " + item.id + " 回调失败：" + e, false);
                                }
                            }
                        }).getRoot();
            case TEXT:
                return ViewTools.createTextCard(activity, joinTitle(item), null).getRoot();
            case BUTTON:
            case LIST_ITEM:
            default:
                return ViewTools.createTextCard(activity, joinTitle(item), () -> {
                    PublicTools.logToast("hotfix",
                            "控件 " + item.id + "（" + mountPoint + "）被点击", false);
                    if (item.onClick != null) {
                        try {
                            item.onClick.onClick(host);
                        } catch (Throwable e) {
                            PublicTools.logToast("hotfix",
                                    "控件 " + item.id + " 回调失败：" + e, false);
                        }
                    }
                }).getRoot();
        }
    }

    private static String joinTitle(HotUiItem item) {
        return item.subtitle == null || item.subtitle.isEmpty()
                ? item.title : item.title + "\n" + item.subtitle;
    }

    /** 宿主能力实现：提示、日志与模块私有持久化。 */
    private static final class HostImpl implements HotHost {
        private final Activity activity;
        private final SharedPreferences prefs;

        HostImpl(Activity activity) {
            this.activity = activity;
            this.prefs = activity.getSharedPreferences("hotfix_module", Context.MODE_PRIVATE);
        }

        @Override
        public Object context() {
            return activity;
        }

        @Override
        public void toast(String message) {
            activity.runOnUiThread(() ->
                    Toast.makeText(activity, message, Toast.LENGTH_SHORT).show());
        }

        @Override
        public void log(String message) {
            PublicTools.logToast("hotfix", message, false);
        }

        @Override
        public boolean getBoolean(String key, boolean defaultValue) {
            return prefs.getBoolean(key, defaultValue);
        }

        @Override
        public void putBoolean(String key, boolean value) {
            prefs.edit().putBoolean(key, value).apply();
        }

        @Override
        public String getString(String key, String defaultValue) {
            return prefs.getString(key, defaultValue);
        }

        @Override
        public void putString(String key, String value) {
            prefs.edit().putString(key, value).apply();
        }
    }
}
