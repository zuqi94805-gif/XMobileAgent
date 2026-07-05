package com.xmobile.agent.planner

import android.util.Log
import com.xmobile.agent.ocr.OcrKeywordMatcher

/**
 * 计划后处理：自动修正 LLM 常见错误，减少重试次数。
 */
object PlanNormalizer {

    private const val TAG = "PlanNormalizer"

    private val INVALID_APP_NAMES = setOf(
        "登录", "注册", "搜索", "确定", "取消", "允许", "同意", "返回", "设置", "首页", "我的"
    )

    private val UI_TAP_KEYWORDS = setOf(
        "登录", "注册", "搜索", "确定", "取消", "允许", "同意", "返回", "下一步", "提交", "发送"
    )

    fun normalize(instruction: String, plan: ActionPlan, context: PlanningContext = PlanningContext.EMPTY): ActionPlan {
        if (plan.actions.isEmpty()) return plan

        val normalized = instruction.replace(" ", "")
        var actions = plan.actions.toMutableList()

        actions = fixLaunchVsTap(normalized, actions).toMutableList()
        actions = insertWaitsAfterLaunch(actions).toMutableList()
        actions = fixKeywordsFromScreen(normalized, actions, context).toMutableList()
        actions = dedupeConsecutive(actions).toMutableList()
        actions = removeRedundantWaits(actions).toMutableList()

        if (actions.size != plan.actions.size) {
            Log.i(TAG, "Normalized ${plan.actions.size} → ${actions.size} steps")
        }
        return plan.copy(actions = actions)
    }

    /** LAUNCH_APP ↔ TAP_OCR 互转修正 */
    private fun fixLaunchVsTap(instruction: String, actions: List<AgentAction>): List<AgentAction> {
        return actions.mapIndexed { index, action ->
            when {
                action.type == ActionType.LAUNCH_APP -> {
                    val app = action.appName ?: return@mapIndexed action
                    when {
                        INVALID_APP_NAMES.any { app.contains(it) } -> toTap(app)
                        instruction.contains("点击") && !instruction.contains("打开") -> toTap(app)
                        else -> action
                    }
                }
                action.type == ActionType.TAP_OCR && index == 0 -> {
                    val kw = action.keyword ?: return@mapIndexed action
                    if (instruction.contains("打开") && !UI_TAP_KEYWORDS.contains(kw) && kw.length <= 8) {
                        AgentAction(
                            type = ActionType.LAUNCH_APP,
                            params = mapOf("app_name" to kw),
                            description = "OCR 查找并打开 $kw"
                        )
                    } else action
                }
                else -> action
            }
        }
    }

    private fun toTap(keyword: String): AgentAction {
        return AgentAction(
            type = ActionType.TAP_OCR,
            params = mapOf("keyword" to keyword),
            description = "OCR 识别「$keyword」并点击"
        )
    }

    /** LAUNCH_APP 后补 WAIT */
    private fun insertWaitsAfterLaunch(actions: List<AgentAction>): List<AgentAction> {
        val result = mutableListOf<AgentAction>()
        for (i in actions.indices) {
            result.add(actions[i])
            if (actions[i].type == ActionType.LAUNCH_APP) {
                val next = actions.getOrNull(i + 1)
                if (next?.type != ActionType.WAIT) {
                    result.add(
                        AgentAction(
                            type = ActionType.WAIT,
                            params = mapOf("wait_ms" to "2500"),
                            description = "等待 App 启动"
                        )
                    )
                }
            }
        }
        return result
    }

    /** 短名指令时缩短 OCR keyword（如 百度 vs 百度地图） */
    private fun fixKeywordsFromScreen(
        instruction: String,
        actions: List<AgentAction>,
        context: PlanningContext
    ): List<AgentAction> {
        if (context.screenLabels.isEmpty()) return actions

        return actions.map { action ->
            if (action.type != ActionType.TAP_OCR && action.type != ActionType.LAUNCH_APP) return@map action

            val name = action.keyword ?: action.appName ?: return@map action
            val exclusions = OcrKeywordMatcher.exclusionsFor(name)
            if (exclusions.isEmpty()) return@map action

            // 指令只说短名，但 LLM 输出了长名
            val bestShort = context.screenLabels
                .filter { OcrKeywordMatcher.score(it, name) > 0 }
                .filter { !OcrKeywordMatcher.isExcluded(it, name, exclusions) }
                .minByOrNull { it.length }
                ?: return@map action

            if (bestShort.length < name.length && instruction.contains(bestShort)) {
                val params = action.params.toMutableMap()
                if (action.type == ActionType.LAUNCH_APP) {
                    params["app_name"] = bestShort
                } else {
                    params["keyword"] = bestShort
                }
                action.copy(params = params)
            } else action
        }
    }

    private fun dedupeConsecutive(actions: List<AgentAction>): List<AgentAction> {
        if (actions.size <= 1) return actions
        return actions.filterIndexed { i, action ->
            i == 0 || action != actions[i - 1]
        }
    }

    /** 合并连续 WAIT */
    private fun removeRedundantWaits(actions: List<AgentAction>): List<AgentAction> {
        val result = mutableListOf<AgentAction>()
        for (action in actions) {
            val last = result.lastOrNull()
            if (action.type == ActionType.WAIT && last?.type == ActionType.WAIT) {
                val merged = (last.waitMs + action.waitMs).toString()
                result[result.lastIndex] = last.copy(
                    params = mapOf("wait_ms" to merged),
                    description = "等待 ${merged}ms"
                )
            } else {
                result.add(action)
            }
        }
        return result
    }
}
