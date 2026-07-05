package com.xmobile.agent.planner

import com.xmobile.agent.ocr.OcrTextBlock

/**
 * 规划上下文：当前屏幕 OCR 摘要，供 LLM 更准确拆解任务。
 */
data class PlanningContext(
    val screenLabels: List<String> = emptyList()
) {
    fun isEmpty(): Boolean = screenLabels.isEmpty()

    /** 压缩为 prompt 片段，限制长度以加快 prefill */
    fun toPromptSnippet(maxLabels: Int = 20): String {
        if (screenLabels.isEmpty()) return ""
        val labels = screenLabels.take(maxLabels).joinToString("|")
        return "\n屏:$labels"
    }

    companion object {
        val EMPTY = PlanningContext()

        fun fromOcrBlocks(
            blocks: List<OcrTextBlock>,
            instruction: String = "",
            maxLabels: Int = 20
        ): PlanningContext {
            val allLabels = blocks
                .map { it.text.trim() }
                .filter { it.isNotEmpty() }
                .distinct()

            val filtered = if (instruction.isBlank()) {
                allLabels
            } else {
                filterRelevantLabels(allLabels, instruction)
            }

            return PlanningContext(filtered.take(maxLabels))
        }

        /**
         * 只保留与指令相关的屏幕文字 + 短标签，减少 prompt token。
         */
        private fun filterRelevantLabels(labels: List<String>, instruction: String): List<String> {
            val keywords = extractInstructionKeywords(instruction)

            val relevant = labels.filter { label ->
                val t = label.replace(" ", "")
                keywords.any { kw -> t.contains(kw, ignoreCase = true) || kw.contains(t, ignoreCase = true) } ||
                    t.length <= 4
            }

            return if (relevant.isEmpty()) labels.take(15) else relevant
        }

        private fun extractInstructionKeywords(instruction: String): List<String> {
            val keywords = mutableListOf<String>()
            val patterns = listOf(
                Regex("(?:打开|启动|open|launch)\\s*(\\S+)"),
                Regex("(?:点击|点|按|tap|click)\\s*(\\S+)"),
                Regex("(?:搜索|搜|search)\\s*(.+)"),
                Regex("(?:输入|input)\\s*(\\S+)")
            )
            for (pattern in patterns) {
                pattern.findAll(instruction).forEach { m ->
                    keywords.add(m.groupValues[1].trim().trim('"', '「', '」', '\''))
                }
            }
            // 常见 App 名兜底
            listOf("微信", "支付宝", "淘宝", "抖音", "百度", "设置", "Chrome", "WeChat")
                .filter { instruction.contains(it, ignoreCase = true) }
                .forEach { keywords.add(it) }
            return keywords.filter { it.length >= 2 }.distinct()
        }
    }
}
