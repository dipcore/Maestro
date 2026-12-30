package maestro.orchestra.util

import java.io.File
import maestro.js.JsEngine
import maestro.orchestra.DefineVariablesCommand
import maestro.orchestra.MaestroCommand

object Env {

    fun String.evaluateScripts(jsEngine: JsEngine): String =
        replaceExpressions { _, script -> jsEngine.evaluateScript(script).toString() }

    /**
     * Like [evaluateScripts], but an expression that throws or yields `undefined` / `null` is left
     * as the raw `${...}`. Used for labels, which may be evaluated before their variables exist.
     */
    fun String.evaluateScriptsLenient(jsEngine: JsEngine): String =
        replaceExpressions { raw, script ->
            try {
                jsEngine.evaluateLabelScript(script) ?: raw
            } catch (ignored: Throwable) {
                raw
            }
        }

    /** Replaces each `${...}` with [evaluate]. `\${...}` only loses its backslash. */
    private fun String.replaceExpressions(evaluate: (raw: String, script: String) -> String): String {
        val result = StringBuilder()
        var copied = 0
        var start = indexOf("\${")
        while (start >= 0) {
            var next = start + 2
            if (start > 0 && this[start - 1] == '\\') {
                if ('}' in substring(next).substringBefore('$')) {
                    result.append(this, copied, start - 1)
                    copied = start
                }
            } else {
                // Unbalanced code still goes to the engine, so that it reports the error
                val end = closingBrace(next).takeIf { it >= 0 } ?: lastBraceBeforeDollar(next)
                if (end >= 0) {
                    val script = substring(next, end)
                    result.append(this, copied, start)
                    if (script.isNotBlank()) result.append(evaluate(substring(start, end + 1), script))
                    next = end + 1
                    copied = next
                }
            }
            start = indexOf("\${", next)
        }
        return result.append(this, copied, length).toString()
    }

    private fun String.lastBraceBeforeDollar(from: Int): Int {
        val last = substring(from).substringBefore('$').lastIndexOf('}')
        return if (last < 0) -1 else from + last
    }

    /** Index of the `}` ending the JS code that starts at [from], or -1 if it is unterminated. */
    private fun String.closingBrace(from: Int): Int {
        var depth = 0
        var i = from
        while (i < length) {
            val c = this[i]
            val next = getOrNull(i + 1)
            when {
                c == '{' -> depth++
                c == '}' -> if (depth-- == 0) return i
                c == '"' || c == '\'' || c == '`' -> i = closingQuote(i).takeIf { it >= 0 } ?: return -1
                c == '/' && next == '*' -> i = indexOf("*/", i + 2).takeIf { it >= 0 }?.plus(1) ?: return -1
                c == '/' && next == '/' -> i = indexOf('\n', i).takeIf { it >= 0 } ?: return -1
                c == '/' && startsRegex(from, i) -> i = closingSlash(i).takeIf { it >= 0 } ?: i
            }
            i++
        }
        return -1
    }

    private fun String.closingQuote(start: Int): Int {
        val quote = this[start]
        var i = start + 1
        while (i < length) {
            when {
                this[i] == '\\' -> i++
                this[i] == quote -> return i
                this[i] == '\n' && quote != '`' -> return -1
                quote == '`' && startsWith("\${", i) -> i = closingBrace(i + 2).takeIf { it >= 0 } ?: return -1
            }
            i++
        }
        return -1
    }

    // A slash starts a regex literal, not a division, when no value precedes it
    private fun String.startsRegex(from: Int, slash: Int): Boolean {
        val before = substring(from, slash).trimEnd()
        return before.isEmpty() || before.last() in "(,=:[!&|?{};+-*%<>~^" ||
            KEYWORD_BEFORE_REGEX.containsMatchIn(before)
    }

    private fun String.closingSlash(start: Int): Int {
        var i = start + 1
        var inClass = false
        while (i < length && this[i] != '\n') {
            when (this[i]) {
                '\\' -> i++
                '[' -> inClass = true
                ']' -> inClass = false
                '/' -> if (!inClass) return i
            }
            i++
        }
        return -1
    }

    private val KEYWORD_BEFORE_REGEX = Regex("\\b(return|typeof|case|in|of|delete|void|new)$")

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
