/*
 * Copyright (c) 2026 MetroVE contributors.
 *
 * Licensed under the GNU General Public License v3
 *
 * This is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 */
package code.name.monkey.retromusic.appwidgets.base

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Sizes widget album art so [android.appwidget.AppWidgetManager.updateAppWidget] cannot throw
 * `RemoteViews for widget update exceeds maximum bitmap memory usage`.
 *
 * AppWidgetManager's cap is `6 * widthPixels * heightPixels`, which is
 * `width * height * 4 bytes * 1.5`. The whole RemoteViews payload, including button
 * icons, must stay strictly under that. Album art is kept to half of it.
 */
object WidgetArt {

    fun albumBudgetBytes(context: Context): Int {
        val metrics = context.resources.displayMetrics
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val platformCap = 6L * width * height
        val budget = (platformCap / 2L).coerceAtLeast(64L * 1024L)
        return budget.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * Pixel size of the largest current widget instance, capped to the screen and to
     * [albumBudgetBytes]. Falls back to the provider minimum when the launcher has not
     * reported a size yet. This is the size to decode, not the full screen.
     */
    fun targetSize(
        context: Context,
        appWidgetIds: IntArray?,
        providerClass: Class<*>,
        fallbackWidthPx: Int,
        fallbackHeightPx: Int,
    ): Pair<Int, Int> {
        val manager = AppWidgetManager.getInstance(context)
        val ids = if (appWidgetIds != null && appWidgetIds.isNotEmpty()) {
            appWidgetIds
        } else {
            manager.getAppWidgetIds(ComponentName(context, providerClass))
        }
        val metrics = context.resources.displayMetrics
        val landscape =
            context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        var width = 0
        var height = 0
        for (id in ids) {
            val options = manager.getAppWidgetOptions(id)
            val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
            val maxW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)
            val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
            val maxH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
            // In portrait the current width is the min bound and the height is the max bound.
            val widthDp = if (landscape) {
                maxW.takeIf { it > 0 } ?: minW
            } else {
                minW.takeIf { it > 0 } ?: maxW
            }
            val heightDp = if (landscape) {
                minH.takeIf { it > 0 } ?: maxH
            } else {
                maxH.takeIf { it > 0 } ?: minH
            }
            val widthPx = dpToPx(widthDp, metrics.density, metrics.widthPixels)
            val heightPx = dpToPx(heightDp, metrics.density, metrics.heightPixels)
            if (widthPx > width) width = widthPx
            if (heightPx > height) height = heightPx
        }
        if (width <= 0) width = fallbackWidthPx.coerceAtLeast(1)
        if (height <= 0) height = fallbackHeightPx.coerceAtLeast(1)
        val screenW = metrics.widthPixels.coerceAtLeast(1)
        val screenH = metrics.heightPixels.coerceAtLeast(1)
        width = width.coerceIn(1, screenW)
        height = height.coerceIn(1, screenH)
        return fitToBytes(width, height, albumBudgetBytes(context))
    }

    fun fitToBytes(width: Int, height: Int, budgetBytes: Int): Pair<Int, Int> {
        var w = width.coerceAtLeast(1)
        var h = height.coerceAtLeast(1)
        val maxPixels = (budgetBytes.toLong() / 4L).coerceAtLeast(1L)
        val pixels = w.toLong() * h.toLong()
        if (pixels > maxPixels) {
            val scale = sqrt(maxPixels.toDouble() / pixels.toDouble())
            w = (w * scale).toInt().coerceAtLeast(1)
            h = (h * scale).toInt().coerceAtLeast(1)
        }
        while (4L * w * h > budgetBytes && (w > 1 || h > 1)) {
            if (w >= h && w > 1) w -= 1 else if (h > 1) h -= 1 else break
        }
        return w to h
    }

    /**
     * Returns a software bitmap that fits in [maxWidth] x [maxHeight] and in [budgetBytes].
     * The source bitmap is left for Glide to recycle.
     */
    fun scale(source: Bitmap, maxWidth: Int, maxHeight: Int, budgetBytes: Int): Bitmap {
        val software = softwareCopy(source)
        val boxW = maxWidth.coerceAtLeast(1)
        val boxH = maxHeight.coerceAtLeast(1)
        var scale = min(
            1f,
            min(boxW.toFloat() / software.width.coerceAtLeast(1), boxH.toFloat() / software.height.coerceAtLeast(1)),
        )
        val maxPixels = (budgetBytes.toLong() / 4L).coerceAtLeast(1L)
        val projected = software.width.toDouble() * software.height.toDouble() * scale * scale
        if (projected > maxPixels) {
            scale *= sqrt(maxPixels / projected).toFloat()
        }
        var width = (software.width * scale).toInt().coerceAtLeast(1)
        var height = (software.height * scale).toInt().coerceAtLeast(1)
        while (4L * width * height > budgetBytes && (width > 1 || height > 1)) {
            val nextW = (width * 9 / 10).coerceAtLeast(1)
            val nextH = (height * 9 / 10).coerceAtLeast(1)
            if (nextW == width && nextH == height) break
            width = nextW
            height = nextH
        }
        val sized = if (width == software.width && height == software.height) {
            software
        } else {
            Bitmap.createScaledBitmap(software, width, height, true)
        }
        if (software !== source && software !== sized) {
            software.recycle()
        }
        if (sized.allocationByteCount > budgetBytes && (width > 1 || height > 1)) {
            val nextW = (width * 9 / 10).coerceAtLeast(1)
            val nextH = (height * 9 / 10).coerceAtLeast(1)
            if (nextW != width || nextH != height) {
                val smaller = scale(sized, nextW, nextH, budgetBytes)
                if (smaller !== sized && sized !== source) sized.recycle()
                return smaller
            }
        }
        return sized
    }

    private fun softwareCopy(source: Bitmap): Bitmap {
        val hardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            source.config == Bitmap.Config.HARDWARE
        if (!hardware) return source
        return source.copy(Bitmap.Config.ARGB_8888, false) ?: source
    }

    private fun dpToPx(dp: Int, density: Float, screenPx: Int): Int {
        if (dp <= 0 || screenPx <= 0) return 0
        return (dp * density).roundToInt().coerceIn(1, screenPx)
    }
}
