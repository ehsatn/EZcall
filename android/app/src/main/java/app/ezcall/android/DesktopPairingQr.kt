package app.ezcall.android

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.nio.ByteBuffer

private val desktopQrHints = mapOf(DecodeHintType.TRY_HARDER to true)

internal fun decodeDesktopQr(source: LuminanceSource): ByteArray? = try {
    val code = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), desktopQrHints)
    PairKey.parseQr(code.text)
} catch (_: ReaderException) {
    null
} catch (_: Throwable) {
    null
}

internal fun decodeDesktopQrPixels(pixels: IntArray, width: Int, height: Int): ByteArray? {
    if (width <= 0 || height <= 0 || pixels.size != width * height) return null
    return decodeDesktopQr(RGBLuminanceSource(width, height, pixels))
}

internal fun decodeDesktopQrLuma(luma: ByteBuffer, width: Int, height: Int, rowStride: Int): ByteArray? {
    if (width <= 0 || height <= 0 || rowStride < width) return null
    val size = (height - 1) * rowStride + width
    if (luma.remaining() < size) return null
    val pixels = ByteArray(size)
    luma.get(pixels)
    return decodeDesktopQr(PlanarYUVLuminanceSource(pixels, rowStride, height, 0, 0, width, height, false))
}
