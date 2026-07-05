package com.xmobile.agent.planner

import android.content.Context
import android.os.Process
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 本地 LLM 任务规划器（llama.cpp + GGUF）。
 *
 * 优化策略:
 * 1. 规则引擎 / 分段混合 → 能解析的部分跳过 LLM
 * 2. 计划缓存 → 重复指令 0 延迟
 * 3. 屏幕 OCR 智能过滤 + PlanNormalizer 自动修正
 * 4. 校验 + 纠错重试 1 次
 * 5. 步骤失败 ReAct 重规划
 * 6. 预热推理 + 高优先级线程
 */
class LocalLlmPlanner(
    private val context: Context
) : TaskPlanner {

    companion object {
        private const val TAG = "LocalLlmPlanner"
        private const val MAX_TOKENS = 80
        private const val MAX_REPLAN_TOKENS = 64
    }

    private var nativeHandle: Long = 0L
    private var llmReady = false
    private var warmedUp = false
    private var nThreads: Int = 4
    private val ruleFallback = RuleBasedPlanner()
    private val inferMutex = Mutex()
    private val initMutex = Mutex()

    suspend fun initialize(): Boolean = initMutex.withLock {
        withContext(Dispatchers.IO) {
            if (llmReady) return@withContext true

        if (!LocalLlmNative.ensureLoaded()) {
            Log.w(TAG, "Native LLM library not built, using rule engine")
            return@withContext false
        }

        val modelPath = LlmModelManager.resolveModelPath(context.applicationContext)
        if (modelPath == null) {
            Log.w(TAG, "GGUF model not found, using rule engine")
            return@withContext false
        }

        nThreads = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(2, 8)
        nativeHandle = LocalLlmNative.init(modelPath, nThreads)
        llmReady = nativeHandle != 0L
        if (llmReady) {
            Log.i(TAG, "Local LLM ready: $modelPath, threads=$nThreads")
        } else {
            Log.e(TAG, "Local LLM init failed")
        }
        llmReady
        }
    }

    /** App 启动时预热：加载 CPU 缓存，首次推理更快 */
    suspend fun warmup(): Boolean = initMutex.withLock {
        withContext(Dispatchers.Default) {
            if (!llmReady || nativeHandle == 0L || warmedUp) return@withContext warmedUp
            Log.i(TAG, "LLM warmup…")
            inferMutex.withLock {
                LocalLlmNative.warmup(nativeHandle)
            }
            warmedUp = true
            Log.i(TAG, "LLM warmup done")
            true
        }
    }

    override suspend fun plan(
        instruction: String,
        context: PlanningContext
    ): ActionPlan = withContext(Dispatchers.Default) {
        Log.i(TAG, "Planning for: $instruction")

        // 1. 计划缓存
        PlanCache.get(instruction, context)?.let { cached ->
            Log.i(TAG, "Plan cache hit (${cached.actions.size} steps)")
            return@withContext cached
        }

        // 2. 规则引擎完整覆盖
        ruleFallback.tryPlan(instruction)?.let { rulePlan ->
            Log.i(TAG, "Rule engine covers task (${rulePlan.actions.size} steps), skip LLM")
            PlanCache.put(instruction, context, rulePlan)
            return@withContext rulePlan
        }

        // 3. 分段混合：已知片段走规则，未知片段走 LLM
        trySegmentHybrid(instruction, context)?.let { hybrid ->
            PlanCache.put(instruction, context, hybrid)
            return@withContext hybrid
        }

        // 4. 全量 LLM
        if (llmReady && nativeHandle != 0L) {
            inferPlan(instruction, context, isRetry = false)?.let { plan ->
                PlanCache.put(instruction, context, plan)
                return@withContext plan
            }
            Log.w(TAG, "LLM plan failed, fallback to rules")
        }

        ruleFallback.plan(instruction, context)
    }

    suspend fun replanRemaining(
        instruction: String,
        completedActions: List<AgentAction>,
        error: String,
        context: PlanningContext
    ): ActionPlan? = withContext(Dispatchers.Default) {
        if (!llmReady || nativeHandle == 0L) return@withContext null

        val descriptions = completedActions.map { it.description }
        val prompt = LlmPlanParser.buildReplanPrompt(instruction, descriptions, error, context)
        Log.i(TAG, "Replan after failure: $error")
        val raw = runInference(prompt, MAX_REPLAN_TOKENS) ?: return@withContext null

        val plan = parseAndNormalize(instruction, raw, context) ?: return@withContext null
        LlmPlanParser.validate(instruction, plan)?.let { err ->
            Log.w(TAG, "Replan validation failed: $err")
            return@withContext null
        }
        Log.i(TAG, "Replan OK: ${plan.actions.size} remaining steps")
        plan
    }

    /** 分段混合规划：部分规则 + 部分 LLM */
    private suspend fun trySegmentHybrid(
        instruction: String,
        context: PlanningContext
    ): ActionPlan? {
        if (!llmReady || nativeHandle == 0L) return null

        val segments = ruleFallback.splitSegments(instruction)
        if (segments.size <= 1) return null

        val knownActions = mutableListOf<AgentAction>()
        val unknownSegments = mutableListOf<String>()

        for (segment in segments) {
            ruleFallback.parseSegmentOrNull(segment)?.let { knownActions.addAll(it) }
                ?: unknownSegments.add(segment)
        }

        if (unknownSegments.isEmpty() || unknownSegments.size == segments.size) return null

        Log.i(TAG, "Segment hybrid: ${segments.size - unknownSegments.size} rule + ${unknownSegments.size} LLM")
        val subInstruction = unknownSegments.joinToString("，")
        val llmPlan = inferPlan(subInstruction, context, isRetry = false) ?: return null

        return ActionPlan(
            instruction,
            knownActions + llmPlan.actions,
            PlanSource.LOCAL_LLM
        )
    }

    private suspend fun inferPlan(
        instruction: String,
        context: PlanningContext,
        isRetry: Boolean
    ): ActionPlan? {
        val prompt = LlmPlanParser.buildPrompt(instruction, context)
        Log.i(TAG, "LLM 推理开始…")
        val raw = runInference(prompt, MAX_TOKENS) ?: return null

        var plan = parseAndNormalize(instruction, raw, context)
        if (plan == null) {
            if (!isRetry) return retryInfer(instruction, raw, "JSON 解析失败", context)
            return null
        }

        var validationError = LlmPlanParser.validate(instruction, plan)
        if (validationError != null) {
            // 先尝试 normalizer 后再校验一次
            plan = PlanNormalizer.normalize(instruction, plan, context)
            validationError = LlmPlanParser.validate(instruction, plan)
        }

        if (validationError != null) {
            Log.w(TAG, "Plan validation failed: $validationError")
            if (!isRetry) return retryInfer(instruction, raw, validationError, context)
            return null
        }

        Log.i(TAG, "LLM plan: ${plan.actions.size} steps")
        return plan
    }

    private suspend fun retryInfer(
        instruction: String,
        badOutput: String,
        error: String,
        context: PlanningContext
    ): ActionPlan? {
        Log.i(TAG, "LLM 纠错重试: $error")
        val prompt = LlmPlanParser.buildRetryPrompt(instruction, badOutput, error, context)
        val raw = runInference(prompt, MAX_TOKENS) ?: return null
        val plan = parseAndNormalize(instruction, raw, context) ?: return null
        LlmPlanParser.validate(instruction, plan)?.let {
            Log.w(TAG, "Retry still invalid: $it")
            return null
        }
        Log.i(TAG, "LLM retry OK: ${plan.actions.size} steps")
        return plan
    }

    private fun parseAndNormalize(
        instruction: String,
        raw: String,
        context: PlanningContext
    ): ActionPlan? {
        val plan = LlmPlanParser.parse(instruction, raw) ?: return null
        return PlanNormalizer.normalize(instruction, plan, context)
    }

    private suspend fun runInference(prompt: String, maxTokens: Int): String? = inferMutex.withLock {
        val prevPriority = Process.getThreadPriority(Process.myTid())
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            val t0 = System.currentTimeMillis()
            val raw = LocalLlmNative.infer(nativeHandle, prompt, maxTokens)
            val elapsed = System.currentTimeMillis() - t0
            Log.i(TAG, "LLM 推理完成 (${elapsed}ms): ${raw.take(120)}")
            raw.takeIf { it.isNotBlank() }
        } finally {
            Process.setThreadPriority(prevPriority)
        }
    }

    fun release() {
        if (nativeHandle != 0L) {
            LocalLlmNative.release(nativeHandle)
            nativeHandle = 0L
        }
        llmReady = false
        warmedUp = false
    }

    val isLlmReady: Boolean get() = llmReady
}

/**
 * 规则引擎（LLM 降级方案）。
 */
class RuleBasedPlanner : TaskPlanner {

    companion object {
        private const val TAG = "RuleBasedPlanner"
    }

    fun tryPlan(instruction: String): ActionPlan? {
        val segments = splitSegments(instruction)
        if (segments.isEmpty()) return null

        val actions = mutableListOf<AgentAction>()
        for (segment in segments) {
            parseSegmentOrNull(segment)?.let { actions.addAll(it) } ?: return null
        }
        return ActionPlan(instruction, actions, PlanSource.RULE_BASED)
    }

    override suspend fun plan(
        instruction: String,
        context: PlanningContext
    ): ActionPlan {
        tryPlan(instruction)?.let { return it }

        val actions = mutableListOf<AgentAction>()
        for (segment in splitSegments(instruction)) {
            parseSegmentOrNull(segment)?.let { actions.addAll(it) }
        }

        if (actions.isEmpty()) {
            Log.w(TAG, "No rule match for: $instruction")
        }
        return ActionPlan(instruction, actions, PlanSource.RULE_BASED)
    }

    fun parseSegmentOrNull(segment: String): List<AgentAction>? = parseSegment(segment)

    internal fun splitSegments(instruction: String): List<String> {
        return instruction.split("，", ",", "；", ";", "然后", "再", "并", "之后", "接着")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun parseSegment(segment: String): List<AgentAction>? {
        val lower = segment.lowercase()

        // 复合：打开 X 点击 Y
        val openTapMatch = Regex(
            "(?:打开|启动|open|launch)\\s*(.+?)\\s*(?:并|然后|再)?\\s*(?:点击|点|按)\\s*(.+)"
        ).find(segment)
        if (openTapMatch != null) {
            val appName = openTapMatch.groupValues[1].trim()
            val tapTarget = openTapMatch.groupValues[2].trim()
            return listOf(
                AgentAction(ActionType.LAUNCH_APP, mapOf("app_name" to appName), "OCR 查找并打开 $appName"),
                AgentAction(ActionType.WAIT, mapOf("wait_ms" to "2500"), "等待 App 启动"),
                AgentAction(ActionType.TAP_OCR, mapOf("keyword" to tapTarget), "OCR 识别「$tapTarget」并点击"),
                AgentAction(ActionType.WAIT, mapOf("wait_ms" to "1500"), "等待页面响应")
            )
        }

        val openMatch = Regex("(?:打开|启动|open|launch)\\s*(.+)").find(segment)
        if (openMatch != null) {
            val appName = openMatch.groupValues[1].trim()
            return listOf(
                AgentAction(ActionType.LAUNCH_APP, mapOf("app_name" to appName), "OCR 查找并打开 $appName"),
                AgentAction(ActionType.WAIT, mapOf("wait_ms" to "2500"), "等待 App 启动")
            )
        }

        val searchMatch = Regex("(?:搜索|搜|search|查找)\\s*(.+)").find(segment)
        if (searchMatch != null) {
            val query = searchMatch.groupValues[1].trim()
            return listOf(
                AgentAction(ActionType.TAP_OCR, mapOf("keyword" to "搜索"), "OCR 点击搜索框"),
                AgentAction(ActionType.WAIT, mapOf("wait_ms" to "800"), "等待搜索框"),
                AgentAction(ActionType.INPUT_TEXT, mapOf("text" to query), "输入: $query"),
                AgentAction(ActionType.WAIT, mapOf("wait_ms" to "500"), "等待输入")
            )
        }

        val tapMatch = Regex("(?:点击|点|按|tap|click)\\s*[「\"']?(.+?)[」\"']?$").find(segment)
        if (tapMatch != null) {
            val keyword = tapMatch.groupValues[1].trim()
            return listOf(
                AgentAction(ActionType.TAP_OCR, mapOf("keyword" to keyword), "OCR 识别「$keyword」并点击"),
                AgentAction(ActionType.WAIT, mapOf("wait_ms" to "1500"), "等待页面响应")
            )
        }

        // 确认/允许/同意 等常见 UI 按钮
        val confirmMatch = Regex("^(确认|允许|同意|确定|知道了|关闭)$").find(segment)
        if (confirmMatch != null) {
            val kw = confirmMatch.groupValues[1]
            return listOf(
                AgentAction(ActionType.TAP_OCR, mapOf("keyword" to kw), "OCR 点击「$kw」")
            )
        }

        val swipeMatch = Regex("(?:滑动|swipe)\\s*(上|下|左|右)").find(segment)
        if (swipeMatch != null) {
            val direction = swipeMatch.groupValues[1]
            return listOf(
                AgentAction(ActionType.SWIPE, swipeParams(direction), "向$direction 滑动")
            )
        }

        val inputMatch = Regex("(?:输入|input)\\s*[「\"']?(.+?)[」\"']?$").find(segment)
        if (inputMatch != null) {
            return listOf(
                AgentAction(ActionType.INPUT_TEXT, mapOf("text" to inputMatch.groupValues[1].trim()), "输入文字")
            )
        }

        if (lower.contains("返回") || lower.contains("back")) {
            return listOf(AgentAction(ActionType.KEY_BACK, description = "按返回键"))
        }

        if (lower.contains("回桌面") || lower.contains("home")) {
            return listOf(AgentAction(ActionType.KEY_BACK, description = "回桌面"))
        }

        val waitMatch = Regex("(?:等待|wait)\\s*(\\d+)\\s*(?:秒|s|ms)?").find(segment)
        if (waitMatch != null) {
            val seconds = waitMatch.groupValues[1].toIntOrNull() ?: 1
            return listOf(
                AgentAction(ActionType.WAIT, mapOf("wait_ms" to (seconds * 1000).toString()), "等待 ${seconds}s")
            )
        }

        Log.w(TAG, "Unrecognized segment: $segment")
        return null
    }

    private fun swipeParams(direction: String): Map<String, String> {
        return when (direction) {
            "上" -> mapOf("x1" to "540", "y1" to "1600", "x2" to "540", "y2" to "600")
            "下" -> mapOf("x1" to "540", "y1" to "600", "x2" to "540", "y2" to "1600")
            "左" -> mapOf("x1" to "900", "y1" to "1200", "x2" to "200", "y2" to "1200")
            "右" -> mapOf("x1" to "200", "y1" to "1200", "x2" to "900", "y2" to "1200")
            else -> mapOf("x1" to "540", "y1" to "1600", "x2" to "540", "y2" to "600")
        }
    }
}
