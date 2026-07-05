package com.xmobile.agent.planner

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 本地 LLM 任务规划器（llama.cpp + GGUF）。
 * 模型不可用时自动降级到规则引擎。
 */
class LocalLlmPlanner(
    private val context: Context
) : TaskPlanner {

    companion object {
        private const val TAG = "LocalLlmPlanner"
        private const val MAX_TOKENS = 128
        private const val N_THREADS = 6
    }

    private var nativeHandle: Long = 0L
    private var llmReady = false
    private val ruleFallback = RuleBasedPlanner()

    suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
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

        nativeHandle = LocalLlmNative.init(modelPath, N_THREADS)
        llmReady = nativeHandle != 0L
        if (llmReady) {
            Log.i(TAG, "Local LLM ready: $modelPath")
        } else {
            Log.e(TAG, "Local LLM init failed")
        }
        llmReady
    }

    override suspend fun plan(instruction: String): ActionPlan = withContext(Dispatchers.Default) {
        Log.i(TAG, "Planning for: $instruction")

        if (llmReady && nativeHandle != 0L) {
            val prompt = LlmPlanParser.buildPrompt(instruction)
            Log.i(TAG, "LLM 推理开始（手机 CPU 约需 15~40 秒）…")
            val t0 = System.currentTimeMillis()
            val raw = LocalLlmNative.infer(nativeHandle, prompt, MAX_TOKENS)
            val elapsed = System.currentTimeMillis() - t0
            Log.i(TAG, "LLM 推理完成 (${elapsed}ms): $raw")

            LlmPlanParser.parse(instruction, raw)?.let { plan ->
                Log.i(TAG, "LLM plan: ${plan.actions.size} steps")
                return@withContext plan
            }
            Log.w(TAG, "LLM parse failed, fallback to rules")
        }

        ruleFallback.plan(instruction)
    }

    fun release() {
        if (nativeHandle != 0L) {
            LocalLlmNative.release(nativeHandle)
            nativeHandle = 0L
        }
        llmReady = false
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

    override suspend fun plan(instruction: String): ActionPlan {
        val actions = mutableListOf<AgentAction>()
        val segments = instruction.split("，", ",", "；", ";", "然后", "再")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        for (segment in segments) {
            parseSegment(segment)?.let { actions.addAll(it) }
        }

        return ActionPlan(instruction, actions, PlanSource.RULE_BASED)
    }

    private fun parseSegment(segment: String): List<AgentAction>? {
        val lower = segment.lowercase()

        val openMatch = Regex("(?:打开|启动|open|launch)\\s*(.+)").find(segment)
        if (openMatch != null) {
            val appName = openMatch.groupValues[1].trim()
            return listOf(
                AgentAction(
                    type = ActionType.LAUNCH_APP,
                    params = mapOf("app_name" to appName),
                    description = "OCR 查找并打开 $appName"
                ),
                AgentAction(
                    type = ActionType.WAIT,
                    params = mapOf("wait_ms" to "2500"),
                    description = "等待 App 启动"
                )
            )
        }

        val searchMatch = Regex("(?:搜索|搜|search)\\s*(.+)").find(segment)
        if (searchMatch != null) {
            val query = searchMatch.groupValues[1].trim()
            return listOf(
                AgentAction(
                    type = ActionType.TAP_OCR,
                    params = mapOf("keyword" to "搜索"),
                    description = "OCR 点击搜索框"
                ),
                AgentAction(
                    type = ActionType.WAIT,
                    params = mapOf("wait_ms" to "800"),
                    description = "等待搜索框"
                ),
                AgentAction(
                    type = ActionType.INPUT_TEXT,
                    params = mapOf("text" to query),
                    description = "输入: $query"
                )
            )
        }

        val tapMatch = Regex("(?:点击|点|按|tap|click)\\s*[「\"']?(.+?)[」\"']?$").find(segment)
        if (tapMatch != null) {
            val keyword = tapMatch.groupValues[1].trim()
            return listOf(
                AgentAction(
                    type = ActionType.TAP_OCR,
                    params = mapOf("keyword" to keyword),
                    description = "OCR 识别「$keyword」并点击"
                ),
                AgentAction(
                    type = ActionType.WAIT,
                    params = mapOf("wait_ms" to "1500"),
                    description = "等待页面响应"
                )
            )
        }

        val swipeMatch = Regex("(?:滑动|swipe)\\s*(上|下|左|右)").find(segment)
        if (swipeMatch != null) {
            val direction = swipeMatch.groupValues[1]
            return listOf(
                AgentAction(
                    type = ActionType.SWIPE,
                    params = swipeParams(direction),
                    description = "向$direction 滑动"
                )
            )
        }

        val inputMatch = Regex("(?:输入|input)\\s*[「\"']?(.+?)[」\"']?$").find(segment)
        if (inputMatch != null) {
            return listOf(
                AgentAction(
                    type = ActionType.INPUT_TEXT,
                    params = mapOf("text" to inputMatch.groupValues[1].trim()),
                    description = "输入文字"
                )
            )
        }

        if (lower.contains("返回") || lower.contains("back")) {
            return listOf(AgentAction(type = ActionType.KEY_BACK, description = "按返回键"))
        }

        val waitMatch = Regex("(?:等待|wait)\\s*(\\d+)\\s*(?:秒|s|ms)?").find(segment)
        if (waitMatch != null) {
            val seconds = waitMatch.groupValues[1].toIntOrNull() ?: 1
            return listOf(
                AgentAction(
                    type = ActionType.WAIT,
                    params = mapOf("wait_ms" to (seconds * 1000).toString()),
                    description = "等待 ${seconds}s"
                )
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
