package com.xmobile.agent.ocr

/**
 * OCR 识别结果：文字内容 + 屏幕矩形坐标
 */
data class OcrTextBlock(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val confidence: Float = 1.0f
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    /**
     * 桌面布局：图标在 App 名称文字上方。
     * 根据 OCR 文字框估算图标中心坐标，用于点击图标而非文字。
     */
    fun launcherIconTapPoint(screenHeight: Int): Pair<Int, Int> {
        val labelHeight = (bottom - top).coerceAtLeast(20)
        val iconSize = (labelHeight * 2.8).toInt().coerceIn(72, screenHeight / 8)
        val gap = (labelHeight * 0.4).toInt().coerceIn(6, 24)
        val tapX = centerX
        val tapY = (top - gap - iconSize / 2).coerceAtLeast(iconSize / 2 + 8)
        return tapX to tapY
    }

    fun containsKeyword(keyword: String, fuzzy: Boolean = true): Boolean {
        val normalizedText = text.replace(" ", "")
        val normalizedKeyword = keyword.replace(" ", "")
        return if (fuzzy) {
            normalizedText.contains(normalizedKeyword) || normalizedKeyword.contains(normalizedText)
        } else {
            normalizedText == normalizedKeyword
        }
    }
}

data class OcrResult(
    val blocks: List<OcrTextBlock>,
    val elapsedMs: Long = 0
) {
    fun findByKeyword(keyword: String): OcrTextBlock? {
        return findBestByKeyword(keyword)
    }

    fun findAllByKeyword(keyword: String): List<OcrTextBlock> {
        return blocks.filter { it.containsKeyword(keyword) }
    }

    /**
     * 最佳匹配：精确 > 短文本 > 模糊；可排除易混淆的长标签。
     */
    fun findBestByKeyword(keyword: String, excludeLabels: List<String> = emptyList()): OcrTextBlock? {
        val excludes = excludeLabels.ifEmpty { OcrKeywordMatcher.exclusionsFor(keyword) }
        return blocks
            .filter { !OcrKeywordMatcher.isExcluded(it.text, keyword, excludes) }
            .mapNotNull { block ->
                val s = OcrKeywordMatcher.score(block.text, keyword)
                if (s > 0) block to s else null
            }
            .maxWithOrNull(compareBy({ it.second }, { -OcrKeywordMatcher.normalize(it.first.text).length }))
            ?.first
    }
}
