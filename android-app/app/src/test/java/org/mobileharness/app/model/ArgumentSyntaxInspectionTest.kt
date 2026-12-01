package org.mobileharness.app.model

import org.junit.Assert.*
import org.junit.Test

class ArgumentSyntaxInspectionTest {
    @Test fun onlyFixedTokenKindsLeaveInspectorAndAllValuesAndNamesAreDiscarded() {
        val result = ArgumentSyntaxInspection.inspect("""{"SYNTHETIC_PRIVATE_KEY":"SYNTHETIC_PRIVATE_VALUE","x":241,"y":[350,2]}""")
        assertEquals(ProtocolJsonReference.ACCEPTED, result.reference)
        assertEquals(listOf(ProtocolArgumentToken.OBJECT_OPEN, ProtocolArgumentToken.STRING,
            ProtocolArgumentToken.COLON, ProtocolArgumentToken.STRING, ProtocolArgumentToken.COMMA,
            ProtocolArgumentToken.STRING, ProtocolArgumentToken.COLON, ProtocolArgumentToken.NUMBER,
            ProtocolArgumentToken.COMMA, ProtocolArgumentToken.STRING, ProtocolArgumentToken.COLON,
            ProtocolArgumentToken.ARRAY_OPEN, ProtocolArgumentToken.NUMBER, ProtocolArgumentToken.COMMA,
            ProtocolArgumentToken.NUMBER, ProtocolArgumentToken.ARRAY_CLOSE, ProtocolArgumentToken.OBJECT_CLOSE), result.tokens)
        assertFalse(result.toString().contains("SYNTHETIC_PRIVATE"))
        assertFalse(result.toString().contains("241"))
        assertFalse(result.toString().contains("350"))
    }

    @Test fun invalidSyntaxIsDiagnosedAndIndependentStrictParserAlsoRejects() {
        val cases = listOf(
            """{"x":(241,350)}""" to ProtocolArgumentSyntax.OUTSIDE_STRING_EXPRESSION,
            """{'x':241,'y':350}""" to ProtocolArgumentSyntax.SINGLE_QUOTED_STRING,
            "{\"text\":\"Alpha\nBeta\"}" to ProtocolArgumentSyntax.UNESCAPED_CONTROL_IN_STRING,
            """{"text":"Alpha\q"}""" to ProtocolArgumentSyntax.INVALID_STRING_ESCAPE,
            "{\"text\":\"Alpha" to ProtocolArgumentSyntax.UNTERMINATED_STRING,
        )
        for ((text, expected) in cases) {
            val d = ArgumentSyntaxInspection.inspect(text)
            assertEquals(expected, d.syntax)
            assertEquals(ProtocolJsonReference.REJECTED, d.reference)
            try { StrictJson.parse(text); fail("Malformed JSON accepted") }
            catch (e: StrictJsonViolation) { assertEquals(StrictJsonReason.INVALID, e.reason) }
        }
    }

    @Test fun validEscapesPunctuationInsideStringsAndScientificNumbersAreNotExpressions() {
        val valid = """{"text":"Alpha\nBeta\"\\ +/*(),' ` \u0030","x":2e2,"y":350}"""
        assertEquals(ProtocolArgumentSyntax.OTHER, ArgumentSyntaxInspection.inspect(valid).syntax)
        assertEquals(ProtocolJsonReference.ACCEPTED, ArgumentSyntaxInspection.inspect(valid).reference)
        assertTrue(StrictJson.parse(valid).isJsonObject)
    }

    @Test fun inspectionIsBoundedAndDoesNotExportUnknownIdentifiers() {
        val huge = "[" + "0,".repeat(100_000) + "0]"
        val d = ArgumentSyntaxInspection.inspect(huge)
        assertTrue(d.tokens.size <= 49)
        assertEquals(ProtocolArgumentToken.DIAGNOSTIC_LIMIT, d.tokens.last())
        assertEquals(ProtocolJsonReference.NOT_CHECKED_SIZE_LIMIT, d.reference)
        val names = ArgumentSyntaxInspection.inspect("{SYNTHETIC_PRIVATE:None}")
        assertEquals(ProtocolJsonReference.REJECTED, names.reference)
        assertFalse(names.toString().contains("SYNTHETIC_PRIVATE"))
        assertFalse(names.toString().contains("None"))
    }
}
