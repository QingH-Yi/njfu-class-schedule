package com.njfu.schedule

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Base64
import java.io.ByteArrayOutputStream

/** Store a small square thumbnail inside the account's encrypted profile, never the original. */
internal object HomeAvatar {
    private const val PREFIX = "webp:"
    private const val SIZE = 256

    fun decode(value: String): Bitmap? {
        if (!value.startsWith(PREFIX)) return null
        return runCatching {
            val bytes = Base64.decode(value.substring(PREFIX.length), Base64.NO_WRAP)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    private fun sample(width: Int, height: Int): Int {
        require(width > 0 && height > 0)
        var factor = 1
        while (maxOf(width, height) / factor > SIZE * 4) factor *= 2
        return factor
    }

    internal fun decodeLegacy(resolver: ContentResolver, uri: Uri): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        options.inSampleSize = sample(options.outWidth, options.outHeight)
        options.inJustDecodeBounds = false
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    }

    @Suppress("DEPRECATION")
    fun importImage(resolver: ContentResolver, uri: Uri): String? {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        return try {
            val bitmap = if (Build.VERSION.SDK_INT >= 28) {
                // The platform decoder also handles camera orientation and HEIF.
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetSampleSize(sample(info.size.width, info.size.height))
                }
            } else decodeLegacy(resolver, uri) ?: return null
            val side = minOf(bitmap.width, bitmap.height)
            val square = Bitmap.createBitmap(bitmap, (bitmap.width-side)/2, (bitmap.height-side)/2, side, side)
            val thumb = if (side > SIZE) Bitmap.createScaledBitmap(square, SIZE, SIZE, true) else square
            val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
            val output = ByteArrayOutputStream()
            if (!thumb.compress(format, 90, output)) return null
            PREFIX + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }
}
