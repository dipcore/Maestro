package maestro.cli.db

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class KeyValueStoreTest {

    @TempDir
    lateinit var dir: Path

    private val dbFile by lazy { dir.resolve("db").toFile() }

    @Test
    fun `malformed lines are ignored`() {
        dbFile.writeText("a=1\nhalf-written\n\nb=2")
        val store = KeyValueStore(dbFile)

        assertThat(store.keys()).containsExactly("a", "b")
        store.set("c", "3")
        assertThat(dbFile.readLines()).containsExactly("a=1", "b=2", "c=3")
    }

    @Test
    fun `an unusable lock does not stop the store`() {
        File(dbFile.path + ".lock").mkdirs()
        val store = KeyValueStore(dbFile)

        store.set("a", "1")

        assertThat(store.get("a")).isEqualTo("1")
    }

    @Test
    fun `processes writing at once lose no record`() {
        KeyValueStore(dbFile)

        val failures = runTogether(KeyValueStoreWriter::class.java, 4) { listOf(dbFile.path, "p$it") }

        assertThat(failures).containsExactly("ok", "ok", "ok", "ok")
        assertThat(KeyValueStore(dbFile).keys()).hasSize(4 * KeyValueStoreWriter.RECORDS)
    }
}

/** Starts [count] JVMs running [main], releases them together and returns the last line each printed. */
fun runTogether(main: Class<*>, count: Int, args: (Int) -> List<String>): List<String> {
    val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
    val processes = (0 until count).map {
        ProcessBuilder(listOf(java, "-cp", System.getProperty("java.class.path"), main.name) + args(it))
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    }
    try {
        val outputs = processes.map { it.inputStream.bufferedReader() }
        outputs.forEach { check(it.readLine() == "ready") }
        processes.forEach { it.outputStream.apply { write('\n'.code); flush() } }
        return outputs.map { it.readLine() ?: "crashed" }
    } finally {
        processes.forEach { it.destroyForcibly() }
    }
}

object KeyValueStoreWriter {
    const val RECORDS = 50

    @JvmStatic
    fun main(args: Array<String>) {
        val store = KeyValueStore(File(args[0]))
        println("ready")
        readln()
        repeat(RECORDS) { store.set("${args[1]}-$it", "1") }
        println("ok")
    }
}
