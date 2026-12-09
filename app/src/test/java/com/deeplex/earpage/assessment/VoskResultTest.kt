package com.deeplex.earpage.assessment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoskResultTest {
    @Test
    fun extractsTextFromAVoskSegment() {
        assertEquals(
            "sleep is essential",
            voskResultText("""{"text":"sleep is essential"}"""),
        )
    }

    @Test
    fun malformedJsonProducesNoText() {
        assertEquals("", voskResultText("not json"))
    }

    @Test
    fun parsesWordTimings() {
        val segment = parseVoskSegment(
            """{"text":"sleep is","result":[
                {"conf":0.9,"start":0.1,"end":0.4,"word":"sleep"},
                {"conf":0.8,"start":0.5,"end":0.7,"word":"is"}
            ]}"""
        )

        assertEquals("sleep is", segment.text)
        assertEquals(2, segment.words.size)
        assertEquals("sleep", segment.words[0].text)
        assertEquals(100, segment.words[0].startMs)
        assertEquals(400, segment.words[0].endMs)
        assertEquals(0.9, segment.words[0].confidence ?: 0.0, 0.0001)
    }

    @Test
    fun wordsWithoutTimingAreIgnored() {
        val segment = parseVoskSegment(
            """{"text":"hello","result":[{"conf":0.9,"word":"hello"}]}"""
        )

        assertEquals("hello", segment.text)
        assertEquals(0, segment.words.size)
    }

    @Test
    fun joinsEndpointAndFinalSegments() {
        assertEquals(
            "sleep is essential for brain health",
            joinVoskTexts(listOf(" sleep is essential ", "", "for brain health")),
        )
    }
}
