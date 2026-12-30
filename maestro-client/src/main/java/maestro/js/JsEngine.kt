package maestro.js

interface JsEngine : AutoCloseable {
    fun onLogMessage(callback: (String) -> Unit)
    fun enterScope()
    fun leaveScope()
    fun putEnv(key: String, value: String)
    /** Like [putEnv] for runtime data: no engine may interpret backslashes or drop newlines. */
    fun putEnvVerbatim(key: String, value: String)
    fun setCopiedText(text: String?)
    fun evaluateScript(
        script: String,
        env: Map<String, String> = emptyMap(),
        sourceName: String = "inline-script",
        runInSubScope: Boolean = false,
    ): Any?

    /**
     * Evaluates a label expression, which may happen repeatedly, so it must not accumulate state.
     * Returns null when the result is undefined or null.
     */
    fun evaluateLabelScript(script: String): String?
    
    fun enterEnvScope()
    fun leaveEnvScope()
}
