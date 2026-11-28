package org.qosp.notes.ui.editor.markdown

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import org.commonmark.node.*
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.tables.*
import io.noties.markwon.ext.tasklist.TaskListItem
import java.security.MessageDigest

/** Generated corpus data is owned centrally. This is a test schema, not a note/API model. */
@Serializable internal data class MarkdownCorpus(val schema:String,val cases:List<MarkdownCase>) {
    companion object {
        const val SHA256="f79ed7faea83a9df8615469dca3e23a013bcb9a2c8cc6caa71466506f69ae251"
        val json=Json {ignoreUnknownKeys=false;encodeDefaults=false}
        fun load():MarkdownCorpus {
            val bytes=requireNotNull(MarkdownCorpus::class.java.getResourceAsStream("/markdown/markdown-v1.json")).use{it.readBytes()}
            check(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}==SHA256)
            val source=bytes.toString(Charsets.UTF_8)
            check(source.toByteArray(Charsets.UTF_8).contentEquals(bytes))
            return decode(source).also{check(it.cases.size==15)}
        }
        fun decode(text:String):MarkdownCorpus=json.decodeFromString<MarkdownCorpus>(text).also {corpus->
            require(json.encodeToJsonElement(corpus)==json.parseToJsonElement(text)) // Reject type coercion, explicit null optional keys and noninteger numbers.
            require(corpus.schema=="nodus.markdown-corpus/v1" && corpus.cases.isNotEmpty())
            require(corpus.cases.map{it.id}.distinct().size==corpus.cases.size)
            corpus.cases.forEach{case->
                require(case.id.matches(Regex("[a-z][a-z0-9]*(?:-[a-z0-9]+)*")))
                require(case.features.isNotEmpty() && case.features.distinct().size==case.features.size && case.features.all{it in FEATURES})
                org.qosp.notes.data.export.SourceExports.utf8(case.source)
                case.expected.apply {
                    headings?.forEach{require(it.level in 1..6)}
                    inline?.forEach{require(it.kind in setOf("strong","emphasis","strikethrough","code"))}
                    lists?.forEach{require(it.depth>=0 && (if(it.ordered)it.start!=null else it.start==null))}
                    lineBreaks?.let{require(it>=0)}
                    tables?.forEach{table->require(table.header.size==table.align.size && table.rows.all{it.size==table.header.size});require(table.align.all{it==null || it in setOf("left","center","right")})}
                    codeBlocks?.forEach{require(!it.info.any(Char::isWhitespace))}
                    footnotes?.forEach{require(it.references>0 && it.label.matches(Regex("[a-z]+")))}
                    inertHtml?.let{require(it)}
                }
            }
        }
        private val FEATURES=setOf("commonmark-headings","commonmark-emphasis","commonmark-code","gfm-strikethrough","commonmark-hard-breaks","soft-break-newline","commonmark-lists","commonmark-blockquotes","footnote-literal-code","gfm-tables","gfm-tasks","commonmark-links","commonmark-images","raw-html-inert","footnotes","source-preservation")
    }
}
@Serializable internal data class MarkdownCase(val id:String,val source:String,val features:List<String>,val expected:MarkdownExpected) {override fun toString()=id}
@Serializable internal data class HeadingFact(val level:Int,val text:String)
@Serializable internal data class InlineFact(val kind:String,val text:String)
@Serializable internal data class ListFact(val ordered:Boolean,val start:Int?,val depth:Int,val items:List<String>)
@Serializable internal data class TaskFact(val text:String,val checked:Boolean)
@Serializable internal data class TableFact(val header:List<String>,val rows:List<List<String>>,val align:List<String?>)
@Serializable internal data class CodeFact(val info:String,val text:String)
@Serializable internal data class LinkFact(val text:String,val destination:String)
@Serializable internal data class ImageFact(val alt:String,val destination:String)
@Serializable internal data class FootnoteFact(val label:String,val references:Int,val text:String)
@Serializable internal data class MarkdownExpected(
    val textContains:List<String>?=null,val headings:List<HeadingFact>?=null,val inline:List<InlineFact>?=null,
    val lists:List<ListFact>?=null,val tasks:List<TaskFact>?=null,val blockquotes:List<String>?=null,val lineBreaks:Int?=null,
    val tables:List<TableFact>?=null,val codeBlocks:List<CodeFact>?=null,val links:List<LinkFact>?=null,
    val images:List<ImageFact>?=null,val footnotes:List<FootnoteFact>?=null,val inertHtml:Boolean?=null
)
internal fun Node.children():List<Node> = buildList{var child=firstChild;while(child!=null){add(child);child=child.next}}
internal fun Node.walk():List<Node> = listOf(this)+children().flatMap{it.walk()}
internal fun normalized(text:String)=text.replace("\r\n","\n").replace('\r','\n').replace(Regex("[\t\n\u000C\r ]+")," ").trim(' ')
internal fun lineEndings(text:String)=text.replace("\r\n","\n").replace('\r','\n')
internal fun Node.text(withoutChildLists:Boolean=false):String = when(this) {
    is Text->literal
    is Code->literal
    is SoftLineBreak,is HardLineBreak->"\n"
    is FencedCodeBlock->literal
    is IndentedCodeBlock->literal
    else->children().filterNot{withoutChildLists && it is ListBlock}.joinToString(""){it.text(withoutChildLists)+(if(it is Paragraph)"\n" else "")}
}
internal fun observations(root:Node):MarkdownExpected {
    val nodes=root.walk()
    return MarkdownExpected(
        headings=nodes.filterIsInstance<Heading>().map{HeadingFact(it.level,normalized(it.text()))},
        inline=nodes.mapNotNull{node->
            val kind=when(node){is StrongEmphasis->"strong";is Emphasis->"emphasis";is Strikethrough->"strikethrough";is Code->"code";else->null}
            kind?.let{InlineFact(it,normalized(node.text()))}
        },
        lists=nodes.filterIsInstance<ListBlock>().map{list->
            var parent=list.parent;var depth=0
            while(parent!=null){if(parent is ListBlock)depth++;parent=parent.parent}
            ListFact(list is OrderedList,(list as? OrderedList)?.startNumber,depth,list.children().map{normalized(it.text(true))})
        },
        tasks=nodes.filterIsInstance<TaskListItem>().map{TaskFact(normalized(it.text()),it.isDone)},
        blockquotes=nodes.filterIsInstance<BlockQuote>().map{normalized(it.text())},
        lineBreaks=nodes.count{it is SoftLineBreak || it is HardLineBreak},
        tables=nodes.filterIsInstance<TableBlock>().map{table->
            val rows=table.walk().filterIsInstance<TableRow>().map{it.children().filterIsInstance<TableCell>()}
            TableFact(rows.first().map{normalized(it.text())},rows.drop(1).map{row->row.map{normalized(it.text())}},rows.first().map{it.alignment?.name?.lowercase()})
        },
        codeBlocks=nodes.mapNotNull{when(it){is FencedCodeBlock->CodeFact(it.info,lineEndings(it.literal));is IndentedCodeBlock->CodeFact("",lineEndings(it.literal));else->null}},
        links=nodes.filterIsInstance<Link>().map{LinkFact(normalized(it.text()),it.destination)},
        images=nodes.filterIsInstance<Image>().map{ImageFact(normalized(it.text()),it.destination)},
        footnotes=emptyList() // Current Markwon has no footnote extension. Such cases are reported unsupported, not passed.
    )
}
