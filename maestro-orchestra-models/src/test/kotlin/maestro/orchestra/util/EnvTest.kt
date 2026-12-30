package maestro.orchestra.util

import com.google.common.truth.Truth.assertThat
import java.io.File
import kotlin.random.Random
import maestro.js.RhinoJsEngine
import maestro.orchestra.ApplyConfigurationCommand
import maestro.orchestra.DefineVariablesCommand
import maestro.orchestra.MaestroCommand
import maestro.orchestra.MaestroConfig
import maestro.orchestra.util.Env.evaluateScripts
import maestro.orchestra.util.Env.withDefaultEnvVars
import maestro.orchestra.util.Env.withEnv
import maestro.orchestra.util.Env.withInjectedShellEnvVars
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class EnvTest {

    private val emptyEnv = emptyMap<String, String>()

    @Test
    fun `withDefaultEnvVars should add file name without extension`() {
        val env = emptyEnv.withDefaultEnvVars(File("myFlow.yml"))
        assertThat(env["MAESTRO_FILENAME"]).isEqualTo("myFlow")
    }

    @Test
    fun `withDefaultEnvVars should override MAESTRO_FILENAME`() {
        val env = mapOf("MAESTRO_FILENAME" to "otherFile").withDefaultEnvVars(File("myFlow.yml"))
        assertThat(env["MAESTRO_FILENAME"]).isEqualTo("myFlow")
    }

    @Test
    fun `withInjectedShellEnvVars only keeps MAESTRO_ vars`() {
        val env = emptyEnv.withInjectedShellEnvVars()
        assertThat(env.filterKeys { it.startsWith("MAESTRO_").not() }).isEmpty()
    }

    @Test
    fun `withInjectedShellEnvVars does not strip previous MAESTRO_ vars`() {
        val rand = Random.nextInt()
        val env = mapOf("MAESTRO_$rand" to "$rand").withInjectedShellEnvVars()
        assertThat(env["MAESTRO_$rand"]).isEqualTo("$rand")
    }

    @Test
    fun `withEnv does not affect empty env`() {
        val commands = emptyList<MaestroCommand>()

        val withEnv = commands.withEnv(emptyEnv)

        assertThat(withEnv).isEmpty()
    }

    @Test
    fun `withEnv prepends DefineVariable command`() {
        val env = mapOf("MY_ENV_VAR" to "1234")
        val applyConfig = MaestroCommand(ApplyConfigurationCommand(MaestroConfig()))
        val defineVariables = MaestroCommand(DefineVariablesCommand(env))

        val withEnv = listOf(applyConfig).withEnv(env)

        assertThat(withEnv).containsExactly(defineVariables, applyConfig)
    }

    private fun evaluate(text: String): String {
        val jsEngine = RhinoJsEngine()
        jsEngine.putEnv("ID", "7")
        return text.evaluateScripts(jsEngine)
    }

    @Test
    fun `an expression inside JSON ends at its own brace`() {
        assertThat(evaluate("""curl -d '{"id":"${'$'}{ID}"}'""")).isEqualTo("""curl -d '{"id":"7"}'""")
    }

    @Test
    fun `braces after an expression are kept`() {
        assertThat(evaluate("echo ${'$'}{ID} | awk '{print}'")).isEqualTo("echo 7 | awk '{print}'")
    }

    @Test
    fun `nested object literals are part of the expression`() {
        assertThat(evaluate("${'$'}{JSON.stringify({a: {b: ID}})}}")).isEqualTo("""{"a":{"b":"7"}}}""")
    }

    @Test
    fun `braces in strings, regex literals and comments do not end the expression`() {
        assertThat(evaluate("${'$'}{'}' + \"{\\\"\" + ID}")).isEqualTo("}{\"7")
        assertThat(evaluate("${'$'}{'a}b\\'c'.replace(/[}']/g, '')}}")).isEqualTo("abc}")
        assertThat(evaluate("${'$'}{ID /* } ' */ + 1}}")).isEqualTo("71}")
        assertThat(evaluate("${'$'}{ID // it's\n}}")).isEqualTo("7}")
        assertThat(evaluate("${'$'}{'${'$'}'}")).isEqualTo("${'$'}")
    }

    @Test
    fun `an unterminated expression reaches the engine up to its last brace`() {
        assertThrows<Exception> { evaluate("${'$'}{ID == 'ok}") }
        assertThrows<Exception> { evaluate("echo ${'$'}{HOME '{print}'") }
        assertThat(evaluate("${'$'}{ ${'$'}{ID}")).isEqualTo("${'$'}{ 7")
        assertThat(evaluate("echo ${'$'}{HOME")).isEqualTo("echo ${'$'}{HOME")
    }

    @Test
    fun `escaped expressions lose only the backslash`() {
        assertThat(evaluate("\\${'$'}{ID} \\${'$'}{a {b} c} ${'$'}{ID} \\${'$'}{open"))
            .isEqualTo("${'$'}{ID} ${'$'}{a {b} c} 7 \\${'$'}{open")
        assertThat(evaluate("${'$'}{}|${'$'}{ }")).isEqualTo("|")
    }
}
