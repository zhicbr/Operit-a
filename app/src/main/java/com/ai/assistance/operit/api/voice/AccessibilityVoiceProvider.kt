package com.ai.assistance.operit.api.voice

import android.content.Context
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.SpeechServicesPreferences
import com.ai.assistance.operit.util.AppLogger
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 基于Android系统TextToSpeech API的语音服务实现
 *
 * 此实现利用Android的TextToSpeech API进行文本转语音
 */
class SimpleVoiceProvider(
    private val context: Context,
    initialLocaleTag: String = "",
    initialVoiceId: String = ""
) : VoiceService {
    companion object {
        private const val TAG = "SimpleVoiceProvider"
        private const val SPEECH_PREVIEW_MAX = 48
    }

    private enum class VoiceLocaleConfigResult {
        CONFIGURED,
        DISCONNECTED
    }

    private fun speechPreview(text: String): String {
        return text.replace("\n", "\\n").take(SPEECH_PREVIEW_MAX)
    }

    private data class PendingUtterance(
        val utteranceId: String,
        val text: String
    )

    // 复用偏好存储实例，避免每句 speak 重复构造 DataStore 包装器
    private val speechPrefs: SpeechServicesPreferences by lazy {
        SpeechServicesPreferences(context.applicationContext)
    }

    // 串行化初始化、配置、提交与控制调用，避免多线程同时争抢 TextToSpeech$Connection.runAction 锁
    private val ttsMutex = Mutex()

    // TextToSpeech引擎实例
    @Volatile
    private var tts: TextToSpeech? = null

    // 标记当前已绑定的 TextToSpeech 实例是否已完成语音与语言校验，
    // 避免每条短句都重复触发 voices / availableLanguages / setLanguage 的跨进程查询。
    @Volatile
    private var isVoiceAndLocaleConfigured: Boolean = false

    // 初始化状态
    private val _isInitialized = MutableStateFlow(false)
    override val isInitialized: Boolean
        get() = _isInitialized.value

    // 播放状态
    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: Boolean
        get() = _isSpeaking.value

    // 播放状态Flow
    override val speakingStateFlow: Flow<Boolean> = _isSpeaking.asStateFlow()

    // 当前语音参数
    private var currentRate: Float = 1.0f
    private var currentPitch: Float = 1.0f
    private var currentVoiceId: String? = initialVoiceId.takeIf { it.isNotBlank() }
    private var currentLocaleTag: String = initialLocaleTag.trim()

    private val queueLock = Any()
    private val queuedUtterances = ArrayDeque<PendingUtterance>()
    private var currentUtteranceId: String? = null
    private var currentUtteranceText: String = ""
    private var currentUtteranceRangeStart: Int = 0
    private var pausedSegments: List<String> = emptyList()
    private var isPausedInternally: Boolean = false

    private fun logQueueState(event: String, extra: String = "") {
        val suffix = if (extra.isNotBlank()) " $extra" else ""
        AppLogger.d(
            TAG,
            "queue[$event] initialized=${_isInitialized.value} speaking=${_isSpeaking.value} size=${queuedUtterances.size} current=$currentUtteranceId rangeStart=$currentUtteranceRangeStart paused=$isPausedInternally pausedSegments=${pausedSegments.size}$suffix"
        )
    }

    private fun updateSpeakingStateLocked(event: String) {
        _isSpeaking.value = queuedUtterances.isNotEmpty()
        logQueueState(event)
    }

    private fun removeQueuedUtteranceLocked(utteranceId: String): PendingUtterance? {
        val iterator = queuedUtterances.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.utteranceId == utteranceId) {
                iterator.remove()
                return entry
            }
        }
        return null
    }

    private fun buildPausedSegmentsLocked(): List<String> {
        if (queuedUtterances.isEmpty()) return emptyList()

        val currentId = currentUtteranceId
        if (currentId == null) {
            return queuedUtterances.map { it.text }.filter { it.isNotBlank() }
        }

        val result = mutableListOf<String>()
        var foundCurrent = false
        queuedUtterances.forEach { entry ->
            if (!foundCurrent && entry.utteranceId == currentId) {
                foundCurrent = true
                val safeStart = currentUtteranceRangeStart.coerceIn(0, entry.text.length)
                val remaining = entry.text.substring(safeStart).trimStart()
                if (remaining.isNotBlank()) {
                    result += remaining
                }
            } else if (foundCurrent && entry.text.isNotBlank()) {
                result += entry.text
            }
        }

        if (!foundCurrent) {
            return queuedUtterances.map { it.text }.filter { it.isNotBlank() }
        }
        return result
    }

    private fun submitUtterance(
        textToSpeech: TextToSpeech,
        entry: PendingUtterance,
        queueMode: Int
    ): Boolean {
        val params = HashMap<String, String>()
        params[TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID] = entry.utteranceId

        val result =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                textToSpeech.speak(entry.text, queueMode, null, entry.utteranceId)
            } else {
                @Suppress("DEPRECATION")
                textToSpeech.speak(entry.text, queueMode, params)
            }
        return result == TextToSpeech.SUCCESS
    }

    private fun isEngineDisconnected(textToSpeech: TextToSpeech): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP &&
            textToSpeech.voices == null &&
            textToSpeech.availableLanguages == null
    }

    private fun releaseCurrentTts(clearPaused: Boolean) {
        val current = tts
        tts = null
        _isInitialized.value = false
        isVoiceAndLocaleConfigured = false
        _isSpeaking.value = false
        synchronized(queueLock) {
            queuedUtterances.clear()
            if (clearPaused) {
                pausedSegments = emptyList()
                isPausedInternally = false
            }
            currentUtteranceId = null
            currentUtteranceText = ""
            currentUtteranceRangeStart = 0
        }
        if (current != null) {
            try {
                current.stop()
                current.shutdown()
            } catch (e: Exception) {
                AppLogger.e(TAG, "关闭TTS引擎失败", e)
            }
        }
    }

    private suspend fun initializeLocked(): Boolean {
        if (_isInitialized.value && tts != null) {
            return true
        }

        // 使用 CompletableDeferred 接收 OnInitListener 回调，
        // 即使 TextToSpeech 构造器内部同步回调 onInit(ERROR)，也能保证 createdTts 已赋值并安全释放，
        // 同时避免 suspendCancellableCoroutine 取消与回调并发引发的重复 resume。
        val initStatus = CompletableDeferred<Int>()
        val createdTts =
            TextToSpeech(context) { status ->
                initStatus.complete(status)
            }

        val status =
            try {
                initStatus.await()
            } catch (e: CancellationException) {
                createdTts.shutdown()
                throw e
            }

        if (status == TextToSpeech.SUCCESS) {
            tts = createdTts
            isVoiceAndLocaleConfigured = false
            createdTts.setSpeechRate(currentRate)
            createdTts.setPitch(currentPitch)
            AppLogger.d(
                TAG,
                "initialize success locale=$currentLocaleTag voice=$currentVoiceId rate=$currentRate pitch=$currentPitch"
            )

            createdTts.setOnUtteranceProgressListener(
                object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String) {
                        synchronized(queueLock) {
                            val entry =
                                queuedUtterances.firstOrNull {
                                    it.utteranceId == utteranceId
                                }
                            if (entry == null) {
                                AppLogger.w(
                                    TAG,
                                    "listener onStart ignored stale utteranceId=$utteranceId"
                                )
                                return
                            }
                            currentUtteranceId = utteranceId
                            currentUtteranceText = entry.text
                            currentUtteranceRangeStart = 0
                            _isSpeaking.value = true
                            logQueueState(
                                event = "listener.onStart",
                                extra = "utteranceId=$utteranceId len=${entry.text.length}"
                            )
                        }
                    }

                    override fun onDone(utteranceId: String) {
                        synchronized(queueLock) {
                            val removed =
                                removeQueuedUtteranceLocked(utteranceId)
                            if (currentUtteranceId == utteranceId) {
                                currentUtteranceId = null
                                currentUtteranceText = ""
                                currentUtteranceRangeStart = 0
                            }
                            updateSpeakingStateLocked("listener.onDone")
                            AppLogger.d(
                                TAG,
                                "listener onDone utteranceId=$utteranceId removed=${removed != null}"
                            )
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String) {
                        synchronized(queueLock) {
                            removeQueuedUtteranceLocked(utteranceId)
                            if (currentUtteranceId == utteranceId) {
                                currentUtteranceId = null
                                currentUtteranceText = ""
                                currentUtteranceRangeStart = 0
                            }
                            updateSpeakingStateLocked("listener.onError")
                        }
                        AppLogger.e(
                            TAG,
                            "listener onError utteranceId=$utteranceId"
                        )
                    }

                    override fun onError(
                        utteranceId: String,
                        errorCode: Int
                    ) {
                        super.onError(utteranceId, errorCode)
                        synchronized(queueLock) {
                            removeQueuedUtteranceLocked(utteranceId)
                            if (currentUtteranceId == utteranceId) {
                                currentUtteranceId = null
                                currentUtteranceText = ""
                                currentUtteranceRangeStart = 0
                            }
                            updateSpeakingStateLocked("listener.onErrorCode")
                        }
                        AppLogger.e(
                            TAG,
                            "TTS错误: utteranceId=$utteranceId, errorCode=$errorCode"
                        )
                    }

                    override fun onRangeStart(
                        utteranceId: String,
                        start: Int,
                        end: Int,
                        frame: Int
                    ) {
                        synchronized(queueLock) {
                            if (utteranceId == currentUtteranceId) {
                                currentUtteranceRangeStart =
                                    start.coerceIn(
                                        0,
                                        currentUtteranceText.length
                                    )
                            }
                            logQueueState(
                                event = "listener.onRangeStart",
                                extra = "utteranceId=$utteranceId start=$start end=$end frame=$frame"
                            )
                        }
                    }
                }
            )

            _isInitialized.value = true
            return true
        } else {
            AppLogger.e(TAG, "TTS初始化失败: $status")
            _isInitialized.value = false
            isVoiceAndLocaleConfigured = false
            createdTts.shutdown()
            throw TtsException(
                context.getString(
                    R.string.accessibility_tts_init_failed,
                    status
                )
            )
        }
    }

    private suspend fun rebindEngineLocked(clearPaused: Boolean): TextToSpeech {
        releaseCurrentTts(clearPaused = clearPaused)
        if (!initializeLocked()) {
            throw TtsException(
                context.getString(R.string.accessibility_tts_init_failed, TextToSpeech.ERROR)
            )
        }
        return tts ?: throw TtsException(
            context.getString(R.string.accessibility_tts_init_failed, TextToSpeech.ERROR)
        )
    }

    private suspend fun ensureBoundAndConfiguredLocked(clearPausedOnRebind: Boolean = true): TextToSpeech {
        if (!_isInitialized.value || tts == null) {
            if (!initializeLocked()) {
                throw TtsException(
                    context.getString(R.string.accessibility_tts_init_failed, TextToSpeech.ERROR)
                )
            }
        }

        var textToSpeech =
            tts ?: throw TtsException(
                context.getString(R.string.accessibility_tts_init_failed, TextToSpeech.ERROR)
            )

        if (!isVoiceAndLocaleConfigured) {
            if (configureVoiceAndLocale(textToSpeech) == VoiceLocaleConfigResult.DISCONNECTED) {
                AppLogger.w(TAG, "检测到系统TTS引擎Binder连接已断开，释放旧实例并重新绑定")
                textToSpeech = rebindEngineLocked(clearPaused = clearPausedOnRebind)
                if (configureVoiceAndLocale(textToSpeech) == VoiceLocaleConfigResult.DISCONNECTED) {
                    releaseCurrentTts(clearPaused = clearPausedOnRebind)
                    throw TtsException(
                        context.getString(R.string.accessibility_tts_init_failed, TextToSpeech.ERROR)
                    )
                }
            }
        }

        return textToSpeech
    }

    private fun applyRateAndPitch(
        textToSpeech: TextToSpeech,
        effectiveRate: Float,
        effectivePitch: Float,
        forceApply: Boolean = false
    ) {
        if (forceApply || currentRate != effectiveRate) {
            textToSpeech.setSpeechRate(effectiveRate)
            currentRate = effectiveRate
        }
        if (forceApply || currentPitch != effectivePitch) {
            textToSpeech.setPitch(effectivePitch)
            currentPitch = effectivePitch
        }
    }

    private fun submitSingleUtteranceLocked(
        textToSpeech: TextToSpeech,
        text: String,
        interrupt: Boolean
    ): Boolean {
        return synchronized(queueLock) {
            if (interrupt) {
                AppLogger.d(
                    TAG,
                    "speak request flushing existing queue size=${queuedUtterances.size}"
                )
                queuedUtterances.clear()
                pausedSegments = emptyList()
                isPausedInternally = false
                currentUtteranceId = null
                currentUtteranceText = ""
                currentUtteranceRangeStart = 0
            }

            if (isPausedInternally && !interrupt) {
                pausedSegments = pausedSegments + text
                logQueueState(
                    event = "speak.bufferedWhilePaused",
                    extra = "len=${text.length} preview=\"${speechPreview(text)}\""
                )
                return@synchronized true
            }

            val entry =
                PendingUtterance(
                    utteranceId = UUID.randomUUID().toString(),
                    text = text
                )
            queuedUtterances.addLast(entry)

            val submitSuccess =
                submitUtterance(
                    textToSpeech = textToSpeech,
                    entry = entry,
                    queueMode =
                        if (interrupt) {
                            TextToSpeech.QUEUE_FLUSH
                        } else {
                            TextToSpeech.QUEUE_ADD
                        }
                )
            if (!submitSuccess) {
                removeQueuedUtteranceLocked(entry.utteranceId)
                updateSpeakingStateLocked("speak.submitFailed")
                AppLogger.e(TAG, "TTS播放失败: submitResult=false")
            } else {
                _isSpeaking.value = true
                logQueueState(
                    event = "speak.submitted",
                    extra = "utteranceId=${entry.utteranceId} queueMode=${if (interrupt) "QUEUE_FLUSH" else "QUEUE_ADD"} len=${entry.text.length}"
                )
            }
            submitSuccess
        }
    }

    /** 初始化TTS引擎 */
    override suspend fun initialize(): Boolean =
        withContext(Dispatchers.IO) {
            ttsMutex.withLock {
                initializeLocked()
            }
        }

    /** 将文本转换为语音并播放 */
    override suspend fun speak(
        text: String,
        interrupt: Boolean,
        rate: Float?,
        pitch: Float?,
        extraParams: Map<String, String>
    ): Boolean =
        withContext(Dispatchers.IO) {
            ttsMutex.withLock {
                val effectiveRate = rate ?: speechPrefs.ttsSpeechRateFlow.first()
                val effectivePitch = pitch ?: speechPrefs.ttsPitchFlow.first()
                val queueSizeBefore = synchronized(queueLock) { queuedUtterances.size }
                AppLogger.d(
                    TAG,
                    "speak request interrupt=$interrupt len=${text.length} preview=\"${speechPreview(text)}\" rate=$effectiveRate pitch=$effectivePitch voice=$currentVoiceId locale=$currentLocaleTag initialized=$isInitialized speaking=$isSpeaking queueSize=$queueSizeBefore paused=$isPausedInternally"
                )

                var textToSpeech = ensureBoundAndConfiguredLocked()
                applyRateAndPitch(textToSpeech, effectiveRate, effectivePitch)

                var success = submitSingleUtteranceLocked(textToSpeech, text, interrupt)
                if (!success && isEngineDisconnected(textToSpeech)) {
                    // 覆盖安装或强杀 TTS 引擎后，已配置实例首次 speak() 会返回 ERROR(-1) 且 Binder 已断开；
                    // 此时必须销毁死连接、重新绑定并重新完成一次语音/语言配置后再提交。
                    AppLogger.w(TAG, "speak 提交失败且检测到系统TTS引擎已断连，重新绑定后提交")
                    textToSpeech = rebindEngineLocked(clearPaused = true)
                    if (configureVoiceAndLocale(textToSpeech) == VoiceLocaleConfigResult.DISCONNECTED) {
                        releaseCurrentTts(clearPaused = true)
                        throw TtsException(
                            context.getString(R.string.accessibility_tts_init_failed, TextToSpeech.ERROR)
                        )
                    }
                    applyRateAndPitch(textToSpeech, effectiveRate, effectivePitch, forceApply = true)
                    success = submitSingleUtteranceLocked(textToSpeech, text, interrupt)
                }

                return@withLock success
            }
        }

    /** 停止当前正在播放的语音 */
    override suspend fun stop(): Boolean =
        withContext(Dispatchers.IO) {
            ttsMutex.withLock {
                if (!isInitialized) return@withLock false

                AppLogger.d(TAG, "stop request speaking=$isSpeaking")
                tts?.let { textToSpeech ->
                    synchronized(queueLock) {
                        queuedUtterances.clear()
                        pausedSegments = emptyList()
                        isPausedInternally = false
                        currentUtteranceId = null
                        currentUtteranceText = ""
                        currentUtteranceRangeStart = 0
                        _isSpeaking.value = false
                        logQueueState("stop.prepare")
                    }
                    val result = textToSpeech.stop() == TextToSpeech.SUCCESS
                    synchronized(queueLock) {
                        _isSpeaking.value = false
                        logQueueState("stop.done", "result=$result")
                    }
                    return@withLock result
                }
                return@withLock false
            }
        }

    /** 暂停当前正在播放的语音 */
    override suspend fun pause(): Boolean =
        withContext(Dispatchers.IO) {
            ttsMutex.withLock {
                if (!isInitialized) return@withLock false

                AppLogger.d(TAG, "pause request speaking=$isSpeaking")
                tts?.let { textToSpeech ->
                    val segmentsToResume =
                        synchronized(queueLock) {
                            val captured =
                                if (isPausedInternally && pausedSegments.isNotEmpty()) {
                                    pausedSegments
                                } else {
                                    buildPausedSegmentsLocked()
                                }
                            if (captured.isEmpty()) {
                                logQueueState("pause.skip", "reason=noPendingSegments")
                                return@synchronized emptyList()
                            }
                            pausedSegments = captured
                            isPausedInternally = true
                            queuedUtterances.clear()
                            currentUtteranceId = null
                            currentUtteranceText = ""
                            currentUtteranceRangeStart = 0
                            _isSpeaking.value = false
                            logQueueState(
                                "pause.capture",
                                "lengths=${captured.joinToString(prefix = "[", postfix = "]") { it.length.toString() }}"
                            )
                            captured
                        }
                    if (segmentsToResume.isEmpty()) {
                        return@withLock false
                    }

                    val result = textToSpeech.stop() == TextToSpeech.SUCCESS
                    synchronized(queueLock) {
                        if (!result) {
                            isPausedInternally = false
                            pausedSegments = emptyList()
                        }
                        _isSpeaking.value = false
                        logQueueState(
                            "pause.done",
                            "result=$result resumeSegments=${segmentsToResume.size}"
                        )
                    }
                    return@withLock result
                }
                return@withLock false
            }
        }

    private fun submitResumeSegmentsLocked(
        textToSpeech: TextToSpeech,
        segmentsToResume: List<String>
    ): Boolean {
        val success =
            synchronized(queueLock) {
                var failed = false
                segmentsToResume.forEachIndexed { index, segment ->
                    val entry =
                        PendingUtterance(
                            utteranceId = UUID.randomUUID().toString(),
                            text = segment
                        )
                    queuedUtterances.addLast(entry)
                    val submitSuccess =
                        submitUtterance(
                            textToSpeech = textToSpeech,
                            entry = entry,
                            queueMode =
                                if (index == 0) {
                                    TextToSpeech.QUEUE_FLUSH
                                } else {
                                    TextToSpeech.QUEUE_ADD
                                }
                        )
                    if (!submitSuccess) {
                        failed = true
                    }
                }

                if (failed) {
                    queuedUtterances.clear()
                    currentUtteranceId = null
                    currentUtteranceText = ""
                    currentUtteranceRangeStart = 0
                    _isSpeaking.value = false
                    logQueueState("resume.submitFailed")
                    false
                } else {
                    _isSpeaking.value = queuedUtterances.isNotEmpty()
                    logQueueState("resume.submitted")
                    true
                }
            }

        if (!success) {
            textToSpeech.stop()
        }
        return success
    }

    /** 继续播放暂停的语音 */
    override suspend fun resume(): Boolean =
        withContext(Dispatchers.IO) {
            ttsMutex.withLock {
                if (!isInitialized) return@withLock false

                val segmentsToResume =
                    synchronized(queueLock) {
                        if (pausedSegments.isEmpty()) {
                            logQueueState("resume.skip", "reason=noPausedSegments")
                            return@synchronized emptyList()
                        }
                        val captured = pausedSegments
                        pausedSegments = emptyList()
                        isPausedInternally = false
                        captured
                    }
                if (segmentsToResume.isEmpty()) {
                    AppLogger.d(
                        TAG,
                        "resume request initialized=$isInitialized speaking=$isSpeaking result=false reason=noPausedSegments"
                    )
                    return@withLock false
                }

                AppLogger.d(
                    TAG,
                    "resume request initialized=$isInitialized speaking=$isSpeaking segments=${segmentsToResume.size} lengths=${segmentsToResume.joinToString(prefix = "[", postfix = "]") { it.length.toString() }}"
                )

                var textToSpeech = ensureBoundAndConfiguredLocked(clearPausedOnRebind = false)
                var success = submitResumeSegmentsLocked(textToSpeech, segmentsToResume)
                if (!success && isEngineDisconnected(textToSpeech)) {
                    AppLogger.w(TAG, "resume 提交失败且检测到系统TTS引擎已断连，重新绑定后继续播放")
                    textToSpeech = rebindEngineLocked(clearPaused = false)
                    if (configureVoiceAndLocale(textToSpeech) == VoiceLocaleConfigResult.DISCONNECTED) {
                        releaseCurrentTts(clearPaused = true)
                        throw TtsException(
                            context.getString(R.string.accessibility_tts_init_failed, TextToSpeech.ERROR)
                        )
                    }
                    applyRateAndPitch(textToSpeech, currentRate, currentPitch, forceApply = true)
                    success = submitResumeSegmentsLocked(textToSpeech, segmentsToResume)
                }
                return@withLock success
            }
        }

    /** 释放TTS引擎资源 */
    override fun shutdown() {
        AppLogger.d(TAG, "shutdown request initialized=$isInitialized speaking=$isSpeaking")
        releaseCurrentTts(clearPaused = true)
    }

    /** 获取可用的语音列表 */
    override suspend fun getAvailableVoices(): List<VoiceService.Voice> =
        withContext(Dispatchers.IO) {
            ttsMutex.withLock {
                val result = mutableListOf<VoiceService.Voice>()

                if (!isInitialized) {
                    val initResult = initializeLocked()
                    if (!initResult) {
                        return@withLock emptyList<VoiceService.Voice>()
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    var textToSpeech = tts ?: return@withLock emptyList<VoiceService.Voice>()
                    var voices = textToSpeech.voices
                    if (voices == null && isEngineDisconnected(textToSpeech)) {
                        AppLogger.w(TAG, "getAvailableVoices 检测到系统TTS引擎已断连，重新绑定后再查询")
                        textToSpeech = rebindEngineLocked(clearPaused = true)
                        voices = textToSpeech.voices
                    }
                    if (voices != null) {
                        for (voice in voices) {
                            val gender =
                                when {
                                    voice.name.contains("female", ignoreCase = true) -> "FEMALE"
                                    voice.name.contains("male", ignoreCase = true) -> "MALE"
                                    else -> "NEUTRAL"
                                }

                            result.add(
                                VoiceService.Voice(
                                    id = voice.name,
                                    name = voice.name,
                                    locale = voice.locale.toLanguageTag(),
                                    gender = gender
                                )
                            )
                        }
                    }
                } else {
                    AppLogger.w(TAG, "当前Android版本不支持获取TTS语音列表")
                }

                return@withLock result
            }
        }

    /** 设置当前使用的语音 */
    override suspend fun setVoice(voiceId: String): Boolean =
        withContext(Dispatchers.IO) {
            ttsMutex.withLock {
                if (!isInitialized) {
                    val initResult = initializeLocked()
                    if (!initResult) {
                        return@withLock false
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    var textToSpeech = tts ?: return@withLock false
                    var voices = textToSpeech.voices
                    if (voices == null && isEngineDisconnected(textToSpeech)) {
                        AppLogger.w(TAG, "setVoice 检测到系统TTS引擎已断连，重新绑定后再设置")
                        textToSpeech = rebindEngineLocked(clearPaused = true)
                        voices = textToSpeech.voices
                    }
                    if (voices != null) {
                        val voice = voices.find { it.name == voiceId }
                        if (voice != null) {
                            val result = textToSpeech.setVoice(voice) == TextToSpeech.SUCCESS
                            if (result) {
                                currentVoiceId = voiceId
                                currentLocaleTag = voice.locale.toLanguageTag()
                                isVoiceAndLocaleConfigured = true
                            }
                            return@withLock result
                        } else {
                            AppLogger.e(TAG, "未找到ID为'$voiceId'的语音")
                            return@withLock false
                        }
                    }
                } else {
                    AppLogger.w(TAG, "当前Android版本不支持设置TTS语音")
                }

                return@withLock false
            }
        }

    private fun configureVoiceAndLocale(textToSpeech: TextToSpeech): VoiceLocaleConfigResult {
        val voices =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                textToSpeech.voices
            } else {
                emptySet()
            }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && !currentVoiceId.isNullOrBlank()) {
            val selectedVoice = voices?.firstOrNull { it.name == currentVoiceId }
            if (selectedVoice != null) {
                val result = textToSpeech.setVoice(selectedVoice)
                if (result == TextToSpeech.SUCCESS) {
                    currentLocaleTag = selectedVoice.locale.toLanguageTag()
                    isVoiceAndLocaleConfigured = true
                    return VoiceLocaleConfigResult.CONFIGURED
                }
                if (result == TextToSpeech.ERROR && isEngineDisconnected(textToSpeech)) {
                    return VoiceLocaleConfigResult.DISCONNECTED
                }
            }
        }

        val availableLanguages = textToSpeech.availableLanguages
        val requestedTag = currentLocaleTag.ifBlank { Locale.getDefault().toLanguageTag() }
        val resolution =
            resolveBestLocaleFromSnapshot(
                requestedTag = requestedTag,
                voiceLocales = voices?.mapNotNull { it.locale },
                availableLocales = availableLanguages,
                isLanguageAvailable = { locale -> textToSpeech.isLanguageAvailable(locale) }
            )

        val targetLocale =
            when (resolution) {
                VoiceLocaleResolution.EngineDisconnected -> {
                    return VoiceLocaleConfigResult.DISCONNECTED
                }
                VoiceLocaleResolution.Unsupported -> {
                    throw TtsException(
                        context.getString(R.string.accessibility_tts_locale_not_supported, requestedTag)
                    )
                }
                is VoiceLocaleResolution.Matched -> resolution.locale
            }

        val result = textToSpeech.setLanguage(targetLocale)
        if (result == TextToSpeech.ERROR && isEngineDisconnected(textToSpeech)) {
            return VoiceLocaleConfigResult.DISCONNECTED
        }
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            throw TtsException(
                context.getString(R.string.accessibility_tts_locale_not_supported, requestedTag)
            )
        }

        currentLocaleTag = targetLocale.toLanguageTag()
        isVoiceAndLocaleConfigured = true
        return VoiceLocaleConfigResult.CONFIGURED
    }
}
