package maestro.cli.runner.resultview

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

class AnsiResultViewTest {

    private val originalOut = System.out
    private val originalErr = System.err
    private val terminal = ByteArrayOutputStream()

    @AfterEach
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
    }

    @Test
    fun `marker printed to stderr goes above the redrawn frame`() {
        val view = interactiveView()
        view.setState(UiState.Error("frame"))

        System.err.println("BUG_COUNT=4/50")

        val afterFirstFrame = terminal.toString().substringAfter("frame")
        assertThat(afterFirstFrame).containsMatch("(?s)\\[\\d+A.*\\[0J.*BUG_COUNT=4/50.*frame")
    }

    @Test
    fun `nothing is repainted after shutdown`() {
        val view = interactiveView()
        view.onShutdown()
        val sizeAtShutdown = terminal.size()

        view.setState(UiState.Error("late"))

        assertThat(terminal.size()).isEqualTo(sizeAtShutdown)
    }

    private fun interactiveView(): AnsiResultView {
        System.setOut(PrintStream(terminal, true))
        System.setErr(PrintStream(terminal, true))
        return AnsiResultView(isInteractive = true, stderrIsTerminal = true)
    }
}
