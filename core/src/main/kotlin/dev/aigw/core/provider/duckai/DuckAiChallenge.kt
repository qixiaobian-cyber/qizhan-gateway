package dev.aigw.core.provider.duckai

/**
 * 挑战求解器。
 *
 * duck.ai 每个请求都要解一段混淆 JS 的反爬挑战（`x-vqd-hash-1`），
 * 里面会读 `offsetWidth`、`getBoundingClientRect`、`innerHTML`、`querySelectorAll` 等
 * 真实 DOM 属性，并对结果做求和校验 —— 纯 JVM 里无法可靠复现。
 *
 * 所以求解交给宿主（App 侧的隐藏 WebView），core 只定义契约。
 */
fun interface DuckAiChallengeSolver {
    fun solve(challengeBase64: String): SolveResult
}

/** 求解结果；失败时 [error] 是能直接给用户看的原因。 */
class SolveResult(
    val value: String? = null,
    val error: String = "",
) {
    val ok: Boolean get() = value != null

    companion object {
        fun ok(value: String) = SolveResult(value = value)
        fun fail(error: String) = SolveResult(error = error)
    }
}

/** 宿主注册的求解器；为 null 表示当前平台不支持（如纯 JVM 测试）。 */
object DuckAiChallenge {
    @Volatile
    var solver: DuckAiChallengeSolver? = null
}
