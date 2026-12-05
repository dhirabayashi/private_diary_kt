package diary.lib.json

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Runs every file of JSONTestSuite's test_parsing (see resources/JSONTestSuite/README.md). */
class JsonTestSuiteTest {
    private val dir: Path = Path.of(javaClass.getResource("/JSONTestSuite/test_parsing")!!.toURI())

    private fun files(prefix: String): List<Path> =
        Files.list(dir).use { s -> s.filter { it.fileName.toString().startsWith(prefix) }.sorted().toList() }

    private fun accepts(p: Path): Boolean = try {
        JsonParser.parse(Files.readAllBytes(p)); true
    } catch (_: JsonSyntaxException) {
        false
    }

    @Test
    fun mustAccept() {
        val rejected = files("y_").filterNot(::accepts).map { it.fileName }
        assertEquals(emptyList(), rejected)
        assertEquals(95, files("y_").size)
    }

    @Test
    fun mustReject() {
        val accepted = files("n_").filter(::accepts).map { it.fileName }
        assertEquals(emptyList(), accepted)
        assertEquals(188, files("n_").size)
    }

    /**
     * Implementation-defined cases. Pinned so that a change of behaviour is noticed:
     * big numbers are kept as text, invalid UTF-8 / lone surrogates in strings become U+FFFD (as in Go),
     * a UTF-8 BOM and UTF-16/32 input are rejected, deep nesting within 10000 levels is accepted.
     */
    @Test
    fun implementationDefined() {
        val result = files("i_").associate { it.fileName.toString() to accepts(it) }
        val rejected = result.filterValues { !it }.keys.sorted()
        assertEquals(
            listOf(
                "i_string_UTF-16LE_with_BOM.json",
                "i_string_utf16BE_no_BOM.json",
                "i_string_utf16LE_no_BOM.json",
                "i_structure_UTF-8_BOM_empty_object.json",
            ),
            rejected,
        )
        assertTrue(result.size == 35, "i_ count changed: ${result.size}")
    }

    @Test
    fun deepNestingIsRejectedWithoutStackOverflow() {
        val e = try {
            JsonParser.parse(Files.readAllBytes(dir.resolve("n_structure_100000_opening_arrays.json"))); fail("accepted")
        } catch (e: JsonSyntaxException) { e }
        assertEquals(JsonSyntaxContext.MAX_DEPTH, e.context)
    }
}
