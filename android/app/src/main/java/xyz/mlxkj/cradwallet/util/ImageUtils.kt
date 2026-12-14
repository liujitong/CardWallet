package xyz.mlxkj.cradwallet.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream

/**
 * 卡面图片处理工具
 *
 * 将原始图片字节压缩降采样到适合卡面显示的尺寸，
 * 避免 OOM 和 SQLite CursorWindow 溢出。
 */
object ImageUtils {

    /** 卡面图片最大边长（像素），卡面实际显示约 600-800px，留余量取 1024 */
    private const val MAX_DIMENSION = 1024

    /** 压缩后最大字节数，留安全余量（SQLite CursorWindow 限制 ~2MB） */
    private const val MAX_BYTES = 500 * 1024 // 500KB

    /**
     * 直接解码的安全阈值。超过此大小的 BLOB 先走降采样再解码，
     * 避免全分辨率解码触发 OOM。
     */
    private const val SAFE_DECODE_THRESHOLD = 2 * 1024 * 1024 // 2MB

    /**
     * 将原始图片字节处理为适合卡面显示的压缩字节。
     * 流程：先解码获取原始尺寸 → 计算 inSampleSize 降采样 → JPEG 压缩。
     *
     * @param rawBytes 原始图片字节（来自 ContentResolver）
     * @return 压缩后的 JPEG 字节，若解码失败返回 null
     */
    fun processCardFaceImage(rawBytes: ByteArray): ByteArray? {
        // 第一步：仅解码边界信息，不分配像素内存
        val boundsOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOptions)

        val width = boundsOptions.outWidth
        val height = boundsOptions.outHeight
        if (width <= 0 || height <= 0) return null // 无法解码

        // 第二步：计算降采样倍数（2 的幂次，BitmapFactory 要求）
        val sampleSize = calculateInSampleSize(width, height, MAX_DIMENSION)

        // 第三步：降采样解码到 Bitmap
        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOptions)
            ?: return null

        // 第四步：如果降采样后仍超尺寸，精确缩放到 MAX_DIMENSION
        val scaled = if (bitmap.width > MAX_DIMENSION || bitmap.height > MAX_DIMENSION) {
            val ratio = MAX_DIMENSION.toFloat() / maxOf(bitmap.width, bitmap.height)
            val newW = (bitmap.width * ratio).toInt()
            val newH = (bitmap.height * ratio).toInt()
            val result = Bitmap.createScaledBitmap(bitmap, newW, newH, true)
            if (result !== bitmap) bitmap.recycle()
            result
        } else {
            bitmap
        }

        // 第五步：JPEG 压缩，逐步降低质量直到满足大小限制
        val output = ByteArrayOutputStream()
        var quality = 85
        while (quality > 20) {
            output.reset()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, output)
            if (output.size() <= MAX_BYTES) break
            quality -= 10
        }

        scaled.recycle()
        return output.toByteArray()
    }

    private fun calculateInSampleSize(
        rawWidth: Int,
        rawHeight: Int,
        maxDimension: Int
    ): Int {
        var sampleSize = 1
        val longer = maxOf(rawWidth, rawHeight)
        while (longer / sampleSize > maxDimension * 2) {
            sampleSize *= 2
        }
        return sampleSize
    }

    /**
     * OOM 安全解码：对大图自动降采样，解码失败返回 null 而非崩溃。
     * 用于渲染时直接解码 cardFaceImage BLOB。
     *
     * @param bytes 卡面图片字节
     * @return ImageBitmap，解码失败返回 null
     */
    fun safeDecodeAsImageBitmap(bytes: ByteArray): androidx.compose.ui.graphics.ImageBitmap? {
        return try {
            if (bytes.size > SAFE_DECODE_THRESHOLD) {
                // 大图：先读边界，算 inSampleSize，降采样解码
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
                if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

                val sampleSize = calculateInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, MAX_DIMENSION)
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)?.asImageBitmap()
            } else {
                // 小图：直接解码
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Exception) {
            null
        }
    }
}
