package de.robv.android.xposed;

/** 编译期桩。 */
public abstract class XC_MethodHook {
    public XC_MethodHook() { }
    public XC_MethodHook(int priority) { }

    public static class MethodHookParam {
        public Object thisObject;
        public Object[] args;
        public Object result;
        public Throwable throwable;
        public boolean returnEarly;

        public void setResult(Object result) {
            this.result = result;
            this.returnEarly = true;
        }
        public Object getResult() { return result; }
        public void setThrowable(Throwable t) {
            this.throwable = t;
            this.returnEarly = true;
        }
    }

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable { }
    protected void afterHookedMethod(MethodHookParam param) throws Throwable { }
}
