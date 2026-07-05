package com.xmobile.agent.planner

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 解析 LLM 输出的 JSON 动作计划，并提供 prompt 构建与校验。
 */
object LlmPlanParser {

    private const val TAG = "LlmPlanParser"

    /** 不应作为 App 名的 UI 关键字 */
    private val INVALID_APP_NAMES = setOf(
        "登录", "注册", "搜索", "确定", "取消", "允许", "同意", "返回", "设置", "首页"
    )

    fun parse(instruction: String, raw: String): ActionPlan? {
        val jsonText = extractJson(raw) ?: run {
            Log.w(TAG, "No JSON found in LLM output")
            return null
        }

        return try {
            val root = JSONObject(jsonText)
            val steps = root.optJSONArray("steps") ?: JSONArray()
            val actions = mutableListOf<AgentAction>()

            for (i in 0 until steps.length()) {
                val step = steps.optJSONObject(i) ?: continue
                parseStep(step)?.let { actions.add(it) }
            }

            if (actions.isEmpty()) {
                Log.w(TAG, "LLM returned empty steps")
                null
            } else {
                ActionPlan(instruction, actions, PlanSource.LOCAL_LLM)
            }
        } catch (e: Exception) {
            Log.e(TAG, "JSON parse failed: ${e.message}", e)
            null
        }
    }

    /**
     * 校验计划是否符合指令语义。返回 null 表示通过，否则为错误描述。
     */
    fun validate(instruction: String, plan: ActionPlan): String? {
        if (plan.actions.isEmpty()) return "步骤为空"

        val normalized = instruction.replace(" ", "")

        if (normalized.contains("打开") && !normalized.contains("点击")) {
            val first = plan.actions.firstOrNull()
            if (first?.type != ActionType.LAUNCH_APP) {
                return "指令含「打开」，第一步应为 LAUNCH_APP"
            }
        }

        if (normalized.contains("点击") && !normalized.contains("打开")) {
            if (plan.actions.any { it.type == ActionType.LAUNCH_APP }) {
                return "指令为「点击」，不应使用 LAUNCH_APP"
            }
        }

        if (normalized.contains("搜索")) {
            if (plan.actions.none { it.type == ActionType.INPUT_TEXT }) {
                return "指令含「搜索」，应包含 INPUT_TEXT"
            }
        }

        for (action in plan.actions) {
            if (action.type == ActionType.LAUNCH_APP) {
                val app = action.appName ?: return "LAUNCH_APP 缺少 app_name"
                if (INVALID_APP_NAMES.any { app.contains(it) }) {
                    return "「$app」不是 App 名，应用 TAP_OCR"
                }
            }
            if (action.type == ActionType.TAP_OCR) {
                val kw = action.keyword ?: return "TAP_OCR 缺少 keyword"
                if (kw.length > 12 && normalized.contains("打开")) {
                    return "TAP_OCR keyword「$kw」过长，打开 App 应用 LAUNCH_APP"
                }
            }
        }

        return null
    }

    fun buildPrompt(instruction: String, context: PlanningContext = PlanningContext.EMPTY): String {
        val userContent = buildString {
            append("输出JSON。打开=LAUNCH_APP,点击=TAP_OCR,搜索=TAP_OCR+INPUT_TEXT,短名勿混(百度≠百度地图)")
            append(context.toPromptSnippet())
            append("\n任务:")
            append(instruction)
        }
        return chatTemplate(userContent)
    }

    fun buildWarmupPrompt(): String = chatTemplate("输出JSON:{\"steps\":[]}")

    fun buildRetryPrompt(
        instruction: String,
        badOutput: String,
        error: String,
        context: PlanningContext = PlanningContext.EMPTY
    ): String {
        val userContent = "修正JSON。错:$error\n${context.toPromptSnippet()}\n任务:$instruction"
        return chatTemplate(userContent)
    }

    fun buildReplanPrompt(
        instruction: String,
        completedDescriptions: List<String>,
        error: String,
        context: PlanningContext
    ): String {
        val done = completedDescriptions.takeLast(3).joinToString("→")
        val userContent = "剩余步骤JSON。任务:$instruction 已完成:$done 失败:$error${context.toPromptSnippet()}"
        return chatTemplate(userContent)
    }

    private fun chatTemplate(userContent: String): String {
        return "<|im_start|>system\nJSON only\n" +
            "<|im_start|>user\n$userContent\n" +
            "<|im_start|>assistant\n"
    }

    private fun parseStep(step: JSONObject): AgentAction? {
        val typeStr = step.optString("type", "").uppercase()
        val type = runCatching { ActionType.valueOf(typeStr) }.getOrNull() ?: run {
            Log.w(TAG, "Unknown action type: $typeStr")
            return null
        }

        val params = mutableMapOf<String, String>()

        when (type) {
            ActionType.LAUNCH_APP -> {
                val appName = step.optString("app_name").ifBlank { step.optString("app") }
                if (appName.isBlank()) return null
                params["app_name"] = appName
            }
            ActionType.TAP_OCR -> {
                val keyword = step.optString("keyword").ifBlank { step.optString("text") }
                if (keyword.isBlank()) return null
                params["keyword"] = keyword
                step.optString("optional").takeIf { it.isNotBlank() }?.let { params["optional"] = it }
            }
            ActionType.SWIPE -> {
                val direction = step.optString("direction")
                if (direction.isNotBlank()) {
                    swipeParams(direction).forEach { params[it.key] = it.value }
                } else {
                    listOf("x1", "y1", "x2", "y2").forEach { key ->
                        step.optString(key).takeIf { it.isNotBlank() }?.let { params[key] = it }
                    }
                }
            }
            ActionType.INPUT_TEXT -> {
                val text = step.optString("text")
                if (text.isBlank()) return null
                params["text"] = text
            }
            ActionType.WAIT -> {
                val waitMs = when {
                    step.has("wait_ms") -> step.optLong("wait_ms").toString()
                    step.has("seconds") -> (step.optInt("seconds") * 1000L).toString()
                    else -> "1500"
                }
                params["wait_ms"] = waitMs
            }
            ActionType.TAP_COORD -> {
                params["x"] = step.optInt("x").toString()
                params["y"] = step.optInt("y").toString()
            }
            ActionType.SCREENSHOT_VERIFY -> {
                val keyword = step.optString("verify_keyword").ifBlank { step.optString("keyword") }
                if (keyword.isBlank()) return null
                params["verify_keyword"] = keyword
            }
            ActionType.KEY_BACK -> { /* no params */ }
        }

        val description = step.optString("description").ifBlank {
            when (type) {
                ActionType.LAUNCH_APP -> "OCR 查找并打开 ${params["app_name"]}"
                ActionType.TAP_OCR -> "OCR 识别「${params["keyword"]}」并点击"
                ActionType.WAIT -> "等待 ${params["wait_ms"]}ms"
                else -> type.name
            }
        }

        return AgentAction(type, params, description)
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

    private fun extractJson(raw: String): String? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return raw.substring(start, end + 1)
    }
}
