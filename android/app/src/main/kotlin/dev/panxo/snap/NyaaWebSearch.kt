package dev.panxo.snap

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast

internal fun Activity.openNyaaWebSearch(query: String) {
    val title = query.trim().take(160)
    if (title.length < 2) {
        Toast.makeText(this, "Enter at least two characters to search releases.", Toast.LENGTH_SHORT).show()
        return
    }
    val url = Uri.Builder()
        .scheme("https")
        .authority("search.brave.com")
        .path("/search")
        .appendQueryParameter("q", "site:nyaa.si/view/ $title")
        .build()
    try {
        startActivity(Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, "No web browser is available.", Toast.LENGTH_SHORT).show()
    }
}
