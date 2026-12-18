package dev.aigw.core.provider.duckai

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * duck.ai 的 SSE → OpenAI `chat.completion.chunk`，以及出图事件的提取。
 *
 * 上游事件：
 *  - `{"role":"assistant","message":"字"}` 正文增量
 *  - `{"role":"reasoning","text":"..."}` 思考
 *  - `{"role":"partial-image",...}` 画到一半的预览帧（上游前端自己也丢弃）
 *  - `{"role":"generated-image","result":"data:image/...;base64,..."}` 最终图（持久化形态）
 *  - `{"role":"ui-component","name":"generate-image","data":{"b64Image":...}}` 最终图（流式形态）
 *
 * 流里实际到达的是最后一种，所以两种都要认。
 */
internal object DuckAiSse {

    private sealed class Event {
        class Text(val text: String) : Event()
        class Reasoning(val text: String) : Event()
        class Image(val base64: String, val mime: String, val width: Int, val height: Int) : Event()
        class Failure(val type: String) : Event()
    }

    private fun parse(text: String): List<Event> {
        val events = mutableListOf<Event>()
        for (line in text.lineSequence()) {
            if (!line.startsWith("data:")) continue
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty() || payload == "[DONE]") continue
            val obj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: continue

            if (obj.stringOrNull("action") == "error") {
                val type = obj.get("error")?.let { err ->
                    runCatching { err.asJsonObject.stringOrNull("type") }.getOrNull()
                }.orEmpty()
                events.add(Event.Failure(type.ifEmpty { "ERR_UNKNOWN" }))
                continue
            }

            when (obj.stringOrNull("role").orEmpty()) {
                "reasoning" -> {
                    val t = obj.stringOrNull("text").orEmpty()
                    if (t.isNotEmpty()) events.add(Event.Reasoning(t))
                }
                "generated-image" ->
                    addImage(events, obj, obj.stringOrNull("result").orEmpty(), "image/png")
                "ui-component" -> {
                    if (obj.stringOrNull("name") == "generate-image") {
                        val data = obj.getAsJsonObject("data")
                        if (data != null) {
                            val format = data.stringOrNull("format")
                            addImage(
                                events, data,
                                data.stringOrNull("b64Image").orEmpty(),
                                format?.let { "image/$it" } ?: "image/png",
                            )
                        }
                    }
                }
                "partial-image" -> Unit
                else -> {
                    val m = obj.stringOrNull("message").orEmpty()
                    if (m.isNotEmpty()) events.add(Event.Text(m))
                }
            }
        }
        return events
    }

    private fun addImage(
        events: MutableList<Event>,
        obj: JsonObject,
        raw: String,
        defaultMime: String,
    ) {
        if (raw.isEmpty()) return
        val (mime, b64) = splitDataUrl(raw)
        if (b64.isEmpty()) return
        events.add(
            Event.Image(
                base64 = b64,
                mime = mime.ifEmpty { defaultMime },
                width = obj.intOrNull("width") ?: 0,
                height = obj.intOrNull("height") ?: 0,
            ),
        )
    }

    /** `data:image/png;base64,xxx` → (mime, base64)。不带前缀时按原样当 base64。 */
    private fun splitDataUrl(raw: String): Pair<String, String> {
        if (!raw.startsWith("data:")) return "" to raw
        val comma = raw.indexOf(',')
        if (comma < 0) return "" to ""
        return raw.substring(5, comma).substringBefore(';') to raw.substring(comma + 1)
    }

    fun collectImages(text: String): List<Triple<String, String, IntArray>> =
        parse(text).filterIsInstance<Event.Image>().map {
            Triple(it.base64, it.mime, intArrayOf(it.width, it.height))
        }

    fun collectText(text: String): String =
        parse(text).filterIsInstance<Event.Text>().joinToString("") { it.text }

    fun translate(source: InputStream, model: String): InputStream {
        val text = source.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        val out = StringBuilder()
        val id = "chatcmpl-duckai-${System.currentTimeMillis()}"
        val created = System.currentTimeMillis() / 1000

        fun emit(delta: JsonObject, finish: String? = null) {
            val chunk = JsonObject().apply {
                addProperty("id", id)
                addProperty("object", "chat.completion.chunk")
                addProperty("created", created)
                addProperty("model", model)
                add("choices", com.google.gson.JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("index", 0)
                        add("delta", delta)
                        if (finish == null) add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                        else addProperty("finish_reason", finish)
                    })
                })
            }
            out.append("data: ").append(chunk).append("\n\n")
        }

        emit(JsonObject().apply {
            addProperty("role", "assistant")
            addProperty("content", "")
        })

        for (event in parse(text)) {
            when (event) {
                is Event.Failure -> throw DuckAiStreamError(event.type)
                is Event.Reasoning -> emit(JsonObject().apply {
                    addProperty("reasoning_content", event.text)
                })
                is Event.Text -> emit(JsonObject().apply {
                    addProperty("content", event.text)
                })
                is Event.Image -> emit(JsonObject().apply {
                    addProperty("content", "\n\n![图片](data:${event.mime};base64,${event.base64})\n\n")
                })
            }
        }
        emit(JsonObject(), "stop")
        out.append("data: [DONE]\n\n")
        return out.toString().byteInputStream(StandardCharsets.UTF_8)
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        get(key)?.takeIf { !it.isJsonNull }?.asString

    private fun JsonObject.intOrNull(key: String): Int? =
        get(key)?.takeIf { !it.isJsonNull }?.asInt
}

internal class DuckAiStreamError(val type: String) : RuntimeException(type)
