package org.qosp.notes.ui.editor.markdown

import android.content.Context
import android.text.Spanned
import android.text.SpannedString
import android.text.style.StrikethroughSpan
import android.text.style.URLSpan
import android.view.ContextThemeWrapper
import android.widget.TextView
import coil.ImageLoader
import coil.request.Disposable
import coil.request.ImageRequest
import io.mockk.*
import io.noties.markwon.*
import io.noties.markwon.core.spans.*
import io.noties.markwon.ext.tables.TableSpan
import io.noties.markwon.ext.tables.TableRowSpan
import io.noties.markwon.ext.tasklist.TaskListSpan
import io.noties.markwon.image.AsyncDrawable
import io.noties.markwon.image.AsyncDrawableSpan
import io.noties.markwon.image.AsyncDrawableScheduler
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.commonmark.node.*
import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.footnotes.FootnoteReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.R
import org.qosp.notes.data.export.*
import org.qosp.notes.data.sync.nodus.integration.MemoryPreferences
import org.qosp.notes.di.MarkwonModule
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.ui.utils.coil.CoilImagesPlugin
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.nio.file.Files

/** Semantic display observation removes only Markwon's two proven CodeSpan layout pads.
 * User NBSP, raw source, code contents and Unicode composition are never normalized away. */
private fun semanticDisplayText(rendered:Spanned):String {
    val pads=mutableSetOf<Int>()
    for(span in rendered.getSpans(0,rendered.length,CodeSpan::class.java)) {
        val start=rendered.getSpanStart(span);val end=rendered.getSpanEnd(span)
        assertTrue("generated code padding",end-start>=2 && rendered[start]=='\u00A0' && rendered[end-1]=='\u00A0')
        pads+=start;pads+=end-1
    }
    val text=StringBuilder(rendered.toString())
    pads.sortedDescending().forEach{text.deleteCharAt(it)}
    return normalized(text.toString())
}

/** Typed AST observations must ALSO be corroborated by actual production renderer spans.
 * No source rewrite, network or independently authored replacement fixture is involved.
 */
internal fun verifyCorpusCase(case:MarkdownCase,root:Node,rendered:Spanned,htmlLoads:List<String>,markwon:Markwon,parsed:MarkdownExpected=observations(root)) {
    val expected=MarkdownCorpus.json.encodeToJsonElement(case.expected).jsonObject
    val actual=MarkdownCorpus.json.encodeToJsonElement(parsed).jsonObject
    for((key,value)in expected)if(key !in setOf("textContains","inertHtml","footnotes"))assertEquals("${case.id}:$key AST",value,actual[key])
    case.expected.textContains?.forEach{assertTrue("${case.id}: text '$it'",semanticDisplayText(rendered).contains(it))}
    fun <T> spans(type:Class<T>)=rendered.getSpans(0,rendered.length,type).toList()
    fun spanText(span:Any)=normalized(rendered.subSequence(rendered.getSpanStart(span),rendered.getSpanEnd(span)).toString())
    case.expected.headings?.let{facts->
        val spans=spans(HeadingSpan::class.java).sortedBy{rendered.getSpanStart(it)}
        assertEquals("${case.id}: heading render",facts,spans.map{HeadingFact(it.level,spanText(it))})
    }
    case.expected.inline?.let{facts->
        val types=mapOf("strong" to StrongEmphasisSpan::class.java,"emphasis" to EmphasisSpan::class.java,"strikethrough" to StrikethroughSpan::class.java,"code" to CodeSpan::class.java)
        for((kind,type)in types) {
            val renderedSpans=spans(type)
            val matching=facts.filter{it.kind==kind}
            assertEquals("${case.id}: $kind render count",matching.size,renderedSpans.size)
            val texts=renderedSpans.sortedWith(compareBy({rendered.getSpanStart(it)},{-rendered.getSpanEnd(it)})).map{span->
                if(kind!="code")spanText(span) else {
                    val raw=rendered.subSequence(rendered.getSpanStart(span),rendered.getSpanEnd(span)).toString()
                    // Core4.6.2 inserts exactly one layout NBSP around CodeSpan. Remove only
                    // those generated pads BEFORE semantic normalization, never source NBSP.
                    assertTrue("${case.id}: generated code padding",raw.length>=2 && raw.first()=='\u00A0' && raw.last()=='\u00A0')
                    normalized(raw.substring(1,raw.length-1))
                }
            }
            assertEquals("${case.id}: $kind render text",matching.map{it.text},texts)
        }
    }
    case.expected.lists?.let{facts->
        assertEquals("${case.id}: bullet render",facts.filterNot{it.ordered}.sumOf{it.items.size},spans(BulletListItemSpan::class.java).size)
        assertEquals("${case.id}: ordered render",facts.filter{it.ordered}.sumOf{it.items.size},spans(OrderedListItemSpan::class.java).size)
    }
    case.expected.tasks?.let{facts->
        val spans=spans(TaskListSpan::class.java).sortedBy{rendered.getSpanStart(it)}
        assertEquals("${case.id}: task render",facts,spans.map{TaskFact(spanText(it),it.isDone)})
    }
    case.expected.blockquotes?.let{assertEquals("${case.id}: quote render",it,spans(BlockQuoteSpan::class.java).sortedBy{rendered.getSpanStart(it)}.map(::spanText))}
    case.expected.lineBreaks?.let {
        // Check actual newline placement in each break-bearing paragraph, not block separators.
        root.walk().filterIsInstance<Paragraph>().filter{p->p.walk().any{it is SoftLineBreak || it is HardLineBreak}}.forEach{p->
            assertTrue("${case.id}: rendered breaks",rendered.toString().contains(p.text().trimEnd('\n')))
        }
    }
    case.expected.tables?.let{facts->
        assertEquals("${case.id}: table render",facts.size,spans(TableSpan::class.java).size)
        assertEquals("${case.id}: table row render",facts.sumOf{it.rows.size+1},spans(TableRowSpan::class.java).size)
    }
    case.expected.codeBlocks?.let{facts->
        val spans=spans(CodeBlockSpan::class.java).sortedBy{rendered.getSpanStart(it)}
        assertEquals("${case.id}: code render count",facts.size,spans.size)
        facts.zip(spans).forEach{(fact,span)->assertTrue("${case.id}: literal code render",lineEndings(rendered.subSequence(rendered.getSpanStart(span),rendered.getSpanEnd(span)).toString()).contains(fact.text.trimEnd('\n')))}
    }
    case.expected.links?.let{facts->
        val spans=spans(URLSpan::class.java).sortedBy{rendered.getSpanStart(it)}
        assertEquals("${case.id}: link render",facts,spans.map{LinkFact(spanText(it),it.url)})
    }
    case.expected.images?.let{facts->
        val spans=spans(AsyncDrawableSpan::class.java).sortedBy{rendered.getSpanStart(it)}
        assertEquals("${case.id}: image render destinations",facts.map{it.destination},spans.map{it.drawable.destination})
    }
    case.expected.footnotes?.let { facts ->
        val definitions=spans(FootnoteDefinitionSpan::class.java).sortedBy{rendered.getSpanStart(it)}
        val references=spans(FootnoteReferenceSpan::class.java)
        val backlinks=spans(FootnoteBacklinkSpan::class.java)
        val observed=definitions.map { definition ->
            val start=rendered.getSpanStart(definition)+definition.bodyOffset
            val end=rendered.getSpanEnd(definition)
            assertTrue("${case.id}: real native body range",start<=end)
            FootnoteFact(definition.label,references.count{it.destination===definition.anchor},
                normalized(rendered.subSequence(start,end).toString()))
        }
        assertEquals("${case.id}: native footnote facts",facts,observed)
        assertEquals("${case.id}: all native occurrences",facts.sumOf{it.references},references.size)
        assertEquals("${case.id}: every occurrence has a backlink",references.size,backlinks.size)
        references.forEach { reference ->
            assertEquals("${case.id}: exact opaque return target",1,backlinks.count{it.destination===reference.reference})
            assertEquals("${case.id}: live definition target",1,definitions.count{it.anchor===reference.destination})
        }
        // Independent typed upstream AST evidence; do not substitute source-matched/fabricated facts.
        val astDefinitions=DefinitionMap(FootnoteDefinition::class.java)
        root.walk().filterIsInstance<FootnoteDefinition>().forEach{astDefinitions.putIfAbsent(it.label,it)}
        val astReferences=root.walk().filterIsInstance<FootnoteReference>()
        assertEquals("${case.id}: upstream reference nodes",references.size,astReferences.size)
        facts.forEach { fact ->
            val definition=requireNotNull(astDefinitions.get(fact.label))
            assertEquals(fact.text,normalized(definition.text()))
            assertEquals(fact.references,astReferences.count{astDefinitions.get(it.label)===definition})
        }
    }
    case.expected.inertHtml?.let {
        assertTrue(it);assertTrue("${case.id}: raw HTML fetch",htmlLoads.isEmpty())
        assertTrue("${case.id}: raw HTML image",spans(AsyncDrawableSpan::class.java).isEmpty())
        assertFalse("${case.id}: active HTML plugin",markwon.plugins.any{it.javaClass.name.contains("html",ignoreCase=true)})
        // Actual output target is native TextView, not a WebView/HTML evaluator.
    }
}

internal class CorpusRenderer(links:LinkResolver=LinkResolver{_,_->},footnotes:Boolean=true) {
    val context:Context=ContextThemeWrapper(RuntimeEnvironment.getApplication(),R.style.AppTheme)
    val loads=mutableListOf<String>()
    private val loader=mockk<ImageLoader>().also{loader->every{loader.enqueue(any())} returns mockk<Disposable>(relaxed=true)}
    private val images=CoilImagesPlugin.create(object:CoilImagesPlugin.CoilStore {
        override fun load(drawable:AsyncDrawable):ImageRequest {loads+=drawable.destination;return ImageRequest.Builder(context).data(null).build()}
        override fun cancel(disposable:Disposable){disposable.dispose()}
    },loader)
    val markwon=MarkwonModule.getMarkwon(context,PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)),images,links,footnotes)
    fun render(root:Node):Pair<TextView,Spanned> {
        val view=TextView(context);markwon.setParsedMarkdown(view,markwon.render(root))
        return view to (view.text as Spanned)
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk=[28])
class MarkdownCorpusTest internal constructor(private val case:MarkdownCase) {
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="{0}")
        fun cases():List<Array<Any>> = MarkdownCorpus.load().cases.map{arrayOf(it)}
    }
    @Test fun centralSemanticsHaveActualRenderStructure() {
        val renderer=CorpusRenderer();val root=renderer.markwon.parse(case.source)
        val parsed=observations(root) // Core renderer advances OrderedList.startNumber while producing item spans.
        val(view,display)=renderer.render(root)
        try {
            verifyCorpusCase(case,root,display,renderer.loads,renderer.markwon,parsed)
        } finally {AsyncDrawableScheduler.unschedule(view)}
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
class MarkdownCorpusContractTest {
    @Test fun pinAndClosedShapeRejectUnknownOrWrongTypesAndSchema() {
        val corpus=MarkdownCorpus.load();assertEquals(15,corpus.cases.size)
        val valid="""{"schema":"nodus.markdown-corpus/v1","cases":[{"id":"test","source":"x","features":["commonmark-headings"],"expected":{"headings":[]}}]}"""
        MarkdownCorpus.decode(valid)
        for(changed in listOf(valid.replace("\"schema\":","\"extra\":true,\"schema\":"),valid.replace("\"headings\":[]","\"unknown\":[]"),valid.replace("corpus/v1","corpus/v2"),valid.replace("\"id\":\"test\"","\"id\":\"1test\""),valid.replace("\"source\":\"x\"","\"source\":1"),valid.replace("\"headings\":[]","\"headings\":null"),valid.replace("\"headings\":[]","\"lineBreaks\":-1"))) {
            assertThrows(Exception::class.java){MarkdownCorpus.decode(changed)}
        }
    }
    @Test fun plainTextCannotPassAnyStructuralCase() {
        val renderer=CorpusRenderer()
        for(case in MarkdownCorpus.load().cases.filter{it.expected.headings!=null || it.expected.lists!=null || it.expected.tasks!=null || it.expected.tables!=null || it.expected.footnotes?.isNotEmpty()==true}) {
            val root=renderer.markwon.parse(case.source)
            assertThrows(AssertionError::class.java){verifyCorpusCase(case,root,SpannedString(root.text()),emptyList(),renderer.markwon)}
        }
    }
    @Test fun generatedCodePaddingDoesNotStripUserNbsp() {
        val source="`\u00A0e\u0301\u00A0`"
        val case=MarkdownCase("code-padding-guard",source,listOf("commonmark-code"),MarkdownExpected(inline=listOf(InlineFact("code","\u00A0e\u0301\u00A0")),links=emptyList()))
        val renderer=CorpusRenderer();val root=renderer.markwon.parse(source);val parsed=observations(root)
        val(view,display)=renderer.render(root)
        try {
            verifyCorpusCase(case,root,display,renderer.loads,renderer.markwon,parsed)
            assertEquals("`\u00A0e\u0301\u00A0`",source)
            for(wrong in listOf("e\u0301","\u00A0é\u00A0")) {
                val changed=case.copy(expected=case.expected.copy(inline=listOf(InlineFact("code",wrong))))
                assertThrows(AssertionError::class.java){verifyCorpusCase(changed,root,display,renderer.loads,renderer.markwon,parsed)}
            }
        } finally {AsyncDrawableScheduler.unschedule(view)}
    }
    @Test fun textContainsRemovesOnlyGeneratedCodePadsNotUserNbspOrComposition() {
        val source="Literal `\u00A0e\u0301\u00A0` and [^missing]."
        val expected="Literal \u00A0e\u0301\u00A0 and [^missing]."
        val case=MarkdownCase("text-padding-guard",source,listOf("commonmark-code","footnotes"),
            MarkdownExpected(textContains=listOf(expected),inline=listOf(InlineFact("code","\u00A0e\u0301\u00A0")),footnotes=emptyList()))
        val renderer=CorpusRenderer();val root=renderer.markwon.parse(source);val parsed=observations(root)
        val(view,display)=renderer.render(root)
        try {
            verifyCorpusCase(case,root,display,renderer.loads,renderer.markwon,parsed)
            for(wrong in listOf("Literal e\u0301 and [^missing].","Literal \u00A0é\u00A0 and [^missing]."))
                assertThrows(AssertionError::class.java){verifyCorpusCase(case.copy(expected=case.expected.copy(textContains=listOf(wrong))),root,display,renderer.loads,renderer.markwon,parsed)}
            assertEquals("A\u00A0B",semanticDisplayText(SpannedString("A\u00A0B")))
            assertEquals(source,"Literal `\u00A0e\u0301\u00A0` and [^missing].")
        }finally{AsyncDrawableScheduler.unschedule(view)}
    }
    @Test fun exactlyThreeCentralFootnoteCasesHaveRealNativeContracts() {
        val cases=MarkdownCorpus.load().cases.filter{"footnotes" in it.features}
        assertEquals(listOf("footnote-single","footnotes-repeated-and-linked","footnote-missing-and-code"),cases.map{it.id})
        val renderer=CorpusRenderer()
        assertTrue(renderer.markwon.plugins.any{it is NativeFootnotesPlugin})
        for(case in cases){
            val root=renderer.markwon.parse(case.source);val parsed=observations(root)
            val(view,display)=renderer.render(root)
            try{verifyCorpusCase(case,root,display,renderer.loads,renderer.markwon,parsed)}
            finally{AsyncDrawableScheduler.unschedule(view)}
        }
    }
    @Test fun renderedNormalizationNeverTouchesNbspOrUnicodeComposition() {
        assertEquals("A B\u00A0 e\u0301",normalized(" \tA\r\nB\u00A0 e\u0301 \u000C"))
        assertEquals(" x  \ny\t\n",lineEndings(" x  \r\ny\t\r"))
    }
    @Test fun allCentralSourcesExportByteExactlyIncludingUnsupportedSyntax():Unit=runBlocking {
        val directory=Files.createTempDirectory("markdown-corpus-export-unit").toFile()
        try {
            val exports=SourceExports(directory){}
            for(case in MarkdownCorpus.load().cases) {
                val snapshot=exports.capture(SourceExportInput(1,case.id,case.source,SourceProvenance.ROOM))
                val output=ByteArrayOutputStream();exports.write(snapshot.id){output}
                assertArrayEquals(case.id,SourceExports.utf8(case.source),output.toByteArray())
                assertEquals(case.source,exports.get(snapshot.id).source)
            }
        } finally {directory.deleteRecursively()} // Disposable unit fixtures only, never real-API evidence.
    }
}
