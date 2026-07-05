package com.xmobile.agent.executor

import com.xmobile.agent.capture.ScreenCaptureManager
import com.xmobile.agent.ocr.OcrEngine
import com.xmobile.agent.ocr.OcrResult
import com.xmobile.agent.ocr.OcrTextBlock
import com.xmobile.agent.planner.ActionType
import com.xmobile.agent.planner.AgentAction
import kotlinx.coroutines.delay

/**
 * 动作执行器：根据 AgentAction 类型，调用 ADB 或 OCR 完成操作。
 */
class ActionExecutor(
    private val adbClient: AdbSocketClient,
    private val ocrEngine: OcrEngine,
    private val captureManager: ScreenCaptureManager,
    private val logger: (String) -> Unit
) {
    companion object {
        private const val TAG = "ActionExecutor"
        private const val MAX_OCR_RETRY = 3
        private const val MAX_LAUNCHER_PAGES = 6
        private const val PAGE_SWIPE_DELAY_MS = 700L

        /** App 名称 → OCR 搜索关键词（含中英文别名） */
        val APP_SEARCH_ALIASES = mapOf(
            "微信" to listOf("微信", "WeChat", "Weixin"),
            "wechat" to listOf("微信", "WeChat", "Weixin"),
            "支付宝" to listOf("支付宝", "Alipay"),
            "alipay" to listOf("支付宝", "Alipay"),
            "淘宝" to listOf("淘宝", "Taobao"),
            "taobao" to listOf("淘宝", "Taobao"),
            "抖音" to listOf("抖音", "TikTok", "Douyin"),
            "douyin" to listOf("抖音", "TikTok"),
            "设置" to listOf("设置", "Settings"),
            "settings" to listOf("设置", "Settings"),
            "浏览器" to listOf("浏览器", "Chrome", "Internet"),
            "chrome" to listOf("Chrome", "浏览器"),
            "百度" to listOf("百度", "Baidu"),
            "baidu" to listOf("百度", "Baidu"),
            "京东" to listOf("京东", "JD"),
            "美团" to listOf("美团", "Meituan"),
            "拼多多" to listOf("拼多多", "Pinduoduo"),
            "qq" to listOf("QQ"),
            "微博" to listOf("微博", "Weibo"),
            "weibo" to listOf("微博", "Weibo"),
            "小红书" to listOf("小红书", "RED"),
            "bilibili" to listOf("哔哩哔哩", "Bilibili", "B站"),
            "哔哩" to listOf("哔哩哔哩", "Bilibili"),
            "网易云" to listOf("网易云音乐", "NetEase Cloud Music"),
            "地图" to listOf("地图", "Maps", "高德地图", "百度地图"),
            "相机" to listOf("相机", "Camera"),
            "相册" to listOf("相册", "Gallery", "图库"),
            "日历" to listOf("日历", "Calendar"),
            "时钟" to listOf("时钟", "Clock", "闹钟"),
            "邮件" to listOf("邮件", "Email", "Gmail", "邮箱"),
            "音乐" to listOf("音乐", "Music")
        )

        val APP_SEARCH_EXCLUDES = mapOf(
            "百度" to listOf("百度地图", "百度网盘", "百度贴吧", "百度翻译"),
            "baidu" to listOf("百度地图", "百度网盘", "Baidu Map"),
            "阿里" to listOf("阿里云", "支付宝"),
            "腾讯" to listOf("腾讯视频", "腾讯会议", "腾讯地图"),
            "字节" to listOf("抖音", "今日头条"),
            "华为" to listOf("华为商城", "华为运动健康"),
            "小米" to listOf("小米商城", "小米运动"),
            "微信" to listOf("微信支付"),
            "地图" to listOf("百度地图", "腾讯地图", "高德地图")
        )
    }

    suspend fun execute(action: AgentAction): ExecuteResult {
        logger("▶ ${action.description.ifEmpty { action.type.name }}")

        return when (action.type) {
            ActionType.LAUNCH_APP -> {
                val appName = action.appName
                    ?: return ExecuteResult(false, "Missing app name")
                findAndTapAppByOcr(appName)
            }

            ActionType.TAP_OCR -> {
                val keyword = action.keyword
                    ?: return ExecuteResult(false, "Missing OCR keyword")
                val optional = action.params["optional"] == "true"
                tapByOcr(keyword, optional)
            }

            ActionType.TAP_COORD -> {
                val x = action.x ?: return ExecuteResult(false, "Missing x")
                val y = action.y ?: return ExecuteResult(false, "Missing y")
                val result = adbClient.tap(x, y)
                ExecuteResult(result.success, "tap ($x, $y)")
            }

            ActionType.SWIPE -> {
                val x1 = action.x1 ?: return ExecuteResult(false, "Missing x1")
                val y1 = action.y1 ?: return ExecuteResult(false, "Missing y1")
                val x2 = action.x2 ?: return ExecuteResult(false, "Missing x2")
                val y2 = action.y2 ?: return ExecuteResult(false, "Missing y2")
                val result = adbClient.swipe(x1, y1, x2, y2)
                ExecuteResult(result.success, "swipe ($x1,$y1)->($x2,$y2)")
            }

            ActionType.INPUT_TEXT -> {
                val text = action.text ?: return ExecuteResult(false, "Missing text")
                val result = adbClient.inputText(text)
                ExecuteResult(result.success, "input: $text")
            }

            ActionType.KEY_BACK -> {
                val result = adbClient.keyBack()
                ExecuteResult(result.success, "key back")
            }

            ActionType.WAIT -> {
                delay(action.waitMs)
                ExecuteResult(true, "wait ${action.waitMs}ms")
            }

            ActionType.SCREENSHOT_VERIFY -> {
                val keyword = action.verifyKeyword ?: return ExecuteResult(false, "Missing verify keyword")
                verifyScreen(keyword)
            }
        }
    }

    /**
     * 回到桌面，OCR 识别 App 名称并点击；当前页未找到则左右滑动翻页继续找。
     */
    private suspend fun findAndTapAppByOcr(appName: String): ExecuteResult {
        val keywords = buildAppSearchKeywords(appName)
        logger("  回到桌面，OCR 查找「$appName」(关键词: ${keywords.joinToString()})")

        adbClient.keyHome()
        delay(600)

        // 先向左翻页搜索
        repeat(MAX_LAUNCHER_PAGES) { page ->
            logger("  搜索桌面第 ${page + 1} 页…")
            val target = scanScreenForApp(keywords)
            if (target != null) {
                return tapAppIcon(target, appName)
            }
            if (page < MAX_LAUNCHER_PAGES - 1) {
                swipeLauncherPage(left = true)
                delay(PAGE_SWIPE_DELAY_MS)
            }
        }

        // 向左未找到，回到起点再向右翻页
        logger("  向左未找到，尝试向右翻页…")
        repeat(MAX_LAUNCHER_PAGES) {
            swipeLauncherPage(left = false)
            delay(PAGE_SWIPE_DELAY_MS)
        }
        repeat(MAX_LAUNCHER_PAGES) { page ->
            logger("  向右搜索第 ${page + 1} 页…")
            val target = scanScreenForApp(keywords)
            if (target != null) {
                return tapAppIcon(target, appName)
            }
            if (page < MAX_LAUNCHER_PAGES - 1) {
                swipeLauncherPage(left = true)
                delay(PAGE_SWIPE_DELAY_MS)
            }
        }

        return ExecuteResult(false, "桌面未找到 App「$appName」，已搜索 ${MAX_LAUNCHER_PAGES * 2} 页")
    }

    private suspend fun scanScreenForApp(keywords: List<String>): OcrTextBlock? {
        val bitmap = captureManager.captureFrame() ?: return null
        val ocrResult = ocrEngine.recognize(bitmap)
        logOcrElements(ocrResult, keywords.firstOrNull())
        for (keyword in keywords) {
            val excludes = APP_SEARCH_EXCLUDES.entries
                .firstOrNull { keyword.contains(it.key, ignoreCase = true) }
                ?.value ?: emptyList()
            ocrResult.findBestByKeyword(keyword, excludes)?.let { return it }
        }
        return null
    }

    private suspend fun tapAppIcon(labelBlock: OcrTextBlock, appName: String): ExecuteResult {
        val bitmap = captureManager.captureFrame()
        val screenH = bitmap?.height ?: 2400
        val (tapX, tapY) = labelBlock.launcherIconTapPoint(screenH)
        logger(
            "  找到「${labelBlock.text}」文字@(${labelBlock.centerX},${labelBlock.centerY})" +
                " → 点击图标@($tapX, $tapY)"
        )
        val result = adbClient.tap(tapX, tapY)
        return ExecuteResult(
            result.success,
            "打开「$appName」via 图标点击 ($tapX, $tapY)"
        )
    }

    private suspend fun swipeLauncherPage(left: Boolean) {
        val bitmap = captureManager.captureFrame()
        val w = bitmap?.width ?: 1080
        val h = bitmap?.height ?: 2400
        val y = (h * 0.55).toInt()
        val (x1, x2) = if (left) {
            (w * 0.82).toInt() to (w * 0.18).toInt()
        } else {
            (w * 0.18).toInt() to (w * 0.82).toInt()
        }
        adbClient.swipe(x1, y, x2, y, 350)
    }

    private fun buildAppSearchKeywords(appName: String): List<String> {
        val keywords = linkedSetOf(appName)
        APP_SEARCH_ALIASES.entries
            .filter { appName.contains(it.key, ignoreCase = true) }
            .forEach { keywords.addAll(it.value) }
        return keywords.toList()
    }

    private suspend fun tapByOcr(keyword: String, optional: Boolean): ExecuteResult {
        repeat(MAX_OCR_RETRY) { attempt ->
            val bitmap = captureManager.captureFrame()
            if (bitmap == null) {
                logger("  截屏失败，重试 ${attempt + 1}/$MAX_OCR_RETRY")
                delay(500)
                return@repeat
            }

            logger("  实时 OCR 扫描…")
            val ocrResult = ocrEngine.recognize(bitmap)
            logOcrElements(ocrResult, keyword)

            val target = ocrEngine.matchTarget(ocrResult, keyword)

            if (target != null) {
                logger("  ✓ 匹配「${target.text}」(目标「$keyword」) → (${target.centerX}, ${target.centerY})")
                val result = adbClient.tap(target.centerX, target.centerY)
                return ExecuteResult(result.success, "tap「$keyword」@(${target.centerX}, ${target.centerY})")
            }

            logger("  未找到「$keyword」，重试 ${attempt + 1}/$MAX_OCR_RETRY")
            delay(800)
        }

        return if (optional) {
            ExecuteResult(true, "optional: keyword「$keyword」not found, skipped")
        } else {
            ExecuteResult(false, "OCR 未找到「$keyword」，已重试 $MAX_OCR_RETRY 次")
        }
    }

    /** 输出当前屏幕 OCR 元素列表 */
    private fun logOcrElements(ocrResult: OcrResult, highlightKeyword: String? = null) {
        if (ocrResult.blocks.isEmpty()) {
            logger("  OCR: 屏幕上无文字")
            return
        }
        logger("  OCR: ${ocrResult.blocks.size} 个元素 (${ocrResult.elapsedMs}ms)")
        for (block in ocrResult.blocks.take(25)) {
            val hit = highlightKeyword != null && block.containsKeyword(highlightKeyword)
            val tag = if (hit) " ★" else ""
            logger("    「${block.text}」(${block.centerX},${block.centerY})$tag")
        }
        if (ocrResult.blocks.size > 25) {
            logger("    …还有 ${ocrResult.blocks.size - 25} 个")
        }
    }

    private suspend fun verifyScreen(keyword: String): ExecuteResult {
        val bitmap = captureManager.captureFrame() ?: return ExecuteResult(false, "Capture failed")
        val ocrResult = ocrEngine.recognize(bitmap)
        val found = ocrResult.findByKeyword(keyword)
        return if (found != null) {
            ExecuteResult(true, "Verified: found「$keyword」")
        } else {
            ExecuteResult(false, "Verify failed:「$keyword」not on screen")
        }
    }
}

data class ExecuteResult(
    val success: Boolean,
    val message: String
)
