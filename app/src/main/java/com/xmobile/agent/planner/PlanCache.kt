package com.xmobile.agent.planner

/**
 * LRU 计划缓存：相同指令 + 相似屏幕上下文时跳过 LLM 推理。
 */
object PlanCache {

    private const val MAX_ENTRIES = 32
    private val cache = object : LinkedHashMap<String, ActionPlan>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ActionPlan>?): Boolean {
            return size > MAX_ENTRIES
        }
    }

    @Synchronized
    fun get(instruction: String, context: PlanningContext): ActionPlan? {
        return cache[cacheKey(instruction, context)]
    }

    @Synchronized
    fun put(instruction: String, context: PlanningContext, plan: ActionPlan) {
        if (plan.actions.isEmpty()) return
        cache[cacheKey(instruction, context)] = plan
    }

    @Synchronized
    fun clear() {
        cache.clear()
    }

    private fun cacheKey(instruction: String, context: PlanningContext): String {
        val norm = instruction.replace(" ", "").lowercase()
        // 屏幕标签排序后取 hash，容忍 OCR 轻微波动
        val screenHash = context.screenLabels.sorted().joinToString("|").hashCode()
        return "$norm#$screenHash"
    }
}
