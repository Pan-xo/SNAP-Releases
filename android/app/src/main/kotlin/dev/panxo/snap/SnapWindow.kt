package dev.panxo.snap

import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.core.view.WindowInsetsCompat

/** The window supplies the background. Each screen positions its controls inside the safe area. */
@Suppress("DEPRECATION")
internal object SnapWindow {
    fun configure(window: Window) {
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val attributes = window.attributes
        attributes.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30)
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        window.attributes = attributes
        if (Build.VERSION.SDK_INT < 35) {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        hideBars(window)
    }

    fun hideBars(window: Window) {
        val decor = window.decorView
        if (Build.VERSION.SDK_INT >= 30) {
            // A PhoneWindow can be configured before its view is attached to the display.
            decor.windowInsetsController?.apply {
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsets.Type.systemBars())
            }
        } else {
            decor.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    fun keyboardVisible(view: View): Boolean {
        val insets = view.rootWindowInsets ?: return false
        return if (Build.VERSION.SDK_INT >= 30) insets.isVisible(WindowInsets.Type.ime())
        else keyboardInset(insets, view) > 0
    }

    fun contentInsets(insets: WindowInsets, view: View): Rect {
        if (Build.VERSION.SDK_INT >= 30) {
            val area = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            return Rect(area.left, area.top, area.right, area.bottom)
        }
        val area = WindowInsetsCompat.toWindowInsetsCompat(insets, view)
            .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        return Rect(area.left, area.top, area.right, area.bottom)
    }

    fun bottomControlInset(insets: WindowInsets, contentBottom: Int): Int {
        val gestureBottom = when {
            Build.VERSION.SDK_INT >= 30 -> insets.getInsets(WindowInsets.Type.mandatorySystemGestures()).bottom
            Build.VERSION.SDK_INT >= 29 -> insets.mandatorySystemGestureInsets.bottom
            else -> 0
        }
        return maxOf(contentBottom, gestureBottom)
    }

    fun topGestureInset(insets: WindowInsets): Int = when {
        Build.VERSION.SDK_INT >= 30 -> maxOf(
            insets.getInsets(WindowInsets.Type.systemGestures()).top,
            insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top,
        )
        Build.VERSION.SDK_INT >= 29 -> maxOf(insets.systemGestureInsets.top, insets.stableInsetTop)
        else -> maxOf(insets.stableInsetTop, insets.displayCutout?.safeInsetTop ?: 0)
    }

    fun keyboardInset(insets: WindowInsets, view: View): Int = if (Build.VERSION.SDK_INT >= 30)
        insets.getInsets(WindowInsets.Type.ime()).bottom
    else WindowInsetsCompat.toWindowInsetsCompat(insets, view).getInsets(WindowInsetsCompat.Type.ime()).bottom

    fun cutoutArea(insets: WindowInsets): Rect = insets.displayCutout?.let {
        Rect(it.safeInsetLeft, it.safeInsetTop, it.safeInsetRight, it.safeInsetBottom)
    } ?: Rect()

    fun pad(view: View, left: Int, top: Int, right: Int, bottom: Int) {
        if (view.paddingLeft != left || view.paddingTop != top ||
            view.paddingRight != right || view.paddingBottom != bottom) {
            view.setPadding(left, top, right, bottom)
        }
    }
}
