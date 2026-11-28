package org.qosp.notes.ui.main

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.navigation.NavigationView
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.R
import org.qosp.notes.data.sync.nodus.integration.MemoryPreferences
import org.qosp.notes.databinding.FragmentMainBinding
import org.qosp.notes.preferences.*
import org.qosp.notes.ui.tasks.TasksAdapter
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class KeepAppearanceTest {
    private fun themed(palette: Int? = null): Context {
        val configuration = Configuration(RuntimeEnvironment.getApplication().resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        }
        return ContextThemeWrapper(RuntimeEnvironment.getApplication().createConfigurationContext(configuration), R.style.AppTheme).apply {
            theme.applyStyle(R.style.NodusAppearance, true)
            theme.applyStyle(R.style.NodusAccent, true)
            palette?.let { theme.applyStyle(it, true) }
        }
    }
    private fun Context.color(attribute: Int): Int = TypedValue().also {
        assertTrue(theme.resolveAttribute(attribute, it, true))
    }.data

    @Test fun appearancePersistsLocallyWithoutChangingLegacyAccentOrEditorChoices(): Unit = runBlocking {
        val preferences = PreferenceRepository(MemoryPreferences(), mockk(relaxed = true))
        assertEquals(ThemeMode.SYSTEM, preferences.getAll().first().themeMode)
        assertEquals(ColorScheme.NODUS, preferences.getAll().first().colorScheme)
        assertEquals(DefaultEditorMode.EDIT, preferences.getAll().first().defaultEditorMode)
        preferences.set(ColorScheme.BLUE)
        preferences.set(DefaultEditorMode.VIEW)
        for (mode in ThemeMode.entries) {
            preferences.set(mode)
            val stored = preferences.getAll().first()
            assertEquals(mode, stored.themeMode)
            assertEquals(ColorScheme.BLUE, stored.colorScheme)
            assertEquals(DefaultEditorMode.VIEW, stored.defaultEditorMode)
            if (mode.paletteStyle != null) assertEquals(AppCompatDelegate.MODE_NIGHT_YES, mode.mode)
        }
    }

    @Test fun namedPalettesUseWebCanvasRolesWithoutRecoloringAnExplicitNote() {
        val originalNoteRed = themed().color(R.attr.colorNoteRed)
        for ((mode, canvas) in listOf(ThemeMode.CATPPUCCIN to "#181825", ThemeMode.NORD to "#2e3440", ThemeMode.DRACULA to "#222330")) {
            val context = themed(mode.paletteStyle)
            assertEquals(Color.parseColor(canvas), context.color(R.attr.colorBackground))
            assertEquals(originalNoteRed, context.color(R.attr.colorNoteRed))
            // The real drawer requires resource-backed text colors, not inline color literals.
            assertNotNull(NavigationView(context))
        }
    }

    @Test fun quickComposerAndChecklistInflateWithReadableDefaultTaskText() {
        val context = themed(R.style.NodusAppearanceCatppuccin)
        val binding = FragmentMainBinding.inflate(LayoutInflater.from(context))
        assertEquals(context.getString(R.string.nodus_quick_note), binding.quickNote.text.toString())
        assertTrue(binding.quickNote.isFocusable)
        assertTrue(binding.quickChecklist.contentDescription.isNotBlank())
        val holder = TasksAdapter(false, null).onCreateViewHolder(FrameLayout(context), 0)
        assertTrue(holder.itemView.findViewById<TextView>(R.id.edit_text).textSize > 0f)
    }
}
