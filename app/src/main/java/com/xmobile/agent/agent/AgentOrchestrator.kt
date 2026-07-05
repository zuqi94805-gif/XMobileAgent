package com.xmobile.agent.agent

import android.content.Context
import android.util.Log
import com.xmobile.agent.capture.ScreenCaptureManager
import com.xmobile.agent.executor.ActionExecutor
import com.xmobile.agent.executor.AdbKeyManager
import com.xmobile.agent.executor.AdbSocketClient
import com.xmobile.agent.ocr.OcrEngine
import com.xmobile.agent.planner.AgentAction
import com.xmobile.agent.planner.LocalLlmPlanner
import com.xmobile.agent.planner.PlanningContext
import com.xmobile.agent.util.AgentExecutionNotifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Agent 编排器：完整闭环 + 并行初始化
 */
class AgentOrchestrator(
    context: Context,
    private val adbHost: String = "127.0.0.1",
    private val adbPort: Int = 5555,
    private val planner: LocalLlmPlanner,
    private val executionNotifier: AgentExecutionNotifier? = null,
    private val onLog: (String) -> Unit = {},
    private val onBeforeExecute: suspend () -> Unit = {}
) {
    companion object {
        private const val TAG = "AgentOrchestrator"
        private const val MAX_TASK_RETRY = 2
        private const val POST_ACTION_DELAY_MS = 500L
    }

    private val appContext = context.applicationContext
    private val captureManager = ScreenCaptureManager.getInstance(appContext)
    private val ocrEngine = OcrEngine(appContext)
    private val adbCrypto = AdbKeyManager.loadOrCreate(appContext)
    private val adbClient = AdbSocketClient(adbHost, adbPort, adbCrypto)

    private lateinit var executor: ActionExecutor

    @Volatile
    private var running = false

    val isRunning: Boolean get() = running

    suspend fun runTask(instruction: String): AgentResult = withContext(Dispatchers.IO) {
        if (running) return@withContext AgentResult(false, "Task already running")
        running = true

        try {
            executionNotifier?.start(instruction)
            log("═══ 任务开始 ═══")
            log("指令: $instruction")
            log("ADB: $adbHost:$adbPort")

            if (!captureManager.isCapturing) {
                val msg = "截屏 Service 未启动，请先授权录屏"
                executionNotifier?.finish(false, msg)
                return@withContext AgentResult(false, msg)
            }

            if (!ocrEngine.initialize()) {
                val msg = "OCR 初始化失败，请查看 logcat 中 OcrEngine 日志"
                executionNotifier?.finish(false, msg)
                return@withContext AgentResult(false, msg)
            }

            // 并行：ADB 连接 + 屏幕 OCR 上下文
            val (adbOk, planningContext) = coroutineScope {
                val adbDeferred = async { connectAdb() }
                val ctxDeferred = async { capturePlanningContext(instruction) }
                adbDeferred.await() to ctxDeferred.await()
            }

            if (!adbOk) {
                val msg = "ADB 连接失败 ($adbHost:$adbPort)"
                executionNotifier?.finish(false, msg)
                log("  排查: 1) PC 执行 adb tcpip 5555  2) 主机填 127.0.0.1  3) 弹窗点允许  4) push adbkey")
                return@withContext AgentResult(
                    false,
                    "$msg。请确认 adb tcpip 5555 已执行，主机 127.0.0.1，" +
                        "首次请在弹窗点「允许 USB 调试」。"
                )
            }

            if (planningContext.screenLabels.isNotEmpty()) {
                log("屏幕识别 ${planningContext.screenLabels.size} 个相关文字")
            }

            executor = ActionExecutor(adbClient, ocrEngine, captureManager, ::log)

            log("正在规划任务…")
            var plan = planner.plan(instruction, planningContext)
            log("规划完成 (${plan.source}): ${plan.actions.size} 步")

            log("切到后台继续执行…")
            onBeforeExecute()
            delay(800)

            var retryCount = 0
            var lastError: String? = null
            val completedActions = mutableListOf<AgentAction>()

            while (retryCount <= MAX_TASK_RETRY) {
                if (retryCount > 0) {
                    log("── 反思重试 #$retryCount ──")
                    val ctx = capturePlanningContext(instruction)
                    plan = planner.plan(instruction, ctx)
                    completedActions.clear()
                    delay(1000)
                }

                var stepIndex = 0
                var taskSuccess = true
                val actionQueue = plan.actions.toMutableList()

                while (actionQueue.isNotEmpty()) {
                    val action = actionQueue.removeAt(0)
                    if (action.params["optional"] == "true") continue

                    stepIndex++
                    log("[$stepIndex] ${action.description}")

                    val result = executor.execute(action)
                    if (!result.success) {
                        log("  ✗ ${result.message}")
                        taskSuccess = false
                        lastError = result.message
                        completedActions.add(action)

                        if (planner.isLlmReady) {
                            val ctx = capturePlanningContext(instruction)
                            val replan = planner.replanRemaining(
                                instruction, completedActions, result.message, ctx
                            )
                            if (replan != null && replan.actions.isNotEmpty()) {
                                log("  ↻ ReAct 重规划 ${replan.actions.size} 步")
                                actionQueue.addAll(0, replan.actions)
                                taskSuccess = true
                                continue
                            }
                        }
                        break
                    } else {
                        log("  ✓ ${result.message}")
                        completedActions.add(action)
                    }
                    delay(POST_ACTION_DELAY_MS)
                }

                if (taskSuccess) {
                    log("═══ 任务完成 ═══")
                    executionNotifier?.finish(true, "任务完成")
                    return@withContext AgentResult(true, "Task completed successfully")
                }

                retryCount++
            }

            log("═══ 任务失败 ═══")
            executionNotifier?.finish(false, lastError ?: "任务失败")
            AgentResult(false, lastError ?: "Task failed after retries")

        } catch (e: Exception) {
            Log.e(TAG, "Task error", e)
            log("异常: ${e.message}")
            executionNotifier?.finish(false, e.message ?: "未知异常")
            AgentResult(false, e.message ?: "Unknown error")
        } finally {
            adbClient.disconnect()
            running = false
        }
    }

    private suspend fun connectAdb(): Boolean {
        if (planner.isLlmReady) {
            log("本地 LLM 已就绪")
        } else {
            log("本地 LLM 不可用，使用规则引擎规划")
        }
        log("连接无线 ADB ($adbHost:$adbPort)…")
        val ok = adbClient.connect()
        if (ok) log("ADB 已连接 ✓")
        return ok
    }

    private suspend fun capturePlanningContext(instruction: String): PlanningContext {
        val bitmap = captureManager.captureFrame() ?: return PlanningContext.EMPTY
        val ocrResult = ocrEngine.recognize(bitmap)
        return PlanningContext.fromOcrBlocks(ocrResult.blocks, instruction)
    }

    fun release() {
        ocrEngine.release()
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        onLog(msg)
        executionNotifier?.update(msg)
    }
}

data class AgentResult(
    val success: Boolean,
    val message: String
)
