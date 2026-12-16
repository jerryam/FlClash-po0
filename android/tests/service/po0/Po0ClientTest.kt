package com.follow.clash.service.po0

import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val TOKEN = "pgnfw_abcdef0123456789"
private const val LISTED = """{"enabled":true,"currentIp":"1.2.3.4","whitelist":["1.2.3.0/24"]}"""

/** Answers every request with what [answer] returns for it, or leaves it waiting on null. */
private class FakeServer(private val answer: (String) -> String?) : Closeable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()
    val requests = CopyOnWriteArrayList<String>()
    val asked = CountDownLatch(1)
    val address = InetSocketAddress(server.inetAddress, server.localPort)
    val connections: Int
        get() = sockets.size

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                sockets += socket
                thread(isDaemon = true) { runCatching { serve(socket) } }
            }
        }
    }

    private fun serve(socket: Socket) {
        val reader = socket.inputStream.bufferedReader()
        while (true) {
            val request = reader.readLine() ?: return
            while (reader.readLine()?.isNotEmpty() == true) Unit
            requests += request
            asked.countDown()
            val text = answer(request) ?: continue
            socket.outputStream.write(text.toByteArray())
        }
    }

    override fun close() {
        server.close()
        sockets.forEach(Socket::close)
    }
}

private fun ok(body: String) = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body"

class Po0ClientTest {
    private var server: FakeServer? = null

    private fun serve(answer: (String) -> String?) = FakeServer(answer).also { server = it }

    @After
    fun close() {
        server?.close()
    }

    /** Cancels and resets as the network changing does, and returns how long the request took to end. */
    private fun interrupted(client: Po0Client, whenReady: CountDownLatch, request: suspend () -> Unit): Long =
        runBlocking {
            val running = async(Dispatchers.IO) { request() }
            assertTrue(whenReady.await(5, TimeUnit.SECONDS))
            val start = System.nanoTime()
            (running as Job).cancel()
            client.reset()
            running.join()
            assertTrue(running.isCancelled)
            (System.nanoTime() - start) / 1_000_000
        }

    @Test
    fun `reuses a connection for fifteen seconds at most`() = runBlocking {
        val server = serve { ok(LISTED) }
        var seconds = 0L
        val client = Po0Client(server.address, { it }, { seconds * 1_000_000_000L }) {}
        repeat(3) {
            assertEquals(Po0ResultType.APPLIED, client.check(TOKEN).type)
            seconds += 5
        }
        assertEquals(1, server.connections)
        assertEquals(Po0ResultType.APPLIED, client.check(TOKEN).type)
        assertEquals(2, server.connections)
    }

    @Test
    fun `a request waiting for its answer ends as soon as it is interrupted`() {
        val server = serve { null }
        val client = Po0Client(server.address, { it }) {}
        assertTrue(interrupted(client, server.asked) { client.add(TOKEN) } < 1_000)
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `a connection still being set up ends as soon as it is interrupted`() {
        val server = serve { null }
        val connecting = CountDownLatch(1)
        val client = Po0Client(
            server.address,
            secure = { raw ->
                connecting.countDown()
                raw.inputStream.read()
                raw
            },
        ) {}
        assertTrue(interrupted(client, connecting) { client.check(TOKEN) } < 1_000)
        assertEquals(0, server.requests.size)
    }

    @Test
    fun `a wait between two tries ends as soon as it is interrupted`() {
        val server = serve { "HTTP/1.1 400 Bad Request\r\nContent-Length: 5\r\n\r\nError" }
        val client = Po0Client(server.address, { it }) {}
        assertTrue(interrupted(client, server.asked) { client.add(TOKEN) } < 1_000)
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `a cancelled round sends nothing after the request under way`() = runBlocking {
        val server = serve { ok(LISTED) }
        lateinit var request: Job
        val client = Po0Client(server.address, { it }) { request.cancel() }
        request = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            client.check(TOKEN)
            client.check(TOKEN)
        }
        request.join()
        assertTrue(request.isCancelled)
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `the timeout covers the connection and the check`() = runBlocking {
        val server = serve { null }
        val client = Po0Client(server.address, { it }) {}
        val start = System.nanoTime()
        val result = client.check(TOKEN, Po0Timeouts(300, 300))
        assertEquals(Po0ResultType.ERROR, result.type)
        assertEquals("请求超时", result.message)
        assertTrue((System.nanoTime() - start) / 1_000_000 in 250..2_000)
    }
}
