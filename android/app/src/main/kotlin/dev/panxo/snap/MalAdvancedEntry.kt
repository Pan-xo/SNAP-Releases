package dev.panxo.snap

import android.app.Activity
import android.app.AlertDialog
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.json.JSONObject

internal data class MalAdvancedEntry(
    val rewatching: Boolean, val times: Int, val priority: Int, val rewatchValue: Int,
    val tags: List<String>, val comments: String,
    val start: String = "", val finish: String = "",
) {
    fun fields() = mapOf(
        "is_rewatching" to rewatching.toString(), "num_times_rewatched" to times.toString(),
        "priority" to priority.toString(), "rewatch_value" to rewatchValue.toString(),
        "tags" to tags.joinToString(","), "comments" to comments,
    )

    companion object {
        fun fromJson(json: JSONObject): MalAdvancedEntry {
            val tags = json.optJSONArray("tags")
            return MalAdvancedEntry(
                json.optBoolean("is_rewatching"), json.optInt("num_times_rewatched").coerceAtLeast(0),
                json.optInt("priority").coerceIn(0, 2), json.optInt("rewatch_value").coerceIn(0, 5),
                if (tags == null) emptyList() else (0 until tags.length()).mapNotNull { index ->
                    tags.optString(index).trim().takeIf(String::isNotBlank)
                },
                json.optString("comments"), json.optString("start_date"), json.optString("finish_date"),
            )
        }
    }
}

internal fun showMalAdvancedEntry(activity: Activity, id: Long, title: String) {
    val account = MalAccount.get(activity)
    val ticket = account.version()
    val loading = AlertDialog.Builder(activity).setTitle("MAL list details")
        .setMessage("Loading $title…").setNegativeButton("Close", null).show()
    Thread {
        val result = runCatching { account.advancedAnimeEntry(ticket, id) }
        activity.runOnUiThread {
            if (!loading.isShowing || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            if (!account.isCurrent(ticket)) { loading.dismiss(); return@runOnUiThread }
            result.onSuccess { entry ->
                loading.dismiss()
                editMalAdvancedEntry(activity, account, ticket, id, title, entry)
            }.onFailure { loading.setMessage(it.message ?: "MAL list details are unavailable.") }
        }
    }.start()
}

private fun editMalAdvancedEntry(activity: Activity, account: MalAccount, ticket: Long,
                                 id: Long, title: String, original: MalAdvancedEntry) {
    val padding = (20 * activity.resources.displayMetrics.density).toInt()
    val form = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(padding, 0, padding, padding) }
    val rewatching = CheckBox(activity).apply { text = "Rewatching"; isChecked = original.rewatching }
    form.addView(rewatching)
    fun input(label: String, value: String, maximum: Int, numbers: Boolean = false) = EditText(activity).apply {
        hint = label
        contentDescription = label
        setText(value)
        filters = arrayOf(InputFilter.LengthFilter(maximum))
        if (numbers) inputType = InputType.TYPE_CLASS_NUMBER
        form.addView(TextView(activity).apply { text = label })
        form.addView(this)
    }
    fun selector(label: String, choices: List<String>, initial: Int) = Spinner(activity).apply {
        contentDescription = label
        adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, choices)
        setSelection(initial)
        form.addView(TextView(activity).apply { text = label })
        form.addView(this)
    }
    val times = input("Times rewatched", original.times.toString(), 9, numbers = true)
    val priority = selector("Priority", listOf("Low", "Medium", "High"), original.priority)
    val value = selector("Rewatch value", listOf("Unset", "Very low", "Low", "Medium", "High", "Very high"),
        original.rewatchValue)
    val tags = input("Tags, separated by commas", original.tags.joinToString(", "), 1024)
    val comments = input("Comments", original.comments, 2000)
    if (original.start.isNotBlank()) form.addView(TextView(activity).apply { text = "Started on MAL · ${original.start}" })
    if (original.finish.isNotBlank()) form.addView(TextView(activity).apply { text = "Finished on MAL · ${original.finish}" })
    val status = TextView(activity).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    form.addView(status)
    val dialog = AlertDialog.Builder(activity).setTitle(title)
        .setView(ScrollView(activity).apply { addView(form) })
        .setNegativeButton("Cancel", null).setPositiveButton("Save", null).show()
    val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    save.setOnClickListener {
        if (!account.isCurrent(ticket)) { dialog.dismiss(); return@setOnClickListener }
        val count = times.text.toString().trim().toIntOrNull()
        if (count == null || count < 0) { times.error = "Enter a valid count"; return@setOnClickListener }
        val changed = original.copy(
            rewatching = rewatching.isChecked, times = count, priority = priority.selectedItemPosition,
            rewatchValue = value.selectedItemPosition,
            tags = tags.text.toString().split(',').map(String::trim).filter(String::isNotEmpty),
            comments = comments.text.toString(),
        )
        save.isEnabled = false
        status.text = "Saving to MyAnimeList…"
        Thread {
            val saved = runCatching { account.saveAdvancedAnimeEntry(ticket, id, original, changed) }
            activity.runOnUiThread {
                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (!account.isCurrent(ticket) || saved.isSuccess) dialog.dismiss()
                else {
                    status.text = saved.exceptionOrNull()?.message ?: "Could not save. Try again."
                    save.isEnabled = true
                }
            }
        }.start()
    }
}
