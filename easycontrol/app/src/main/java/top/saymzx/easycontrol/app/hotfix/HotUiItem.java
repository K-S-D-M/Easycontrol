package top.saymzx.easycontrol.app.hotfix;

/**
 * 热更新模块声明的动态控件。模块在 {@link HotModule#uiItems(String, HotHost)}
 * 中按挂载点返回控件清单，底包按声明动态渲染为与内置设置项一致的卡片，
 * 因此新增按钮、开关、文本或列表项只需推模块 dex，无需重装底包。
 * 控件文案由模块直接提供字符串，不走底包资源文件。
 */
public final class HotUiItem {
    public enum Type {
        /** 可点击按钮卡片。 */
        BUTTON,
        /** 带开关的设置项卡片。 */
        SWITCH,
        /** 纯文本说明卡片，不可点击。 */
        TEXT,
        /** 列表项卡片，样式同按钮，语义为入口条目。 */
        LIST_ITEM
    }

    /** 点击回调。 */
    public interface OnClick {
        void onClick(HotHost host);
    }

    /** 开关状态变化回调。 */
    public interface OnCheckedChange {
        void onCheckedChange(HotHost host, boolean checked);
    }

    public final Type type;
    /** 控件唯一标识，用于日志与状态区分。 */
    public final String id;
    public final String title;
    /** 副标题，可为 null。 */
    public final String subtitle;
    /** 开关初始状态，仅 SWITCH 有效。 */
    public final boolean checked;
    public final OnClick onClick;
    public final OnCheckedChange onCheckedChange;

    private HotUiItem(Type type, String id, String title, String subtitle,
                      boolean checked, OnClick onClick, OnCheckedChange onCheckedChange) {
        this.type = type;
        this.id = id;
        this.title = title;
        this.subtitle = subtitle;
        this.checked = checked;
        this.onClick = onClick;
        this.onCheckedChange = onCheckedChange;
    }

    public static HotUiItem button(String id, String title, String subtitle, OnClick onClick) {
        return new HotUiItem(Type.BUTTON, id, title, subtitle, false, onClick, null);
    }

    public static HotUiItem listItem(String id, String title, String subtitle, OnClick onClick) {
        return new HotUiItem(Type.LIST_ITEM, id, title, subtitle, false, onClick, null);
    }

    public static HotUiItem switchItem(String id, String title, String subtitle,
                                       boolean checked, OnCheckedChange onCheckedChange) {
        return new HotUiItem(Type.SWITCH, id, title, subtitle, checked, null, onCheckedChange);
    }

    public static HotUiItem text(String id, String title, String subtitle) {
        return new HotUiItem(Type.TEXT, id, title, subtitle, false, null, null);
    }
}
