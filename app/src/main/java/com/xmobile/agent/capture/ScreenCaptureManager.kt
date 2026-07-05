package com.xmobile.agent.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.projection.MediaProjectionManager
import android.util.Log
import androidx.activity.result.ActivityResultLauncher

/**
 * 屏幕截屏管理器：封装 MediaProjection 权限申请与 Service 生命周期。
 *
 * 技术原理：前台 Service + MediaProjection + VirtualDisplay + ImageReader
 * 全程纯本地，不联网。
 */
class ScreenCaptureManager(private val context: Context) {

    companion object {
        private const val TAG = "ScreenCaptureManager"
        const val REQUEST_MEDIA_PROJECTION = 1001

        @Volatile
        private var instance: ScreenCaptureManager? = null

        fun getInstance(context: Context): ScreenCaptureManager {
            return instance ?: synchronized(this) {
                instance ?: ScreenCaptureManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val projectionManager: MediaProjectionManager by lazy {
        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    private var captureActive = false

    val isCapturing: Boolean get() = captureActive

    /** 注册 Activity Result Launcher 用于申请录屏权限 */
    fun createProjectionLauncher(
        activity: Activity,
        onGranted: (resultCode: Int, data: Intent) -> Unit,
        onDenied: () -> Unit
    ): ActivityResultLauncher<Intent> {
        return (activity as androidx.activity.ComponentActivity).registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                onGranted(result.resultCode, result.data!!)
            } else {
                Log.w(TAG, "MediaProjection permission denied")
                onDenied()
            }
        }
    }

    fun createProjectionIntent(): Intent {
        return projectionManager.createScreenCaptureIntent()
    }

    /**
     * 启动前台截屏 Service。
     * 用户必须手动授权录屏权限，无法静默后台截屏。
     */
    fun startCapture(resultCode: Int, data: Intent) {
        val serviceIntent = ScreenCaptureService.createStartIntent(context, resultCode, data)
        context.startForegroundService(serviceIntent)
        captureActive = true
        Log.i(TAG, "Screen capture started")
    }

    fun stopCapture() {
        context.startService(ScreenCaptureService.createStopIntent(context))
        captureActive = false
        Log.i(TAG, "Screen capture stopped")
    }

    /**
     * 获取当前屏幕帧 Bitmap。
     * @return 全屏位图，Service 未就绪时返回 null
     */
    suspend fun captureFrame(): Bitmap? {
        return ScreenCaptureService.captureCurrentFrame()
    }
}
