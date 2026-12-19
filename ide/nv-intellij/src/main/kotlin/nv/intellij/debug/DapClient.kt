package nv.intellij.debug

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedInputStream
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A request that the adapter refused, with what it said. */
class DapError(message: String) : Exception(message)

/**
 * The Debug Adapter Protocol with an adapter started as a process, over its standard input and
 * output: requests with their answers, and the adapter's events.
 *
 * [onEvent] and the completion of each request happen on the one thread that reads the adapter,
 * so neither may wait for another answer there.
 */
class DapClient(command: List<String>, private val onEvent: (name: String, body: JsonObject) -> Unit, private val onClosed: () -> Unit) {
    private val process: Process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
    private val seq = AtomicInteger()
    private val closed = AtomicBoolean()

    init {
        Thread({ read(BufferedInputStream(process.inputStream)) }, "Nordvest debug adapter").apply { isDaemon = true }.start()
    }

    /** Sends a request. The future gives the body of the answer (empty when there is none), or fails with a [DapError]. */
    fun request(command: String, arguments: JsonObject = JsonObject()): CompletableFuture<JsonObject> {
        val id = seq.incrementAndGet()
        val future = CompletableFuture<JsonObject>()
        pending[id] = future
        val message = JsonObject().apply {
            addProperty("seq", id); addProperty("type", "request"); addProperty("command", command); add("arguments", arguments)
        }
        val bytes = message.toString().toByteArray(Charsets.UTF_8)
        try {
            synchronized(process) {
                val out = process.outputStream
                out.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.write(bytes)
                out.flush()
            }
        } catch (e: Exception) {
            pending.remove(id)
            future.completeExceptionally(DapError("the debug adapter is gone"))
        }
        return future
    }

    /** Ends the adapter. Requests still waiting fail. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        process.destroy()
        pending.values.forEach { it.completeExceptionally(DapError("the debug adapter is gone")) }
        pending.clear()
        onClosed()
    }

    private fun read(input: InputStream) {
        try {
            while (true) {
                var length = -1
                while (true) {
                    val line = line(input) ?: return
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
                }
                if (length < 0) continue
                val bytes = input.readNBytes(length)
                if (bytes.size < length) return
                val message = try { JsonParser.parseString(String(bytes, Charsets.UTF_8)).asJsonObject } catch (_: Exception) { continue }
                val body = message.get("body")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
                when (message.get("type")?.asString) {
                    "response" -> {
                        val future = pending.remove(message.get("request_seq")?.asInt ?: continue) ?: continue
                        if (message.get("success")?.asBoolean == true) future.complete(body)
                        else future.completeExceptionally(DapError(message.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                            ?: body.getAsJsonObject("error")?.get("format")?.asString ?: "the request failed"))
                    }
                    "event" -> try { onEvent(message.get("event")?.asString ?: continue, body) } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
        } finally {
            close()
        }
    }

    /** A header line, without its line end; null at the end of the stream. */
    private fun line(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return null
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }
}
