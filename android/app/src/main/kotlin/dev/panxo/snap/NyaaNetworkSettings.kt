package dev.panxo.snap

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import dev.panxo.snap.core.DirectNyaaSearch
import dev.panxo.snap.core.NyaaHttpRoute
import dev.panxo.snap.core.NyaaSourceClient
import dev.panxo.snap.core.NyaaSearchReport
import dev.panxo.snap.core.NyaaSourceSearchService
import java.net.URI

internal class NyaaNetworkSettings(private val context: Context) {
    private val prefs = context.getSharedPreferences("snap_nyaa_network", Context.MODE_PRIVATE)

    val proxyEndpoint: String get() = prefs.getString("proxy_endpoint", "").orEmpty()
    val readerEnabled: Boolean get() = prefs.getBoolean("reader_enabled", true)

    fun save(value: String, useReader: Boolean): Boolean {
        val endpoint = value.trim()
        if (endpoint.isNotEmpty() && runCatching { NyaaHttpRoute.parseProxy(endpoint) }.isFailure) {
            return false
        }
        prefs.edit().putString("proxy_endpoint", endpoint).putBoolean("reader_enabled", useReader).apply()
        return true
    }

    fun route(): NyaaHttpRoute = route(shortenDirectConnect = false)

    private fun route(shortenDirectConnect: Boolean): NyaaHttpRoute = NyaaHttpRoute(
        fallback = runCatching { NyaaHttpRoute.parseProxy(proxyEndpoint) }.getOrNull(),
        directConnectTimeoutMillis = if (shortenDirectConnect) 4_000 else 10_000,
    )

    fun search(query: DirectNyaaSearch, preferShared: Boolean = false, cancelled: () -> Boolean): NyaaSearchReport {
        val useReader = readerEnabled
        val client = NyaaSourceClient(route(shortenDirectConnect = useReader))
        return NyaaSourceSearchService(client::fetch).search(
            query, cancelled,
            snapshot = { term, stop -> client.fetchViaSnapshot(snapshotEndpoint, term, stop) },
            relay = if (useReader) client::fetchViaReader else null,
            sharedRelay = if (useReader) ({ term, stop -> client.fetchViaSharedReader(readerEndpoint, term, stop) }) else null,
            savedFeed = NyaaSavedFeed(context)::load,
            preferShared = preferShared,
        )
    }

    private companion object {
        val snapshotEndpoint = URI(ApprovedCommunityOrigin.VALUE + "/api/nyaa/search")
        val readerEndpoint = URI(ApprovedCommunityOrigin.VALUE + "/api/nyaa/relay")
    }
}

internal fun Activity.showNyaaConnectionOptions(onSaved: () -> Unit = {}) {
    val settings = NyaaNetworkSettings(this)
    val endpoint = EditText(this).apply {
        hint = "Optional proxy host:port"
        setSingleLine(true)
        setText(settings.proxyEndpoint)
    }
    val reader = CheckBox(this).apply {
        text = "Use Jina Reader for source search"
        isChecked = settings.readerEnabled
    }
    val fields = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val padding = (24 * resources.displayMetrics.density).toInt()
        setPadding(padding, 0, padding, 0)
        addView(endpoint)
        addView(reader)
    }
    val dialog = AlertDialog.Builder(this)
        .setTitle("Nyaa connection options")
        .setMessage("A trusted HTTP CONNECT proxy can help with Nyaa search and torrent metadata. " +
            "Jina Reader receives the search title when it fetches public Nyaa RSS for SNAP. " +
            "SNAP checks its shared title cache before making a new Jina request. " +
            "Turning this off skips both Jina routes. SNAP can still search its server catalog.")
        .setView(fields)
        .setPositiveButton("Save", null)
        .setNegativeButton("Cancel", null)
        .show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        if (settings.save(endpoint.text.toString(), reader.isChecked)) {
            dialog.dismiss()
            onSaved()
        } else endpoint.error = "Enter a host and port, without login details."
    }
}
