package top.saymzx.easycontrol.app.hotfix;

import java.util.Collections;
import java.util.List;

/**
 * 开发期热更新模块接口。隧道桥接与连接逻辑中需要频繁迭代的部分
 * 逐步收敛到本接口之后，模块 dex 推到应用目录、重启进程即可替换，
 * 无需重装。仅测试包（ENABLE_DEBUG_FEATURE）加载，正式版不带此通道。
 *
 * 接口版本化：新增能力以默认方法追加，旧模块无需改动即可继续加载；
 * {@link #apiVersion()} 返回模块按哪一版接口编写，底包据此记录日志。
 * 版本 1：仅标记。版本 2：动态 UI 挂载点（{@link HotMount}）。
 */
public interface HotModule {
    /** 当前底包支持的接口版本。 */
    int API_VERSION = 2;

    /** 模块标记（版本或构建标识），用于确认热替换是否生效。 */
    String marker();

    /** 模块编写所依据的接口版本，旧模块默认 1。 */
    default int apiVersion() {
        return 1;
    }

    /**
     * 按挂载点声明动态控件，底包动态渲染；返回空清单则该挂载点
     * 隐藏且不占位。挂载点标识见 {@link HotMount}；host 可读取
     * 持久化状态以决定开关初始值等。
     */
    default List<HotUiItem> uiItems(String mountPoint, HotHost host) {
        return Collections.emptyList();
    }
}
