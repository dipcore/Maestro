package maestro.drivers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream

class DeadForwarderHandlerTest {

    @Test
    fun `hides only the dead forwarder message`() {
        assertThat(stderrOf(forwarderException("Command failed (tcp:7001): closed"))).isEmpty()
        assertThat(stderrOf(forwarderException("stream closed"))).contains("stream closed")
        assertThat(stderrOf(IOException("Command failed (tcp:7001): closed"))).contains("tcp:7001")
    }

    @Test
    fun `prints other exceptions like the JVM when there is no previous handler`() {
        val stderr = stderrOf(IllegalStateException("boom"))

        assertThat(stderr).startsWith("Exception in thread \"worker\" java.lang.IllegalStateException: boom")
        assertThat(stderr).contains("at ")
    }

    private fun forwarderException(message: String) = IOException(message).apply {
        stackTrace = arrayOf(StackTraceElement("dadb.forwarding.TcpForwarder", "handleForwarding", "TcpForwarder.kt", 1))
    }

    private fun stderrOf(throwable: Throwable): String {
        val original = System.err
        val captured = ByteArrayOutputStream()
        System.setErr(PrintStream(captured, true))
        try {
            DeadForwarderHandler(previous = null).uncaughtException(Thread("worker"), throwable)
        } finally {
            System.setErr(original)
        }
        return captured.toString()
    }
}
