package top.saymzx.easycontrol.hotfix;

import top.saymzx.easycontrol.app.hotfix.HotModule;

/** 热更新模块示例实现。改标记后重新构建 dex 推送，重启应用确认生效。 */
public class ModuleImpl implements HotModule {
    @Override
    public String marker() {
        return "hotfix-v1";
    }
}
