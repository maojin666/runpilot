package de.robv.android.xposed;

import java.util.Set;

/** 编译期桩。 */
public final class XposedBridge {
    private XposedBridge() { }
    public static void log(String text) { }
    public static void log(Throwable t) { }

    /** hook 一个类的所有同名方法（运行时由容器提供真正实现）。 */
    public static Set hookAllMethods(Class<?> hookClass, String methodName, XC_MethodHook callback) { return null; }
}
