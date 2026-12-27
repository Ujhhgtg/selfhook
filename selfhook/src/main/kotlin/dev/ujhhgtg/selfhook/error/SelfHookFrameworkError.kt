package dev.ujhhgtg.selfhook.error

/** Thrown to indicate that the SelfHook framework runtime is broken. */
open class SelfHookFrameworkError : Error {
    constructor(message: String?) : super(message)

    constructor(message: String?, cause: Throwable?) : super(message, cause)

    constructor(cause: Throwable?) : super(cause)
}
