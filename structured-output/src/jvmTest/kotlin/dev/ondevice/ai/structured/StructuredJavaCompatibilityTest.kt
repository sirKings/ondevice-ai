package dev.ondevice.ai.structured

import dev.ondevice.ai.core.GenerationRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StructuredJavaCompatibilityTest {
    @Test
    fun originalJavaNoArgumentOptionsConstructorRemainsAvailable() {
        val options = StructuredGenerationOptions::class.java.getConstructor().newInstance()
        assertEquals(256, options.maxOutputTokens)
        assertEquals(1, options.maxCorrectionAttempts)
        assertEquals(StructuredGenerationMode.VALIDATED_PROMPT, options.mode)
    }

    @Test
    fun originalJavaRequestAndOptionsConstructorsRemainAvailable() {
        val request =
            GenerationRequest::class.java
                .getConstructor(
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Set::class.java,
                ).newInstance("text", 64, emptySet<Any>())
        assertEquals(64, request.maxOutputTokens)
        assertNull(request.outputConstraint)
        val options =
            StructuredGenerationOptions::class.java
                .getConstructor(
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    StructuredDecodingOptions::class.java,
                ).newInstance(64, 0, StructuredDecodingOptions())
        assertEquals(64, options.maxOutputTokens)
        assertEquals(StructuredGenerationMode.VALIDATED_PROMPT, options.mode)
    }
}
