package de.robv.android.xposed;

/** 编译期桩。运行时由容器提供真正的实现。 */
public final class XposedHelpers {
    private XposedHelpers() { }

    public static void findAndHookMethod(String className, ClassLoader classLoader, String methodName,
                                         Object... parameterTypesAndCallback) { }

    public static void findAndHookMethod(Class<?> clazz, String methodName,
                                         Object... parameterTypesAndCallback) { }

    public static void findAndHookConstructor(String className, ClassLoader classLoader,
                                              Object... parameterTypesAndCallback) { }

    public static Class<?> findClass(String className, ClassLoader classLoader) { return null; }

    public static Object newInstance(Class<?> clazz, Object... args) { return null; }

    public static Object callMethod(Object obj, String methodName, Object... args) { return null; }

    public static Object callStaticMethod(Class<?> clazz, String methodName, Object... args) { return null; }

    public static Object getObjectField(Object obj, String fieldName) { return null; }

    public static int getIntField(Object obj, String fieldName) { return 0; }

    public static void setObjectField(Object obj, String fieldName, Object value) { }

    public static Object getStaticField(Class<?> clazz, String fieldName) { return null; }

    public static void setStaticField(Class<?> clazz, String fieldName, Object value) { }
}
