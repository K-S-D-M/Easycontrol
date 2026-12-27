package top.saymzx.easycontrol.app.hotfix;

/**
 * 开发期热更新模块接口。隧道桥接与连接逻辑中需要频繁迭代的部分
 * 逐步收敛到本接口之后，模块 dex 推到应用目录、重启进程即可替换，
 * 无需重装。仅测试包（ENABLE_DEBUG_FEATURE）加载，正式版不带此通道。
 */
public interface HotModule {
    /** 模块标记（版本或构建标识），用于确认热替换是否生效。 */
    String marker();
}
