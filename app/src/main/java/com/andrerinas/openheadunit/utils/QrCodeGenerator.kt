package com.andrerinas.openheadunit.utils

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

object QrCodeGenerator {
    fun generateQrCode(content: String, size: Int): Bitmap? {
        return try {
            val writer = QRCodeWriter()
            val bitMatrix = writer.encode(content, BarcodeFormat.QR_CODE, size, size)
            val width = bitMatrix.width
            val height = bitMatrix.height
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            for (x in 0 until width) {
                for (y in 0 until height) {
                    bitmap.setPixel(x, y, if (bitMatrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            bitmap
        } catch (e: Exception) {
            AppLog.e("QrCodeGenerator: Failed to generate QR code: ${e.message}", e)
            null
        }
    }

    /**
     * [content]'s QR code at a whole number of pixels per module, the most that fit in [maxPx], with
     * no quiet zone of its own (the white frame round it is one): every module the same size and
     * sharp, to be shown unscaled. Null when it does not fit at one pixel per module.
     */
    fun crisp(content: String, maxPx: Int): Bitmap? = try {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))
        val modules = matrix.width
        val scale = maxPx / modules
        if (scale < 1) {
            null
        } else {
            val side = modules * scale
            val pixels = IntArray(side * side)
            for (y in 0 until side) {
                val row = y / scale
                for (x in 0 until side) pixels[y * side + x] = if (matrix.get(x / scale, row)) Color.BLACK else Color.WHITE
            }
            Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
        }
    } catch (e: Exception) {
        AppLog.e("QrCodeGenerator: Failed to generate QR code: ${e.message}", e)
        null
    }

    /** Modules on a side of [content]'s QR code, without its quiet zone; for the tests. */
    internal fun modules(content: String): Int =
        QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0)).width
}
