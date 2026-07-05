package com.xmobile.agent.planner

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 解析 LLM 输出的 JSON 动作计划。
 */
object LlmPlanParser {

    private const val TAG = "LlmPlanParser"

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

    private fun parseStep(step: JSONObject): AgentAction? {
        val typeStr = step.optString("type", "").uppercase()
        val type = runCatching { ActionType.valueOf(typeStr) }.getOrNull() ?: run {
            Log.w(TAG, "Unknown action type: $typeStr")
            return null
        }

        val params = mutableMapOf<String, String>()
        step.optString("description", "").takeIf { it.isNotBlank() }?.let { /* use below */ }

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

    /** 从 LLM 输出中提取第一个 JSON 对象 */
    private fun extractJson(raw: String): String? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return raw.substring(start, end + 1)
    }

    fun buildPrompt(instruction: String): String {
        val userContent = """
将任务拆解为 JSON 步骤，只输出 JSON。

规则：
1. 「点击XX」= TAP_OCR（点屏幕上的文字），不是 LAUNCH_APP
2. 「打开XX」= LAUNCH_APP（从桌面找 App 图标）
3. 「搜索YYY」= 先 TAP_OCR 搜索框/搜索按钮，再 INPUT_TEXT 输入 YYY
4. 名称区分：「百度」≠「百度地图」；用户说百度时 app_name/keyword 只用「百度」
5. 不要添加用户未要求的步骤

动作: LAUNCH_APP(app_name), TAP_OCR(keyword), INPUT_TEXT(text), SWIPE(direction), WAIT(wait_ms)

示例1-打开微信: {"steps":[{"type":"LAUNCH_APP","app_name":"微信"},{"type":"TAP_OCR","keyword":"登录"}]}
示例2-点击百度搜索: {"steps":[{"type":"TAP_OCR","keyword":"百度"},{"type":"WAIT","wait_ms":2000},{"type":"TAP_OCR","keyword":"搜索"},{"type":"INPUT_TEXT","text":"app相关知识"}]}

任务: $instruction
""".trimIndent()
        return "<|im_start|>system\n你是 GUI 自动化助手，只输出 JSON。\n" +
            "<|im_start|>user\n$userContent\n" +
            "<|im_start|>assistant\n"
    }
}
