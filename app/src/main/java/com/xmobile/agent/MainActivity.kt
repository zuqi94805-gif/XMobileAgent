package com.xmobile.agent

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.xmobile.agent.agent.AgentOrchestrator
import com.xmobile.agent.capture.ScreenCaptureManager
import com.xmobile.agent.databinding.ActivityMainBinding
import com.xmobile.agent.ocr.OcrEngine
import com.xmobile.agent.planner.LocalLlmPlanner
import com.xmobile.agent.util.AgentExecutionNotifier
import com.xmobile.agent.util.PermissionHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var captureManager: ScreenCaptureManager
    private var projectionLauncher: androidx.activity.result.ActivityResultLauncher<android.content.Intent>? = null
    private lateinit var executionNotifier: AgentExecutionNotifier

    /** 复用规划器，避免每次任务重复加载模型 */
    private val llmPlanner = LocalLlmPlanner(this)
    private val preloadOcr = OcrEngine(this)
    @Volatile private var preloaded = false
    private val preloadMutex = Mutex()

    private val logBuffer = StringBuilder()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private var pendingTask: String? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingTask?.let { runTaskInternal(it) }
        } else {
            Toast.makeText(this, "未授权通知权限，后台执行时将看不到进度", Toast.LENGTH_LONG).show()
            pendingTask?.let { runTaskInternal(it) }
        }
        pendingTask = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        captureManager = ScreenCaptureManager.getInstance(this)
        executionNotifier = AgentExecutionNotifier(this)

        projectionLauncher = captureManager.createProjectionLauncher(
            activity = this,
            onGranted = { resultCode, data ->
                captureManager.startCapture(resultCode, data)
                onCaptureStarted()
            },
            onDenied = {
                appendLog("录屏权限被拒绝")
                Toast.makeText(this, R.string.permission_projection, Toast.LENGTH_SHORT).show()
            }
        )

        setupButtons()
        appendLog("XMobileAgent 就绪 — 无 Root / 无无障碍 / 纯本地离线")
    }

    override fun onDestroy() {
        super.onDestroy()
        llmPlanner.release()
        preloadOcr.release()
    }

    private fun setupButtons() {
        binding.btnStartCapture.setOnClickListener {
            if (!PermissionHelper.canDrawOverlays(this)) {
                Toast.makeText(this, R.string.permission_overlay, Toast.LENGTH_SHORT).show()
                PermissionHelper.requestOverlayPermission(this)
                return@setOnClickListener
            }
            projectionLauncher?.launch(captureManager.createProjectionIntent())
        }

        binding.btnStopCapture.setOnClickListener {
            captureManager.stopCapture()
            executionNotifier.cancel()
            binding.btnStartCapture.isEnabled = true
            binding.btnStopCapture.isEnabled = false
            binding.btnRunTask.isEnabled = false
            binding.tvStatus.text = getString(R.string.status_idle)
            appendLog("截屏已停止")
        }

        binding.btnRunTask.setOnClickListener {
            val task = binding.etTask.text?.toString()?.trim()
            if (task.isNullOrEmpty()) {
                Toast.makeText(this, "请输入任务指令", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !PermissionHelper.canPostNotifications(this)
            ) {
                pendingTask = task
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return@setOnClickListener
            }

            runTaskInternal(task)
        }
    }

    private fun runTaskInternal(task: String) {
        val host = binding.etAdbHost.text?.toString()?.trim() ?: "127.0.0.1"
        val port = binding.etAdbPort.text?.toString()?.toIntOrNull() ?: 5555

        binding.btnRunTask.isEnabled = false
        binding.tvStatus.text = getString(R.string.status_running)

        lifecycleScope.launch {
            try {
                // 确保预加载完成
                if (!preloaded) preloadEngines()

                val orchestrator = AgentOrchestrator(
                    context = this@MainActivity,
                    adbHost = host,
                    adbPort = port,
                    planner = llmPlanner,
                    executionNotifier = executionNotifier,
                    onLog = { msg -> runOnUiThread { appendLog(msg) } },
                    onBeforeExecute = {
                        withContext(Dispatchers.Main) {
                            moveTaskToBack(true)
                        }
                    }
                )

                val result = orchestrator.runTask(task)
                orchestrator.release()

                binding.btnRunTask.isEnabled = true
                binding.tvStatus.text = if (result.success) "完成 ✓" else "失败 ✗"
                appendLog(if (result.success) "任务完成" else "任务失败: ${result.message}")

                Toast.makeText(
                    this@MainActivity,
                    result.message,
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: Exception) {
                binding.btnRunTask.isEnabled = true
                binding.tvStatus.text = "失败 ✗"
                appendLog("未捕获异常: ${e.message}")
                executionNotifier.finish(false, e.message ?: "任务异常")
                Toast.makeText(this@MainActivity, "任务异常: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 录屏授权后立即后台预加载 OCR + LLM + 预热 */
    private fun onCaptureStarted() {
        binding.btnStartCapture.isEnabled = false
        binding.btnStopCapture.isEnabled = true
        binding.btnRunTask.isEnabled = true
        appendLog("MediaProjection 截屏已启动")

        lifecycleScope.launch {
            val bitmap = captureManager.captureFrame()
            if (bitmap != null) {
                binding.ivPreview.setImageBitmap(bitmap)
                appendLog("预览帧: ${bitmap.width}x${bitmap.height}")
            }
            preloadEngines()
        }
    }

    private suspend fun preloadEngines() = preloadMutex.withLock {
        if (preloaded) return
        appendLog("后台预加载 OCR + LLM…")
        val ocrOk = preloadOcr.initialize()
        val llmOk = llmPlanner.initialize()
        if (llmOk) llmPlanner.warmup()
        preloaded = ocrOk
        appendLog(
            when {
                ocrOk && llmOk -> "预加载完成 ✓（OCR + LLM 已预热）"
                ocrOk -> "预加载完成（OCR 就绪，LLM 不可用）"
                else -> "预加载部分失败，首次任务可能较慢"
            }
        )
    }

    private fun appendLog(msg: String) {
        val line = "[${timeFormat.format(Date())}] $msg\n"
        logBuffer.append(line)
        binding.tvLog.text = logBuffer.toString()
        binding.scrollLog.post {
            binding.scrollLog.fullScroll(android.view.View.FOCUS_DOWN)
        }
    }
}
