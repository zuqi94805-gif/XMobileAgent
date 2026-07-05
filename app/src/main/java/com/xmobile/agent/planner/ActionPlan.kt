package com.xmobile.agent.planner

/**
 * Agent 可执行动作类型
 */
enum class ActionType {
    LAUNCH_APP,     // OCR 在桌面查找 App 名称并点击
    TAP_OCR,        // OCR 识别关键字后点击
    TAP_COORD,      // 直接点击坐标
    SWIPE,          // 滑动
    INPUT_TEXT,     // 输入文字
    KEY_BACK,       // 返回键
    WAIT,           // 等待
    SCREENSHOT_VERIFY // 截屏校验
}

data class AgentAction(
    val type: ActionType,
    val params: Map<String, String> = emptyMap(),
    val description: String = ""
) {
    val packageName: String? get() = params["package"]
    val keyword: String? get() = params["keyword"]
    val x: Int? get() = params["x"]?.toIntOrNull()
    val y: Int? get() = params["y"]?.toIntOrNull()
    val x1: Int? get() = params["x1"]?.toIntOrNull()
    val y1: Int? get() = params["y1"]?.toIntOrNull()
    val x2: Int? get() = params["x2"]?.toIntOrNull()
    val y2: Int? get() = params["y2"]?.toIntOrNull()
    val text: String? get() = params["text"]
    val waitMs: Long get() = params["wait_ms"]?.toLongOrNull() ?: 1000L
    val verifyKeyword: String? get() = params["verify_keyword"]
    val appName: String? get() = params["app_name"]
}

data class ActionPlan(
    val originalInstruction: String,
    val actions: List<AgentAction>,
    val source: PlanSource = PlanSource.RULE_BASED
)

enum class PlanSource {
    RULE_BASED,
    LOCAL_LLM
}
