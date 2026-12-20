package com.deeplex.earpage.assessment

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.deeplex.earpage.BuildConfig
import com.deeplex.earpage.bridge.BridgeException
import com.deeplex.earpage.bridge.BridgeHost
import com.tencent.cloud.soe.TAIOralController
import com.tencent.cloud.soe.entity.ClientException
import com.tencent.cloud.soe.entity.HttpParameterKey
import com.tencent.cloud.soe.entity.OralEvaluationRequest
import com.tencent.cloud.soe.entity.ServerException
import com.tencent.cloud.soe.entity.TAIConfig
import com.tencent.cloud.soe.listener.TAIListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Cloud pronunciation assessment for a completed sentence take.
 *
 * The page names a take by its recording session; the native host decodes it to
 * 16 kHz mono PCM, obtains short-lived Tencent credentials from the configured
 * token service, and runs Tencent SOE in recording mode. Audio leaves the device
 * only when the page passed explicit consent for this take. The page never sees
 * credentials or audio.
 */
@Suppress("InlinedApi", "NewApi")
class AssessmentCapability(
    private val context: Context,
    private val bridge: BridgeHost,
    private val recordingProvider: (String) -> Pair<File, Long>?,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var completion: ((Any?, BridgeException?) -> Unit)? = null
    private var timeoutRunnable: Runnable? = null
    private var controller: TAIOralController? = null
    private var listener: TAIListener? = null
    private var workerThread: Thread? = null
    private val tokenLock = Any()
    private var tokenCache: TokenCredentials? = null

    @Volatile
    private var generation = 0

    @Volatile
    private var decodeCancelled = false

    @Volatile
    private var providerResult: JSONObject? = null

    @Volatile
    private var providerDurationMs: Long = 0

    @Volatile
    private var providerSpeechStartMs: Int? = null

    @Volatile
    private var providerSpeechEndMs: Int? = null

    private data class TokenCredentials(
        val appId: String,
        val secretId: String,
        val secretKey: String,
        val token: String,
        val expiredTime: Long,
    )

    fun register() {
        bridge.register("assessment.isAvailable") { params -> availability(params) }
        // The recorder owns microphone authorization. Assessment itself has no
        // separate speech-recognition authorization.
        bridge.register("assessment.requestPermission") { _ ->
            JSONObject().put("permission", "granted")
        }
        bridge.registerAsync("assessment.transcribe") { params, complete ->
            transcribe(params, complete)
        }
    }

    /** Discards any work in progress; called when the activity goes away. */
    fun dispose() {
        resetForNewRequest()
        cleanup()
        runCatching { workerThread?.join(1_000) }
    }

    // MARK: - Availability

    private fun availability(params: JSONObject?): JSONObject {
        val language = params?.optString("language", DEFAULT_LANGUAGE)
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_LANGUAGE
        val configured = BuildConfig.ASSESSMENT_TOKEN_URL.isNotBlank()

        return JSONObject()
            .put("available", configured)
            .put("onDevice", false)
            .put("engine", if (configured) "tencent-soe" else "")
            .put("language", language)
            .put("permission", "granted")
            .apply {
                if (!configured) put("reason", "cloud_not_configured")
            }
    }

    // MARK: - Assessment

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
        val text = params?.optString("text", "").orEmpty()
        if (text.trim().isEmpty()) {
            complete(null, BridgeException("INVALID_REQUEST", "The expected sentence text is required"))
            return
        }
        if (params?.optBoolean("consent", false) != true) {
            complete(
                null,
                BridgeException(
                    "ASSESSMENT_CONSENT_REQUIRED",
                    "Consent is required before the take can be uploaded for assessment",
                ),
            )
            return
        }
        if (BuildConfig.ASSESSMENT_TOKEN_URL.isBlank()) {
            complete(
                null,
                BridgeException(
                    "ASSESSMENT_CLOUD_NOT_CONFIGURED",
                    "The cloud assessment service is not configured",
                ),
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
        val format = readAudioFormat(file)
        if (format == null) {
            complete(
                null,
                BridgeException("RECOGNITION_FAILED", "The take's audio format could not be read"),
            )
            return
        }
        val language = params.optString("language", DEFAULT_LANGUAGE)
            .takeIf { it.isNotEmpty() } ?: DEFAULT_LANGUAGE

        resetForNewRequest()
        completion = complete
        generation += 1
        val requestGeneration = generation
        decodeCancelled = false
        providerResult = null
        providerDurationMs = durationMs
        providerSpeechStartMs = null
        providerSpeechEndMs = null
        Log.i(TAG, "assessment engine=tencent-soe")

        val worker = Thread({
            try {
                val decoded = decodeToPcm(file, format.first, format.second, requestGeneration)
                if (requestGeneration != generation || decodeCancelled) return@Thread
                if (decoded == null) {
                    throw IllegalStateException("The take could not be decoded")
                }
                providerSpeechStartMs = decoded.speechStartMs
                providerSpeechEndMs = decoded.speechEndMs
                val credentials = fetchToken()
                if (requestGeneration != generation || decodeCancelled) return@Thread

                handler.post {
                    if (requestGeneration != generation || completion == null) return@post
                    startSoeAssessment(
                        text,
                        language,
                        decoded.pcm,
                        credentials,
                        requestGeneration,
                    )
                }
            } catch (error: Exception) {
                if (requestGeneration != generation || decodeCancelled) return@Thread
                val code = when (error) {
                    is BridgeException -> error.code
                    is java.io.IOException -> "ASSESSMENT_PROVIDER_UNAVAILABLE"
                    else -> "ASSESSMENT_PROVIDER_FAILED"
                }
                handler.post {
                    if (requestGeneration != generation) return@post
                    settle(
                        null,
                        BridgeException(code, error.message ?: "Cloud assessment failed"),
                    )
                    cleanup()
                }
            }
        }, "earpage-assessment-cloud")

        workerThread = worker
        worker.start()
        scheduleTimeout(requestGeneration)
    }

    private fun startSoeAssessment(
        text: String,
        language: String,
        pcm: ByteArray,
        credentials: TokenCredentials,
        requestGeneration: Int,
    ) {
        val appId = credentials.appId.toIntOrNull()
        if (appId == null) {
            settle(null, BridgeException("ASSESSMENT_CREDENTIALS_FAILED", "The assessment AppID is invalid"))
            cleanup()
            return
        }

        val apiParams = TreeMap<String, Any>()
        apiParams[HttpParameterKey.SERVER_ENGINE_TYPE] =
            if (language.lowercase().startsWith("zh")) "16k_zh" else "16k_en"
        apiParams[HttpParameterKey.EVAL_MODE] =
            if (wordCount(text) > SENTENCE_MODE_MAX_WORDS) 2 else 1
        apiParams[HttpParameterKey.TEXT_MODE] = 0
        apiParams[HttpParameterKey.SCORE_COEFF] = "1.0"
        apiParams[HttpParameterKey.SENTENCE_INFO_ENABLED] = 0
        apiParams[HttpParameterKey.VOICE_FORMAT] = 0
        apiParams[HttpParameterKey.REF_TEXT] = text
        apiParams[HttpParameterKey.REC_MODE] = 1

        val config = try {
            TAIConfig.Builder()
                .appID(appId)
                .secretID(credentials.secretId)
                .secretKey(credentials.secretKey)
                .token(credentials.token)
                .apiParams(apiParams)
                .recordAudioData(pcm)
                .build()
        } catch (error: Exception) {
            settle(null, BridgeException("ASSESSMENT_PROVIDER_FAILED", "The assessment configuration failed"))
            cleanup()
            return
        }

        val created = try {
            TAIOralController(config)
        } catch (error: Exception) {
            settle(null, BridgeException("ASSESSMENT_PROVIDER_FAILED", "The assessment engine could not start"))
            cleanup()
            return
        }
        controller = created

        val callback = object : TAIListener {
            override fun onMessage(msg: String) {
                updateProviderResult(msg)
            }

            override fun onVad() = Unit

            override fun onFinish(msg: String) {
                updateProviderResult(msg)
                handler.post {
                    if (requestGeneration != generation) return@post
                    val payload = providerResult
                    if (payload == null) {
                        settle(
                            null,
                            BridgeException(
                                "ASSESSMENT_PROVIDER_FAILED",
                                "The cloud assessment returned no result",
                            ),
                        )
                    } else {
                        settle(payload, null)
                    }
                    cleanup()
                }
            }

            override fun onError(
                request: OralEvaluationRequest?,
                clientException: ClientException?,
                serverException: ServerException?,
                response: String?,
            ) {
                val detail = clientException?.message ?: serverException?.message ?: "provider error"
                Log.w(TAG, "assessment provider error: $detail")
                handler.post {
                    if (requestGeneration != generation) return@post
                    settle(
                        null,
                        BridgeException("ASSESSMENT_PROVIDER_FAILED", "The cloud assessment failed"),
                    )
                    cleanup()
                }
            }

            override fun onVolumeDb(volumeDb: Float) = Unit
        }
        listener = callback

        try {
            created.startOralEvaluation(callback)
        } catch (error: Exception) {
            settle(null, BridgeException("ASSESSMENT_PROVIDER_FAILED", "The assessment engine could not start"))
            cleanup()
        }
    }

    private fun updateProviderResult(message: String?) {
        val parsed = parseProviderResult(message, providerDurationMs) ?: return
        providerResult = parsed
    }

    private fun parseProviderResult(message: String?, durationMs: Long): JSONObject? {
        if (message.isNullOrBlank()) return null
        val root = runCatching { JSONObject(message) }.getOrNull() ?: return null
        if (root.optInt("code", 0) != 0) return null
        val result = root.optJSONObject("result") ?: return null

        val suggested = numberField(result, "SuggestedScore", "suggestedScore") ?: return null
        val accuracy = numberField(result, "PronAccuracy", "pronAccuracy") ?: return null
        val fluency = numberField(result, "PronFluency", "pronFluency") ?: return null
        val completion = numberField(result, "PronCompletion", "pronCompletion") ?: return null

        val recognizedWords = ArrayList<String>()
        val words = JSONArray()
        val rawWords = result.optJSONArray("Words")
        if (rawWords != null) {
            for (index in 0 until rawWords.length()) {
                val raw = rawWords.optJSONObject(index) ?: continue
                val word = raw.optString("Word", "")
                val reference = raw.optString("ReferenceWord", "")
                if (word.isEmpty() && reference.isEmpty()) continue
                if (word.isNotEmpty()) recognizedWords.add(word)

                val matchTag = raw.optInt("MatchTag", -1)
                val wordJson = JSONObject()
                    .put("text", word)
                    .put("startMs", raw.optInt("MemBeginTime", 0))
                    .put("endMs", raw.optInt("MemEndTime", 0))
                if (reference.isNotEmpty()) wordJson.put("referenceWord", reference)
                if (matchTag in 0..4) wordJson.put("matchTag", matchTag)
                if (raw.has("PronAccuracy")) wordJson.put("accuracy", raw.optDouble("PronAccuracy"))
                if (raw.has("PronFluency")) wordJson.put("fluency", raw.optDouble("PronFluency"))
                if (raw.has("PronCompletion")) wordJson.put("completion", raw.optDouble("PronCompletion"))
                words.put(wordJson)
            }
        }

        val payload = JSONObject()
            .put("transcript", recognizedWords.joinToString(" "))
            .put("scores", JSONObject()
                .put("suggested", suggested)
                .put("accuracy", accuracy)
                .put("fluency", fluency)
                .put("completion", completion))
            .put("audioDurationMs", durationMs)
            .put("onDevice", false)
            .put("engine", "tencent-soe")
        if (words.length() > 0) payload.put("words", words)
        providerSpeechStartMs?.let { payload.put("speechStartMs", it) }
        providerSpeechEndMs?.let { payload.put("speechEndMs", it) }
        return payload
    }

    private fun numberField(source: JSONObject, upper: String, lower: String): Double? {
        val key = when {
            source.has(upper) -> upper
            source.has(lower) -> lower
            else -> return null
        }
        val value = source.optDouble(key)
        return if (value.isFinite()) value else null
    }

    // MARK: - Token service

    private fun fetchToken(): TokenCredentials {
        val nowSeconds = System.currentTimeMillis() / 1_000
        tokenCache?.let { cached ->
            if (cached.expiredTime > nowSeconds + TOKEN_REFRESH_SKEW_SECONDS) return cached
        }
        synchronized(tokenLock) {
            tokenCache?.let { cached ->
                if (cached.expiredTime > System.currentTimeMillis() / 1_000 + TOKEN_REFRESH_SKEW_SECONDS) {
                    return cached
                }
            }

            val url = BuildConfig.ASSESSMENT_TOKEN_URL
            if (url.isBlank()) {
                throw BridgeException(
                    "ASSESSMENT_CLOUD_NOT_CONFIGURED",
                    "The cloud assessment service is not configured",
                )
            }

            val client = OkHttpClient.Builder()
                .connectTimeout(TOKEN_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(TOKEN_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder()
                .url(url)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val body = try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw BridgeException(
                            "ASSESSMENT_CREDENTIALS_FAILED",
                            "The assessment token service returned ${response.code}",
                        )
                    }
                    response.body?.string()
                        ?: throw BridgeException(
                            "ASSESSMENT_CREDENTIALS_FAILED",
                            "The assessment token service returned no body",
                        )
                }
            } catch (error: BridgeException) {
                throw error
            } catch (error: Exception) {
                throw BridgeException(
                    "ASSESSMENT_PROVIDER_UNAVAILABLE",
                    "The assessment token service is unreachable",
                )
            }

            var json = runCatching { JSONObject(body) }.getOrNull()
                ?: throw BridgeException(
                    "ASSESSMENT_CREDENTIALS_FAILED",
                    "The assessment token service returned invalid JSON",
                )
            // API Gateway may pass the function's {statusCode, body} response
            // through as the body; accept that shape for local/dev setups.
            if (!json.has("appId") && json.optString("body").isNotEmpty()) {
                json = runCatching { JSONObject(json.optString("body")) }.getOrNull()
                    ?: throw BridgeException(
                        "ASSESSMENT_CREDENTIALS_FAILED",
                        "The assessment token service returned invalid JSON",
                    )
            }
            val credentials = TokenCredentials(
                appId = json.optString("appId", ""),
                secretId = json.optString("secretId", ""),
                secretKey = json.optString("secretKey", ""),
                token = json.optString("token", ""),
                expiredTime = json.optLong("expiredTime", 0),
            )
            if (
                credentials.appId.isEmpty() ||
                credentials.secretId.isEmpty() ||
                credentials.secretKey.isEmpty() ||
                credentials.token.isEmpty() ||
                credentials.expiredTime <= System.currentTimeMillis() / 1_000
            ) {
                throw BridgeException(
                    "ASSESSMENT_CREDENTIALS_FAILED",
                    "The assessment token service returned unusable credentials",
                )
            }
            tokenCache = credentials
            return credentials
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

    /** Decodes the take to 16 kHz mono PCM plus its speech span. */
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
                            codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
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

    /**
     * Converts the decoder's PCM to 16 kHz mono 16-bit little-endian, the input
     * Tencent SOE expects. Linear interpolation is enough for speech assessment
     * and avoids a resampler dependency.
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

    private fun wordCount(text: String): Int =
        text.trim().split(Regex("\\s+")).count { it.isNotBlank() }

    // MARK: - Lifecycle

    private fun resetForNewRequest() {
        generation += 1
        val pending = completion
        completion = null
        providerResult = null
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
                BridgeException("RECOGNITION_FAILED", "Cloud assessment timed out"),
            )
            cleanup()
        }
        timeoutRunnable = timeout
        handler.postDelayed(timeout, ASSESSMENT_TIMEOUT_MS)
    }

    private fun cleanup() {
        decodeCancelled = true
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        timeoutRunnable = null
        listener = null
        runCatching { controller?.cancelOralEvaluation() }
        runCatching { controller?.release() }
        controller = null
        workerThread?.interrupt()
        workerThread = null
    }

    private companion object {
        const val TAG = "EARPAGE"
        const val DEFAULT_LANGUAGE = "en-US"
        const val FRAME_MS = 20
        const val TARGET_SAMPLE_RATE = 16_000
        const val DEQUEUE_TIMEOUT_US = 10_000L
        const val ASSESSMENT_TIMEOUT_MS = 115_000L
        const val SENTENCE_MODE_MAX_WORDS = 30
        const val TOKEN_REFRESH_SKEW_SECONDS = 60L
        const val TOKEN_CONNECT_TIMEOUT_SECONDS = 10L
        const val TOKEN_READ_TIMEOUT_SECONDS = 10L
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}
