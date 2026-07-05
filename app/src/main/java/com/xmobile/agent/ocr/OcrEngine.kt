package com.xmobile.agent.ocr

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * 本地离线 OCR 引擎（PaddleOCR-Lite + libNative.so）。
 */
class OcrEngine(private val context: Context) {

    companion object {
        private const val TAG = "OcrEngine"
        private const val MODELS_ASSET_DIR = "models"
        private const val DICT_FILE = "ppocr_keys.txt"
    }

    private var initialized = false
    private var predictor: OCRPredictorNative? = null
    private val wordLabels = mutableListOf<String>()

    /** 裁剪区域：null 表示全屏 */
    var cropRegion: android.graphics.Rect? = null

    suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        if (initialized) return@withContext true
        try {
            val modelDir = copyModelsFromAssets()
            if (!loadLabels(modelDir)) {
                Log.e(TAG, "Failed to load dictionary")
                return@withContext false
            }
            val config = OCRPredictorNative.Config(
                useOpencl = 0,
                cpuThreadNum = 2,
                cpuPower = "LITE_POWER_HIGH",
                detModelFilename = "$modelDir/det_db.nb",
                recModelFilename = "$modelDir/rec_crnn.nb",
                clsModelFilename = ""  // det+rec 模式，不加载 cls
            )
            predictor = OCRPredictorNative(config)
            if (!predictor!!.isReady()) {
                Log.e(TAG, "OCR native predictor not ready")
                predictor?.destroy()
                predictor = null
                return@withContext false
            }
            initialized = true
            Log.i(TAG, "PaddleOCR initialized, modelDir=$modelDir")
            true
        } catch (e: Exception) {
            Log.e(TAG, "OCR init failed", e)
            false
        }
    }

    suspend fun recognize(bitmap: Bitmap): OcrResult = withContext(Dispatchers.Default) {
        val start = System.currentTimeMillis()
        val input = preprocessBitmap(bitmap)
        val pred = predictor

        val blocks = if (pred != null && initialized) {
            val results = pred.runImage(input, maxSizeLen = 960, runDet = 1, runCls = 0, runRec = 1)
            results.mapNotNull { model -> toTextBlock(model) }
                .let { offsetBlocksIfCropped(it) }
        } else {
            emptyList()
        }

        val elapsed = System.currentTimeMillis() - start
        Log.d(TAG, "OCR found ${blocks.size} blocks in ${elapsed}ms")
        OcrResult(blocks, elapsed)
    }

    fun matchTarget(ocrResult: OcrResult, keyword: String): OcrTextBlock? {
        return ocrResult.findBestByKeyword(keyword)
    }

    fun release() {
        predictor?.destroy()
        predictor = null
        initialized = false
    }

    private fun toTextBlock(model: OcrResultModel): OcrTextBlock? {
        val text = buildLabel(model.wordIndex)
        if (text.isBlank()) return null
        val rect = model.boundingRect()
        return OcrTextBlock(
            text = text,
            left = rect.left,
            top = rect.top,
            right = rect.right,
            bottom = rect.bottom,
            confidence = model.confidence
        )
    }

    private fun buildLabel(wordIndex: List<Int>): String {
        val sb = StringBuilder()
        for (index in wordIndex) {
            if (index in wordLabels.indices) {
                sb.append(wordLabels[index])
            }
        }
        return sb.toString()
    }

    private fun preprocessBitmap(source: Bitmap): Bitmap {
        val cropped = cropRegion?.let { region ->
            val safeLeft = region.left.coerceIn(0, source.width - 1)
            val safeTop = region.top.coerceIn(0, source.height - 1)
            val safeRight = region.right.coerceIn(safeLeft + 1, source.width)
            val safeBottom = region.bottom.coerceIn(safeTop + 1, source.height)
            Bitmap.createBitmap(source, safeLeft, safeTop, safeRight - safeLeft, safeBottom - safeTop)
        } ?: source
        return cropped.copy(Bitmap.Config.ARGB_8888, false)
    }

    private fun offsetBlocksIfCropped(blocks: List<OcrTextBlock>): List<OcrTextBlock> {
        val region = cropRegion ?: return blocks
        return blocks.map { block ->
            block.copy(
                left = block.left + region.left,
                top = block.top + region.top,
                right = block.right + region.left,
                bottom = block.bottom + region.top
            )
        }
    }

    private fun copyModelsFromAssets(): String {
        val destDir = File(context.filesDir, "paddle_models")
        // 清除旧模型缓存，避免版本不兼容
        if (destDir.exists()) {
            destDir.listFiles()?.forEach { it.delete() }
        } else {
            destDir.mkdirs()
        }
        val assetManager = context.assets
        val files = assetManager.list(MODELS_ASSET_DIR) ?: emptyArray()
        for (fileName in files) {
            if (fileName.endsWith(".md")) continue
            val destFile = File(destDir, fileName)
            // 始终覆盖 .nb 模型，避免旧版缓存导致 PaddleLite 算子不兼容
            if (fileName.endsWith(".nb") || !destFile.exists()) {
                assetManager.open("$MODELS_ASSET_DIR/$fileName").use { input ->
                    FileOutputStream(destFile).use { output -> input.copyTo(output) }
                }
            }
        }
        return destDir.absolutePath
    }

    private fun loadLabels(modelDir: String): Boolean {
        wordLabels.clear()
        wordLabels.add("black")
        return try {
            val dictFile = File(modelDir, DICT_FILE)
            if (!dictFile.exists()) return false
            dictFile.readLines().forEach { line ->
                if (line.isNotEmpty()) wordLabels.add(line)
            }
            wordLabels.add(" ")
            Log.i(TAG, "Dictionary loaded: ${wordLabels.size} entries")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Load dictionary failed", e)
            false
        }
    }
}
