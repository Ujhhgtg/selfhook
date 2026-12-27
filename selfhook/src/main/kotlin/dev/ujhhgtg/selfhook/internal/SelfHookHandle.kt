package dev.ujhhgtg.selfhook.internal

import dev.ujhhgtg.selfhook.SelfHook.HookHandle
import dev.ujhhgtg.selfhook.SelfHook.Hooker
import dev.ujhhgtg.selfhook.error.HookFailedError
import java.lang.reflect.Executable
import java.util.concurrent.ConcurrentHashMap

internal object SelfHookRegistry {
    private data class IdKey(val executable: Executable, val id: String)

    private val ids = ConcurrentHashMap<IdKey, SelfHookHandle>()
    val lock = Any()

    fun findId(origin: Executable, id: String): SelfHookHandle? = ids[IdKey(origin, id)]

    fun claimId(origin: Executable, id: String, handle: SelfHookHandle) {
        ids[IdKey(origin, id)] = handle
    }

    fun releaseId(origin: Executable, id: String, handle: SelfHookHandle) {
        ids.remove(IdKey(origin, id), handle)
    }
}

internal class SelfHookHandle(
    private val origin: Executable,
    initialRecord: SelfHookRecord,
) : HookHandle {
    @Volatile
    internal var record: SelfHookRecord = initialRecord
        private set

    @Volatile
    internal var isLive: Boolean = true
        private set

    override val executable: Executable
        get() = origin

    override val id: String?
        get() = record.id

    override fun unhook() {
        synchronized(SelfHookRegistry.lock) {
            if (!isLive) return
            isLive = false
            record.id?.let { SelfHookRegistry.releaseId(origin, it, this) }
            HookBridge.unhookMethod(origin, record)
        }
    }

    override fun replaceHook(hooker: Hooker): HookHandle {
        @Suppress("SENSELESS_COMPARISON")
        if (hooker == null) throw IllegalArgumentException("hooker is null")

        synchronized(SelfHookRegistry.lock) {
            if (!isLive) throw IllegalStateException("This hook handle is no longer valid")
            return swapLocked(
                SelfHookRecord(
                    hooker = hooker,
                    priority = record.priority,
                    exceptionMode = record.exceptionMode,
                    id = record.id,
                ),
            )
        }
    }

    internal fun swapLocked(replacement: SelfHookRecord): SelfHookHandle {
        if (!HookBridge.replaceCallback(origin, record, replacement, replacement.priority)) {
            throw HookFailedError("Cannot replace the hook on $origin")
        }
        isLive = false
        val handle = SelfHookHandle(origin, replacement)
        replacement.id?.let { SelfHookRegistry.claimId(origin, it, handle) }
        return handle
    }
}
