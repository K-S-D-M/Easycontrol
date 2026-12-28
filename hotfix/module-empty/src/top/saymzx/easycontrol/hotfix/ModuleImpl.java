package top.saymzx.easycontrol.hotfix;

import top.saymzx.easycontrol.app.hotfix.HotModule;

/**
 * 空热更新模块：不声明任何动态控件，用于验证挂载点在模块无声明时
 * 隐藏且不占位。推送本模块后重启，动态控件应全部消失。
 */
public class ModuleImpl implements HotModule {
    @Override
    public String marker() {
        return "hotfix-empty";
    }

    @Override
    public int apiVersion() {
        return 2;
    }
}
