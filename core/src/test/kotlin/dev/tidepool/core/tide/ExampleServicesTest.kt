package dev.tidepool.core.tide

import dev.tidepool.core.resolve.RequestedService
import dev.tidepool.core.resolve.ServiceResolver
import dev.tidepool.core.resolve.TideFileSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** The `tide.yaml` of every service in `examples/` is valid, and they resolve together (backlog I1–I3). */
class ExampleServicesTest {
    private val examples = File("../examples").listFiles { f -> File(f, "tide.yaml").isFile }.orEmpty().associate { dir ->
        dir.name to TideYaml.load(File(dir, "tide.yaml").readText())
    }

    @Test
    fun `each example's tide yaml is valid and named after its folder`() {
        assertTrue(examples.isNotEmpty(), "no examples found from ${File(".").absolutePath}")
        examples.forEach { (folder, tide) -> assertEquals(folder, tide.service) }
    }

    @Test
    fun `each example resolves with everything it requires`() {
        val source = TideFileSource { name, _ -> examples[name] }
        for (name in examples.keys) {
            val resolved = ServiceResolver(source).resolve(listOf(RequestedService(name)))
            assertEquals(name, resolved.last().name)
        }
    }
}
