package de.robv.android.xposed;

/** 编译期桩。 */
public abstract class XC_MethodReplacement extends XC_MethodHook {
    public XC_MethodReplacement() { }
    public XC_MethodReplacement(int priority) { super(priority); }

    @Override
    protected final void beforeHookedMethod(MethodHookParam param) throws Throwable {
        Object r = replaceHookedMethod(param);
        param.setResult(r);
    }

    protected abstract Object replaceHookedMethod(MethodHookParam param) throws Throwable;

    public static XC_MethodReplacement returnConstant(final Object value) {
        return new XC_MethodReplacement() {
            @Override protected Object replaceHookedMethod(MethodHookParam param) { return value; }
        };
    }
}
