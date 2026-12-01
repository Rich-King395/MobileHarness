package org.mobileharness.app.model

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** Shipping policy must not silently rename the reference arms used by older experiments. */
class PreparationPolicyIsolationTest {
    private val promptRoot = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { File(it, "prompts/v1.1.0") }.first { it.isDirectory }
    private val assets: (String) -> String = { File(promptRoot, it).readText(Charsets.UTF_8) }
    private val transport = object : ModelTransport {
        override suspend fun exchange(endpoint: String, key: String, body: ByteArray): ByteArray = error("Network forbidden")
        override fun cancelAll() = Unit
    }

    @Test fun shippingPolicySelectsValidatedPipeline() {
        assertEquals(PreparationMode.PIPELINED, PreparationDefaults.productionMode)
    }

    @Test fun historicalPrimaryConstructorRemainsReference() {
        assertEquals(PreparationMode.REFERENCE, QwenGateway(assets, transport).requestPreparationMode)
        assertEquals(PreparationMode.REFERENCE, PreparationControl().mode)
    }

    @Test fun explicitReferenceAndCandidateRemainAvailable() {
        for (mode in listOf(PreparationMode.REFERENCE, PreparationMode.PIPELINED)) {
            assertEquals(mode, QwenGateway(assets, transport, preparationMode = mode).requestPreparationMode)
        }
    }
}
