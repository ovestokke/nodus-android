package org.qosp.notes.ui.editor.markdown

import android.text.SpannableStringBuilder
import android.text.style.BackgroundColorSpan
import android.text.style.StrikethroughSpan
import io.noties.markwon.Markwon
import io.noties.markwon.editor.MarkwonEditor
import io.noties.markwon.image.AsyncDrawableScheduler
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.data.export.SourceExports
import org.qosp.notes.di.MarkwonModule
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Android-owned compatibility fixtures; not changes to the central corpus or source semantics. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[24,28])
class MarkwonParserCompatibilityTest {
    @Test fun legacyTwoCharacterDelimiterRunsRetainActualNativeSpanSemantics() {
        data class Case(val source:String,val text:String,val highlight:Int=0,val strike:Int=0)
        val cases=listOf(
            Case("~one~","~one~"),Case("~~one~~","one",strike=1),
            Case("pre ~~~one~~~ post","pre ~one~ post",strike=1),Case("pre ~~~~one~~~~ post","pre one post",strike=2),
            Case("~~one~~~","one~",strike=1),Case("pre ~~~one~~ post","pre ~one post",strike=1),
            Case("==one==","one",highlight=1),Case("====one====","one",highlight=2),
            Case("==one===","one=",highlight=1),Case("===one==","=one",highlight=1),
            Case("\\==escaped==","==escaped=="),Case("\\~~escaped~~","~~escaped~~"),
            Case("`==literal== ~~literal~~`","\u00a0==literal== ~~literal~~\u00a0"),
            Case("==one **two**==","one two",highlight=1),Case("~~one *two*~~","one two",strike=1),
        )
        val renderer=CorpusRenderer()
        for(case in cases){
            val root=renderer.markwon.parse(case.source);val(view,text)=renderer.render(root)
            try {
                assertEquals(case.source,case.text,text.toString())
                assertEquals(case.source,case.highlight,text.getSpans(0,text.length,BackgroundColorSpan::class.java).size)
                assertEquals(case.source,case.strike,text.getSpans(0,text.length,StrikethroughSpan::class.java).size)
            }finally{AsyncDrawableScheduler.unschedule(view)}
        }
    }

    @Test fun actualConfiguredEditorHandlersPreserveRawSourceBytesAndValidOffsets() {
        val renderer=CorpusRenderer()
        val factory=MarkwonModule::class.java.getDeclaredMethod("getMarkWonEditor",Markwon::class.java).apply{isAccessible=true}
        val editor=factory.invoke(MarkwonModule,renderer.markwon) as MarkwonEditor
        val source="\uFEFF# Heading\r\n\r\n**bold** *emphasis* ~~strike~~ ==highlight== `\u00a0e\u0301\u00a0`\r\n\r\n> quoted\r\n\r\n```kotlin\r\nval x = 1\r\n```\r\n\t  "
        val editable=SpannableStringBuilder(source);val bytes=SourceExports.utf8(source)
        editor.process(editable)
        assertEquals(source,editable.toString());assertArrayEquals(bytes,SourceExports.utf8(editable.toString()))
        val spans=editable.getSpans(0,editable.length,Any::class.java)
        assertTrue(spans.isNotEmpty())
        spans.forEach{assertTrue(editable.getSpanStart(it)>=0);assertTrue(editable.getSpanEnd(it)<=source.length)}
        editor.process(editable)
        assertEquals(source,editable.toString());assertArrayEquals(bytes,SourceExports.utf8(editable.toString()))
    }
}
