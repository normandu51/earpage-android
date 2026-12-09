package com.deeplex.earpage.assessment

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.deeplex.earpage.bridge.BridgeException
import com.deeplex.earpage.bridge.BridgeHost
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.sqrt

/**
 * On-device speech assessment for a completed sentence take.
 *
 * The page names a take by its recording session; this capability asks the
 * recorder for that file and decodes it to 16 kHz mono PCM. It uses the
 * platform on-device recognizer when available and a bundled Vosk model
 * otherwise, so Android markets without GMS still get a real rating. Only the
 * transcript and timing cross the bridge — the page never sees the audio and
 * nothing is uploaded.
 */
@Suppress("InlinedApi", "NewApi")
class AssessmentCapability(
    private val context: Context,
    private val bridge: BridgeHost,
    private val recordingProvider: (String) -> Pair<File, Long>?,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var completion: ((Any?, BridgeException?) -> Unit)? = null
    private var timeoutRunnable: Runnable? = null
    private var audioSource: ParcelFileDescriptor? = null
    private var decodeThread: Thread? = null
    private var bundledThread: Thread? = null

    @Volatile
    private var generation = 0

    @Volatile
    private var decodeCancelled = false

    @Volatile
    private var speechStartMs: Int? = null

    @Volatile
    private var speechEndMs: Int? = null

    private val modelLock = Any()
    private var voskModel: Model? = null

    fun register() {
        bridge.register("assessment.isAvailable") { params -> availability(params) }
        // Android has no separate speech grant; the recorder owns RECORD_AUDIO.
        bridge.register("assessment.requestPermission") { _ ->
            JSONObject().put("permission", "granted")
        }
        bridge.registerAsync("assessment.transcribe") { params, complete ->
            transcribe(params, complete)
        }
    }

    /** Discards any work in progress; called when the activity goes away. */
    fun dispose() {
        val running = bundledThread
        resetForNewRequest()
        cleanup()
        runCatching { running?.join(1_000) }
        // Do not close the model under a live native recognizer; process death
        // reclaims it instead.
        if (running?.isAlive != true) {
            synchronized(modelLock) {
                runCatching { voskModel?.close() }
                voskModel = null
            }
        }
    }

    // MARK: - Availability

    private fun availability(params: JSONObject?): JSONObject {
        val language = params?.optString("language", DEFAULT_LANGUAGE)
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_LANGUAGE
        val engine = selectAssessmentEngine(platformEngineAvailable(), bundledEngineAvailable())
        val permission = if (hasMicrophonePermission()) "granted" else "undetermined"

        return JSONObject()
            .put("available", engine != AssessmentEngine.NONE)
            .put("onDevice", engine != AssessmentEngine.NONE)
            .put("engine", assessmentEngineName(engine))
            .put("language", language)
            .put("permission", permission)
            .apply {
                if (engine == AssessmentEngine.NONE) put("reason", "no_assessment_engine")
            }
    }

    private fun platformEngineAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    private fun bundledEngineAvailable(): Boolean =
        runCatching {
            context.assets.list(MODEL_ASSET_DIR)?.contains(MODEL_ZIP) == true
        }.getOrDefault(false)

    // MARK: - Transcription

    private fun transcribe(
        params: JSONObject?,
        complete: (Any?, BridgeException?) -> Unit,
    ) {
        val sessionId = params?.optString("sessionId", "")
            ?.takeIf { it.isNotEmpty() }
        if (sessionId == null) {
            complete(null, BridgeException("INVALID_REQUEST", "A recording sessionId is required"))
            return
        }
        val hasText = params.optString("text", "").trim().isNotEmpty()
        if (!hasText) {
            complete(null, BridgeException("INVALID_REQUEST", "The expected sentence text is required"))
            return
        }
        if (!hasMicrophonePermission()) {
            complete(null, BridgeException("SPEECH_PERMISSION_DENIED", "Microphone permission is required"))
            return
        }

        val engine = selectAssessmentEngine(platformEngineAvailable(), bundledEngineAvailable())
        if (engine == AssessmentEngine.NONE) {
            complete(
                null,
                BridgeException("ASSESSMENT_UNSUPPORTED", "No on-device assessment engine is available"),
            )
            return
        }

        val recording = recordingProvider(sessionId)
        if (recording == null) {
            complete(
                null,
                BridgeException(
                    "NO_COMPLETED_RECORDING",
                    "There is no completed take for session $sessionId",
                ),
            )
            return
        }
        val (file, durationMs) = recording
        val language = params.optString("language", DEFAULT_LANGUAGE)
            .takeIf { it.isNotEmpty() } ?: DEFAULT_LANGUAGE
        if (engine == AssessmentEngine.BUNDLED && !language.equals(DEFAULT_LANGUAGE, ignoreCase = true)) {
            complete(
                null,
                BridgeException(
                    "ASSESSMENT_UNSUPPORTED",
                    "The bundled assessment engine only supports US English",
                ),
            )
            return
        }

        val format = readAudioFormat(file)
        if (format == null) {
            complete(
                null,
                BridgeException("RECOGNITION_FAILED", "The take's audio format could not be read"),
            )
            return
        }

        // The expected sentence is validated but not used to bias recognition:
        // biasing would make the recognizer hear words the learner did not say.
        resetForNewRequest()
        completion = complete
        Log.i(TAG, "assessment engine=${assessmentEngineName(engine)}")
        when (engine) {
            AssessmentEngine.PLATFORM -> startPlatformRecognition(
                file,
                durationMs,
                format.first,
                format.second,
                language,
                generation,
            )

            AssessmentEngine.BUNDLED -> startBundledRecognition(
                file,
                durationMs,
                format.first,
                format.second,
                generation,
            )

            AssessmentEngine.NONE -> Unit
        }
    }

    // MARK: - Platform recognizer

    private fun startPlatformRecognition(
        file: File,
        durationMs: Long,
        sampleRate: Int,
        channels: Int,
        language: String,
        requestGeneration: Int,
    ) {
        speechStartMs = null
        speechEndMs = null
        decodeCancelled = false

        val fallback = { fallbackToBundled(file, durationMs, sampleRate, channels, language) }

        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (error: Exception) {
            fallback()
            return
        }
        val read = pipe[0]
        val write = pipe[1]
        audioSource = read

        val created = try {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } catch (error: Exception) {
            runCatching { read.close() }
            runCatching { write.close() }
            audioSource = null
            fallback()
            return
        }
        recognizer = created
        created.setRecognitionListener(
            platformListener(requestGeneration, durationMs, language, fallback)
        )

        decodeThread = Thread(
            { decode(file, write, sampleRate, channels, requestGeneration) },
            "earpage-assessment-decode",
        ).apply { start() }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, read)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, TARGET_SAMPLE_RATE)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        }
        try {
            created.startListening(intent)
        } catch (error: Exception) {
            fallback()
            return
        }

        scheduleTimeout(requestGeneration)
    }

    private fun platformListener(
        requestGeneration: Int,
        durationMs: Long,
        language: String,
        fallback: () -> Unit,
    ): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
        override fun onPartialResults(partialResults: Bundle?) = Unit

        override fun onResults(results: Bundle?) {
            if (requestGeneration != generation) return
            val transcript = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
            val payload = JSONObject()
                .put("transcript", transcript)
                .put("audioDurationMs", durationMs)
                .put("onDevice", true)
                .put("engine", "android-speech")
            val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
            if (scores != null && scores.isNotEmpty()) {
                payload.put("confidence", scores.average())
            }
            speechStartMs?.let { payload.put("speechStartMs", it) }
            speechEndMs?.let { payload.put("speechEndMs", it) }
            settle(payload, null)
            cleanup()
        }

        override fun onError(error: Int) {
            if (requestGeneration != generation) return
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    val payload = JSONObject()
                        .put("transcript", "")
                        .put("audioDurationMs", durationMs)
                        .put("onDevice", true)
                        .put("engine", "android-speech")
                    speechStartMs?.let { payload.put("speechStartMs", it) }
                    speechEndMs?.let { payload.put("speechEndMs", it) }
                    settle(payload, null)
                    cleanup()
                }

                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    settle(
                        null,
                        BridgeException("SPEECH_PERMISSION_DENIED", "Microphone permission is required"),
                    )
                    cleanup()
                }

                // The service exists but cannot handle this language; the
                // bundled English model may still be able to assess the take.
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> fallback()

                else -> {
                    settle(
                        null,
                        BridgeException(
                            "RECOGNITION_FAILED",
                            "Speech recognition failed (${errorName(error)})",
                        ),
                    )
                    cleanup()
                }
            }
        }
    }

    private fun fallbackToBundled(
        file: File,
        durationMs: Long,
        sampleRate: Int,
        channels: Int,
        language: String,
    ) {
        if (completion == null) return
        if (!canFallbackToBundled(language, bundledEngineAvailable())) {
            settle(
                null,
                BridgeException("ASSESSMENT_UNSUPPORTED", "On-device assessment is not available"),
            )
            cleanup()
            return
        }

        // Stop the platform attempt and invalidate its late callbacks before
        // starting the bundled engine.
        cleanup()
        generation += 1
        Log.i(TAG, "platform assessment fell back to bundled")
        startBundledRecognition(file, durationMs, sampleRate, channels, generation)
    }

    // MARK: - Bundled Vosk engine

    private fun startBundledRecognition(
        file: File,
        durationMs: Long,
        sampleRate: Int,
        channels: Int,
        requestGeneration: Int,
    ) {
        speechStartMs = null
        speechEndMs = null
        decodeCancelled = false
        Log.i(TAG, "bundled assessment started")

        val thread = Thread({
            try {
                val model = ensureVoskModel()
                val decoded = decodeToPcm(file, sampleRate, channels, requestGeneration)
                    ?: throw IllegalStateException("The take could not be decoded")
                if (requestGeneration != generation || decodeCancelled) return@Thread

                val transcript = recognizeWithVosk(model, decoded.pcm, requestGeneration)
                if (requestGeneration != generation || decodeCancelled) return@Thread

                val payload = JSONObject()
                    .put("transcript", transcript.text)
                    .put("audioDurationMs", durationMs)
                    .put("onDevice", true)
                    .put("engine", "vosk")
                decoded.speechStartMs?.let { payload.put("speechStartMs", it) }
                decoded.speechEndMs?.let { payload.put("speechEndMs", it) }
                if (transcript.words.isNotEmpty()) {
                    val words = JSONArray()
                    transcript.words.forEach { word ->
                        words.put(
                            JSONObject()
                                .put("text", word.text)
                                .put("startMs", word.startMs)
                                .put("endMs", word.endMs)
                                .apply { word.confidence?.let { put("confidence", it) } }
                        )
                    }
                    payload.put("words", words)
                }

                handler.post {
                    if (requestGeneration != generation) return@post
                    settle(payload, null)
                    cleanup()
                }
            } catch (error: Exception) {
                if (requestGeneration != generation || decodeCancelled) return@Thread
                handler.post {
                    if (requestGeneration != generation) return@post
                    settle(
                        null,
                        BridgeException(
                            "RECOGNITION_FAILED",
                            error.message ?: "The bundled assessment engine failed",
                        ),
                    )
                    cleanup()
                }
            }
        }, "earpage-assessment-vosk")

        bundledThread = thread
        thread.start()
        scheduleTimeout(requestGeneration)
    }

    private fun ensureVoskModel(): Model = synchronized(modelLock) {
        voskModel?.let { return it }

        val root = File(context.filesDir, MODEL_STORE_DIR)
        val marker = File(root, MODEL_MARKER)
        val modelDir = File(root, MODEL_DIR_NAME)
        val ready = marker.isFile &&
            marker.readText().trim() == MODEL_VERSION &&
            File(modelDir, "am/final.mdl").isFile

        if (!ready) {
            root.deleteRecursively()
            if (!root.mkdirs() && !root.isDirectory) {
                throw IllegalStateException("Could not create the model directory")
            }
            extractModel(root)
            if (!File(modelDir, "am/final.mdl").isFile) {
                throw IllegalStateException("The bundled model is incomplete")
            }
            marker.writeText(MODEL_VERSION)
        }

        val model = try {
            Model(modelDir.absolutePath)
        } catch (error: Exception) {
            root.deleteRecursively()
            throw error
        }
        voskModel = model
        Log.i(TAG, "bundled assessment model ready at ${modelDir.absolutePath}")
        model
    }

    private fun extractModel(root: File) {
        context.assets.open("$MODEL_ASSET_DIR/$MODEL_ZIP").use { input ->
            extractModelArchive(input, root)
        }
    }

    private fun recognizeWithVosk(
        model: Model,
        pcm: ByteArray,
        requestGeneration: Int,
    ): VoskTranscript {
        val recognizer = Recognizer(model, TARGET_SAMPLE_RATE.toFloat())
        try {
            recognizer.setWords(true)
            val segments = ArrayList<VoskSegment>()
            var offset = 0
            while (offset < pcm.size) {
                if (decodeCancelled || requestGeneration != generation) {
                    return VoskTranscript("", emptyList())
                }
                val size = minOf(VOSK_CHUNK_BYTES, pcm.size - offset)
                val chunk = pcm.copyOfRange(offset, offset + size)
                if (recognizer.acceptWaveForm(chunk, size)) {
                    segments.add(parseVoskSegment(recognizer.result))
                }
                offset += size
            }
            segments.add(parseVoskSegment(recognizer.finalResult))
            return VoskTranscript(
                text = joinVoskTexts(segments.map { it.text }),
                words = segments.flatMap { it.words },
            )
        } finally {
            runCatching { recognizer.close() }
        }
    }

    // MARK: - PCM decode

    private data class DecodedPcm(
        val pcm: ByteArray,
        val speechStartMs: Int?,
        val speechEndMs: Int?,
    )

    private fun readAudioFormat(file: File): Pair<Int, Int>? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("audio/")) continue
                val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                return sampleRate to channels
            }
            null
        } catch (error: Exception) {
            Log.w(TAG, "could not read take format", error)
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    /** Decodes the take once for either engine: 16 kHz mono PCM plus its span. */
    private fun decodeToPcm(
        file: File,
        sampleRate: Int,
        channels: Int,
        requestGeneration: Int,
    ): DecodedPcm? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                val format = extractor.getTrackFormat(index)
                format.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalStateException("The take has no audio track")
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("The take has no audio mime type")

            val codec = MediaCodec.createDecoderByType(mime)
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()

            val decoded = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (decodeCancelled || requestGeneration != generation) return null
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val buffer = codec.getInputBuffer(inputIndex)
                        if (buffer == null) {
                            codec.queueInputBuffer(
                                inputIndex,
                                0,
                                0,
                                0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outputIndex = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                if (outputIndex >= 0) {
                    if (info.size > 0) {
                        val bytes = ByteArray(info.size)
                        codec.getOutputBuffer(outputIndex)?.apply {
                            position(info.offset)
                            get(bytes)
                        }
                        decoded.write(bytes)
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }

            val resampled = resampleTo16kMono(decoded.toByteArray(), sampleRate, channels)
            val span = speechSpan(speechFrames(resampled))
            return DecodedPcm(resampled, span.first, span.second)
        } catch (error: Exception) {
            if (!decodeCancelled) Log.w(TAG, "assessment decode failed", error)
            return null
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    /** Feeds the platform recognizer's pipe from the decoded PCM. */
    private fun decode(
        file: File,
        output: ParcelFileDescriptor,
        sampleRate: Int,
        channels: Int,
        requestGeneration: Int,
    ) {
        val outputStream = try {
            FileOutputStream(output.fileDescriptor)
        } catch (error: Exception) {
            Log.w(TAG, "could not open the PCM pipe", error)
            runCatching { output.close() }
            return
        }

        try {
            val decoded = decodeToPcm(file, sampleRate, channels, requestGeneration) ?: return
            speechStartMs = decoded.speechStartMs
            speechEndMs = decoded.speechEndMs

            var offset = 0
            while (offset < decoded.pcm.size) {
                if (decodeCancelled || requestGeneration != generation) return
                val chunk = minOf(16 * 1_024, decoded.pcm.size - offset)
                outputStream.write(decoded.pcm, offset, chunk)
                offset += chunk
            }
        } catch (error: Exception) {
            if (!decodeCancelled) Log.w(TAG, "assessment pipe write failed", error)
        } finally {
            runCatching { outputStream.close() }
            runCatching { output.close() }
        }
    }

    /**
     * Converts the decoder's PCM to 16 kHz mono 16-bit little-endian, the input
     * both engines are told to expect. Linear interpolation is enough for
     * speech recognition and avoids a resampler dependency.
     */
    private fun resampleTo16kMono(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        if (pcm.size < 2 || sampleRate <= 0 || channels <= 0) return ByteArray(0)
        val sourceSamples = pcm.size / 2 / channels
        if (sourceSamples == 0) return ByteArray(0)
        if (sampleRate == TARGET_SAMPLE_RATE && channels == 1) return pcm

        val targetSamples = (sourceSamples.toLong() * TARGET_SAMPLE_RATE / sampleRate).toInt()
        if (targetSamples <= 0) return ByteArray(0)
        val output = ByteArray(targetSamples * 2)

        fun sourceSample(index: Int): Float {
            var sum = 0f
            for (channel in 0 until channels) {
                val offset = (index * channels + channel) * 2
                if (offset + 1 >= pcm.size) break
                val low = pcm[offset].toInt() and 0xFF
                val high = pcm[offset + 1].toInt() shl 8
                sum += (low or high).toShort().toFloat()
            }
            return sum / channels
        }

        for (index in 0 until targetSamples) {
            val position = index.toDouble() * sampleRate / TARGET_SAMPLE_RATE
            val base = position.toInt().coerceAtMost(sourceSamples - 1)
            val next = (base + 1).coerceAtMost(sourceSamples - 1)
            val fraction = position - base
            val value = (
                sourceSample(base) * (1 - fraction) + sourceSample(next) * fraction
                ).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            output[index * 2] = (value and 0xFF).toByte()
            output[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return output
    }

    /** RMS per 20 ms frame of 16 kHz mono PCM, for the speech span. */
    private fun speechFrames(pcm: ByteArray): List<Float> {
        val frameBytes = TARGET_SAMPLE_RATE / 1_000 * FRAME_MS * 2
        val frames = ArrayList<Float>()
        var offset = 0
        while (offset < pcm.size) {
            val length = minOf(frameBytes, pcm.size - offset)
            frames.add(rmsOf(pcm, offset, length))
            offset += frameBytes
        }
        return frames
    }

    private fun rmsOf(buffer: ByteArray, offset: Int, length: Int): Float {
        var sum = 0.0
        var count = 0
        var index = offset
        val end = minOf(buffer.size, offset + length)
        while (index + 1 < end) {
            val low = buffer[index].toInt() and 0xFF
            val high = buffer[index + 1].toInt() shl 8
            val sample = (low or high).toShort()
            sum += sample.toDouble() * sample.toDouble()
            count += 1
            index += 2
        }
        if (count == 0) return 0f
        return sqrt(sum / count / 32768.0 / 32768.0).toFloat()
    }

    private fun speechSpan(frames: List<Float>): Pair<Int?, Int?> {
        val peak = frames.maxOrNull() ?: 0f
        if (peak <= 0.01f) return null to null
        val threshold = max(0.02f, peak * 0.1f)
        val first = frames.indexOfFirst { it >= threshold }
        val last = frames.indexOfLast { it >= threshold }
        if (first < 0 || last < first) return null to null
        return (first * FRAME_MS) to ((last + 1) * FRAME_MS)
    }

    // MARK: - Lifecycle

    private fun resetForNewRequest() {
        generation += 1
        speechStartMs = null
        speechEndMs = null
        val pending = completion
        completion = null
        if (pending != null) {
            timeoutRunnable?.let { handler.removeCallbacks(it) }
            timeoutRunnable = null
            pending(
                null,
                BridgeException("RECOGNITION_CANCELLED", "A new assessment replaced this one"),
            )
        }
        cleanup()
    }

    private fun settle(payload: Any?, failure: BridgeException?) {
        val pending = completion ?: return
        completion = null
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        timeoutRunnable = null
        pending(payload, failure)
    }

    private fun scheduleTimeout(requestGeneration: Int) {
        if (requestGeneration != generation || completion == null) return
        val timeout = Runnable {
            if (requestGeneration != generation || completion == null) return@Runnable
            settle(
                null,
                BridgeException("RECOGNITION_FAILED", "Speech recognition timed out"),
            )
            cleanup()
        }
        timeoutRunnable = timeout
        handler.postDelayed(timeout, RECOGNITION_TIMEOUT_MS)
    }

    private fun cleanup() {
        decodeCancelled = true
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        timeoutRunnable = null
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        runCatching { audioSource?.close() }
        audioSource = null
        decodeThread?.interrupt()
        decodeThread = null
        bundledThread?.interrupt()
        bundledThread = null
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun errorName(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "audio"
        SpeechRecognizer.ERROR_CLIENT -> "client"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "permissions"
        SpeechRecognizer.ERROR_NETWORK -> "network"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network_timeout"
        SpeechRecognizer.ERROR_NO_MATCH -> "no_match"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "recognizer_busy"
        SpeechRecognizer.ERROR_SERVER -> "server"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "speech_timeout"
        else -> "error_$error"
    }

    private companion object {
        const val TAG = "EARPAGE"
        const val DEFAULT_LANGUAGE = "en-US"
        const val FRAME_MS = 20
        const val TARGET_SAMPLE_RATE = 16_000
        const val DEQUEUE_TIMEOUT_US = 10_000L
        const val RECOGNITION_TIMEOUT_MS = 55_000L
        const val VOSK_CHUNK_BYTES = 8 * 1_024
        const val MODEL_ASSET_DIR = "models"
        const val MODEL_ZIP = "vosk-model-small-en-us-0.15.zip"
        const val MODEL_DIR_NAME = "vosk-model-small-en-us-0.15"
        const val MODEL_STORE_DIR = "assessment-model"
        const val MODEL_MARKER = ".ready"
        const val MODEL_VERSION = "vosk-model-small-en-us-0.15:0.15"
    }
}
