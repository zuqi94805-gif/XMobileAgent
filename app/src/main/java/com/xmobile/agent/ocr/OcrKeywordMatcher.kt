package com.xmobile.agent.ocr

/**
 * OCR 关键字匹配：优先精确匹配，避免「百度」误点「百度地图」。
 */
object OcrKeywordMatcher {

    val EXCLUDE_WHEN_SHORT = mapOf(
        "百度" to listOf("百度地图", "百度网盘", "百度贴吧", "百度翻译", "百度文库", "百度糯米"),
        "baidu" to listOf("百度地图", "百度网盘", "Baidu Map", "Baidu Netdisk"),
        "阿里" to listOf("阿里云", "支付宝", "阿里旺旺", "阿里巴巴", "淘宝"),
        "alibaba" to listOf("阿里云", "支付宝", "淘宝"),
        "腾讯" to listOf("腾讯视频", "腾讯会议", "腾讯地图", "腾讯文档", "QQ"),
        "tencent" to listOf("腾讯视频", "腾讯会议", "WeChat"),
        "字节" to listOf("抖音", "今日头条", "西瓜视频", "剪映"),
        "华为" to listOf("华为商城", "华为运动健康", "华为云"),
        "小米" to listOf("小米商城", "小米运动", "小米云"),
        "网易" to listOf("网易云音乐", "网易邮箱", "网易新闻"),
        "京东" to listOf("京东金融", "京东到家"),
        "美团" to listOf("美团外卖", "美团优选"),
        "拼多多" to listOf("多多买菜"),
        "微信" to listOf("微信支付", "微信小程序"),
        "wechat" to listOf("WeChat Pay", "Weixin")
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
