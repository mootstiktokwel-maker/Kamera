package com.gwix.r30.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import kotlin.math.max

/** Mencari foto terakhir hasil app ini dan memuatnya sebagai thumbnail / pratinjau. */
object PhotoThumbs {
    /** Foto terbaru yang diambil app ini (folder Pictures/GwixR30), atau null. */
    fun latestUri(context: Context): Uri? {
        return try {
            val selection: String
            val args: Array<String>
            if (Build.VERSION.SDK_INT >= 29) {
                selection = MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?"
                args = arrayOf("Pictures/GwixR30%")
            } else {
                selection = MediaStore.Images.Media.DISPLAY_NAME + " LIKE ?"
                args = arrayOf("GWIX_%")
            }
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media._ID),
                selection,
                args,
                MediaStore.Images.Media.DATE_ADDED + " DESC, " + MediaStore.Images.Media._ID + " DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    android.content.ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        cursor.getLong(0)
                    )
                } else null
            }
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Latest photo query failed", error)
            null
        }
    }

    /** Muat gambar dengan sisi terpanjang sekitar maxSide, sudah diputar sesuai EXIF. */
    fun load(context: Context, uri: Uri, maxSide: Int): Bitmap? {
        return try {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                ?: return null
            val rotation = runCatching {
                resolver.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
            }.getOrDefault(0)
            if (rotation == 0) decoded else {
                val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            }
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Photo load failed", error)
            null
        }
    }
}
