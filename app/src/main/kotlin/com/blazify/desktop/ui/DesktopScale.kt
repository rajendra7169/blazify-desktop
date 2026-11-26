package com.blazify.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Blazify Project (C) 2026
 * Licensed under GPL-3.0
 */

/**
 * The desktop's display scale on Linux when it is a fraction, like 150%.
 *
 * Java on Linux only scales a window by whole numbers: at 200% everything is
 * drawn twice the size, at 150% it is drawn at 100%, and asking it for 1.5 is
 * rounded down to 1 before it is used. So a fractional scale is read from the
 * desktop here and the difference is made up inside the window, where every
 * size is in units that can be any size at all. Whole-number scales, and a
 * desktop that sets none, are left exactly as Java draws them.
 *
 * Read from KDE Plasma, which tells programs drawn the old X11 way to scale
 * themselves and says by how much. Other desktops either scale such windows
 * themselves or use the same setting for larger text, where reading it would
 * make everything larger. BLAZIFY_SCALE=1.5 sets a scale by hand on any
 * desktop, and BLAZIFY_SCALE=off leaves Java's choice alone.
 */
object DesktopScale {

    /** The scale wanted, or null to leave things as Java draws them. */
    val wanted: Float? by lazy { runCatching { detect() }.getOrNull() }

    /**
     * How much larger than Java's own scale things are drawn: 1 when nothing
     * is changed, 1.5 at 150%, 1.25 at 250% (where Java already doubles).
     */
    val extra: Float by lazy {
        val scale = wanted ?: return@lazy 1f
        val java = runCatching {
            java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                .defaultScreenDevice.defaultConfiguration.defaultTransform.scaleX.toFloat()
        }.getOrDefault(1f).takeIf { it > 0f } ?: 1f
        scale / java
    }

    /** A window size, made as much larger as the content inside it. */
    fun size(size: DpSize): DpSize =
        if (extra == 1f) size else DpSize(size.width * extra, size.height * extra)

    /** A size in Java's own window units, for the few places that take one. */
    fun pixels(value: Int): Int = if (extra == 1f) value else (value * extra).roundToInt()

    /** Everything inside a window, drawn at the desktop's scale. */
    @Composable
    fun Apply(content: @Composable () -> Unit) {
        if (extra == 1f) {
            content()
            return
        }
        val density = LocalDensity.current
        CompositionLocalProvider(
            LocalDensity provides Density(density.density * extra, density.fontScale),
            content = content,
        )
    }

    private fun detect(): Float? {
        if (!System.getProperty("os.name").orEmpty().startsWith("Linux")) return null

        val chosen = System.getenv("BLAZIFY_SCALE")?.trim()?.removeSuffix("%")
        if (!chosen.isNullOrEmpty()) {
            if (chosen.equals("off", ignoreCase = true)) return null
            val value = chosen.toFloatOrNull() ?: return null
            // Written as a percentage or as a factor, both read the same.
            val factor = if (value >= 50f) value / 100f else value
            return factor.takeIf { it in 0.5f..4f }
        }

        // Not asked whether Java was already given a scale: the drawing library
        // gives it one on every Linux desktop, from the same number read below,
        // and Java rounds that down just the same.
        if (!onPlasma()) return null

        val scale = xftDpi()?.let { it / 96f }
            ?: qtScale()
            ?: x11SessionScale()
            ?: return null
        return scale.takeIf { it in 1f..4f && abs(scale - scale.roundToInt()) > 0.01f }
    }

    private fun onPlasma(): Boolean =
        System.getenv("XDG_CURRENT_DESKTOP").orEmpty().split(':').any { it.equals("KDE", ignoreCase = true) } ||
            System.getenv("KDE_FULL_SESSION") == "true"

    /**
     * What the desktop tells X11 programs their text and pictures should be
     * scaled by, as dots per inch, 96 being 100%.
     *
     * Plasma sets this to match the display scale for programs it asks to
     * scale themselves, and leaves it at 96 when it scales them itself, so
     * reading it can never scale something twice. Read straight from the
     * display rather than through a command that may not be installed.
     */
    private fun xftDpi(): Float? {
        if (System.getenv("DISPLAY").isNullOrEmpty()) return null
        val x = runCatching { Native.load("X11", Xlib::class.java) }.getOrNull() ?: return null
        val display = x.XOpenDisplay(null) ?: return null
        try {
            val resources = x.XResourceManagerString(display) ?: return null
            return resources.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("Xft.dpi:") }
                ?.substringAfter(':')?.trim()?.toFloatOrNull()
                ?.takeIf { it > 0f }
        } finally {
            x.XCloseDisplay(display)
        }
    }

    @Suppress("FunctionName")
    private interface Xlib : Library {
        fun XOpenDisplay(name: String?): Pointer?
        fun XResourceManagerString(display: Pointer): String?
        fun XCloseDisplay(display: Pointer): Int
    }

    /** Qt's own scale settings, which Plasma sets for the X11 session. */
    private fun qtScale(): Float? {
        System.getenv("QT_SCREEN_SCALE_FACTORS")?.let { all ->
            // "eDP-1=1.5;HDMI-A-1=1;" or "1.5;1": the first screen's.
            all.split(';').firstOrNull { it.isNotBlank() }
                ?.substringAfter('=')?.toFloatOrNull()
                ?.let { return it }
        }
        return System.getenv("QT_SCALE_FACTOR")?.toFloatOrNull()
    }

    /**
     * The scale chosen in Plasma's display settings for an X11 session.
     *
     * Only believed in an X11 session: the same file can still hold a value
     * from an X11 session long ago while a Wayland session runs, where it
     * means nothing.
     */
    private fun x11SessionScale(): Float? {
        if (System.getenv("XDG_SESSION_TYPE") != "x11") return null
        val config = System.getenv("XDG_CONFIG_HOME")?.let { File(it) }
            ?: File(System.getProperty("user.home"), ".config")
        val lines = runCatching { File(config, "kdeglobals").readLines() }.getOrNull() ?: return null
        var inScreen = false
        for (line in lines) {
            val text = line.trim()
            if (text.startsWith("[")) inScreen = text == "[KScreen]"
            else if (inScreen && text.startsWith("ScaleFactor=")) return text.substringAfter('=').toFloatOrNull()
        }
        return null
    }
}
