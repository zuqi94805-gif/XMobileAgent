package com.xmobile.agent.ocr

/**
 * OCR 关键字匹配：优先精确匹配，避免「百度」误点「百度地图」。
 */
object OcrKeywordMatcher {

    /**
     * 短名称 → 需排除的更长 OCR 标签（用户未明确说全名时）。
     * 例：找「百度」时跳过「百度地图」「百度网盘」。
     */
    val EXCLUDE_WHEN_SHORT = mapOf(
        "百度" to listOf("百度地图", "百度网盘", "百度贴吧", "百度翻译"),
        "baidu" to listOf("百度地图", "百度网盘", "Baidu Map"),
        "阿里" to listOf("阿里云", "支付宝", "阿里旺旺"),
        "腾讯" to listOf("腾讯视频", "腾讯会议", "腾讯地图")
    )

    fun exclusionsFor(keyword: String): List<String> {
        EXCLUDE_WHEN_SHORT.entries
            .firstOrNull { keyword.contains(it.key, ignoreCase = true) }
            ?.let { return it.value }
        return emptyList()
    }

    fun normalize(text: String): String = text.replace(" ", "").trim()

    fun score(text: String, keyword: String): Int {
        val t = normalize(text)
        val k = normalize(keyword)
        if (t.isEmpty() || k.isEmpty()) return 0
        return when {
            t == k -> 1000
            t.equals(k, ignoreCase = true) -> 950
            // 「百度地图」相对「百度」降权
            t.startsWith(k) && t.length > k.length -> 400 - (t.length - k.length) * 25
            t.contains(k) -> 250 - (t.length - k.length) * 15
            k.contains(t) && t.length >= 2 -> 80
            else -> 0
        }
    }

    fun isExcluded(text: String, keyword: String, excludeLabels: List<String>): Boolean {
        val t = normalize(text)
        val k = normalize(keyword)
        for (label in excludeLabels) {
            val ex = normalize(label)
            if (t == ex || (t.contains(ex) && t != k && t.length > k.length)) {
                return true
            }
        }
        return false
    }
}
