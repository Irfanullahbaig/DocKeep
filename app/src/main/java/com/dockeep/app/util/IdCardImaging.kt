package com.dockeep.app.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Geometry and image work for the ID card camera: the on-screen card guide, cropping a photo to
 * that guide, and joining the front and back into one image.
 */
object IdCardImaging {
    /** ISO/IEC 7810 ID-1 (NIC, CNIC, bank cards, most driving licences): 85.6 × 54 mm. */
    const val CARD_RATIO = 85.6f / 54f

    /** Longest side of a cropped card side. ~23 px/mm, plenty for OCR, small enough for old phones. */
    private const val MAX_CARD_SIDE = 2000

    /** Extra room around the guide, so a card that isn't lined up exactly keeps its edges. */
    private const val CROP_PADDING = 0.04f

    /**
     * The card guide inside a camera preview of [viewWidth] × [viewHeight] pixels. The preview
     * overlay and the crop both use this, so what's inside the frame is what gets saved.
     */
    fun frameFor(viewWidth: Float, viewHeight: Float): RectF {
        var width = viewWidth * 0.88f
        var height = width / CARD_RATIO
        val maxHeight = viewHeight * 0.6f
        if (height > maxHeight) {
            height = maxHeight
            width = height * CARD_RATIO
        }
        val left = (viewWidth - width) / 2f
        // Slightly above centre, leaving room for the shutter controls.
        val top = (viewHeight - height) / 2f - viewHeight * 0.04f
        return RectF(left, top, left + width, top + height)
    }

    /**
     * Crops [photo] (a camera JPEG, possibly rotated through EXIF) to the part that was inside
     * [frame] on a FILL_CENTER preview of [viewWidth] × [viewHeight], and writes it upright to
     * [dest]. Only the card region is decoded, so full-resolution photos don't run phones out of
     * memory. Returns false if the photo couldn't be read.
     */
    fun cropToFrame(photo: File, viewWidth: Int, viewHeight: Int, frame: RectF, dest: File): Boolean = safely {
        if (viewWidth <= 0 || viewHeight <= 0) return@safely false
        val rotation = runCatching { ExifInterface(photo.absolutePath).rotationDegrees }.getOrDefault(0)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(photo.absolutePath, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return@safely false
        val sideways = rotation == 90 || rotation == 270
        val uprightW = if (sideways) rawH else rawW
        val uprightH = if (sideways) rawW else rawH

        // FILL_CENTER: the photo is scaled to cover the preview and centred, edges cut off.
        val scale = max(viewWidth / uprightW.toFloat(), viewHeight / uprightH.toFloat())
        val offsetX = (viewWidth - uprightW * scale) / 2f
        val offsetY = (viewHeight - uprightH * scale) / 2f
        val padX = frame.width() * CROP_PADDING
        val padY = frame.height() * CROP_PADDING
        val upright = Rect(
            ((frame.left - padX - offsetX) / scale).roundToInt().coerceIn(0, uprightW - 1),
            ((frame.top - padY - offsetY) / scale).roundToInt().coerceIn(0, uprightH - 1),
            ((frame.right + padX - offsetX) / scale).roundToInt().coerceIn(1, uprightW),
            ((frame.bottom + padY - offsetY) / scale).roundToInt().coerceIn(1, uprightH)
        )
        if (upright.width() < 8 || upright.height() < 8) return@safely false

        val region = uprightToRaw(upright, rotation, rawW, rawH)
        val longest = max(region.width(), region.height())
        val sample = generateSequence(1) { it * 2 }.first { longest / it <= MAX_CARD_SIDE }
        val decoder = newRegionDecoder(photo) ?: return@safely false
        val cropped = try {
            decoder.decodeRegion(region, BitmapFactory.Options().apply { inSampleSize = sample })
        } finally {
            decoder.recycle()
        } ?: return@safely false
        val result = ImageEditing.rotateOrSame(cropped, rotation)
        if (result !== cropped) cropped.recycle()
        ImageEditing.saveJpeg(result, dest, quality = 95)
        result.recycle()
        dest.length() > 0L
    }

    /**
     * Writes the front with the back below it as a single JPEG, the way people photocopy an ID.
     * With no back, the front is copied as it is.
     */
    fun combine(front: File, back: File?, dest: File): Boolean = safely {
        if (back == null || !back.exists()) {
            front.copyTo(dest, overwrite = true)
            return@safely dest.length() > 0L
        }
        val frontBitmap = BitmapFactory.decodeFile(front.absolutePath) ?: return@safely false
        val backBitmap = BitmapFactory.decodeFile(back.absolutePath)
        if (backBitmap == null) {
            frontBitmap.recycle()
            return@safely false
        }
        val width = max(frontBitmap.width, backBitmap.width)
        val frontH = (frontBitmap.height * width / frontBitmap.width.toFloat()).roundToInt()
        val backH = (backBitmap.height * width / backBitmap.width.toFloat()).roundToInt()
        val gap = (width / 24f).roundToInt()
        val output = Bitmap.createBitmap(width + gap * 2, frontH + backH + gap * 3, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(frontBitmap, null, Rect(gap, gap, gap + width, gap + frontH), paint)
        val backTop = gap * 2 + frontH
        canvas.drawBitmap(backBitmap, null, Rect(gap, backTop, gap + width, backTop + backH), paint)
        frontBitmap.recycle()
        backBitmap.recycle()
        ImageEditing.saveJpeg(output, dest, quality = 92)
        output.recycle()
        dest.length() > 0L
    }

    /** Maps a rectangle in the upright photo back to the stored (unrotated) pixel grid. */
    internal fun uprightToRaw(rect: Rect, rotation: Int, rawW: Int, rawH: Int): Rect = when (rotation) {
        90 -> Rect(rect.top, rawH - rect.right, rect.bottom, rawH - rect.left)
        180 -> Rect(rawW - rect.right, rawH - rect.bottom, rawW - rect.left, rawH - rect.top)
        270 -> Rect(rawW - rect.bottom, rect.left, rawW - rect.top, rect.right)
        else -> Rect(rect)
    }

    private fun newRegionDecoder(file: File): BitmapRegionDecoder? = runCatching {
        if (Build.VERSION.SDK_INT >= 31) {
            BitmapRegionDecoder.newInstance(file.absolutePath)
        } else {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(file.absolutePath, false)
        }
    }.getOrNull()

    private inline fun safely(block: () -> Boolean): Boolean = try {
        block()
    } catch (_: Exception) {
        false
    } catch (_: OutOfMemoryError) {
        false
    }
}
