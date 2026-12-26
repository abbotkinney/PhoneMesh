package org.lweb.phonemeshplus.security

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import android.net.Uri
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

object ContactQr {
    fun createJoinUri(alias: String, keys: IdentityKeys): String {
        val artifact = CryptoEngine.createContactArtifact(alias, keys)
        val encoded = Base64.encodeToString(artifact, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return Uri.Builder().scheme("phonemesh").authority("join").appendQueryParameter("artifact", encoded).build().toString()
    }

    fun createBitmap(uri: String, size: Int = 640): Bitmap {
        require(size in 256..2048)
        val matrix = QRCodeWriter().encode(uri, BarcodeFormat.QR_CODE, size, size)
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { bitmap ->
            for (y in 0 until size) for (x in 0 until size) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
    }

    fun decodeJoinUri(bitmap: Bitmap): Uri {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        val decoded = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)))
        return Uri.parse(decoded.text)
    }

    fun parseJoinUri(uri: Uri): VerifiedContact {
        require(uri.scheme == "phonemesh" || uri.scheme == "lweb") { "Unsupported contact URI scheme" }
        require(uri.host == "join") { "Unsupported contact URI action" }
        val encoded = uri.getQueryParameter("artifact") ?: error("Contact URI has no identity artifact")
        val bytes = Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return CryptoEngine.verifyContactArtifact(bytes)
    }
}
