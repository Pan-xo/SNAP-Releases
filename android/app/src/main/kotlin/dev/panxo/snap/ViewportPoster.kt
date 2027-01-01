package dev.panxo.snap

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.widget.ImageView

/** Keep offscreen cards out of the artwork queue until they are drawn. */
internal class ViewportPoster(context: Context, private val posterUrl: String?) : ImageView(context) {
    private var queued = false
    private val visibleBounds = Rect()

    init { setImageResource(R.drawable.ic_anime_placeholder) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (queued || posterUrl == null || !getGlobalVisibleRect(visibleBounds)) return
        queued = true
        post {
            if (isAttachedToWindow && getGlobalVisibleRect(visibleBounds)) MalCatalog.poster(posterUrl, this)
            else queued = false
        }
    }
}
