package top.saymzx.easycontrol.app.hotfix;

import android.content.Context;

import java.io.File;

import dalvik.system.DexClassLoader;
import top.saymzx.easycontrol.app.BuildConfig;
import top.saymzx.easycontrol.app.helper.PublicTools;

/**
 * 开发期热更新加载器：从应用外部文件目录 hotfix/module.dex 加载模块，
 * 推送经 ADB 或局域网文件传输，重启进程后生效，不重装应用。
 * 边界：Manifest、权限、资源与原生库改动仍需重装；正式版不启用。
 */
public final class HotModuleLoader {
    private static HotModule module;
    private static boolean tried = false;

    private HotModuleLoader() {
    }

    public static synchronized HotModule load(Context context) {
        if (tried) return module;
        tried = true;
        if (!BuildConfig.ENABLE_DEBUG_FEATURE) return null;
        try {
            File dir = new File(context.getExternalFilesDir(null), "hotfix");
            File dex = new File(dir, "module.dex");
            if (!dex.isFile()) {
                PublicTools.logToast("hotfix", "未发现热更新模块，使用内置逻辑", false);
                return null;
            }
            File opt = new File(context.getCacheDir(), "hotfix-opt");
            //noinspection ResultOfMethodCallIgnored
            opt.mkdirs();
            DexClassLoader loader = new DexClassLoader(dex.getAbsolutePath(),
                    opt.getAbsolutePath(), null, context.getClassLoader());
            Class<?> cls = Class.forName(
                    "top.saymzx.easycontrol.hotfix.ModuleImpl", true, loader);
            module = (HotModule) cls.getDeclaredConstructor().newInstance();
            PublicTools.logToast("hotfix", "热更新模块已加载，标记：" + module.marker()
                    + "，接口版本：" + module.apiVersion()
                    + "（底包支持 " + HotModule.API_VERSION + "）", false);
        } catch (Throwable e) {
            PublicTools.logToast("hotfix", "热更新模块加载失败，回退内置逻辑：" + e, false);
            module = null;
        }
        return module;
    }

    public static String marker(Context context) {
        HotModule m = load(context);
        return m == null ? "内置" : m.marker();
    }
}
