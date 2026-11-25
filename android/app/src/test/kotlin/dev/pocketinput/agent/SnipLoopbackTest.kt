package dev.pocketinput.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class SnipLoopbackTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun authenticatedRequestReturnsExactlyThePixelsSelectedOnWindows() {
        val events = LinkedBlockingQueue<SnipState>()
        val receiver = AgentSnipReceiver(
            createFile = { files.newFile() },
            validateImage = ::isBoundedSnipPng,
            report = { events.add(it) },
        )
        loopback(emptyList(), drive = { drive ->
            drive.withAgent(receiver) { agent ->
                agent.start()
                val link = drive.await { it.id != 0L && it.wireMinor >= 7 }
                assertFalse(agent.requestSnip(link.id + 1))
                assertTrue(agent.requestSnip(link.id))
                val request = events.poll(3, TimeUnit.SECONDS) as SnipState.Pending
                assertEquals(SnipState.Receiving(request.id), events.poll(5, TimeUnit.SECONDS))
                drive.awaitInputFence(agent)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                var result: SnipState?
                do {
                    result = events.poll((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                } while (result != null && result !is SnipState.Ready && result !is SnipState.Failed && result !is SnipState.Cancelled)
                assertTrue("Expected the returned PNG, got $result", result is SnipState.Ready)
                val ready = result as SnipState.Ready
                assertEquals(request.id, ready.id)
                val verifyPixels = ProcessBuilder(
                    checkNotNull(System.getenv("POCKETINPUT_TEST_PYTHON")), "-B", "-c",
                    "import hashlib,sys; from PIL import Image; " +
                        "im=Image.open(sys.argv[1]); assert im.size == (320,150); " +
                        "print(hashlib.sha256(im.convert('RGB').tobytes()).hexdigest())",
                    ready.file.absolutePath,
                ).redirectErrorStream(true).start()
                try {
                    assertTrue("PNG decoder timed out", verifyPixels.waitFor(5, TimeUnit.SECONDS))
                    val digest = verifyPixels.inputStream.bufferedReader().use { it.readText().trim() }
                    assertEquals(digest, 0, verifyPixels.exitValue())
                    assertEquals("461ae35987d4adbcd16e56992fe99333be4e16e6914ed43bf07ff913001a4a29", digest)
                } finally {
                    if (verifyPixels.isAlive) verifyPixels.destroyForcibly()
                }
                assertEquals(link.id, agent.snapshot.id)
            }
        }, simulateSnip = true)
    }
}
