package dev.panxo.snap

import android.animation.ValueAnimator
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator

internal object SnapMotion {
    fun enabled(view: View): Boolean = ValueAnimator.areAnimatorsEnabled() &&
        view.context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled != true

    fun reveal(view: View, travel: Int = 0) {
        view.animate().cancel()
        if (!enabled(view)) {
            view.alpha = 1f
            view.translationY = 0f
            return
        }
        view.alpha = 0.76f
        view.translationY = travel.toFloat()
        view.animate().alpha(1f).translationY(0f).setDuration(170L)
            .setInterpolator(DecelerateInterpolator()).start()
    }
}
