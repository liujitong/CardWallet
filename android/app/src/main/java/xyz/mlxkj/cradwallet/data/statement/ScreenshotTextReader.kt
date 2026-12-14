package xyz.mlxkj.cradwallet.data.statement

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.net.Uri
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 把一张截图读成文本行。
 *
 * 用的是 **ML Kit 的中文文字识别（捆绑版）**：模型随 APK 一起安装，
 * **识别完全在本机完成，截图不会被上传到任何地方**——这一点对银行截图尤其重要，
 * 界面上也向用户明说了。
 *
 * 之所以要新增这个依赖：项目此前连网络库都刻意只用 JDK 自带的，没有任何识别能力，
 * 而「从截图读余额」绕不开 OCR。这也是本应用唯一一个第三方识别库。
 */
@Singleton
class ScreenshotTextReader @Inject constructor(
    @param:ApplicationContext private val context: Context
) {

    /**
     * 读图 → 识别 → 按视觉行返回文本。
     *
     * 失败时**抛异常**，不返回空列表：调用方要能区分「图里没有文字」和「识别压根没跑起来」，
     * 后者必须让用户看到一句明确的错误，而不是一片空白。
     */
    suspend fun readLines(uri: Uri): List<String> = withContext(Dispatchers.IO) {
        // 每次用完就关：这是一个由用户主动触发的低频操作，没必要长期占着识别器。
        val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        try {
            val image = InputImage.fromFilePath(context, uri)
            recognizer.process(image).awaitTask().orderedLines()
        } finally {
            recognizer.close()
        }
    }

    /**
     * 同一张图的候选识别结果：原图优先，另附一份放大并增强对比度的本地版本。
     * 云闪付的 0.00/0.04 使用很浅的灰色，小字在部分设备上会被中文模型直接漏掉。
     */
    suspend fun readCandidates(uri: Uri): List<List<String>> = withContext(Dispatchers.IO) {
        val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        try {
            val original = InputImage.fromFilePath(context, uri)
            val first = recognizer.process(original).awaitTask().orderedLines()
            val bitmap = context.contentResolver.openInputStream(uri)?.use(BitmapFactory::decodeStream)
                ?: return@withContext listOf(first)
            val candidates = mutableListOf(first)
            // 长截图会被识别器整体缩小，小号浅灰数字随之丢失。使用 30% 重叠纵向切片，
            // 保证跨切片边界的卡片至少会完整落在其中一片里。
            val tileHeight = minOf(bitmap.height, (bitmap.width * 1.35f).toInt())
            val step = maxOf(1, (tileHeight * 0.7f).toInt())
            var top = 0
            while (top < bitmap.height) {
                val height = minOf(tileHeight, bitmap.height - top)
                val tile = Bitmap.createBitmap(bitmap, 0, top, bitmap.width, height)
                val enhanced = enhanceForSmallGrayText(tile)
                candidates += recognizer.process(InputImage.fromBitmap(enhanced, 0)).awaitTask().orderedLines()
                enhanced.recycle()
                tile.recycle()
                if (top + height >= bitmap.height) break
                top += step
            }
            bitmap.recycle()
            candidates
        } finally {
            recognizer.close()
        }
    }

    private fun enhanceForSmallGrayText(source: Bitmap): Bitmap {
        val scale = if (source.width < 1400) 1.6f else 1.25f
        val target = Bitmap.createBitmap(
            (source.width * scale).toInt(), (source.height * scale).toInt(), Bitmap.Config.ARGB_8888
        )
        val contrast = 1.65f
        val translate = (-0.5f * contrast + 0.5f) * 255f
        val matrix = ColorMatrix().apply {
            setSaturation(0f)
            postConcat(ColorMatrix(floatArrayOf(
                contrast, 0f, 0f, 0f, translate,
                0f, contrast, 0f, 0f, translate,
                0f, 0f, contrast, 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )))
        }
        Canvas(target).drawBitmap(
            source, null, android.graphics.Rect(0, 0, target.width, target.height),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(matrix)
            }
        )
        return target
    }
}

/** ML Kit 的 block 列表不承诺阅读顺序；按识别框恢复从上到下、从左到右。 */
private fun com.google.mlkit.vision.text.Text.orderedLines(): List<String> = textBlocks
    .flatMap { it.lines }
    .sortedWith(compareBy({ it.boundingBox?.top ?: Int.MAX_VALUE }, { it.boundingBox?.left ?: Int.MAX_VALUE }))
    .map { it.text }

/**
 * 把 Play Services 的 `Task` 接进协程。
 *
 * 不用 `kotlinx-coroutines-play-services` 的 `await()`：为了一个调用点多引入一个依赖不值得，
 * 这个几十行的适配器更符合本项目「只加必要的依赖」的既有取向。
 */
private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { value -> if (cont.isActive) cont.resume(value) }
    addOnFailureListener { error -> if (cont.isActive) cont.resumeWithException(error) }
    addOnCanceledListener { cont.cancel() }
}
