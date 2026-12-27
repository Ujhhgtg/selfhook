package dev.ujhhgtg.selfhook.error

/**
 * Thrown to indicate that installing or replacing a hook failed due to a framework internal error.
 */
class HookFailedError : SelfHookFrameworkError {
    constructor(message: String?) : super(message)

    constructor(message: String?, cause: Throwable?) : super(message, cause)

    constructor(cause: Throwable?) : super(cause)
}
