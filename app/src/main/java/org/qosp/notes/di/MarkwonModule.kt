package org.qosp.notes.di

import android.content.Context
import android.text.style.BackgroundColorSpan
import android.text.util.Linkify.EMAIL_ADDRESSES
import android.text.util.Linkify.WEB_URLS
import android.util.TypedValue
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.LinkResolverDef
import io.noties.markwon.LinkResolver
import org.qosp.notes.ui.editor.markdown.NoteMarkdownRenderer
import io.noties.markwon.Markwon
import io.noties.markwon.Markwon.builder
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.SoftBreakAddsNewLinePlugin
import io.noties.markwon.SpanFactory
import io.noties.markwon.editor.MarkwonEditor
import io.noties.markwon.editor.handler.EmphasisEditHandler
import io.noties.markwon.editor.handler.StrongEmphasisEditHandler
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tasklist.TaskListPlugin
import io.noties.markwon.linkify.LinkifyPlugin
import io.noties.markwon.movement.MovementMethodPlugin
import org.qosp.notes.ui.editor.markdown.LegacyDelimiterPlugin
import org.qosp.notes.ui.editor.markdown.NativeFootnotesPlugin
import me.saket.bettermovementmethod.BetterLinkMovementMethod.getInstance
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module
import org.qosp.notes.R.attr.colorBackground
import org.qosp.notes.R.attr.colorMarkdownTask
import org.qosp.notes.R.attr.colorNoteTextHighlight
import org.qosp.notes.R.attr.colorOnPrimary
import org.qosp.notes.R.attr.colorPrimary
import org.qosp.notes.R.attr.colorTaskDone
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.ui.editor.markdown.BlockQuoteHandler
import org.qosp.notes.ui.editor.markdown.CodeBlockHandler
import org.qosp.notes.ui.editor.markdown.CodeHandler
import org.qosp.notes.ui.editor.markdown.HeadingHandler
import org.qosp.notes.ui.editor.markdown.MarkdownTaskPlugin
import org.qosp.notes.ui.editor.markdown.StrikethroughHandler
import org.qosp.notes.ui.utils.coil.CoilImagesPlugin
import org.qosp.notes.ui.utils.resolveAttribute

object MarkwonModule {

    val markwonModule = module {
        factory<Markwon> { getMarkwon(context = androidContext(), preferenceRepository = get()) }
        single { NoteMarkdownRenderer(androidContext(), get(), get()) }
        // Editor offset mapping operates on raw source order, not a display footer/reordered bodies.
        factory<MarkwonEditor> { getMarkWonEditor(getMarkwon(androidContext(),get(),footnotes = false)) }
    }

    internal fun getMarkwon(context: Context, preferenceRepository: PreferenceRepository,
        images: CoilImagesPlugin = CoilImagesPlugin.create(context, preferenceRepository),
        links: LinkResolver = LinkResolverDef(),
        footnotes: Boolean = true,
        interactiveTasks: Boolean = false,
    ): Markwon = builder(context)
        .usePlugin(LinkifyPlugin.create(EMAIL_ADDRESSES or WEB_URLS))
        .usePlugin(SoftBreakAddsNewLinePlugin.create())
        .usePlugin(MovementMethodPlugin.create(getInstance()))
        .usePlugin(LegacyDelimiterPlugin(SpanFactory { _, _ ->
            val typedValue = TypedValue()
            context.theme.resolveAttribute(colorNoteTextHighlight, typedValue, true)
            BackgroundColorSpan(typedValue.data)
        }))
        .usePlugin(TablePlugin.create(context))
        .usePlugin(object : AbstractMarkwonPlugin() {
            override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                builder.linkResolver(links)
            }
        })
        .usePlugin(images)
        .apply {
            val outlineColor = context.resolveAttribute(colorMarkdownTask)
            val checkedFillColor = context.resolveAttribute(colorPrimary) ?: outlineColor
            val checkMarkColor = context.resolveAttribute(colorOnPrimary) ?: context.resolveAttribute(colorBackground)
            val taskPlugin = if (checkedFillColor != null && outlineColor != null && checkMarkColor != null)
                TaskListPlugin.create(checkedFillColor, outlineColor, checkMarkColor)
            else TaskListPlugin.create(context)
            usePlugin(taskPlugin)
            usePlugin(MarkdownTaskPlugin(context.resolveAttribute(colorTaskDone) ?: outlineColor, interactiveTasks))
            if (footnotes) usePlugin(NativeFootnotesPlugin(context))
        }
        .build()

    private fun getMarkWonEditor(markwon: Markwon): MarkwonEditor {
        return MarkwonEditor.builder(markwon)
            .useEditHandler(EmphasisEditHandler())
            .useEditHandler(StrongEmphasisEditHandler())
            .useEditHandler(CodeHandler())
            .useEditHandler(CodeBlockHandler())
            .useEditHandler(BlockQuoteHandler())
            .useEditHandler(StrikethroughHandler())
            .useEditHandler(HeadingHandler())
            .build()
    }

}
