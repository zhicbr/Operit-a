package com.ai.assistance.operit.ui.features.chat.viewmodel

import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SpeechPlaybackQueueTest {
    @Test
    fun nonInterruptingRequests_preserveStrictSubmissionOrderEvenWhenFirstIsSlower() = runBlocking {
        val queue = SpeechPlaybackQueue(this)
        val executed = Collections.synchronizedList(mutableListOf<String>())
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val job1 =
            queue.enqueue(interrupt = true) {
                firstEntered.complete(Unit)
                releaseFirst.await()
                withContext(Dispatchers.Default) {
                    delay(20)
                }
                executed += "1:FLUSH"
            }

        firstEntered.await()

        val jobs =
            (2..8).map { idx ->
                queue.enqueue(interrupt = false) {
                    executed += "$idx:ADD"
                }
            }

        releaseFirst.complete(Unit)
        job1.join()
        jobs.forEach { it.join() }

        assertEquals(
            listOf("1:FLUSH", "2:ADD", "3:ADD", "4:ADD", "5:ADD", "6:ADD", "7:ADD", "8:ADD"),
            executed
        )
    }

    @Test
    fun interruptingRequest_cancelsAllPreviouslyQueuedJobsBeforeRunning() = runBlocking {
        val queue = SpeechPlaybackQueue(this)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val firstStarted = CompletableDeferred<Unit>()
        val neverCompletes = CompletableDeferred<Unit>()
        var cancelCallbackCount = 0

        queue.enqueue(interrupt = true) {
            firstStarted.complete(Unit)
            try {
                neverCompletes.await()
            } catch (e: CancellationException) {
                events += "job1.cancelled"
                throw e
            }
        }
        queue.enqueue(interrupt = false) {
            events += "job2.ran"
        }
        queue.enqueue(interrupt = false) {
            events += "job3.ran"
        }

        firstStarted.await()

        val interruptingJob =
            queue.enqueue(
                interrupt = true,
                onInterruptCancelled = { cancelCallbackCount++ }
            ) {
                events += "job4.ran"
            }

        interruptingJob.join()

        assertEquals(1, cancelCallbackCount)
        assertEquals(listOf("job1.cancelled", "job4.ran"), events)
    }

    @Test
    fun cancelAllAndJoin_cancelsAndDrainsEveryQueuedJob() = runBlocking {
        val queue = SpeechPlaybackQueue(this)
        val started = CompletableDeferred<Unit>()
        val blockForever = CompletableDeferred<Unit>()
        val executedAfterFirst = Collections.synchronizedList(mutableListOf<String>())
        var firstFinishedCleanup = false

        queue.enqueue(interrupt = true) {
            started.complete(Unit)
            try {
                blockForever.await()
            } finally {
                firstFinishedCleanup = true
            }
        }
        queue.enqueue(interrupt = false) {
            executedAfterFirst += "job2"
        }
        queue.enqueue(interrupt = false) {
            executedAfterFirst += "job3"
        }

        started.await()
        queue.cancelAllAndJoin()

        assertTrue(firstFinishedCleanup)
        assertTrue(executedAfterFirst.isEmpty())
    }
}
