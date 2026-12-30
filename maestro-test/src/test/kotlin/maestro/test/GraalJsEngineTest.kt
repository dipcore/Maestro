package maestro.test

import com.github.tomakehurst.wiremock.client.WireMock
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo
import com.google.common.net.HttpHeaders
import com.google.common.truth.Truth.assertThat
import maestro.js.GraalJsEngine
import maestro.orchestra.util.Env.evaluateScriptsLenient
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class GraalJsEngineTest : JsEngineTest() {

    @BeforeEach
    fun setUp() {
        engine = GraalJsEngine()
    }

    @Test
    fun `Allow redefinitions of variables`() {
        engine.evaluateScript("const foo = null")
        engine.evaluateScript("const foo = null")
    }

    @Test
    fun `You can't share variables between scopes`() {
        engine.evaluateScript("const foo = 'foo'")
        val result = engine.evaluateScript("foo").toString()
        assertThat(result).contains("undefined")
    }

    @Test
    fun `Backslash and newline are supported`() {
        engine.setCopiedText("\\\n")
        engine.putEnv("FOO", "\\\n")

        val result = engine.evaluateScript("maestro.copiedText + FOO").toString()

        assertThat(result).isEqualTo("\\\n\\\n")
    }

    @Test
    fun `parseInt returns an int representation`() {
        val result = engine.evaluateScript("parseInt('1')").toString()
        assertThat(result).isEqualTo("1")
    }

    @Test
    fun `Environment variables are isolated between env scopes`() {
        // Set a variable in the root scope
        engine.putEnv("ROOT_VAR", "root_value")
        
        // Enter new env scope and set a variable
        engine.enterEnvScope()
        engine.putEnv("SCOPED_VAR", "scoped_value")
        
        // Both variables should be accessible in the child scope
        assertThat(engine.evaluateScript("ROOT_VAR").toString()).isEqualTo("root_value")
        assertThat(engine.evaluateScript("SCOPED_VAR").toString()).isEqualTo("scoped_value")
        
        // Leave the env scope
        engine.leaveEnvScope()
        
        // Root variable should still be accessible
        assertThat(engine.evaluateScript("ROOT_VAR").toString()).isEqualTo("root_value")
        
        // Scoped variable should no longer be accessible (undefined)
        assertThat(engine.evaluateScript("SCOPED_VAR").toString()).contains("undefined")
    }

    @Test
    fun `Label evaluation does not retain a context per evaluation`() {
        repeat(20) { "${'$'}{1 + 1}".evaluateScriptsLenient(engine) }

        val contexts = GraalJsEngine::class.java.getDeclaredField("openContexts")
            .apply { isAccessible = true }
            .get(engine) as Set<*>
        assertThat(contexts.size).isAtMost(1)
    }

    @Test
    fun `Label evaluation sees the current env and keeps output objects alive`() {
        engine.enterEnvScope()
        engine.putEnv("SCOPED", "in")
        assertThat("${'$'}{SCOPED}".evaluateScriptsLenient(engine)).isEqualTo("in")
        engine.leaveEnvScope()
        assertThat("${'$'}{SCOPED}".evaluateScriptsLenient(engine)).isEqualTo("${'$'}{SCOPED}")

        "${'$'}{output.fromLabel = {n: 5}}".evaluateScriptsLenient(engine)
        assertThat("${'$'}{typeof SCOPED}".evaluateScriptsLenient(engine)).isEqualTo("undefined")
        assertThat(engine.evaluateScript("output.fromLabel.n").toString()).isEqualTo("5")
    }
}
