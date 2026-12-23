package dev.aigw.core.failover

import java.util.concurrent.ConcurrentHashMap

/**
 * 模型级冷却表。
 *
 * 某些上游错误是**模型级**的：CodeBuddy `429 code=6004`（「该模型已超限」）、
 * Trae `1005`（套餐权益拒绝）。这类错误换个账号仍然撞同一道墙——换号既浪费时间又
 * 会把重试配额耗光，而且它们**不代表供应商故障**，不该计入供应商熔断。
 *
 * 所以按 `供应商|模型` 记一段冷却：冷却期内直接跳过该模型（转下一候选供应商），
 * 冷却结束后自然恢复。
 *
 * 与熔断器/健康指标一致：**仅内存**。冷却本就是瞬态状态，重启即清空。
 */
class ModelCooldownTracker(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    /** 键：`providerId|region|model`（无区域的供应商 region 为空串）；值：冷却截止毫秒。 */
    private val until = ConcurrentHashMap<String, Long>()

    /**
     * 冷却键。
     *
     * 区域必须入键：`codebuddy-cn` 与 `codebuddy-global` 是同一供应商 id 下的两套账号，
     * 同名模型的额度互相独立。只按 `供应商|模型` 记，会把另一区域的同名模型一起封掉，
     * 让一个已经耗尽额度的区域拖死另一个还能用的区域。
     */
    private fun key(providerId: String, model: String, region: String?) =
        if (region.isNullOrBlank()) "$providerId|$model" else "$providerId|$region|$model"

    /** 该 (供应商, 区域, 模型) 是否正在冷却。到期项会被顺手清掉。 */
    fun isCooling(providerId: String, model: String, region: String? = null): Boolean {
        val k = key(providerId, model, region)
        val deadline = until[k] ?: return false
        if (nowMillis() >= deadline) {
            until.remove(k, deadline)
            return false
        }
        return true
    }

    /** 标记冷却 [durationMs] 毫秒；[durationMs] <= 0 时不记（由调用方用配置值）。 */
    fun markCooling(providerId: String, model: String, durationMs: Long, region: String? = null) {
        if (durationMs <= 0) return
        until[key(providerId, model, region)] = nowMillis() + durationMs
    }

    /** 成功一次即解除该模型的冷却（上游已恢复可用）。 */
    fun clear(providerId: String, model: String, region: String? = null) {
        until.remove(key(providerId, model, region))
    }

    /** 当前仍在冷却中的条目：`providerId|model` → 剩余毫秒。供界面展示。 */
    fun snapshot(): Map<String, Long> {
        val now = nowMillis()
        val out = LinkedHashMap<String, Long>()
        for ((k, deadline) in until) {
            val remaining = deadline - now
            if (remaining > 0) out[k] = remaining else until.remove(k, deadline)
        }
        return out
    }
}
