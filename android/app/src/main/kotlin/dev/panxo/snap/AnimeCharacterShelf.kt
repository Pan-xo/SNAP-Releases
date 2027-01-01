package dev.panxo.snap

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal class AnimeCharacterShelf(context: Context, private val malId: Long) : LinearLayout(context) {
    private val palette = context.snapPalette()
    private var loading = false
    private var cast: List<MalCharacter>? = null
    private val body = LinearLayout(context).apply {
        orientation = VERTICAL
        visibility = View.GONE
    }
    private val toggle = Button(context).apply {
        text = "Characters ▾"
        isAllCaps = false
        minHeight = dp(48)
        setOnClickListener {
            val expand = body.visibility != View.VISIBLE
            body.visibility = if (expand) View.VISIBLE else View.GONE
            text = if (expand) "Characters ▴" else "Characters ▾"
            if (expand && cast == null && !loading) load()
        }
    }

    init {
        orientation = VERTICAL
        addView(toggle, LayoutParams(-1, -2))
        addView(body, LayoutParams(-1, -2))
    }

    private fun load() {
        loading = true
        body.removeAllViews()
        body.addView(label("Loading characters…", 14).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE })
        MalCharacters.load(context, malId) { result ->
            loading = false
            if (isAttachedToWindow) result.fold(
                onSuccess = { characters -> cast = characters; render(characters) },
                onFailure = {
                    body.removeAllViews()
                    body.addView(label("Characters are temporarily unavailable.", 14))
                    body.addView(Button(context).apply {
                        text = "Retry characters"
                        isAllCaps = false
                        setOnClickListener { if (!loading) load() }
                    })
                },
            )
        }
    }

    private fun render(characters: List<MalCharacter>) {
        body.removeAllViews()
        if (characters.isEmpty()) {
            body.addView(label("No characters listed.", 14))
            return
        }
        val row = LinearLayout(context)
        body.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        })
        characters.forEach { character ->
            val card = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(6), dp(6), dp(6), dp(7))
                background = rounded(palette.surface)
                isFocusable = true
                contentDescription = "${character.name}, ${character.role.lowercase()} character"
                setOnClickListener { showCharacterDetails(character, this) }
            }
            val fallback = label(character.name.first().uppercaseChar().toString(), 28).apply {
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val portrait = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val imageBox = FrameLayout(context).apply {
                background = rounded(palette.glow)
                clipToOutline = true
                addView(fallback, FrameLayout.LayoutParams(-1, -1))
                addView(portrait, FrameLayout.LayoutParams(-1, -1))
            }
            card.addView(imageBox, LayoutParams(-1, dp(100)))
            card.addView(label(character.name, 14).apply {
                setTypeface(null, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            card.addView(label(character.role, 12).apply { setTextColor(palette.accent) })
            row.addView(card, LayoutParams(dp(114), -2).apply { marginEnd = dp(8) })
            MalCatalog.characterPicture(character.picture, portrait) { result ->
                fallback.visibility = if (result == MalPosterState.PLACEHOLDER) View.VISIBLE else View.INVISIBLE
            }
        }
        body.addView(Button(context).apply {
            text = "View full cast on MyAnimeList"
            isAllCaps = false
            setOnClickListener { openMal("anime/$malId/_/characters") }
        })
        SnapMotion.reveal(body, dp(4))
    }

    internal fun showCharacterDetails(character: MalCharacter, anchor: View? = null): AlertDialog {
        val content = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(18))
        }
        val portraitBox = FrameLayout(context).apply {
            background = rounded(palette.glow)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val initial = label(character.name.first().uppercaseChar().toString(), 30).apply {
            gravity = Gravity.CENTER
        }
        val portrait = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        portraitBox.addView(initial, FrameLayout.LayoutParams(-1, -1))
        portraitBox.addView(portrait, FrameLayout.LayoutParams(-1, -1))
        content.addView(portraitBox, LayoutParams(dp(92), dp(112)))
        MalCatalog.characterPicture(character.picture, portrait) { state ->
            initial.visibility = if (state == MalPosterState.PLACEHOLDER) View.VISIBLE else View.INVISIBLE
        }
        fun detailText(value: String, size: Int) = label(value, size).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setPadding(0, dp(8), 0, dp(5))
        }
        content.addView(detailText("${character.role} character", 15).apply {
            setTextColor(palette.accent)
            setTypeface(null, Typeface.BOLD)
        })
        if (character.alternateName.isNotBlank() && character.alternateName != character.name)
            content.addView(detailText(character.alternateName, 15))
        val rawBiography = character.biography
        if (rawBiography.isNotBlank()) {
            val spoiler = Regex("""(?is)\[spoiler[^]]*].*?\[/spoiler]""")
            val clean = spoiler.replace(rawBiography, "Spoiler omitted").trim()
            content.addView(detailText(clean, 16).apply { setLineSpacing(dp(3).toFloat(), 1f) })
        }
        val dialog = if (SnapAppearance.current(context) == SnapAppearance.MIDNIGHT)
            AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
        else AlertDialog.Builder(context)
        return dialog
            .setTitle(character.name)
            .setView(ScrollView(context).apply { addView(content) })
            .setPositiveButton("Close", null)
            .setOnDismissListener { anchor?.requestFocus() }
            .show()
    }

    private fun openMal(path: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://myanimelist.net/$path"))) }
    }

    private fun label(title: String, size: Int) = TextView(context).apply {
        text = title
        textSize = size.toFloat()
        setTextColor(Color.WHITE)
        setPadding(dp(3), dp(3), dp(3), dp(3))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(10).toFloat()
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
}
