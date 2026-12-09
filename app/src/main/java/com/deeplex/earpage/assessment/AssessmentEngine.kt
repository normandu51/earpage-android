package com.deeplex.earpage.assessment

/** Which local engine can assess a take on this Android host. */
internal enum class AssessmentEngine {
    PLATFORM,
    BUNDLED,
    NONE,
}

/**
 * Selects the assessment engine. The platform recognizer wins when it exists;
 * the bundled engine is the fallback for GMS-less ROMs; neither means the
 * device cannot assess.
 */
internal fun selectAssessmentEngine(
    platformAvailable: Boolean,
    bundledAvailable: Boolean,
): AssessmentEngine = when {
    platformAvailable -> AssessmentEngine.PLATFORM
    bundledAvailable -> AssessmentEngine.BUNDLED
    else -> AssessmentEngine.NONE
}

internal fun assessmentEngineName(engine: AssessmentEngine): String = when (engine) {
    AssessmentEngine.PLATFORM -> "android-speech"
    AssessmentEngine.BUNDLED -> "vosk"
    AssessmentEngine.NONE -> "none"
}

/** The bundled engine is en-US only; it cannot replace a non-English request. */
internal fun canFallbackToBundled(language: String, bundledAvailable: Boolean): Boolean =
    bundledAvailable && language.equals("en-US", ignoreCase = true)
