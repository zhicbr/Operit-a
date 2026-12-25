package com.ai.assistance.operit.ui.features.chat.viewmodel

import java.util.ArrayDeque
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 聊天页朗读串行任务队列。
 *
 * 为什么必须串行化并跟踪全部排队中的 Job：
 * 1. 流式自动朗读在 Dispatchers.IO 上连续触发多次 speakMessage(..., interrupt = false)。
 *    如果不等待前序任务完成就直接并发 launch，多个协程会在 SimpleVoiceProvider 中竞争
 *    TextToSpeech 锁导致句序乱序，且迟到的首句（携带 QUEUE_FLUSH）会打断抢先进入引擎的第二句。
 * 2. 如果只保留最后一个 speechPlaybackJob 引用，interrupt = true、stopSpeaking() 或
 *    pauseSpeaking() 将无法取消前面仍在途的旧协程，导致停止后仍有残留句子被提交到 TTS 引擎。
 */
internal class SpeechPlaybackQueue(
    private val scope: CoroutineScope
) {
    private val lock = Any()
    private val activeJobs = ArrayDeque<Job>()

    fun enqueue(
        interrupt: Boolean,
        onInterruptCancelled: (() -> Unit)? = null,
        block: suspend () -> Unit
    ): Job {
        val jobsToCancel: List<Job>
        val previousJob: Job?
        val newJob: Job

        synchronized(lock) {
            if (interrupt) {
                jobsToCancel = activeJobs.toList()
                activeJobs.clear()
                previousJob = null
            } else {
                jobsToCancel = emptyList()
                previousJob = activeJobs.lastOrNull()
            }

            newJob =
                scope.launch(start = CoroutineStart.LAZY) {
                    // 等待被中断的旧任务退出（或等待前序排队任务完成），
                    // 防止旧任务已进入的 QUEUE_ADD 晚于新的 QUEUE_FLUSH 到达引擎。
                    jobsToCancel.forEach { it.join() }
                    previousJob?.join()
                    block()
                }
            activeJobs.addLast(newJob)
            newJob.invokeOnCompletion {
                synchronized(lock) {
                    activeJobs.remove(newJob)
                }
            }
        }

        if (jobsToCancel.isNotEmpty()) {
            onInterruptCancelled?.invoke()
            jobsToCancel.forEach { it.cancel() }
        }
        newJob.start()
        return newJob
    }

    fun cancelAll(): List<Job> {
        val jobsToCancel =
            synchronized(lock) {
                val snapshot = activeJobs.toList()
                activeJobs.clear()
                snapshot
            }
        jobsToCancel.forEach { it.cancel() }
        return jobsToCancel
    }

    suspend fun cancelAllAndJoin() {
        val jobs = cancelAll()
        jobs.forEach { it.join() }
    }
}
