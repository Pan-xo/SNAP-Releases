package dev.panxo.snap

import android.graphics.Typeface
import android.os.Bundle
import android.text.Html
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Public MAL forums. Posts are rendered as plain text and only retained in this screen. */
class MalForumActivity : PlaybackBrowseActivity() {
    internal companion object {
        const val EXTRA_QUERY = "mal_forum_query"
        const val EXTRA_EPISODE = "mal_forum_episode"
    }
    private data class Page(
        val title: String, val board: Int = 0, val subboard: Int = 0,
        val query: String = "", val topic: Int = 0, val offset: Int = 0,
    )

    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private var request = 0
    private val pages = ArrayDeque<Page>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(16)) }
        root.addView(action("‹ Back", ::onBackPressed))
        val query = EditText(this).apply {
            hint = "Search MAL forum topics"
            setSingleLine()
            setText(intent.getStringExtra(EXTRA_QUERY).orEmpty())
        }
        root.addView(query)
        root.addView(action("Search topics") {
            val term = query.text.toString().trim().take(100)
            if (term.isNotBlank()) open(Page("Topics for $term", query = term))
        })
        val animeTitle = intent.getStringExtra(EXTRA_QUERY).orEmpty().trim()
        val episode = intent.getIntExtra(EXTRA_EPISODE, 0)
        if (animeTitle.isNotBlank() && episode in 1..9999) {
            root.addView(action("Find episode $episode discussions") {
                val term = "$animeTitle Episode $episode Discussion"
                query.setText(term)
                open(Page("Episode $episode discussion search", query = term))
            })
        }
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll = ScrollView(this).apply { addView(content) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setBrowseContent(root)
        open(Page("MAL Community"))
        query.text.toString().trim().take(100).takeIf(String::isNotBlank)?.let {
            open(Page("Topics for $it", query = it))
        }
    }

    @Deprecated("Native Activity Back navigation")
    override fun onBackPressed() {
        if (pages.size <= 1) { closeBrowsePage(); return }
        pages.removeLast()
        render(pages.last())
    }

    private fun open(page: Page) {
        pages.addLast(page)
        render(page)
    }

    private fun render(page: Page) {
        val ticket = ++request
        content.removeAllViews()
        scroll.scrollTo(0, 0)
        content.addView(text(page.title, 23).apply { setTypeface(null, Typeface.BOLD); isAccessibilityHeading = true })
        val status = text("Loading discussions…")
        content.addView(status)
        Thread {
            val data = runCatching { fetch(page) }
            runOnUiThread {
                if (isFinishing || isDestroyed || ticket != request) return@runOnUiThread
                data.onSuccess { response ->
                    content.removeView(status)
                    showResponse(page, response)
                }.onFailure {
                    status.text = MalCatalog.userMessage(it)
                    content.addView(action("Retry") { render(page) })
                }
            }
        }.start()
    }

    private fun fetch(page: Page): JSONObject {
        val clientId = BuildConfig.MAL_CLIENT_ID
        require(clientId.isNotBlank()) { "MyAnimeList is unavailable in this build" }
        val path = when {
            page.topic > 0 -> "topic/${page.topic}?limit=20&offset=${page.offset}"
            page.board > 0 || page.query.isNotBlank() -> buildString {
                append("topics?sort=recent&limit=20&offset=${page.offset}")
                if (page.board > 0) append("&board_id=${page.board}")
                if (page.subboard > 0) append("&subboard_id=${page.subboard}")
                if (page.query.isNotBlank()) append("&q=${URLEncoder.encode(page.query, "UTF-8")}")
            }
            else -> "boards"
        }
        val connection = URL("https://api.myanimelist.net/v2/forum/$path").openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("X-MAL-CLIENT-ID", clientId)
            if (connection.responseCode != 200) throw MalApiException(connection.responseCode)
            JSONObject(String(connection.inputStream.use { readBounded(it, 900_000) }, Charsets.UTF_8))
        } finally {
            connection.disconnect()
        }
    }

    private fun showResponse(page: Page, response: JSONObject) {
        when {
            page.topic > 0 -> {
                val topic = response.optJSONObject("data")
                val posts = rows(topic?.optJSONArray("posts"), 20)
                if (posts.isEmpty()) content.addView(text("No posts on this page."))
                for (post in posts) {
                    val author = post.optJSONObject("created_by")?.optString("name").orEmpty().take(64)
                    val body = text("").apply { visibility = View.GONE }
                    val toggle = action("Show post by ${author.ifBlank { "MAL member" }}") {}
                    toggle.setOnClickListener {
                        val expanded = body.visibility == View.VISIBLE
                        body.visibility = if (expanded) View.GONE else View.VISIBLE
                        if (body.text.isEmpty()) {
                            body.text = Html.fromHtml(post.optString("body").take(12000),
                                Html.FROM_HTML_MODE_LEGACY).toString().trim().take(8000)
                        }
                        toggle.text = if (expanded) "Show post by ${author.ifBlank { "MAL member" }}" else "Hide post"
                    }
                    content.addView(toggle)
                    content.addView(body)
                }
            }
            page.board > 0 || page.query.isNotBlank() -> {
                val topics = rows(response.optJSONArray("data"), 20)
                if (topics.isEmpty()) content.addView(text("No matching topics."))
                for (topic in topics) {
                    val id = topic.optInt("id")
                    val name = topic.optString("title").trim().take(160)
                    if (id <= 0 || name.isBlank()) continue
                    val summary = buildList {
                        val author = topic.optJSONObject("created_by")?.optString("name").orEmpty().trim().take(64)
                        if (author.isNotBlank()) add("Started by $author")
                        if (topic.has("number_of_posts")) {
                            topic.optInt("number_of_posts", -1).takeIf { it >= 0 }?.let {
                                add(if (it == 1) "1 post" else "$it posts")
                            }
                        }
                        val lastPost = topic.optString("last_post_created_at").substringBefore('T')
                        if (ISO_DATE.matches(lastPost)) add("Last post $lastPost")
                        if (topic.optBoolean("is_locked")) add("Locked")
                    }.joinToString(" · ")
                    content.addView(action(name) { open(Page(name, topic = id)) })
                    if (summary.isNotEmpty()) content.addView(text(summary, 13))
                }
            }
            else -> {
                val categories = rows(response.optJSONArray("categories"), 20)
                if (categories.isEmpty()) content.addView(text("No boards available."))
                for (category in categories) {
                    content.addView(text(category.optString("title").take(100), 19).apply { isAccessibilityHeading = true })
                    for (board in rows(category.optJSONArray("boards"), 40)) {
                        val id = board.optInt("id")
                        if (id <= 0) continue
                        val name = board.optString("title").take(120)
                        content.addView(action(name) { open(Page(name, board = id)) })
                        for (sub in rows(board.optJSONArray("subboards"), 25)) {
                            val subId = sub.optInt("id")
                            val subName = sub.optString("title").take(120)
                            if (subId > 0) content.addView(action("↳ $subName") { open(Page(subName, board = id, subboard = subId)) })
                        }
                    }
                }
            }
        }
        if (page.offset < 980 && response.optJSONObject("paging")?.optString("next").orEmpty().isNotBlank()) {
            content.addView(action("Next page") { open(page.copy(offset = page.offset + 20)) })
        }
    }

    private fun rows(array: JSONArray?, limit: Int): List<JSONObject> {
        if (array == null) return emptyList()
        return (0 until minOf(array.length(), limit)).mapNotNull(array::optJSONObject)
    }

    private val ISO_DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private fun action(label: String, click: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; minHeight = dp(48); setOnClickListener { click() }
    }
    private fun text(label: String, size: Int = 15) = TextView(this).apply {
        text = label; textSize = size.toFloat(); setTextColor(palette.text); setPadding(dp(4), dp(10), dp(4), dp(10))
    }
}
