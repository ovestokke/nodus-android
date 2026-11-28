package org.qosp.notes.ui.settings

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.res.ResourcesCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.qosp.notes.R
import org.qosp.notes.preferences.AppPreferences
import org.qosp.notes.preferences.ThemeMode
import org.qosp.notes.ui.utils.dp
import org.qosp.notes.ui.utils.resolveAttribute

internal fun showAppearanceDialog(
    context: Context,
    preferences: AppPreferences,
    selected: (ThemeMode) -> Unit,
) {
    val grid = GridLayout(context).apply {
        columnCount = 2
        setPadding(12.dp(context), 8.dp(context), 12.dp(context), 8.dp(context))
    }
    val scroll = ScrollView(context).apply {
        addView(grid, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    val dialog = MaterialAlertDialogBuilder(context)
        .setTitle(R.string.nodus_appearance)
        .setView(scroll)
        .setNegativeButton(android.R.string.cancel, null)
        .create()
    ThemeMode.entries.forEach { mode ->
        grid.addView(MaterialButton(context).apply {
            layoutParams = GridLayout.LayoutParams().apply {
                width = 0
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                rowSpec = GridLayout.spec(GridLayout.UNDEFINED, GridLayout.FILL)
                setMargins(4.dp(context), 4.dp(context), 4.dp(context), 4.dp(context))
            }
            minHeight = 64.dp(context)
            setText(mode.nameResource)
            isAllCaps = false
            textSize = 13f
            typeface = ResourcesCompat.getFont(context, R.font.inter_font_family)
            letterSpacing = 0f
            maxLines = 2
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            insetTop = 0
            insetBottom = 0
            cornerRadius = 8.dp(context)
            elevation = 0f
            stateListAnimator = null
            backgroundTintList = ColorStateList.valueOf(checkNotNull(context.resolveAttribute(R.attr.colorSurface)))
            setPadding(10.dp(context), 0, 10.dp(context), 0)
            icon = appearanceSwatch(context, mode, preferences)
            iconTint = null
            iconSize = 32.dp(context)
            iconPadding = 8.dp(context)
            isCheckable = true
            isChecked = mode == preferences.themeMode
            strokeWidth = (if (isChecked) 2 else 1).dp(context)
            strokeColor = ColorStateList.valueOf(checkNotNull(context.resolveAttribute(if (isChecked) R.attr.colorPrimary else R.attr.colorOutline)))
            setTextColor(checkNotNull(context.resolveAttribute(android.R.attr.textColorPrimary)))
            setOnClickListener {
                dialog.dismiss()
                if (mode != preferences.themeMode) selected(mode)
            }
        })
    }
    dialog.show()
}

private fun appearanceSwatch(context: Context, mode: ThemeMode, preferences: AppPreferences): LayerDrawable {
    val night = when (mode.mode) {
        AppCompatDelegate.MODE_NIGHT_YES -> Configuration.UI_MODE_NIGHT_YES
        AppCompatDelegate.MODE_NIGHT_NO -> Configuration.UI_MODE_NIGHT_NO
        else -> Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    }
    val configuration = Configuration(context.resources.configuration).apply {
        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
    }
    val sample = ContextThemeWrapper(context.createConfigurationContext(configuration), R.style.AppTheme).apply {
        theme.applyStyle(R.style.NodusAppearance, true)
        theme.applyStyle(preferences.colorScheme.styleResource, true)
        if (mode.paletteStyle == null && night == Configuration.UI_MODE_NIGHT_YES) {
            preferences.darkThemeMode.styleResource?.let { theme.applyStyle(it, true) }
        }
        mode.paletteStyle?.let { theme.applyStyle(it, true) }
    }
    fun fill(attribute: Int) = GradientDrawable().apply {
        cornerRadius = 3.dp(context).toFloat()
        setColor(checkNotNull(sample.resolveAttribute(attribute)))
    }
    return LayerDrawable(arrayOf(
        fill(R.attr.colorBackground).apply {
            setSize(32.dp(context), 26.dp(context))
            setStroke(1.dp(context), checkNotNull(sample.resolveAttribute(R.attr.colorOutline)))
        },
        fill(R.attr.colorNoteDefault),
        fill(R.attr.colorPrimary),
    )).apply {
        setLayerInset(1, 5.dp(context), 5.dp(context), 5.dp(context), 5.dp(context))
        setLayerInset(2, 18.dp(context), 16.dp(context), 5.dp(context), 5.dp(context))
    }
}
