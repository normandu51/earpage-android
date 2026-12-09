package com.deeplex.earpage.assessment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssessmentEngineTest {
    @Test
    fun platformWinsWhenBothAreAvailable() {
        assertEquals(
            AssessmentEngine.PLATFORM,
            selectAssessmentEngine(platformAvailable = true, bundledAvailable = true),
        )
    }

    @Test
    fun bundledEngineIsUsedWithoutAPlatformRecognizer() {
        assertEquals(
            AssessmentEngine.BUNDLED,
            selectAssessmentEngine(platformAvailable = false, bundledAvailable = true),
        )
    }

    @Test
    fun noEngineMeansUnsupported() {
        assertEquals(
            AssessmentEngine.NONE,
            selectAssessmentEngine(platformAvailable = false, bundledAvailable = false),
        )
    }

    @Test
    fun bundledFallbackRequiresUsEnglishAndAModel() {
        assertTrue(canFallbackToBundled("en-US", bundledAvailable = true))
        assertFalse(canFallbackToBundled("en-GB", bundledAvailable = true))
        assertFalse(canFallbackToBundled("en-US", bundledAvailable = false))
    }

    @Test
    fun engineNamesMatchTheBridgeContract() {
        assertEquals("android-speech", assessmentEngineName(AssessmentEngine.PLATFORM))
        assertEquals("vosk", assessmentEngineName(AssessmentEngine.BUNDLED))
        assertEquals("none", assessmentEngineName(AssessmentEngine.NONE))
    }
}
