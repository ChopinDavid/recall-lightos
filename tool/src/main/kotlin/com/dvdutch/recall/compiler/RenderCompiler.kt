package com.dvdutch.recall.compiler

import com.dvdutch.recall.api.BlockAlign
import com.dvdutch.recall.api.ClozeNode
import com.dvdutch.recall.api.DetailsNode
import com.dvdutch.recall.api.ImageNode
import com.dvdutch.recall.api.RenderNode
import com.dvdutch.recall.api.RowCell
import com.dvdutch.recall.api.RowNode
import com.dvdutch.recall.api.RuleNode
import com.dvdutch.recall.api.TextNode
import com.dvdutch.recall.api.TextRun
import com.dvdutch.recall.api.UnsupportedNode

/**
 * HTML card side -> render nodes. Direct port of `anki_bridge.compiler`.
 *
 * Degradation ladder, per element:
 *   1. known tag       -> mapped node / style run
 *   2. unknown textual -> descend into children (keeps the text)
 *   3. unrenderable    -> UnsupportedNode(kind = tag)
 * Never raises on any input; worst case is a text node of the flattened content.
 *
 * `ImageNode.src` carries the bare, percent-DECODED media filename (the value of
 * the `src` attribute as authored) — NOT a `/v1/media/...` URL. This is the new
 * phone wire contract.
 */
fun compileHtml(
    html: String,
    side: String,
    css: String = "",
    tags: List<String> = emptyList(),
): List<RenderNode> {
    if (html.isBlank()) return emptyList()
    val hidden = CssHidden.parse(css)
    val layout = CssTextAlign.parse(css)
    val margins = CssMargins.parse(css)
    val fontSize = CssFontSize.parse(css)
    val listStyle = CssListStyle.parse(css)
    // The card base px: the font-size on the card root class (e.g. prettify-flashcard's
    // 28px), else the default. Every per-node scale is measured against this one base.
    val cardBasePx = fontSize.cardBasePx(CARD_ROOT_CLASSES)
    // The tokenizer never raises on any input; libxml2's `fragment_fromstring`
    // ParserError/ValueError fallback (flatten to a single text node) is
    // therefore unreachable in practice, but we keep the never-empty contract:
    // an empty parse simply yields no nodes.
    val root = HtmlTokenizer.parse(html)
    // Only tags that actually carry a `::` can produce a leaf, so pre-filter to
    // the hierarchical ones. Empty (the common case) disables the mapping wholly.
    val ctx = Ctx(side, tags.filter { it.contains("::") }.toSet())
    val sheets = Sheets(hidden, layout, margins, fontSize, listStyle, cardBasePx)
    // Anki shows the card inside an element with the class `card`, so a `.card` rule's
    // text-align is what the whole card starts from.
    val cardAlign = layout.alignForClasses(listOf("card")) ?: BlockAlign.START
    ctx.align = cardAlign
    walk(root, ctx, emptySet(), sheets, cardAlign, emptyList())
    ctx.flushText()
    return ctx.nodes
}

/** The notetype CSS, parsed once per side into the bounded forms the walk consults. */
private class Sheets(
    val hidden: CssHidden,
    val layout: CssTextAlign,
    val margins: CssMargins,
    val fontSize: CssFontSize,
    val listStyle: CssListStyle,
    val cardBasePx: Float,
)

// The card root class whose declared font-size (if any) sets the base every scale is
// measured against. Matches the anki-prettify wrapper; absent → CssFontSize default.
private val CARD_ROOT_CLASSES = listOf("prettify-flashcard", "card")

// tags whose content cannot be meaningfully flattened to text
private val UNSUPPORTED = setOf("video", "audio", "object", "embed", "iframe", "canvas", "svg", "applet")

// tags dropped entirely, including content
private val DROPPED = setOf("script", "style", "head", "title")

// block-level tags that force a new text node (`details` is compiled whole before this
// applies, unless its summary line is hidden; a stray `summary` outside one is just a block)
private val BLOCK = setOf(
    "div", "p", "li", "ul", "ol", "table", "tr", "blockquote", "section", "article", "center",
    "h1", "h2", "h3", "h4", "h5", "h6", "pre", "summary", "details",
)

// A browser's label for a <details> that has no <summary>.
private const val DEFAULT_SUMMARY = "Details"

// Headings: bold, and scaled like a browser's defaults unless the card CSS sizes them.
private val HEADING_SCALE = mapOf("h1" to 1.5f, "h2" to 1.3f, "h3" to 1.15f, "h4" to 1f, "h5" to 1f, "h6" to 1f)

private val STYLE_TAGS = mapOf(
    "b" to "b", "strong" to "b",
    "i" to "i", "em" to "i",
    "code" to "mono", "pre" to "mono", "tt" to "mono", "kbd" to "mono",
    "s" to "strike", "del" to "strike", "strike" to "strike",
    "u" to "underline", "ins" to "underline",
    "small" to "small", "sub" to "small", "sup" to "small",
)

// A styled text run, OR (when [audioTrack] != null) an inline audio marker run: empty
// visible text, carrying the 0-based index into the side's audio list. Audio runs never
// merge with text runs (they carry a non-null token), so they keep their exact position.
// A list [marker] run ("• ", "1. ") likewise stays its own run ahead of the item's text.
private class Run(val s: String, val styles: Set<String>, val audioTrack: Int? = null, val marker: Boolean = false)

// An enclosing <ul>/<ol>: the marker style its items get, and the next item's ordinal.
private class ListFrame(val type: ListStyleType, var next: Int) {
    /**
     * Whether the list has markers. Its items' text then starts right beside them, whatever
     * alignment surrounds the list: centred, as most decks centre the whole card, each line
     * would start somewhere else, away from a marker column that stays put. An alignment set on
     * the list or inside it still counts, and an unmarked list is aligned like any other text.
     */
    val marked: Boolean get() = type != ListStyleType.NONE
}

/**
 * Matches the backend's inline play markers `[anki:play:q:N]` / `[anki:play:a:N]`
 * (from `extractAvTags(...).text`), capturing the 0-based track index N. Only this
 * exact shape is treated as audio; any other `[x:y:z]` bracket text is left intact.
 */
private val AUDIO_MARKER = Regex("""\[anki:play:[qa]:(\d+)]""")

/**
 * Splits [text] into alternating visible-text and inline-audio [Run]s at each
 * `[anki:play:q|a:N]` marker, preserving the surrounding text byte-for-byte. A text
 * without any marker yields a single text [Run] (the common, hot path). Each marker
 * becomes an audio [Run] carrying its captured track index; the marker itself never
 * survives as literal text.
 */
private fun splitAudioMarkers(text: String, styles: Set<String>): List<Run> {
    if (!text.contains("[anki:play:")) return listOf(Run(text, styles))
    val out = mutableListOf<Run>()
    var last = 0
    for (m in AUDIO_MARKER.findAll(text)) {
        if (m.range.first > last) out.add(Run(text.substring(last, m.range.first), styles))
        out.add(Run("", styles, audioTrack = m.groupValues[1].toInt()))
        last = m.range.last + 1
    }
    if (last < text.length) out.add(Run(text.substring(last), styles))
    return out
}

private class Ctx(val side: String, val hierarchicalTags: Set<String> = emptySet()) {
    val nodes = mutableListOf<RenderNode>()
    private val runs = mutableListOf<Run>()

    // The block alignment in effect for text flushed right now (Feature 2). Set
    // by [walk] on entering an aligned block and restored on leaving, so a flush
    // stamps the alignment of the block that produced the run.
    var align: BlockAlign = BlockAlign.START

    // Fix D: the vertical margins (em) in effect for text flushed right now, stamped
    // from the block element that produced the run; reset with [align].
    var marginTop: Float = 0f
    var marginBottom: Float = 0f

    // Task 1: the font scale in effect for text flushed right now (nearest declared
    // ancestor size / card base, clamped); reset with [align].
    var scale: Float = 1f

    // Cells seen so far in the current table row, so cells after the first get a
    // " | " separator instead of running together ("7 // 2" + "3" read as "7 // 23").
    var cellsInRow: Int = 0

    // The <ul>/<ol> elements being walked, outermost first. Text flushed inside them is
    // indented by their count, and an <li> takes its marker from the innermost.
    val lists = ArrayDeque<ListFrame>()

    // Lists already open around this context when it was started (a <details> body inside
    // an <li>): not this context's to indent — the enclosing node already is — but they
    // count toward a nested <ul>'s bullet style (disc, circle, square by depth).
    var listDepthBase: Int = 0

    // Whether the next node continues the current line: true after a node emitted
    // inside a block with no block boundary since. Lets [InlineFlow] join a cloze with
    // the text around it. Phone-side layout only; the parity-governed output is unchanged.
    private var lineOpen = false

    // A whitespace-only gap was dropped while the line was open (e.g. between two
    // clozes); the next cloze records it as [ClozeNode.spaceBefore].
    private var spaceBeforeNext = false

    /**
     * Emits the pending runs as a [TextNode]. [boundary] is false only when an inline
     * cloze interrupts the text: the line stays open so what follows can rejoin it.
     * With [unlessOnlyMarker], a pending list marker with no text yet stays pending.
     */
    fun flushText(boundary: Boolean = true, unlessOnlyMarker: Boolean = false) {
        if (unlessOnlyMarker && pendingIsOnlyMarker()) return
        // Audio marker runs are empty-text but must survive (they position an inline replay
        // glyph), so a block is emitted when it has any non-blank text OR any audio run.
        val kept = runs.filter { it.s.isNotEmpty() || it.audioTrack != null }
        // A <br> between two clozes ({{c1::Na}}<br>{{c1::K}}) is whitespace-only but is
        // content: it keeps each cloze on its own line when the line is joined.
        val breakOnOpenLine = !boundary && lineOpen && kept.any { '\n' in it.s }
        if (kept.isNotEmpty() && (kept.any { it.s.isNotBlank() || it.audioTrack != null } || breakOnOpenLine)) {
            nodes.add(
                TextNode(
                    mergeRuns(kept, hierarchicalTags), align, marginTop, marginBottom, scale,
                    joinsPrevious = lineOpen,
                    indent = lists.size,
                ),
            )
            lineOpen = !boundary
            spaceBeforeNext = false
        } else if (!boundary && lineOpen && kept.isNotEmpty()) {
            spaceBeforeNext = true
        }
        runs.clear()
        if (boundary) {
            lineOpen = false
            spaceBeforeNext = false
        }
    }

    /** Emits an inline cloze, joined to the open line if there is one. */
    fun addCloze(node: ClozeNode) {
        nodes.add(node.copy(joinsPrevious = lineOpen, spaceBefore = lineOpen && spaceBeforeNext, align = align))
        lineOpen = true
        spaceBeforeNext = false
    }

    fun addRun(text: String, styles: Set<String>) {
        if (text.isEmpty()) return
        // Split out any inline `[anki:play:q|a:N]` markers into audio runs at their position;
        // marker-free text (the common case) stays one run.
        runs.addAll(splitAudioMarkers(text, styles))
    }

    /** A list item's marker, as its own run ahead of the item's text (see [TextRun.marker]). */
    fun addMarker(text: String) {
        if (text.isNotEmpty()) runs.add(Run(text, emptySet(), marker = true))
    }

    /**
     * True when the only thing pending is a list item's marker (pretty-printed HTML puts
     * whitespace between `<li>` and its first block; that counts for nothing).
     */
    private fun pendingIsOnlyMarker(): Boolean =
        runs.any { it.marker } && runs.all { it.marker || (it.audioTrack == null && it.s.isBlank()) }

    /**
     * Takes a pending marker-only line (see [pendingIsOnlyMarker]) off the context, as
     * [TextRun]s, so a block that is its own node (a `<details>` right inside an `<li>`)
     * can carry the item's marker instead of leaving it stranded on a line of its own.
     */
    fun takePendingMarker(): List<TextRun> {
        if (!pendingIsOnlyMarker()) return emptyList()
        val marker = runs.filter { it.marker }.map { TextRun(it.s, marker = true) }
        runs.clear()
        return marker
    }
}

/**
 * Rewrites whitespace-delimited tokens that EXACTLY equal one of the note's
 * hierarchical [tags] (an `a::b::c` tag) to their leaf segment (`c`), preserving
 * the original whitespace between tokens. Exact-match only: prose or cloze text
 * that merely contains `::` (and isn't a note tag) is left byte-for-byte intact.
 * Matches AnkiDroid's prettify-tags `<script>`, which shows the leaf of `{{Tags}}`.
 */
private fun mapTagLeaves(s: String, tags: Set<String>): String {
    if (tags.isEmpty() || !s.contains("::")) return s
    val sb = StringBuilder()
    val token = StringBuilder()
    fun flushToken() {
        if (token.isEmpty()) return
        val t = token.toString()
        sb.append(if (t in tags) t.substringAfterLast("::") else t)
        token.setLength(0)
    }
    for (c in s) {
        if (c.isPyWhitespace()) {
            flushToken()
            sb.append(c)
        } else {
            token.append(c)
        }
    }
    flushToken()
    return sb.toString()
}

private fun mergeRuns(runs: List<Run>, tags: Set<String> = emptySet()): List<TextRun> {
    val merged = mutableListOf<Run>()
    for (r in runs) {
        val last = merged.lastOrNull()
        // Never merge into/across an audio marker run — it must keep its exact position and
        // its distinct track index — nor a list marker run, which the renderer sets apart.
        // Only merge two plain text runs with identical styles.
        if (last != null && last.audioTrack == null && r.audioTrack == null &&
            !last.marker && !r.marker && last.styles == r.styles
        ) {
            merged[merged.size - 1] = Run(last.s + r.s, last.styles)
        } else {
            merged.add(r)
        }
    }
    return merged.map { run ->
        if (run.audioTrack != null) return@map TextRun(s = "", audioTrack = run.audioTrack)
        TextRun(
            s = mapTagLeaves(run.s, tags),
            b = "b" in run.styles,
            i = "i" in run.styles,
            small = "small" in run.styles,
            mono = "mono" in run.styles,
            strike = "strike" in run.styles,
            underline = "underline" in run.styles,
            pre = "pre" in run.styles,
            marker = run.marker,
        )
    }
}

/**
 * Collapse HTML whitespace like a browser: internal runs -> single space, and a
 * leading/trailing space is preserved (it separates adjacent inline runs).
 * All-whitespace -> single space.
 *
 * Ported from Python `_clean_ws`, which relies on `str.split()` / `str.strip()`
 * / `str[i].isspace()`. Those use Python's `str.isspace()` whitespace set (which
 * INCLUDES NBSP ` `, ``, and the Unicode space separators) — a
 * strictly wider set than Java/Kotlin's regex `\s` or `Char.isWhitespace()`. To
 * stay byte-identical we split/strip on exactly [isPyWhitespace].
 */
private fun cleanWs(rawText: String?): String {
    if (rawText.isNullOrEmpty()) return ""
    if (pyStrip(rawText).isEmpty()) return " "
    // Math delimiter regions (`\(...\)`, `\[...\]`, `[$]...[$]`, `[$$]...[$$]`)
    // are rewritten to a Unicode subset HERE — before whitespace collapse — so
    // the delimiters and their contents are handled as one text piece, before
    // the content is split into styled runs. Non-math text is untouched.
    val text = MathUnicode.transform(rawText)
    if (text.isEmpty()) return ""
    val collapsed = pySplit(text).joinToString(" ")
    val sb = StringBuilder()
    if (text[0].isPyWhitespace()) sb.append(' ')
    sb.append(collapsed)
    if (text[text.length - 1].isPyWhitespace()) sb.append(' ')
    return sb.toString()
}

/**
 * Text inside `<pre>`: whitespace and line breaks are kept verbatim (tabs become four
 * spaces, which Compose renders predictably). No math rewriting: code isn't MathJax.
 */
private fun preWs(rawText: String?): String =
    rawText.orEmpty().replace("\r\n", "\n").replace("\t", "    ")

/**
 * Python's `str.isspace()` whitespace set, matched exactly. Java's
 * `Character.isWhitespace` disagrees on NBSP (` `, ` `, ` ` are
 * non-breaking and NOT Java-whitespace) and on ``, so we enumerate the
 * Python set directly. (Source: CPython unicodetype — Py_UNICODE_ISSPACE.)
 */
internal fun Char.isPyWhitespace(): Boolean = when (this.code) {
    0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x1C, 0x1D, 0x1E, 0x1F, 0x20,
    0x85, 0xA0, 0x1680,
    0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006, 0x2007,
    0x2008, 0x2009, 0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000,
    -> true
    else -> false
}

/** Equivalent of Python `str.split()` with no args: split on runs of whitespace, no empties. */
internal fun pySplit(s: String): List<String> {
    val out = mutableListOf<String>()
    val sb = StringBuilder()
    for (c in s) {
        if (c.isPyWhitespace()) {
            if (sb.isNotEmpty()) { out.add(sb.toString()); sb.setLength(0) }
        } else {
            sb.append(c)
        }
    }
    if (sb.isNotEmpty()) out.add(sb.toString())
    return out
}

/** Equivalent of Python `str.strip()` with no args. */
private fun pyStrip(s: String): String {
    var start = 0
    var end = s.length
    while (start < end && s[start].isPyWhitespace()) start++
    while (end > start && s[end - 1].isPyWhitespace()) end--
    return s.substring(start, end)
}

private fun walk(
    el: Element,
    ctx: Ctx,
    styles: Set<String>,
    sheets: Sheets,
    inheritedAlign: BlockAlign,
    // Ancestor class list, NEAREST-first, of the enclosing blocks that have already
    // been entered — so this element's own classes are prepended before resolving the
    // nearest-ancestor font size.
    ancestorClasses: List<String>,
    // Inside a <pre>: whitespace is verbatim (see [preWs]).
    pre: Boolean = false,
) {
    val tag = el.tag
    val hidden = sheets.hidden
    val layout = sheets.layout
    // This element's own text is preformatted inside (or as) a <pre>; its tail belongs
    // to the parent, so it follows the parent's mode.
    val inPre = pre || tag == "pre"
    val tailWs: (String) -> String = if (pre) ::preWs else ::cleanWs
    val textWs: (String) -> String = if (inPre) ::preWs else ::cleanWs

    if (tag in DROPPED) {
        // The element and its contents go, but the text after it stays: a field with an
        // inline <style> block followed by its actual text would otherwise come out blank.
        el.tail?.let { ctx.addRun(tailWs(it), styles) }
        return
    }

    if (tag == null) {
        // comment / PI: drop body, keep tail.
        el.tail?.let { ctx.addRun(tailWs(it), styles) }
        return
    }

    val classes = pySplit(el.attr("class") ?: "")
    val elId = el.attr("id") ?: ""
    if (hidden.matches(tag, classes, elId) || isInlineHidden(el)) {
        // A `visibility: hidden` item keeps its box, so it still takes its number (and its
        // `value=`) and the count shows the gap; a `display: none` item has no box and
        // isn't counted at all — as in a browser.
        val displayNone = hidden.matchesDisplayNone(tag, classes, elId) ||
            CssHidden.declaresDisplayNone(el.attr("style") ?: "")
        if (tag == "li" && !displayNone) ctx.lists.lastOrNull()?.let { frame ->
            el.attr("value")?.trim()?.toIntOrNull()?.let { frame.next = it }
            frame.next++
        }
        el.tail?.let { ctx.addRun(tailWs(it), styles) }
        return
    }

    // Fix D: this element's own vertical margins (em) from its class CSS.
    val marginTop = sheets.margins.topEmForClasses(classes)
    val marginBottom = sheets.margins.bottomEmForClasses(classes)

    // Task 1: the class chain seen from THIS element outward (nearest-first), and the
    // resulting font scale (nearest ancestor with a declared size wins).
    val chainClasses = classes + ancestorClasses
    val scale = sheets.fontSize.scaleForClasses(chainClasses, sheets.cardBasePx)

    // The list this element opens, if it is one. A marked list doesn't take the alignment around
    // it ([ListFrame.marked]).
    val list = if (tag == "ul" || tag == "ol") {
        listFrame(el, tag, classes, elId, sheets.listStyle, depth = ctx.listDepthBase + ctx.lists.size + 1)
    } else {
        null
    }

    // Feature 2 / Fix B: this element's effective PLACEMENT alignment. An
    // inline-block's own text-align governs only its internal content, NOT its
    // placement — placement follows the parent (CSS shrink-to-fit + inline
    // centering). So for an inline-block we ignore its own text-align and keep the
    // inherited placement; otherwise the element's own text-align (inline style
    // wins over class CSS) applies, else inherit the enclosing block's alignment.
    val aroundAlign = if (list?.marked == true) BlockAlign.START else inheritedAlign
    val elAlign = if (isInlineBlock(el, layout, classes)) {
        aroundAlign
    } else {
        inlineTextAlign(el) ?: layout.alignForClasses(classes) ?: aroundAlign
    }

    if (tag in UNSUPPORTED) {
        ctx.flushText()
        ctx.nodes.add(UnsupportedNode(tag))
        el.tail?.let { ctx.addRun(tailWs(it), styles) }
        return
    }

    if (tag == "img") {
        ctx.flushText()
        val w = el.attr("width")?.takeIf { it.isAsciiDigits() }?.toInt()
        val h = el.attr("height")?.takeIf { it.isAsciiDigits() }?.toInt()
        // Bare, percent-decoded filename: the src attribute value as authored.
        ctx.nodes.add(ImageNode(src = el.attr("src") ?: "", w = w, h = h))
        el.tail?.let { ctx.addRun(tailWs(it), styles) }
        return
    }

    if (tag == "hr") {
        ctx.flushText()
        ctx.nodes.add(
            RuleNode(
                marginTop = marginTop,
                marginBottom = marginBottom,
                answerDivider = elId.equals("answer", ignoreCase = true),
            ),
        )
        el.tail?.let { ctx.addRun(tailWs(it), styles) }
        return
    }

    // Furigana: <ruby>猫<rt>ねこ</rt></ruby>. A browser sets the reading above the base;
    // in a line of text it reads as 猫(ねこ), the reading small. <rp> holds the fallback
    // parentheses browsers hide, so it is dropped (its tail kept) to avoid doubling them.
    if (tag == "rp") {
        el.tail?.let { ctx.addRun(tailWs(it), styles) }
        return
    }
    if (tag == "rt") {
        val small = styles + "small"
        // U+2060 WORD JOINER: no line break between the base and its reading.
        ctx.addRun("⁠(", small)
        el.text?.let { ctx.addRun(textWs(it), small) }
        for (child in el.children) {
            walk(child, ctx, small, sheets, elAlign, chainClasses, inPre)
        }
        ctx.addRun(")", small)
        el.tail?.let { ctx.addRun(tailWs(it), styles) }
        return
    }

    if (tag == "br") {
        // Inside <pre> the break keeps the preformatted styles so it stays verbatim.
        ctx.addRun("\n", if (pre) styles else emptySet())
        el.tail?.let { ctx.addRun(tailWs(it), styles) }
        return
    }

    if (tag == "span" && "cloze" in classes) {
        ctx.flushText(boundary = false)
        val node: ClozeNode = if (ctx.side == "front") {
            val hint = el.text ?: ""
            if (hint != "[...]" && hint != "[…]" && hint.isNotEmpty() &&
                hint.startsWith("[") && hint.endsWith("]")
            ) {
                ClozeNode(state = "hidden", hint = hint.substring(1, hint.length - 1))
            } else {
                ClozeNode(state = "hidden")
            }
        } else {
            // The answer's inline formatting ({{c1::CO<sub>2</sub>}}) is compiled into
            // styled runs alongside the flat parity text, so the reveal keeps it.
            val scratch = Ctx(ctx.side, ctx.hierarchicalTags)
            el.text?.let { scratch.addRun(textWs(it), styles) }
            for (child in el.children) {
                walk(child, scratch, styles, sheets, elAlign, chainClasses, inPre)
            }
            scratch.flushText()
            val runs = scratch.nodes.filterIsInstance<TextNode>().flatMap { it.runs }
            ClozeNode(
                state = "revealed",
                text = cleanWs(el.textContent()),
                runs = runs.takeIf { r -> r.any { it.b || it.i || it.small || it.mono || it.strike || it.underline || it.audioTrack != null } },
            )
        }
        ctx.addCloze(node)
        el.tail?.let { ctx.addRun(tailWs(it), styles) }
        return
    }

    if (tag == "details") {
        if (!summaryLineHidden(el, sheets)) {
            compileDetails(el, ctx, styles, sheets, elAlign, chainClasses, inPre, scale)
            el.tail?.let { ctx.addRun(tailWs(it), styles) }
            return
        }
        // With its summary line hidden nothing could ever toggle it. Closed, a browser
        // paints nothing — though an <li> it sits in keeps its marker for what follows —
        // the way the Russian Core 5000 front hides its etymology; open, it is a plain
        // block of its content (the hidden summary skipped below like any hidden element).
        if (el.attr("open") == null) {
            el.tail?.let { ctx.addRun(tailWs(it), styles) }
            return
        }
    }

    // Feature 1: a flex-row element compiles its ELEMENT children as row cells,
    // under strict guardrails, else falls through to vertical linearization.
    if (layout.isFlexRow(classes) &&
        tryCompileFlexRow(el, ctx, sheets, elAlign, marginTop, marginBottom, chainClasses)
    ) {
        el.tail?.let { ctx.addRun(tailWs(it), styles) }
        return
    }

    var childStyles = STYLE_TAGS[tag]?.let { styles + it } ?: styles
    if (tag == "pre") childStyles = childStyles + "pre"
    if (tag in HEADING_SCALE || tag == "th") childStyles = childStyles + "b"
    val isBlock = tag in BLOCK
    val outerScale = ctx.scale
    if (isBlock) {
        // A block opening right after an <li>'s marker (`<li><div>text</div></li>`) keeps
        // the marker pending, so it heads the block's first line instead of its own — except
        // a nested list, which always starts below its item's (then bare) marker.
        ctx.flushText(unlessOnlyMarker = list == null)
        ctx.align = elAlign
        ctx.marginTop = marginTop
        ctx.marginBottom = marginBottom
        ctx.scale = scale
        // A heading's default size applies unless the card CSS sizes it by CLASS
        // (CssFontSize reads class selectors only; a bare `h2 { font-size }` rule is not seen).
        if (scale == 1f) HEADING_SCALE[tag]?.let { ctx.scale = it }
        if (list != null) ctx.lists.addLast(list)
        if (tag == "li") ctx.addMarker(itemMarker(el, ctx, classes, elId, sheets.listStyle))
        if (tag == "tr" || tag == "table") ctx.cellsInRow = 0
    }
    if (tag == "td" || tag == "th") {
        if (ctx.cellsInRow > 0) ctx.addRun(" | ", styles)
        ctx.cellsInRow++
    }

    // A browser drops the single newline right after <pre>.
    val ownText = el.text?.let { if (tag == "pre") it.removePrefix("\n") else it }
    ownText?.let { ctx.addRun(textWs(it), childStyles) }
    for (child in el.children) {
        walk(child, ctx, childStyles, sheets, elAlign, chainClasses, inPre)
    }

    if (isBlock) {
        ctx.flushText()
        if (list != null) ctx.lists.removeLast()
        ctx.align = inheritedAlign
        ctx.marginTop = 0f
        ctx.marginBottom = 0f
        // Text after this block belongs to the block around it, so it takes that one's size.
        ctx.scale = outerScale
    }
    el.tail?.let { ctx.addRun(tailWs(it), styles) }
}

/** The marker style and first ordinal of a `<ul>`/`<ol>` opening at list [depth] (1 = top level). */
private fun listFrame(
    el: Element,
    tag: String,
    classes: List<String>,
    elId: String,
    listStyle: CssListStyle,
    depth: Int,
): ListFrame {
    val ordered = tag == "ol"
    // CSS (inline, then class rules) beats the presentational `type` attribute, as in a browser.
    val type = inlineListStyle(el)
        ?: listStyle.typeFor(tag, classes, elId)
        ?: (if (ordered) el.attr("type")?.let(ListStyleType::fromTypeAttr) else null)
        ?: ListStyleType.default(ordered, depth)
    val start = if (ordered) el.attr("start")?.trim()?.toIntOrNull() ?: 1 else 1
    return ListFrame(type, start)
}

/**
 * An `<li>`'s marker: its own `list-style-type` (inline, then class CSS) over its list's,
 * at its ordinal in the list. Every item counts, even one whose own style shows nothing,
 * and `<li value=N>` restarts the count — as in a browser. A stray `<li>` outside any
 * list gets a bullet.
 */
private fun itemMarker(el: Element, ctx: Ctx, classes: List<String>, elId: String, listStyle: CssListStyle): String {
    val frame = ctx.lists.lastOrNull()
    el.attr("value")?.trim()?.toIntOrNull()?.let { frame?.next = it }
    val n = if (frame != null) frame.next++ else 1
    val type = inlineListStyle(el) ?: listStyle.typeFor("li", classes, elId) ?: frame?.type ?: ListStyleType.DISC
    return type.marker(n)
}

/** The `list-style-type` (or `list-style` keyword) from an element's inline `style="…"`, or null. */
private fun inlineListStyle(el: Element): ListStyleType? {
    val style = el.attr("style") ?: return null
    if (!style.contains("list-style", ignoreCase = true)) return null
    return CssListStyle.declaredType(style)
}

/**
 * True when a `<details>`'s summary line is hidden by the card CSS or an inline style —
 * the Russian Core 5000 front template's `<summary class="… hidden">`.
 */
private fun summaryLineHidden(el: Element, sheets: Sheets): Boolean {
    val summaryEl = el.children.firstOrNull { it.tag == "summary" } ?: return false
    return sheets.hidden.matches("summary", pySplit(summaryEl.attr("class") ?: ""), summaryEl.attr("id") ?: "") ||
        isInlineHidden(summaryEl)
}

/**
 * `<details>` with a visible summary line (see [summaryLineHidden] for the rest): its
 * first `<summary>` becomes the [DetailsNode.summary] runs (a browser's "Details" when
 * there is none), everything else its body, each compiled in a context of its own so the
 * body's blocks stay inside the node. [scale] is the element's own font scale, which
 * loose body text (not inside a block of its own) reads at.
 */
private fun compileDetails(
    el: Element,
    ctx: Ctx,
    styles: Set<String>,
    sheets: Sheets,
    elAlign: BlockAlign,
    chainClasses: List<String>,
    inPre: Boolean,
    scale: Float,
) {
    val textWs: (String) -> String = if (inPre) ::preWs else ::cleanWs
    val summaryEl = el.children.firstOrNull { it.tag == "summary" }
    val summaryOwnClasses = pySplit(summaryEl?.attr("class") ?: "")
    val summaryClasses = summaryOwnClasses + chainClasses

    // A <details> right inside an <li> carries the item's marker on its summary line.
    val marker = ctx.takePendingMarker()
    ctx.flushText()

    // The summary line. A cloze in it reads inline, laid out the way the body will be.
    val summary = Ctx(ctx.side, ctx.hierarchicalTags)
    summary.listDepthBase = ctx.listDepthBase + ctx.lists.size
    var summaryScale = scale
    var summaryAlign = elAlign
    if (summaryEl == null) {
        summary.addRun(DEFAULT_SUMMARY, styles)
    } else {
        summaryScale = sheets.fontSize.scaleForClasses(summaryClasses, sheets.cardBasePx)
        summaryAlign = inlineTextAlign(summaryEl) ?: sheets.layout.alignForClasses(summaryOwnClasses) ?: elAlign
        summaryEl.text?.let { summary.addRun(textWs(it), styles) }
        for (child in summaryEl.children) {
            walk(child, summary, styles, sheets, summaryAlign, summaryClasses, inPre)
        }
    }
    summary.flushText()
    // Blocks inside the summary (`<summary><div>a</div><div>b</div>`) read as one line, a
    // space apart.
    val lines = summaryLines(InlineFlow.apply(summary.nodes))
    val summaryRuns = marker + lines.reduceOrNull { acc, runs -> acc + TextRun(" ") + runs }.orEmpty()

    val body = Ctx(ctx.side, ctx.hierarchicalTags)
    body.align = elAlign
    body.scale = scale
    body.listDepthBase = ctx.listDepthBase + ctx.lists.size
    el.text?.let { body.addRun(textWs(it), styles) }
    for (child in el.children) {
        // The summary's tail is body text: it follows the summary line.
        if (child === summaryEl) child.tail?.let { body.addRun(textWs(it), styles) }
        else walk(child, body, styles, sheets, elAlign, chainClasses, inPre)
    }
    body.flushText()

    ctx.nodes.add(
        DetailsNode(
            summaryRuns, body.nodes.toList(), open = el.attr("open") != null,
            scale = summaryScale, indent = ctx.lists.size, align = summaryAlign,
        ),
    )
}

/**
 * The text lines of a summary's compiled content, in order. The summary is one line of
 * text, so a nested section reads as its summary (and its body, if open) and a row as
 * its cells; an image or unrenderable node has no text to give.
 */
private fun summaryLines(nodes: List<RenderNode>): List<List<TextRun>> = nodes.flatMap { node ->
    when (node) {
        is TextNode -> listOf(node.runs)
        is DetailsNode -> listOfNotNull(node.summary?.filter { !it.marker }) + (if (node.open) summaryLines(node.body) else emptyList())
        is RowNode -> node.cells.flatMap { summaryLines(it.nodes) }
        else -> emptyList()
    }
}.filter { runs -> runs.any { it.s.isNotBlank() || it.audioTrack != null } }

/**
 * Compile [el]'s ELEMENT children as cells of a [RowNode], appending it to
 * [ctx]. Returns false (leaving [ctx] untouched) when the bounded guardrails
 * reject the element, so the caller falls back to vertical linearization:
 *   - 2–4 element children only;
 *   - no non-whitespace loose text (element `text` or child `tail`).
 * `flex-direction: column` is already excluded upstream by [CssTextAlign].
 *
 * Cell roles by position: first START/wrap, last END/wrap, middle(s) CENTER/
 * weight 1. Each cell compiles in its own sub-context (so a divider `hr` becomes
 * a [RuleNode] spanning that cell), inheriting [rowAlign] as its text-align base and
 * its text size from its own classes, else the row's and those around it.
 */
private fun tryCompileFlexRow(
    el: Element,
    ctx: Ctx,
    sheets: Sheets,
    rowAlign: BlockAlign,
    rowMarginTop: Float,
    rowMarginBottom: Float,
    rowChainClasses: List<String>,
): Boolean {
    val layout = sheets.layout
    val kids = el.children.filter { it.tag != null }
    if (kids.size < 2 || kids.size > 4) return false
    // Reject any non-whitespace loose text: the element's own text, or the tail
    // that trails each child before the next sibling.
    if (!pyStrip(el.text ?: "").isEmpty()) return false
    if (el.children.any { !pyStrip(it.tail ?: "").isEmpty() }) return false

    val last = kids.size - 1
    // Fix A: when EVERY child carries an explicit bare `flex: <n>` (via its own
    // class CSS), weight each cell by that number (flex-basis-0 semantics) so a
    // `.25 / 1 / .25` header lays out with equal corners and a truly-centred
    // middle. Otherwise fall back to the positional default (corners wrap-content,
    // middle weight 1).
    val childFlex = kids.map { layout.flexForClasses(pySplit(it.attr("class") ?: "")) }
    val allExplicit = childFlex.all { it != null }
    val cells = kids.mapIndexed { i, child ->
        // The cell's own text-align (its class CSS) wins; else the positional
        // default (first START, last END, middle CENTER).
        val classes = pySplit(child.attr("class") ?: "")
        val align = layout.alignForClasses(classes) ?: when (i) {
            0 -> BlockAlign.START
            last -> BlockAlign.END
            else -> BlockAlign.CENTER
        }
        val weight = if (allExplicit) childFlex[i] else if (i == 0 || i == last) null else 1f
        val cellCtx = Ctx(ctx.side, ctx.hierarchicalTags)
        cellCtx.align = align
        // A cell is a block of its own whatever its tag, as a browser makes any flex item one:
        // text set straight in a <span> cell takes the cell's size, or the one around the row.
        cellCtx.scale = sheets.fontSize.scaleForClasses(classes + rowChainClasses, sheets.cardBasePx)
        walk(child, cellCtx, emptySet(), sheets, align, rowChainClasses)
        cellCtx.flushText()
        RowCell(nodes = cellCtx.nodes.toList(), weight = weight, align = align)
    }
    ctx.flushText()
    ctx.nodes.add(RowNode(cells, marginTop = rowMarginTop, marginBottom = rowMarginBottom))
    return true
}

private fun isInlineHidden(el: Element): Boolean =
    CssHidden.declaresHidden(el.attr("style") ?: "")

/**
 * True iff [el] is `display: inline-block` via its class CSS or its inline
 * `style="display: inline-block"`. Such an element's own text-align governs only
 * its internal content; its placement follows the parent (Fix B).
 */
private fun isInlineBlock(el: Element, layout: CssTextAlign, classes: List<String>): Boolean {
    if (layout.isInlineBlock(classes)) return true
    val style = el.attr("style") ?: return false
    if (!style.contains("display", ignoreCase = true)) return false
    for (decl in style.split(";")) {
        val idx = decl.indexOf(':')
        if (idx < 0) continue
        if (decl.substring(0, idx).trim().lowercase() != "display") continue
        if (decl.substring(idx + 1).trim().lowercase() == "inline-block") return true
    }
    return false
}

/** The `text-align` from an element's inline `style="…"`, mapped to [BlockAlign], or null. */
private fun inlineTextAlign(el: Element): BlockAlign? {
    val style = el.attr("style") ?: return null
    if (!style.contains("text-align", ignoreCase = true)) return null
    var result: BlockAlign? = null
    for (decl in style.split(";")) {
        val idx = decl.indexOf(':')
        if (idx < 0) continue
        if (decl.substring(0, idx).trim().lowercase() != "text-align") continue
        when (decl.substring(idx + 1).trim().lowercase()) {
            "left", "start", "justify" -> result = BlockAlign.START
            "center" -> result = BlockAlign.CENTER
            "right", "end" -> result = BlockAlign.END
        }
    }
    return result
}

// ASCII-only digit check for img width/height, INTENTIONALLY narrower than
// Python's str.isdigit(). str.isdigit() also accepts Unicode digits (e.g.
// superscript "²"), which the reference then feeds to int() — and int("²")
// RAISES ValueError, violating the never-raises contract. ASCII-only is the
// safe, superset-compatible choice: it accepts every value int() would accept
// without ever admitting one int() would reject. lxml attribute values here
// only carry ASCII digits when genuinely numeric, so parity is unaffected.
private fun String.isAsciiDigits(): Boolean = isNotEmpty() && all { it in '0'..'9' }
