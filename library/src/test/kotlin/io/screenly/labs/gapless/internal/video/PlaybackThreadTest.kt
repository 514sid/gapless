package io.screenly.labs.gapless.internal.video

import android.os.Handler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackThreadTest {

    @Test
    fun `an exception thrown on the thread is handed over and the thread keeps working`() {
        val crashes = CopyOnWriteArrayList<Throwable>()
        val thread = PlaybackThread("test") { crashes += it }
        val handler = Handler(thread.looper)
        val after = CountDownLatch(1)
        val posted = CountDownLatch(1)

        // Both messages are queued before either runs. Robolectric refuses a post to a looper
        // after a message on it threw, even though this thread goes on looping, which a device
        // allows; posting the second message after the first ran made the test fail at random.
        handler.post { posted.await(5, TimeUnit.SECONDS) }
        handler.post { throw IllegalStateException("boom") }
        handler.post { after.countDown() }
        posted.countDown()

        assertTrue("a message posted after the exception still runs", after.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("boom"), crashes.map { it.message })
        assertTrue(thread.isAlive)

        thread.quit()
        thread.join(5_000)
        assertFalse("quit ends the thread", thread.isAlive)
    }

    @Test
    fun `an error thrown on the thread is handed over too`() {
        val crashes = CopyOnWriteArrayList<Throwable>()
        val thread = PlaybackThread("test") { crashes += it }
        val handler = Handler(thread.looper)
        val after = CountDownLatch(1)
        val posted = CountDownLatch(1)

        handler.post { posted.await(5, TimeUnit.SECONDS) }
        handler.post { throw OutOfMemoryError("no room") }
        handler.post { after.countDown() }
        posted.countDown()

        assertTrue("a message posted after the error still runs", after.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("no room"), crashes.map { it.message })
        assertTrue(thread.isAlive)

        thread.quit()
        thread.join(5_000)
    }
}
