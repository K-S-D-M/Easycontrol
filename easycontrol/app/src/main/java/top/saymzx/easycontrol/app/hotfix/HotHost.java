package top.saymzx.easycontrol.app.hotfix;

/**
 * 底包提供给热更新模块的宿主能力。模块回调经本接口与底包交互，
 * 无需直接依赖应用内部类；需要 Android API 时可将 {@link #context()}
 * 转型为 android.content.Context（模块编译时需引入 android.jar）。
 */
public interface HotHost {
    /** 当前页面 Activity（以 Object 返回，避免模块编译强依赖 Android SDK）。 */
    Object context();

    /** 显示短提示。 */
    void toast(String message);

    /** 写入运行日志（hotfix 标签）。 */
    void log(String message);

    /** 读取模块私有开关状态（底包 SharedPreferences 持久化）。 */
    boolean getBoolean(String key, boolean defaultValue);

    /** 保存模块私有开关状态。 */
    void putBoolean(String key, boolean value);

    /** 读取模块私有文本配置。 */
    String getString(String key, String defaultValue);

    /** 保存模块私有文本配置。 */
    void putString(String key, String value);
}
