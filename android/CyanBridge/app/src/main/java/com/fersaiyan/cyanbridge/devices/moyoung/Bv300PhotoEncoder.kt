package com.fersaiyan.cyanbridge.devices.moyoung

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File

/** Validate and bound the SDK JPEG before either AI engine receives it. */
internal object Bv300PhotoEncoder {
    fun encode(file: File): ByteArray {
        check(file.isFile && file.length() in 4L..8_000_000L) { "Invalid photo size" }
        val source = file.readBytes()
        check(source.size >= 4 && source[0] == 0xff.toByte() && source[1] == 0xd8.toByte())
        // JPEG may have padding after EOI. Still require a complete JPEG marker.
        check((2 until source.lastIndex).any { source[it] == 0xff.toByte() && source[it + 1] == 0xd9.toByte() })
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(source, 0, source.size, bounds)
        check(bounds.outWidth > 0 && bounds.outHeight > 0 &&
            bounds.outWidth.toLong() * bounds.outHeight.toLong() <= 60_000_000L)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2000) sample *= 2
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(source, 0, source.size,
            BitmapFactory.Options().apply { inSampleSize = sample }))
        var current = bitmap
        try {
            for (maxEdge in listOf(1600, 1200, 800)) {
                val edge = maxOf(current.width, current.height)
                if (edge > maxEdge) {
                    val scale = maxEdge.toFloat() / edge
                    val next = Bitmap.createScaledBitmap(current, maxOf(1, (current.width * scale).toInt()),
                        maxOf(1, (current.height * scale).toInt()), true)
                    if (current !== bitmap && current !== next) current.recycle()
                    current = next
                }
                for (quality in listOf(88, 72, 55)) {
                    val result = ByteArrayOutputStream().use {
                        check(current.compress(Bitmap.CompressFormat.JPEG, quality, it))
                        it.toByteArray()
                    }
                    if (result.size <= 600_000) return result
                }
            }
            error("Photo exceeds AI transfer limit")
        } finally {
            if (current !== bitmap) current.recycle()
            bitmap.recycle()
        }
    }
}
