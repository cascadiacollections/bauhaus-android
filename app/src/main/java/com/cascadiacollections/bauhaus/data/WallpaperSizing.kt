package com.cascadiacollections.bauhaus.data

import android.app.WallpaperManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Size
import android.view.Display
import android.view.WindowManager

/**
 * Pixel size to decode a wallpaper at on this device.
 *
 * Prefers [WallpaperManager.getDesiredMinimumWidth] /
 * [WallpaperManager.getDesiredMinimumHeight], which is what the current launcher
 * actually wants: home screens that scroll the wallpaper with parallax ask for
 * something wider than the display, and handing them a screen-width bitmap makes
 * the system upscale it. Both getters return `0` when the launcher expresses no
 * preference, which is the only reason for a fallback.
 *
 * The fallback reads [WindowManager.getMaximumWindowMetrics] rather than
 * `resources.displayMetrics`. Display metrics off a non-UI context are not a
 * dependable display size.
 *
 * Both the size hints and [WindowManager] belong to a display, so they need a UI
 * context, and StrictMode flags them on any other. The daily worker and the
 * ViewModel only have the application context, so [uiContextFor] makes one for the
 * default display, the display the wallpaper is set on.
 */
fun wallpaperTargetSize(context: Context): Size {
    val uiContext = uiContextFor(context)
    val wallpaperManager = WallpaperManager.getInstance(uiContext)
    val desiredWidth = wallpaperManager.desiredMinimumWidth
    val desiredHeight = wallpaperManager.desiredMinimumHeight
    return if (desiredWidth > 0 && desiredHeight > 0) {
        Size(desiredWidth, desiredHeight)
    } else {
        val bounds = uiContext.getSystemService(WindowManager::class.java)
            ?.maximumWindowMetrics
            ?.bounds
            ?.takeUnless { it.isEmpty }
        if (bounds != null) {
            Size(bounds.width(), bounds.height())
        } else {
            val metrics = uiContext.resources.displayMetrics
            Size(metrics.widthPixels, metrics.heightPixels)
        }
    }
}

/**
 * [context] itself when it is already a UI context (an Activity), otherwise a
 * window context on the default display. A window context is the UI context meant
 * for code with no Activity; its type is only a key for the display area it
 * describes, and no window is ever added to it.
 */
internal fun uiContextFor(context: Context): Context {
    val display = context.takeUnless { it.isUiContext }
        ?.getSystemService(DisplayManager::class.java)
        ?.getDisplay(Display.DEFAULT_DISPLAY)
    return display?.let {
        context.createWindowContext(it, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    } ?: context
}
