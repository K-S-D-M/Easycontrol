package top.saymzx.easycontrol.hotfix;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import top.saymzx.easycontrol.app.hotfix.HotHost;
import top.saymzx.easycontrol.app.hotfix.HotModule;
import top.saymzx.easycontrol.app.hotfix.HotMount;
import top.saymzx.easycontrol.app.hotfix.HotUiItem;

/**
 * 热更新模块示例实现：演示动态 UI 挂载点。新增按钮、开关等控件
 * 只需在此声明并重新构建 dex 推送，无需重装底包。
 */
public class ModuleImpl implements HotModule {
    @Override
    public String marker() {
        return "hotfix-v3-pull";
    }

    @Override
    public int apiVersion() {
        return 2;
    }

    @Override
    public List<HotUiItem> uiItems(String mountPoint, HotHost host) {
        List<HotUiItem> items = new ArrayList<>();
        switch (mountPoint) {
            case HotMount.MAIN:
                items.add(HotUiItem.button("demo_main_button",
                        "热更新示例按钮",
                        "由热更新模块动态添加，点击验证回调",
                        h -> {
                            h.log("示例按钮回调已执行");
                            h.toast("热更新示例按钮已点击");
                        }));
                break;
            case HotMount.SET:
                items.add(HotUiItem.listItem("demo_set_item",
                        "热更新示例条目",
                        "设置首页动态列表项",
                        h -> h.toast("热更新示例条目已点击")));
                break;
            case HotMount.GENERAL_SET:
                items.add(HotUiItem.switchItem("demo_general_switch",
                        "热更新示例开关",
                        "状态经宿主接口持久化，重启后保留",
                        host.getBoolean("demo_general_switch", false),
                        (h, checked) -> {
                            h.putBoolean("demo_general_switch", checked);
                            h.log("示例开关状态已保存：" + checked);
                        }));
                break;
            case HotMount.TUNNEL_SET:
                items.add(HotUiItem.text("demo_tunnel_text",
                        "热更新动态控件已启用",
                        "隧道设置页挂载点示例文本"));
                break;
            default:
                return Collections.emptyList();
        }
        return items;
    }
}
