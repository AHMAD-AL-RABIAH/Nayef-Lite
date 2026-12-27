package com.phoneuse.nayef.localai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Lightweight in-process localhost OpenAI-compatible HTTP/SSE server (127.0.0.1:18433)
 * bridging Nayef Lite's ChatCompletionsClient to the on-device LiteRT-LM engine.
 */
class LocalOpenAiServer(
    private val port: Int,
    private val activeModelId: () -> String,
    private val listedModelIds: () -> List<String>,
    private val generateStream: suspend (systemPrompt: String?, userPrompt: String, onDelta: (String) -> Unit) -> Unit,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private var scope: CoroutineScope? = null
    @Volatile
    private var serverSocket: ServerSocket? = null

    val baseUrl: String get() = "http://127.0.0.1:$port/v1/"

    @Synchronized
    fun ensureStarted(): Boolean {
        if (serverSocket?.isClosed == false) return true
        return runCatching {
            val socket = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = s
            s.launch { acceptLoop(socket) }
            Log.i(TAG, "Local OpenAI server listening on $baseUrl")
            true
        }.onFailure {
            Log.w(TAG, "Failed to bind local OpenAI server on port $port", it)
        }.getOrDefault(false)
    }

    @Synchronized
    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        scope?.cancel()
        scope = null
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            scope?.launch {
                client.use { handleClient(it) }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = 180_000
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())
        try {
            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')

            var contentLength = 0
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    if (name == "content-length") contentLength = value.toIntOrNull() ?: 0
                }
            }

            val bodyBytes = if (contentLength > 0) {
                val buf = ByteArray(contentLength.coerceAtMost(4 * 1024 * 1024))
                var read = 0
                while (read < buf.size) {
                    val n = input.read(buf, read, buf.size - read)
                    if (n < 0) break
                    read += n
                }
                buf.copyOf(read)
            } else {
                ByteArray(0)
            }

            when {
                method == "GET" && (path == "/v1/models" || path == "/models") -> {
                    val ids = listedModelIds().ifEmpty { listOf(activeModelId()) }.distinct().filter { it.isNotBlank() }
                    val payload = buildJsonObject {
                        put("object", "list")
                        put("data", buildJsonArray {
                            for (id in ids) {
                                add(buildJsonObject {
                                    put("id", id)
                                    put("object", "model")
                                    put("owned_by", "nayef-local")
                                })
                            }
                        })
                    }.toString()
                    writeJsonResponse(output, 200, "OK", payload)
                }
                method == "POST" && (path == "/v1/chat/completions" || path == "/chat/completions") -> {
                    handleChatCompletions(String(bodyBytes, StandardCharsets.UTF_8), output)
                }
                else -> {
                    writeJsonResponse(output, 404, "Not Found", """{"error":{"message":"Not found"}}""")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Error handling local OpenAI request", e)
            runCatching {
                val msg = (e.message ?: "Local model error").replace("\"", "'")
                writeJsonResponse(output, 500, "Internal Server Error", """{"error":{"message":"$msg"}}""")
            }
        }
    }

    private fun handleChatCompletions(body: String, output: BufferedOutputStream) {
        val root = json.parseToJsonElement(body).jsonObject
        val model = (root["model"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: activeModelId()
        val stream = (root["stream"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() ?: false
        val messages = (root["messages"] as? JsonArray).orEmpty()
        val tools = (root["tools"] as? JsonArray).orEmpty()

        val systemParts = mutableListOf<String>()
        val transcript = StringBuilder()

        for (el in messages) {
            val obj = el as? JsonObject ?: continue
            val role = (obj["role"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val text = extractContentText(obj["content"])
            when (role) {
                "system", "developer" -> if (text.isNotBlank()) systemParts += text
                "user" -> if (text.isNotBlank()) transcript.append("User: ").append(text).append("\n")
                "assistant" -> {
                    if (text.isNotBlank()) transcript.append("Assistant: ").append(text).append("\n")
                    val tc = obj["tool_calls"] as? JsonArray
                    if (tc != null && tc.isNotEmpty()) {
                        transcript.append("Assistant tool calls: ").append(tc.toString()).append("\n")
                    }
                }
                "tool" -> {
                    val name = (obj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (text.isNotBlank()) transcript.append("Tool($name) result: ").append(text).append("\n")
                }
            }
        }

        if (tools.isNotEmpty()) {
            val toolNames = tools.mapNotNull { t ->
                val fn = (t as? JsonObject)?.get("function") as? JsonObject
                val n = (fn?.get("name") as? JsonPrimitive)?.contentOrNull
                val d = (fn?.get("description") as? JsonPrimitive)?.contentOrNull?.take(90)
                if (n != null) "$n: ${d.orEmpty()}" else null
            }.take(24)
            if (toolNames.isNotEmpty()) {
                systemParts += buildString {
                    append("Available phone tools (optional): ")
                    append(toolNames.joinToString("; "))
                    append("\nIf you need to invoke a tool, reply ONLY with JSON: {\"tool_call\":{\"name\":\"TOOL_NAME\",\"arguments\":{...}}}. Otherwise answer the user directly and concisely.")
                }
            }
        }

        val systemPrompt = systemParts.joinToString("\n\n").trim().take(2400).ifBlank { null }
        val userPrompt = transcript.toString().trim().takeLast(6000).ifBlank { "Hello" }
        val completionId = "chatcmpl-${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val created = System.currentTimeMillis() / 1000L

        if (stream && tools.isEmpty()) {
            writeSseHeaders(output)
            runBlocking {
                generateStream(systemPrompt, userPrompt) { delta ->
                    if (delta.isNotEmpty()) {
                        writeSseChunk(output, completionId, created, model, delta, finishReason = null)
                    }
                }
            }
            writeSseChunk(output, completionId, created, model, "", finishReason = "stop")
            output.write("data: [DONE]\n\n".toByteArray(StandardCharsets.UTF_8))
            output.flush()
            return
        }

        val full = StringBuilder()
        runBlocking {
            generateStream(systemPrompt, userPrompt) { delta -> full.append(delta) }
        }
        val text = full.toString().trim()
        val parsedTool = if (tools.isNotEmpty()) tryParseToolCall(text) else null

        if (stream) {
            writeSseHeaders(output)
            if (parsedTool != null) {
                val (toolName, argsJson) = parsedTool
                val callId = "call_${UUID.randomUUID().toString().replace("-", "").take(12)}"
                val chunk = buildJsonObject {
                    put("id", completionId)
                    put("object", "chat.completion.chunk")
                    put("created", created)
                    put("model", model)
                    put("choices", buildJsonArray {
                        add(buildJsonObject {
                            put("index", 0)
                            put("delta", buildJsonObject {
                                put("role", "assistant")
                                put("tool_calls", buildJsonArray {
                                    add(buildJsonObject {
                                        put("index", 0)
                                        put("id", callId)
                                        put("type", "function")
                                        put("function", buildJsonObject {
                                            put("name", toolName)
                                            put("arguments", argsJson)
                                        })
                                    })
                                })
                            })
                            put("finish_reason", "tool_calls")
                        })
                    })
                }.toString()
                output.write("data: $chunk\n\n".toByteArray(StandardCharsets.UTF_8))
            } else {
                writeSseChunk(output, completionId, created, model, text, finishReason = null)
                writeSseChunk(output, completionId, created, model, "", finishReason = "stop")
            }
            output.write("data: [DONE]\n\n".toByteArray(StandardCharsets.UTF_8))
            output.flush()
        } else {
            val responseJson = buildJsonObject {
                put("id", completionId)
                put("object", "chat.completion")
                put("created", created)
                put("model", model)
                put("choices", buildJsonArray {
                    add(buildJsonObject {
                        put("index", 0)
                        put("message", buildJsonObject {
                            put("role", "assistant")
                            if (parsedTool != null) {
                                val (toolName, argsJson) = parsedTool
                                val callId = "call_${UUID.randomUUID().toString().replace("-", "").take(12)}"
                                put("content", "")
                                put("tool_calls", buildJsonArray {
                                    add(buildJsonObject {
                                        put("id", callId)
                                        put("type", "function")
                                        put("function", buildJsonObject {
                                            put("name", toolName)
                                            put("arguments", argsJson)
                                        })
                                    })
                                })
                            } else {
                                put("content", text)
                            }
                        })
                        put("finish_reason", if (parsedTool != null) "tool_calls" else "stop")
                    })
                })
            }.toString()
            writeJsonResponse(output, 200, "OK", responseJson)
        }
    }

    private fun tryParseToolCall(raw: String): Pair<String, String>? {
        val candidate = raw
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        if (!candidate.startsWith("{") || !candidate.contains("tool_call")) return null
        return runCatching {
            val obj = json.parseToJsonElement(candidate).jsonObject
            val tc = obj["tool_call"]?.jsonObject ?: return null
            val name = (tc["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            val args = tc["arguments"]?.toString() ?: "{}"
            name to args
        }.getOrNull()
    }

    private fun extractContentText(element: kotlinx.serialization.json.JsonElement?): String = when (element) {
        is JsonPrimitive -> element.contentOrNull.orEmpty()
        is JsonArray -> element.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            if ((obj["type"] as? JsonPrimitive)?.contentOrNull == "text") {
                (obj["text"] as? JsonPrimitive)?.contentOrNull
            } else {
                null
            }
        }.joinToString("\n")
        else -> ""
    }

    private fun writeSseHeaders(output: BufferedOutputStream) {
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/event-stream; charset=utf-8\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Connection: close\r\n\r\n"
        output.write(headers.toByteArray(StandardCharsets.UTF_8))
        output.flush()
    }

    private fun writeSseChunk(
        output: BufferedOutputStream,
        id: String,
        created: Long,
        model: String,
        content: String,
        finishReason: String?,
    ) {
        val payload = buildJsonObject {
            put("id", id)
            put("object", "chat.completion.chunk")
            put("created", created)
            put("model", model)
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", buildJsonObject {
                        if (content.isNotEmpty()) put("content", content)
                    })
                    if (finishReason != null) put("finish_reason", finishReason)
                })
            })
        }.toString()
        output.write("data: $payload\n\n".toByteArray(StandardCharsets.UTF_8))
        output.flush()
    }

    private fun writeJsonResponse(output: BufferedOutputStream, status: Int, reason: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val headers = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(headers.toByteArray(StandardCharsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString("UTF-8")
            if (b == '\n'.code) {
                val arr = out.toByteArray()
                val len = if (arr.isNotEmpty() && prev == '\r'.code) arr.size - 1 else arr.size
                return String(arr, 0, len, StandardCharsets.UTF_8)
            }
            out.write(b)
            prev = b
        }
    }

    companion object {
        private const val TAG = "LocalOpenAiServer"
        const val PORT = 18433
    }
}
