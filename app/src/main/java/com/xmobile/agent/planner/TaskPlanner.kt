package com.xmobile.agent.planner

/**
 * 任务规划器接口：输入自然语言 + 可选屏幕上下文，输出有序动作列表。
 */
interface TaskPlanner {
    suspend fun plan(
        instruction: String,
        context: PlanningContext = PlanningContext.EMPTY
    ): ActionPlan
}
