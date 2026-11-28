package org.qosp.notes.ui.editor.markdown

import android.graphics.Bitmap
import android.graphics.Canvas
import android.text.Selection
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ClickableSpan
import android.text.style.BackgroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.TtsSpan
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import io.mockk.mockk
import io.mockk.coVerify
import io.noties.markwon.LinkResolver
import io.noties.markwon.Markwon
import io.noties.markwon.core.spans.CodeSpan
import io.noties.markwon.core.spans.LinkSpan
import io.noties.markwon.core.spans.OrderedListItemSpan
import io.noties.markwon.editor.MarkwonEditor
import io.noties.markwon.ext.tables.TableAwareMovementMethod
import io.noties.markwon.ext.tables.TableRowSpan
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tasklist.TaskListSpan
import io.noties.markwon.image.AsyncDrawableSpan
import org.commonmark.node.OrderedList
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.qosp.notes.data.sync.nodus.integration.MemoryPreferences
import org.qosp.notes.data.sync.nodus.integration.NodusLocalAssets
import org.qosp.notes.di.MarkwonModule
import org.qosp.notes.preferences.PreferenceRepository
import android.text.style.URLSpan
import io.noties.markwon.image.AsyncDrawableScheduler
import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.footnotes.FootnoteReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.data.export.SourceExports
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Supplemental Android fixtures. The pinned central fifteen sources are untouched. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[24,28])
class NativeFootnotesTest {
    private val source="Forward[^beta], again[^beta], finally[^alpha].\n\n[^alpha]: Second footnote.\n[^beta]: First **note**, [manual](https://example.invalid/manual).\n"

    @Test fun actualProductionParserHasUpstreamFootnoteNodesWithoutChangingInput() {
        val bytes=SourceExports.utf8(source)
        val renderer=CorpusRenderer();val root=renderer.markwon.parse(source)
        assertEquals(listOf("beta","beta","alpha"),root.walk().filterIsInstance<FootnoteReference>().map{it.label})
        assertEquals(listOf("alpha","beta"),root.walk().filterIsInstance<FootnoteDefinition>().map{it.label})
        val(view,display)=renderer.render(root)
        try {
            assertTrue(display.toString().contains("Second footnote."))
            assertArrayEquals(bytes,SourceExports.utf8(source))
        }finally{AsyncDrawableScheduler.unschedule(view)}
    }

    @Test fun everyRenderedOccurrenceHasNativeForwardAndBackLinksNotUrlAuthority() {
        val renderer=CorpusRenderer();val root=renderer.markwon.parse(source);val(view,text)=renderer.render(root)
        try {
            val native=text.getSpans(0,text.length,ClickableSpan::class.java).filterNot{it is URLSpan}
            assertEquals("three native references and their three distinct backlinks",6,native.size)
            assertEquals(listOf("https://example.invalid/manual"),text.getSpans(0,text.length,URLSpan::class.java).map{it.url})
            assertTrue(native.all{text.getSpanStart(it)>=0 && text.getSpanEnd(it)>text.getSpanStart(it)})
            assertEquals(6,native.toSet().size)
        }finally{AsyncDrawableScheduler.unschedule(view)}
    }

    @Test fun firstReferencesThenReachableBreadthFirstDefinitionsBoundCyclesAndUnusedBodies() {
        val input="Main[^b], then[^a].\n\n[^a]: Alpha connects[^c].\n[^b]: Beta connects[^d] and itself[^b].\n[^c]: Gamma returns[^a].\n[^d]: Delta.\n[^unused]: Never show[^orphan].\n[^orphan]: Hidden.\n"
        withRendered(input) { _,_,text ->
            val definitions=text.spans(FootnoteDefinitionSpan::class.java).sortedBy{text.getSpanStart(it)}
            assertEquals(listOf("b","a","d","c"),definitions.map{it.label})
            assertEquals(listOf(1,2,3,4),definitions.map{it.number})
            val references=text.spans(FootnoteReferenceSpan::class.java)
            val backlinks=text.spans(FootnoteBacklinkSpan::class.java)
            assertEquals(6,references.size);assertEquals(6,backlinks.size)
            assertEquals(listOf(2,2,1,1),definitions.map{d->references.count{it.destination===d.anchor}})
            references.forEach{r->assertEquals(1,backlinks.count{it.destination===r.reference})}
            assertFalse(text.toString().contains("Never show"));assertFalse(text.toString().contains("Hidden."))
        }
    }

    @Test fun upstreamNormalizedLabelsUseOnlyFirstDefinitionAndOpaqueTargets() {
        withRendered("See[^Ä] and[^ä].\n\n[^Ä]: First definition.\n[^ä]: Duplicate must stay unused.\n") { _,_,text ->
            val definition=text.spans(FootnoteDefinitionSpan::class.java).single()
            assertEquals("Ä",definition.label)
            val references=text.spans(FootnoteReferenceSpan::class.java)
            assertEquals(2,references.size);assertTrue(references.all{it.destination===definition.anchor})
            assertTrue(text.toString().contains("First definition."));assertFalse(text.toString().contains("Duplicate"))
            assertEquals(2,references.map{it.reference}.toSet().size)
        }
    }

    @Test fun repeatedRenderGetsFreshDocumentAndRestoresDefinitionListCounters() {
        val renderer=CorpusRenderer();val root=renderer.markwon.parse("Use[^n].\n\n[^n]: List:\n    \n    7. seven\n    8. eight\n")
        val list=root.walk().filterIsInstance<FootnoteDefinition>().single().walk().filterIsInstance<OrderedList>().single()
        val before=list.markerStartNumber
        val(a,first)=renderer.render(root);val(b,second)=renderer.render(root)
        try {
            assertEquals(7,before);assertEquals(before,list.markerStartNumber)
            assertEquals(first.toString(),second.toString())
            assertEquals(2,first.spans(OrderedListItemSpan::class.java).size)
            assertNotSame(first.spans(FootnoteDocumentSpan::class.java).single().document,second.spans(FootnoteDocumentSpan::class.java).single().document)
            assertNotSame(first.spans(FootnoteReferenceSpan::class.java).single().reference,second.spans(FootnoteReferenceSpan::class.java).single().reference)
        }finally{dispose(a);dispose(b)}
    }

    @Test fun nativeTextViewLayoutScrollsToDefinitionAndBackWithoutReplacingSelection() {
        val input="Reference[^n].\n\n"+(1..50).joinToString("\n\n"){"Paragraph $it keeps the footer below the viewport."}+"\n\n[^n]: Destination body.\n"
        val renderer=CorpusRenderer();val(view,text)=renderer.render(renderer.markwon.parse(input));val scroll=scrolling(view)
        try {
            val selection=text as Spannable
            Selection.setSelection(selection,0,9)
            val beforeStart=Selection.getSelectionStart(selection);val beforeEnd=Selection.getSelectionEnd(selection)
            val reference=text.spans(FootnoteReferenceSpan::class.java).single()
            val definition=text.spans(FootnoteDefinitionSpan::class.java).single()
            assertTrue(view.layout.height>scroll.height)
            assertTrue(reference.navigate(view));assertTrue(scroll.scrollY>0)
            val definitionLine=view.layout.getLineForOffset(text.getSpanStart(definition))
            val top=view.layout.getLineTop(definitionLine)+view.totalPaddingTop-scroll.scrollY
            assertTrue("actual target line is in viewport: $top",top in 0..scroll.height)
            val atFooter=scroll.scrollY
            assertTrue(text.spans(FootnoteBacklinkSpan::class.java).single().navigate(view))
            assertTrue(scroll.scrollY<atFooter)
            assertEquals(beforeStart,Selection.getSelectionStart(selection));assertEquals(beforeEnd,Selection.getSelectionEnd(selection))
        }finally{dispose(view)}
    }

    @Test fun staleEqualLabelAndEqualTextDocumentsCannotReceiveAnotherRenderSpan() {
        val renderer=CorpusRenderer();val root=renderer.markwon.parse("Use[^n].\n\n[^n]: Same words.\n")
        val(view,first)=renderer.render(root);scrolling(view)
        val(oldOther,other)=renderer.render(renderer.markwon.parse("Use[^n].\n\n[^n]: Same words.\n"));scrolling(oldOther)
        try {
            val stale=first.spans(FootnoteReferenceSpan::class.java).single()
            assertTrue(stale.navigate(view));assertFalse(stale.navigate(oldOther))
            renderer.markwon.setParsedMarkdown(view,renderer.markwon.render(root));measure(view.parent as View)
            assertFalse(stale.navigate(view))
            val current=view.text as Spanned
            assertTrue(current.spans(FootnoteReferenceSpan::class.java).single().navigate(view))
            view.text="replacement with no footnotes";measure(view.parent as View)
            assertFalse(stale.navigate(view));assertNotSame(first,other)
        }finally{dispose(view);dispose(oldOther)}
    }

    @Test fun missingLayoutFailsClosedAndEveryActualClickableRangeHasTtsLabel() {
        withRendered(source) { _,view,text ->
            val links=text.spans(FootnoteLinkSpan::class.java)
            assertEquals(6,links.size)
            links.forEach { link ->
                assertFalse(link.navigate(view)) // No measure/layout has run.
                val start=text.getSpanStart(link);val end=text.getSpanEnd(link)
                val tts=text.getSpans(start,end,TtsSpan::class.java).single{ text.getSpanStart(it)==start && text.getSpanEnd(it)==end }
                assertEquals(TtsSpan.TYPE_TEXT,tts.type)
                assertEquals(link.accessibilityLabel,tts.args.getString(TtsSpan.ARG_TEXT))
                assertTrue(link.accessibilityLabel.contains("Footnote",ignoreCase=true))
            }
        }
    }

    @Test @Config(sdk=[28]) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun nestedOrdinaryLinkKeepsItsResolverButNativeReferenceWinsAtMarker() {
        val resolved=mutableListOf<String>();val renderer=CorpusRenderer(LinkResolver{_,url->resolved+=url})
        val(view,text)=renderer.render(renderer.markwon.parse("[Read note[^n]](https://example.invalid/page).\n\n[^n]: Body.\n"));val scroll=scrolling(view)
        try {
            val reference=text.spans(FootnoteReferenceSpan::class.java).single()
            val start=text.getSpanStart(reference)
            assertSame(reference,text.getSpans(start,start,ClickableSpan::class.java).first())
            val offset=start+1;val line=view.layout.getLineForOffset(offset)
            val x=view.layout.getPrimaryHorizontal(offset)+1+view.totalPaddingLeft
            val y=(view.layout.getLineTop(line)+view.layout.getLineBottom(line))/2f+view.totalPaddingTop
            val actual=view.layout.getOffsetForHorizontal(line,x-view.totalPaddingLeft)
            assertTrue("actual touch geometry: marker=$start..${text.getSpanEnd(reference)}, offset=$actual, x=$x",actual in start until text.getSpanEnd(reference))
            touch(view,text as Spannable,x,y)
            assertTrue(resolved.isEmpty())
            text.spans(URLSpan::class.java).single().onClick(view)
            assertEquals(listOf("https://example.invalid/page"),resolved)
            assertTrue(scroll.scrollY>=0)
        }finally{dispose(view)}
    }

    @Test fun actualConfiguredSourceEditorKeepsRawOrderBytesSelectionAndHandlerOffsets() {
        val context=CorpusRenderer().context
        val preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true))
        val app=koinApplication { androidContext(context);modules(module{single{preferences}},MarkwonModule.markwonModule) }
        try {
            val editor=app.koin.get<MarkwonEditor>()
            val field=editor.javaClass.getDeclaredField("markwon").apply{isAccessible=true}
            val editorMarkwon=field.get(editor) as Markwon
            assertFalse(editorMarkwon.plugins.any{it is NativeFootnotesPlugin})
            assertTrue(app.koin.get<Markwon>().plugins.any{it is NativeFootnotesPlugin})
            val raw="\uFEFFUse[^b] then[^a].\r\n\r\n[^a]: ~~alpha~~ `\u00A0e\u0301\u00A0`\r\n[^b]: **beta**\r\n  "
            val editable=SpannableStringBuilder(raw);val selected=raw.indexOf("alpha")
            Selection.setSelection(editable,selected,selected+5)
            repeat(2){editor.process(editable)}
            assertEquals(raw,editable.toString());assertArrayEquals(SourceExports.utf8(raw),SourceExports.utf8(editable.toString()))
            assertEquals(selected,Selection.getSelectionStart(editable));assertEquals(selected+5,Selection.getSelectionEnd(editable))
            val strike=editable.getSpans(0,editable.length,StrikethroughSpan::class.java).single()
            assertEquals("~~alpha~~",editable.subSequence(editable.getSpanStart(strike),editable.getSpanEnd(strike)).toString())
            val code=editable.getSpans(0,editable.length,CodeSpan::class.java).single()
            assertEquals("`\u00A0e\u0301\u00A0`",editable.subSequence(editable.getSpanStart(code),editable.getSpanEnd(code)).toString())
            assertTrue(editable.getSpans(0,editable.length,FootnoteLinkSpan::class.java).isEmpty())
        }finally{app.close()}
    }

    @Test fun footnoteParagraphBoundaryMatchesActualNormalNativeParagraphBoundary() {
        withRendered("First paragraph.\n\nSecond paragraph.") { _,_,normal ->
            withRendered("Main[^a].\n\n[^a]: First paragraph.\n    \n    Second paragraph.\n") { _,_,text ->
                val definition=text.spans(FootnoteDefinitionSpan::class.java).single()
                val body=text.subSequence(text.getSpanStart(definition)+definition.bodyOffset,text.getSpanEnd(definition)).toString()
                assertEquals(normal.toString(),body)
            }
        }
    }

    @Test fun footnoteParagraphBeforeListMatchesActualNormalNativeBlockBoundary() {
        withRendered("First paragraph.\n\n- Item") { _,_,normal ->
            withRendered("Main[^a].\n\n[^a]: First paragraph.\n    \n    - Item\n") { _,_,text ->
                val definition=text.spans(FootnoteDefinitionSpan::class.java).single()
                val body=text.subSequence(text.getSpanStart(definition)+definition.bodyOffset,text.getSpanEnd(definition)).toString()
                assertEquals(normal.toString(),body)
            }
        }
    }

    @Test fun footnoteBodiesKeepTaskStrikeHighlightEscapingCodeAndHtmlInert() {
        val input="Main[^n], escaped \\[^n], literal `[^n]`.\n\n[^n]: ~~removed~~ ~literal~ ==highlight== **bold** *emphasis*.\n    \n    - [x] Done\n    - [ ] Todo\n    \n    <img src=\"https://example.invalid/inert.png\">\n"
        withRendered(input) { renderer,_,text ->
            assertEquals(1,text.spans(FootnoteReferenceSpan::class.java).size)
            assertEquals(1,text.spans(StrikethroughSpan::class.java).size)
            assertEquals(1,text.spans(BackgroundColorSpan::class.java).size)
            assertEquals(1,text.spans(CodeSpan::class.java).size)
            assertEquals(listOf(true,false),text.spans(TaskListSpan::class.java).sortedBy{text.getSpanStart(it)}.map{it.isDone})
            assertTrue(text.toString().contains("~literal~"));assertTrue(text.toString().contains("escaped [^n]"))
            assertTrue(text.spans(AsyncDrawableSpan::class.java).isEmpty());assertTrue(renderer.loads.isEmpty())
        }
    }

    @Test fun reachableChainIsFiniteAndHasOneBodyAndReturnLinkPerEdge() {
        val count=128
        val input="Main[^n0].\n\n"+(0 until count).joinToString("\n"){i->"[^n$i]: Body $i"+(if(i+1<count)" to[^n${i+1}]." else ".")}
        withRendered(input) { _,_,text ->
            val definitions=text.spans(FootnoteDefinitionSpan::class.java).sortedBy{text.getSpanStart(it)}
            assertEquals((0 until count).map{"n$it"},definitions.map{it.label})
            assertEquals(count,text.spans(FootnoteReferenceSpan::class.java).size)
            assertEquals(count,text.spans(FootnoteBacklinkSpan::class.java).size)
            assertEquals((1..count).toList(),definitions.map{it.number})
        }
    }

    @Test fun actualNoteRendererKeepsBodyAssetDestinationsAndOwnNoteFileCallback() {
        val context=CorpusRenderer().context;val assets=mockk<NodusLocalAssets>()
        val renderer=NoteMarkdownRenderer(context,PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)),assets)
        val path="/api/v2/blobs/body-fixture/content";val clicks=mutableListOf<String>()
        val input="Read[^n].\n\n[^n]: ![Body asset]($path) [Download]($path).\n"
        val first=renderer.forNote(41){clicks+="41:$it"}.toMarkdown(input)
        val second=renderer.forNote(42){clicks+="42:$it"}.toMarkdown(input)
        assertEquals(path,first.spans(AsyncDrawableSpan::class.java).single().drawable.destination)
        assertEquals(path,second.spans(AsyncDrawableSpan::class.java).single().drawable.destination)
        assertNotSame(first.spans(FootnoteDocumentSpan::class.java).single().document,second.spans(FootnoteDocumentSpan::class.java).single().document)
        first.spans(FootnoteReferenceSpan::class.java).single().onClick(TextView(context))
        assertTrue(clicks.isEmpty())
        second.spans(LinkSpan::class.java).single().onClick(TextView(context))
        first.spans(LinkSpan::class.java).single().onClick(TextView(context))
        assertEquals(listOf("42:$path","41:$path"),clicks)
        coVerify(exactly=0){assets.resolve(any(),any(),any())} // No scheduled image/HTTP fetch.
    }

    @Test @Config(sdk=[28]) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun actualNativeTableCellTouchAndBacklinkUseVisibleRowAndNeverUrlResolver() {
        val resolved=mutableListOf<String>();val renderer=CorpusRenderer(LinkResolver{_,url->resolved+=url})
        val input="| A | B |\n| --- | --- |\n| ref[^n] | rest |\n\n"+(1..35).joinToString("\n\n"){"Body paragraph $it."}+"\n\n[^n]: Table destination.\n"
        val(view,_)=renderer.render(renderer.markwon.parse(input));val scroll=scrolling(view)
        try {
            assertTrue(view.movementMethod is TableAwareMovementMethod)
            val before=view.text as Spanned
            assertFalse(before.spans(FootnoteBacklinkSpan::class.java).single().navigate(view)) // Cell not drawn yet.
            repeat(3) {
                val bitmap=Bitmap.createBitmap(360,view.height.coerceAtLeast(160),Bitmap.Config.ARGB_8888)
                try{view.draw(Canvas(bitmap))}finally{bitmap.recycle()}
                shadowOf(Looper.getMainLooper()).idle();measure(scroll)
            }
            val text=view.text as Spanned
            val row=text.spans(TableRowSpan::class.java).maxBy{text.getSpanStart(it)}
            val cell=requireNotNull(row.findLayoutForHorizontalOffset(0));val cellText=cell.text as Spanned
            val reference=cellText.spans(FootnoteReferenceSpan::class.java).single()
            val marker=cellText.getSpanStart(reference);val cellLine=cell.getLineForOffset(marker)
            val rootLine=view.layout.getLineForOffset(text.getSpanStart(row))
            val padding=renderer.markwon.requirePlugin(TablePlugin::class.java).theme().tableCellPadding()
            val x=cell.getPrimaryHorizontal(marker)+padding+view.totalPaddingLeft+1
            val y=view.layout.getLineTop(rootLine)+padding+(cell.getLineTop(cellLine)+cell.getLineBottom(cellLine))/2f+view.totalPaddingTop
            val hit=cell.getOffsetForHorizontal(cellLine,x % row.cellWidth())
            assertTrue("actual table marker hit: $hit",hit in marker until cellText.getSpanEnd(reference))
            touch(view,text as Spannable,x,y)
            assertTrue("actual native table touch scrolls to footer",scroll.scrollY>0)
            assertTrue(resolved.isEmpty())
            val atFooter=scroll.scrollY
            assertTrue(text.spans(FootnoteBacklinkSpan::class.java).single().navigate(view))
            assertTrue(scroll.scrollY<atFooter)
            val top=view.layout.getLineTop(rootLine)+view.totalPaddingTop-scroll.scrollY
            assertTrue(top in 0..scroll.height)
        }finally{dispose(view)}
    }

    @Test @Config(sdk=[28]) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun boundedHeightSpannablePreviewJumpsByScrollingItsActualNativeTextLayout() {
        val input="Main[^n].\n\n"+(1..20).joinToString("\n\n"){"Paragraph $it."}+"\n\n[^n]: Hidden footer.\n"
        val renderer=CorpusRenderer();val(view,text)=renderer.render(renderer.markwon.parse(input))
        view.maxLines=2;view.ellipsize=TextUtils.TruncateAt.END;val scroll=scrolling(view)
        try {
            assertTrue(view.layout.height>view.height)
            assertTrue(text.spans(FootnoteReferenceSpan::class.java).single().navigate(view))
            assertTrue(view.scrollY>0)
            val definition=text.spans(FootnoteDefinitionSpan::class.java).single()
            val line=view.layout.getLineForOffset(text.getSpanStart(definition))
            val top=view.layout.getLineTop(line)+view.totalPaddingTop-view.scrollY
            assertTrue("actual destination in bounded TextView: $top",top in 0..view.height)
            val atFooter=view.scrollY
            assertTrue(text.spans(FootnoteBacklinkSpan::class.java).single().navigate(view))
            assertTrue(view.scrollY<atFooter);assertEquals(0,scroll.scrollY)
        }finally{dispose(view)}
    }

    private fun <T> Spanned.spans(type:Class<T>)=getSpans(0,length,type).toList()
    private fun dispose(view:TextView){
        AsyncDrawableScheduler.unschedule(view)
        (view.text as? Spanned)?.let{text->text.getSpans(0,text.length,TableRowSpan::class.java).forEach{it.invalidator(null)}}
    }
    private fun withRendered(input:String,block:(CorpusRenderer,TextView,Spanned)->Unit) {
        val renderer=CorpusRenderer();val(view,text)=renderer.render(renderer.markwon.parse(input))
        try{block(renderer,view,text)}finally{dispose(view)}
    }
    private fun measure(view:View) {
        view.measure(View.MeasureSpec.makeMeasureSpec(360,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(160,View.MeasureSpec.EXACTLY))
        view.layout(0,0,360,160)
    }
    private fun scrolling(view:TextView):ScrollView {
        val scroll=ScrollView(view.context)
        scroll.addView(view,ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT))
        measure(scroll)
        return scroll
    }
    private fun touch(view:TextView,text:Spannable,x:Float,y:Float) {
        val down=MotionEvent.obtain(1,1,MotionEvent.ACTION_DOWN,x,y,0);val up=MotionEvent.obtain(1,2,MotionEvent.ACTION_UP,x,y,0)
        try{view.movementMethod.onTouchEvent(view,text,down);assertTrue(view.movementMethod.onTouchEvent(view,text,up))}
        finally{down.recycle();up.recycle()}
    }
}
