package dev.aigw.core.provider.trae

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str

/** 上游模型目录的一项。 */
data class TraeModel(
    val id: String,
    val name: String,
    /** 上游 `max_input_tokens`；上游未给时为 0（界面据此不展示上下文），不编造默认值。 */
    val contextWindow: Long = 0,
)

/**
 * `get_detail_param` 的请求体构造与响应解析。
 * 响应结构：`{"config_info_list":[{"config_name","context_window_tokens":{"dev":256000},"display_config":{"display_name"}}]}`
 *
 * 上下文长度在 `context_window_tokens` 里，且是「环境 -> 值」的对象（当前只见过 `dev` 键）；
 * 早期实现读的是 `max_input_tokens`，上游已不再下发该字段，导致所有模型上下文都是 0。
 */
internal object TraePayloadModels {

    fun requestBody(): String = JsonObject().apply {
        addProperty("function", TraeConstants.FUNCTION)
        add("config_names", null)
        addProperty("need_prompt", false)
        add("current_config_info", null)
        addProperty("poly_prompt", true)
        add("mode_type", null)
        add("agent_type", null)
    }.toString()

    fun parse(raw: String): List<TraeModel> {
        val root = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return emptyList()
        val list = root.get("config_info_list") as? JsonArray ?: return emptyList()
        val out = ArrayList<TraeModel>(list.size())
        for (element in list) {
            val cfg = element as? JsonObject ?: continue
            val id = cfg.str("config_name")
            if (id.isEmpty()) continue
            val display = cfg.objOrNull("display_config")?.str("display_name").orEmpty()
            val context = contextOf(cfg)
            out.add(TraeModel(id = id, name = display.ifEmpty { id }, contextWindow = context))
        }
        return out
    }

    /**
     * 取上下文长度：优先 `context_window_tokens`（环境→值 的对象，取 `dev`，缺失时取第一个正整数），
     * 其次兼容旧版的 `max_input_tokens` / `maxInputTokens`。都取不到返回 0。
     */
    private fun contextOf(cfg: JsonObject): Long {
        cfg.objOrNull("context_window_tokens")?.let { tokens ->
            val direct = tokens.long("dev").takeIf { it > 0 }
            if (direct != null) return direct
            for ((_, v) in tokens.entrySet()) {
                if (v.isJsonPrimitive) {
                    val n = runCatching { v.asLong }.getOrNull()
                    if (n != null && n > 0) return n
                }
            }
        }
        return cfg.long("max_input_tokens").takeIf { it > 0 }
            ?: cfg.long("maxInputTokens").takeIf { it > 0 }
            ?: 0L
    }
}
