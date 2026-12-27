-keep class dev.ujhhgtg.selfhook.internal.HookBridge {
    native <methods>;
}
-keep class dev.ujhhgtg.selfhook.internal.SelfHookNativeHooker {
    public <init>(java.lang.reflect.Executable);
    public java.lang.Object callback(java.lang.Object[]);
}
-keep class dev.ujhhgtg.selfhook.internal.SelfHookRecord { *; }
