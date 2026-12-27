package dev.ujhhgtg.selfhook

import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method

/**
 * libxposed API 102-compatible hooking surface for in-process self-hooking.
 *
 * Omits APIs that are meaningless outside an external Xposed manager/daemon environment (remote
 * preferences, remote files, module lifecycle callbacks, and module `ApplicationInfo`).
 */
interface SelfHookInterface {
    /** Runtime API version compatibility level (matches libxposed API 102). */
    val apiVersion: Int
        get() = SelfHook.LIB_API

    /** Framework name (`"SelfHook"`). */
    val frameworkName: String

    /** Framework version string. */
    val frameworkVersion: String

    /** Framework version code. */
    val frameworkVersionCode: Long

    /** Framework capability bitmask (`0L` for self-hooking). */
    val frameworkProperties: Long

    /** Hook a method or constructor. */
    fun hook(origin: Executable): SelfHook.HookBuilder

    /**
     * Hook the static initializer (`<clinit>`) of [origin] without triggering class initialization.
     *
     * Note: If the class is already initialized, the hook will never be invoked.
     */
    fun hookClassInitializer(origin: Class<*>): SelfHook.HookBuilder

    /** Deoptimize a method or constructor so callers do not inline hooked callees. */
    fun deoptimize(executable: Executable): Boolean

    /**
     * Get a method invoker for [method] that bypasses access checks. Defaults to
     * [SelfHook.Invoker.Type.Chain.FULL].
     */
    fun getInvoker(method: Method): SelfHook.Invoker<*, Method>

    /**
     * Get a constructor invoker for [constructor] that bypasses access checks. Defaults to
     * [SelfHook.Invoker.Type.Chain.FULL].
     */
    fun <T : Any> getInvoker(constructor: Constructor<T>): SelfHook.CtorInvoker<T>
}
