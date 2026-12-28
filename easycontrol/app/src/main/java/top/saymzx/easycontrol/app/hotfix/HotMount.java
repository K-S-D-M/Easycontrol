package top.saymzx.easycontrol.app.hotfix;

/**
 * 热更新 UI 挂载点标识。底包在各页面预留挂载容器，模块按挂载点
 * 声明控件，底包动态渲染；模块未声明时挂载点隐藏且不占位。
 * 新增挂载点属于接口变更，需要重装一次底包。
 */
public final class HotMount {
    /** 主页：标题栏下方、设备列表上方。 */
    public static final String MAIN = "main";
    /** 设置首页：通用设置与隧道设置入口下方。 */
    public static final String SET = "set";
    /** 通用设置页：内置设置项下方。 */
    public static final String GENERAL_SET = "general_set";
    /** 内嵌组网隧道设置页：运行日志入口下方、节点状态上方。 */
    public static final String TUNNEL_SET = "tunnel_set";

    private HotMount() {
    }
}
