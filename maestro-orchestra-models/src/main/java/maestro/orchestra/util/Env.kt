package maestro.orchestra.util

import java.io.File
import maestro.js.JsEngine
import maestro.orchestra.DefineVariablesCommand
import maestro.orchestra.MaestroCommand

object Env {

    fun String.evaluateScripts(jsEngine: JsEngine): String {
        val result = "(?<!\\\\)\\\$\\{([^\$]*)}".toRegex()
            .replace(this) { match ->
                val script = match.groups[1]?.value ?: ""

                if (script.isNotBlank()) {
                    jsEngine.evaluateScript(script).toString()
                } else {
                    ""
                }
            }

        return result
            .replace("\\\\\\\$\\{([^\$]*)}".toRegex()) { match ->
                match.value.substringAfter('\\')
            }
    }

    /**
     * Like [evaluateScripts], but per-expression failures (a thrown exception, or an evaluator
     * that returns `undefined` / `null`) leave the raw `${...}` in place instead of producing
     * "undefined". Intended for previewing labels of pending commands when only some of the
     * referenced variables are in scope yet.
     */
    fun String.evaluateScriptsLenient(jsEngine: JsEngine): String {
        val result = "(?<!\\\\)\\\$\\{([^\$]*)}".toRegex()
            .replace(this) { match ->
                val script = match.groups[1]?.value ?: ""
                if (script.isBlank()) return@replace ""

                val raw = match.value
                val resolved: Any? = try {
                    jsEngine.evaluateScript(script)
                } catch (ignored: Throwable) {
                    return@replace raw
                }
                if (resolved == null || !resolved.isDefined()) {
                    return@replace raw
                }
                val str = resolved.toString()
                if (str == "undefined" || str == "null") raw else str
            }

        return result
            .replace("\\\\\\\$\\{([^\$]*)}".toRegex()) { match ->
                match.value.substringAfter('\\')
            }
    }

    /**
     * Detect a JS-undefined result regardless of which engine evaluated it.
     * Rhino returns `org.mozilla.javascript.Undefined` (whose toString is the default
     * Object#toString); GraalJS returns a `Value` whose `toString()` is the literal
     * "undefined" — that case is handled by the caller's string check.
     */
    private fun Any.isDefined(): Boolean {
        return this::class.java.name != "org.mozilla.javascript.Undefined"
    }

    fun List<MaestroCommand>.withEnv(env: Map<String, String>): List<MaestroCommand> =
        if (env.isEmpty()) this
        else listOf(MaestroCommand(DefineVariablesCommand(env))) + this

    fun Map<String, String>.withInjectedShellEnvVars(): Map<String, String> = this +
        System.getenv()
            .filterKeys { it.startsWith("MAESTRO_") && this.containsKey(it).not() }
            .filterValues { it != null && it.isNotEmpty() }

    fun Map<String, String>.withDefaultEnvVars(flowFile: File? = null): Map<String, String> {
        val defaultEnvVars = mutableMapOf<String, String>()
        flowFile?.nameWithoutExtension?.let { defaultEnvVars["MAESTRO_FILENAME"] = it }
        return if (defaultEnvVars.isEmpty()) this
        else this + defaultEnvVars
    }
}
