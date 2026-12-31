package com.dvdutch.recall.api

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A single renderable node in a card's front/back payload.
 *
 * The wire format tags each node with a `"t"` discriminator. Unknown tags MUST
 * deserialize to [UnsupportedNode] rather than throwing, so a newer bridge that
 * introduces a node type can never crash an older client.
 */
@Serializable(with = RenderNodeSerializer::class)
sealed interface RenderNode

/**
 * Horizontal alignment of a block node's content, mirroring CSS `text-align`.
 * `start` (the default) is left in LTR; `center`/`end` are honored when the
 * element (or an ancestor block) resolves to a centering/ending `text-align`,
 * whether via an inline `style="text-align: …"` or a class rule in the notetype
 * CSS (including a `var(--name)` that resolves against `:root`).
 */
@Serializable
enum class BlockAlign {
    @SerialName("start")
    START,

    @SerialName("center")
    CENTER,

    @SerialName("end")
    END,
}

@Serializable
data class TextNode(
    val runs: List<TextRun>,
    val align: BlockAlign = BlockAlign.START,
    // Fix D: bounded vertical margins (in em, × the card base text size) extracted
    // from the block's class CSS. A phone-side layout enrichment (like [align]),
    // NOT parity-governed. Adjacent block margins collapse to their max (not sum)
    // when the column stacks them.
    val marginTop: Float = 0f,
    val marginBottom: Float = 0f,
    // Task 1: bounded font SCALE (class font px / card base px, clamped to
    // [0.35, 1.5]) from the block's class CSS. A multiplier on the LP3 base copy text
    // size — 1 means no scaling. A phone-side layout enrichment (like [align]/margins),
    // NOT parity-governed.
    val scale: Float = 1f,
    // True when this text continues the line of the node before it — the text after
    // an inline cloze. [com.dvdutch.recall.compiler.InlineFlow] joins such nodes into
    // one line. A phone-side layout enrichment, NOT parity-governed.
    val joinsPrevious: Boolean = false,
    // List nesting depth of this block: 0 outside any list, 1 for an item of a top-level
    // `<ul>`/`<ol>`, 2 for an item of a list inside that, … The renderer indents the block
    // by the depth and hangs wrapped lines under the marker run (see [TextRun.marker]).
    // Phone-side only, NOT parity-governed.
    val indent: Int = 0,
) : RenderNode

@Serializable
data class TextRun(
    val s: String,
    val b: Boolean = false,
    val i: Boolean = false,
    val small: Boolean = false,
    val mono: Boolean = false,
    val strike: Boolean = false,
    // Underline: from <u>/<ins> in card HTML, and from the type-answer diff parser,
    // which flags a "missed" run with it monochrome-safely. Kotlin-side only: the Python
    // parity reference doesn't emit it, so cards with underlines are the one place the
    // two differ. Default false keeps the wire contract and the rest of the corpus unaffected.
    val underline: Boolean = false,
    // Inline per-sound replay (AnkiDroid parity). When non-null this run is NOT visible
    // text but an INLINE AUDIO MARKER sitting at its template position: [audioTrack] is
    // the 0-based index into the card side's ordered audio list (front_audio/back_audio),
    // so a tap plays exactly that track. The engine emits it from the backend's
    // `[anki:play:q|a:N]` markers (see compileHtml); [s] is empty for an audio run. Additive
    // with a null default, so the parity corpus and every non-audio card are unaffected.
    val audioTrack: Int? = null,
    // Preformatted (<pre>) text: whitespace and line breaks are verbatim, so the
    // layout pass leaves them alone. Phone-side only; not parity-governed.
    val pre: Boolean = false,
    // A list item's marker ("• ", "1. ", …), always the block's first run and never
    // merged with the text after it, so the renderer can set it beside the item's text
    // and wrap that text under itself. Phone-side only; not parity-governed.
    val marker: Boolean = false,
)

/**
 * A single horizontal cell within a [RowNode]. [weight] `null` means the cell
 * wraps its content (used for the flanking first/last cells); a non-null weight
 * is a Compose `Modifier.weight(weight)` share of the leftover width (the middle
 * cell(s), weight `1`). [align] is the horizontal placement of the cell's content
 * inside its box: START/END for the corner labels, CENTER for the middle. All
 * cells are TOP-aligned vertically by the [RowNode] itself, so a short corner
 * label flanks the FIRST line of a tall centre column.
 */
@Serializable
data class RowCell(
    val nodes: List<RenderNode>,
    val weight: Float? = null,
    val align: BlockAlign = BlockAlign.START,
)

/**
 * A horizontal flex row compiled from an element whose class CSS resolved to
 * `display: flex` (direction row/unset). Its element children each become one
 * [RowCell]. Only fired under strict guardrails (2–4 element children, no
 * non-whitespace loose text, not `flex-direction: column`); otherwise the
 * element falls back to today's vertical linearization. Matches the AnkiDroid
 * header row: `Index | centre column | D Dispersion`.
 */
@Serializable
@SerialName("row")
data class RowNode(
    val cells: List<RowCell>,
    val marginTop: Float = 0f,
    val marginBottom: Float = 0f,
) : RenderNode

@Serializable
data class ClozeNode(
    val state: String,
    val hint: String? = null,
    val text: String? = null,
    // True when the cloze sits inline after text (or another cloze) in the same block;
    // [spaceBefore] records a whitespace-only gap before it (e.g. between two clozes),
    // which would otherwise be lost. Phone-side layout enrichments, NOT parity-governed.
    val joinsPrevious: Boolean = false,
    val spaceBefore: Boolean = false,
    // A revealed answer's styled runs (a <sub> or <b> inside the deletion), when it has
    // any; [text] stays the flat parity text. Phone-side only, NOT parity-governed.
    val runs: List<TextRun>? = null,
    // The text-align around it, for a line that is only clozes (see [TextNode.align]).
    // Phone-side only, NOT parity-governed.
    val align: BlockAlign = BlockAlign.START,
) : RenderNode

@Serializable
data class ImageNode(val src: String, val w: Int? = null, val h: Int? = null) : RenderNode

@Serializable
@SerialName("rule")
data class RuleNode(
    val marginTop: Float = 0f,
    val marginBottom: Float = 0f,
    // True for the template's `<hr id=answer>`: where Anki says the answer starts, and
    // what the reveal scrolls to. Phone-side only, NOT parity-governed.
    val answerDivider: Boolean = false,
) : RenderNode

@Serializable
data class UnsupportedNode(val kind: String) : RenderNode

/**
 * A `<details>` disclosure block: a tappable [summary] line that shows or hides [body],
 * closed unless the element carries the `open` attribute — exactly how a browser (and
 * so AnkiWeb/AnkiDroid) renders it. The Russian Core 5000 deck wraps its Etymology
 * section this way. The compiler only emits one for a visible summary line: a section
 * whose template hides that line could never be toggled, so it compiles to its plain
 * content when open and to nothing when closed. A null [summary] (no line, the body
 * simply shown) is still rendered for robustness; an empty list is a visible, empty line.
 */
@Serializable
@SerialName("details")
data class DetailsNode(
    val summary: List<TextRun>?,
    val body: List<RenderNode>,
    val open: Boolean = false,
    // The summary line's font scale from its class CSS, like [TextNode.scale].
    val scale: Float = 1f,
    // List nesting depth, like [TextNode.indent]: a `<details>` inside an `<li>` sits at
    // the item's level, its marker leading the summary line.
    val indent: Int = 0,
    // The summary line's text-align (the summary's own, else the enclosing block's), like
    // [TextNode.align]: a browser sets the disclosure triangle inline with the text.
    val align: BlockAlign = BlockAlign.START,
) : RenderNode

/**
 * A natively-rendered Image Occlusion card side. Emitted directly by the engine
 * from rslib's structured `getImageOcclusionNote` (NOT via the HTML→node compiler),
 * so the canvas/JS template is bypassed entirely.
 *
 * The engine has already resolved every shape's [OcclusionShapeState.state] for this
 * side (front vs back × tested-vs-inactive × hide-one/hide-all), so the composable is
 * dumb: it draws each shape at its natural-pixel coordinates, scaled by
 * displayedSize / (naturalW, naturalH), in the fill/outline/context style its state
 * dictates.
 *
 * @property image the base image filename (bare name, served like any [ImageNode] src).
 * @property naturalW natural image width in pixels — the reference frame for coords.
 * @property naturalH natural image height in pixels.
 * @property shapes the resolved shapes for this side.
 * @property side `"front"` or `"back"`.
 * @property fractional shapes still in fractions of the image, awaiting its natural size.
 */
@Serializable
@SerialName("occlusion")
data class OcclusionNode(
    val image: String,
    val naturalW: Int,
    val naturalH: Int,
    val shapes: List<OcclusionShapeState>,
    val side: String,
    // The card was built before its image was on the phone (media still downloading), so
    // [naturalW]/[naturalH] are 0 and these [shapes] are still fractions of the image: the
    // view sizes them from the file once it arrives (see `withNaturalSize`).
    val fractional: Boolean = false,
) : RenderNode

/** How a single occlusion shape must be drawn on the resolved side. */
enum class ShapeState {
    /**
     * Solid opaque mask for an INACTIVE (not-being-asked) shape — the hide-all case
     * where a non-tested region is also hidden as context.
     */
    MASKED,

    /**
     * Solid opaque mask for the TESTED shape on the FRONT — the region being asked. Drawn
     * in a distinguishing colour so that, among many hide-all masks, the studier can tell
     * exactly WHICH hidden region they must recall. Still fully opaque: the answer stays
     * covered. (Matches AnkiDroid: salmon `#FF8E8E` tested vs. tan `#FFEBA2` inactive by
     * default — see [maskStyle].)
     */
    MASKED_TESTED,

    /** Outline only — the tested shape revealed on the answer side. */
    REVEALED_OUTLINE,

    /** Shown as plain context (no mask, no outline) — hide-one inactive shapes. */
    CONTEXT,
}

/** A simple natural-pixel point for polygon geometry. */
@Serializable
data class Pt(val x: Double, val y: Double)

/**
 * A typed occlusion shape carrying its geometry (natural pixels) and its already
 * resolved [state]. `text` shapes are intentionally NOT modelled in v1 (skipped by
 * the parser); the med-student majority is rect/ellipse/polygon.
 */
@Serializable
sealed interface OcclusionShapeState {
    val state: ShapeState

    @Serializable
    @SerialName("rect")
    data class Rect(
        val left: Double,
        val top: Double,
        val width: Double,
        val height: Double,
        override val state: ShapeState,
    ) : OcclusionShapeState

    @Serializable
    @SerialName("ellipse")
    data class Ellipse(
        val left: Double,
        val top: Double,
        val width: Double,
        val height: Double,
        val rx: Double,
        val ry: Double,
        override val state: ShapeState,
    ) : OcclusionShapeState

    @Serializable
    @SerialName("polygon")
    data class Polygon(
        val points: List<Pt>,
        override val state: ShapeState,
    ) : OcclusionShapeState
}

/**
 * Selects a [RenderNode] subtype from the `"t"` discriminator. Any tag we don't
 * recognise is mapped to [UnsupportedNode] via [UnsupportedNodeSerializer].
 */
object RenderNodeSerializer : JsonContentPolymorphicSerializer<RenderNode>(RenderNode::class) {
    override fun selectDeserializer(element: JsonElement): DeserializationStrategy<RenderNode> {
        val tag = element.jsonObject["t"]?.jsonPrimitive?.content
        return when (tag) {
            "text" -> TextNode.serializer()
            "cloze" -> ClozeNode.serializer()
            "image" -> ImageNode.serializer()
            "rule" -> RuleNode.serializer()
            "row" -> RowNode.serializer()
            "occlusion" -> OcclusionNode.serializer()
            "details" -> DetailsNode.serializer()
            else -> UnsupportedNodeSerializer(tag ?: "")
        }
    }
}

/**
 * Produces an [UnsupportedNode] carrying the unrecognised `"t"` tag. Encoding is
 * unsupported: these nodes only ever originate from inbound bridge payloads.
 */
private class UnsupportedNodeSerializer(private val kind: String) : KSerializer<RenderNode> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("com.dvdutch.recall.api.UnsupportedNode")

    override fun deserialize(decoder: Decoder): RenderNode = UnsupportedNode(kind)

    override fun serialize(encoder: Encoder, value: RenderNode) {
        throw SerializationException("UnsupportedNode is not serializable")
    }
}
