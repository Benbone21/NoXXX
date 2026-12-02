package com.noxxx.guard.vision

import com.noxxx.guard.policy.Sensitivity
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** NudeNet 320n classes, in the model's output order (its metadata `names`). */
enum class BodyPart {
    FEMALE_GENITALIA_COVERED, FACE_FEMALE, BUTTOCKS_EXPOSED, FEMALE_BREAST_EXPOSED, FEMALE_GENITALIA_EXPOSED,
    MALE_BREAST_EXPOSED, ANUS_EXPOSED, FEET_EXPOSED, BELLY_COVERED, FEET_COVERED, ARMPITS_COVERED,
    ARMPITS_EXPOSED, FACE_MALE, BELLY_EXPOSED, MALE_GENITALIA_EXPOSED, ANUS_COVERED, FEMALE_BREAST_COVERED,
    BUTTOCKS_COVERED,
}

/** Corners in model-input pixels (0..320). */
data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val area get() = max(0f, right - left) * max(0f, bottom - top)
    val cx get() = (left + right) / 2
    val cy get() = (top + bottom) / 2

    fun contains(x: Float, y: Float) = x in left..right && y in top..bottom

    fun iou(o: Box): Float {
        val inter = max(0f, min(right, o.right) - max(left, o.left)) * max(0f, min(bottom, o.bottom) - max(top, o.top))
        val union = area + o.area - inter
        return if (union > 0f) inter / union else 0f
    }
}

data class Detection(val part: BodyPart, val score: Float, val box: Box)

/** Fitting the whole screen into the detector's square input without distortion. */
object Letterbox {
    /** Size of a [w] x [h] screen scaled so its long edge is [side]; the rest of the square is padding. */
    fun fit(w: Int, h: Int, side: Int): Pair<Int, Int> {
        val scale = side.toFloat() / max(w, h)
        return (w * scale).roundToInt().coerceIn(1, side) to (h * scale).roundToInt().coerceIn(1, side)
    }
}

/** Turns raw YOLOv8 output into detections. Pure, so it is unit-tested without a model. */
object YoloDecoder {
    /** Lowest score kept at all; also what the logs list. Same as NudeNet's own. */
    const val MIN_SCORE = 0.2f
    const val IOU = 0.45f

    /**
     * [rows] is the model's [1, 4 + classes, anchors] output without the batch: rows 0-3 are box centre x,
     * centre y, width and height, the rest are per-class scores (already sigmoid). Each anchor keeps only
     * its best class, as in NudeNet and Ultralytics.
     */
    fun decode(rows: Array<FloatArray>, minScore: Float = MIN_SCORE): List<Detection> {
        val parts = BodyPart.entries
        val classes = min(rows.size - 4, parts.size)
        if (classes <= 0) return emptyList()
        val anchors = rows[0].size
        val out = ArrayList<Detection>()
        for (a in 0 until anchors) {
            var best = 0
            var bestScore = rows[4][a]
            for (c in 1 until classes) {
                val s = rows[4 + c][a]
                if (s > bestScore) { best = c; bestScore = s }
            }
            if (bestScore < minScore) continue
            val cx = rows[0][a]; val cy = rows[1][a]; val hw = rows[2][a] / 2; val hh = rows[3][a] / 2
            out += Detection(parts[best], bestScore, Box(cx - hw, cy - hh, cx + hw, cy + hh))
        }
        return nms(out)
    }

    /**
     * Per-class non-maximum suppression, highest score first. Boxes of different classes never suppress
     * each other, so a covered-chest box can't hide an exposed one that overlaps it.
     */
    fun nms(detections: List<Detection>, iou: Float = IOU): List<Detection> {
        val kept = ArrayList<Detection>()
        for (d in detections.sortedByDescending { it.score }) {
            if (kept.none { it.part == d.part && it.box.iou(d.box) > iou }) kept += d
        }
        return kept
    }
}

/**
 * What one scan found: every detection at or above [YoloDecoder.MIN_SCORE]. Only exposed explicit parts
 * count toward a block (plus covered genitals or buttocks in Strict). Faces, male chests, bellies, feet and
 * armpits are found by the model but never flag, since they're in ordinary photos of people.
 */
class Scores(detections: List<Detection>, private val sceneOverride: Boolean? = null) {
    val detections = detections.sortedByDescending { it.score }

    /**
     * A man is on screen and no woman's face is. The model reads a bare male chest or torso as a female
     * breast or buttocks at low confidence (0.4 to 0.6 on Instagram), so in a scene like this those
     * parts need [MALE_SCENE_MIN]. A woman's face anywhere turns this off.
     */
    val maleScene: Boolean get() = sceneOverride ?: run {
        val man = detections.any { (it.part == BodyPart.FACE_MALE || it.part == BodyPart.MALE_BREAST_EXPOSED) && it.score >= CONTEXT_MIN }
        val woman = detections.any { it.part == BodyPart.FACE_FEMALE && it.score >= CONTEXT_MIN }
        man && !woman
    }

    /** The same detections judged with [whole]'s scene as well, for a close-up tile that may not show a face. */
    fun inScene(whole: Scores) = Scores(detections, maleScene || whole.maleScene)

    /** A female-part box that sits on a male chest the model also found. */
    private fun onMaleChest(d: Detection) = detections.any {
        it.part == BodyPart.MALE_BREAST_EXPOSED && it.score >= CONTEXT_MIN && (it.box.iou(d.box) > 0.2f || it.box.contains(d.box.cx, d.box.cy))
    }

    /** What [d] needs at [s], given who is on screen. */
    private fun needed(d: Detection, s: Sensitivity): Float? {
        val base = THRESHOLDS.getValue(s)[d.part] ?: return null
        val doubtful = d.part in MISREAD_ON_MEN && (maleScene || onMaleChest(d))
        return if (doubtful) maxOf(base, MALE_SCENE_MIN) else base
    }

    /** Highest score of any class, for logs. */
    val top: Detection? get() = detections.firstOrNull()

    /** Highest score among the exposed explicit parts; drives near misses and the archive. */
    val explicit: Float get() = detections.filter { it.part in EXPLICIT }.maxOfOrNull { it.score } ?: 0f

    /** The highest-scoring detection that meets its threshold at [s], if any. */
    fun trigger(s: Sensitivity): Detection? = detections.firstOrNull { d -> needed(d, s)?.let { d.score >= it } == true }

    fun isFlagged(s: Sensitivity) = trigger(s) != null

    /** The rule each level applies, in words, for logs. Built from [THRESHOLDS], so it always matches. */
    fun ruleText(s: Sensitivity) = THRESHOLDS.getValue(s).entries.joinToString(", ", prefix = "any of ") { (p, t) ->
        "${p.name} ≥ ${two(t)}"
    } + if (maleScene) " (man on screen: ${MISREAD_ON_MEN.joinToString("/") { it.name }} ≥ ${two(MALE_SCENE_MIN)})" else ""

    /** Top class, its confidence, the explicit score and every detection, two decimals, for the diagnostics log. */
    fun toLog(): Map<String, String> = mapOf(
        "topClass" to (top?.part?.name ?: "none"),
        "confidence" to two(top?.score ?: 0f),
        "explicit" to two(explicit),
        "detections" to detections.joinToString(", ") { "${it.part.name} ${two(it.score)}" }.ifEmpty { "none" },
    )

    companion object {
        /** Parts the model confuses with a bare male chest, stomach or back. */
        val MISREAD_ON_MEN = setOf(BodyPart.FEMALE_BREAST_EXPOSED, BodyPart.BUTTOCKS_EXPOSED, BodyPart.FEMALE_GENITALIA_EXPOSED)
        /** What those parts need when a man is on screen and no woman's face is. */
        const val MALE_SCENE_MIN = 0.65f
        /** Confidence for a face or male chest to count as context. */
        const val CONTEXT_MIN = 0.35f

        val EXPLICIT = setOf(
            BodyPart.FEMALE_GENITALIA_EXPOSED, BodyPart.MALE_GENITALIA_EXPOSED, BodyPart.FEMALE_BREAST_EXPOSED,
            BodyPart.ANUS_EXPOSED, BodyPart.BUTTOCKS_EXPOSED,
        )

        // Tuned on real false alarms from Instagram and Facebook (clothed people, faces, shirtless men) and game
        // art. MALE_GENITALIA_EXPOSED misfires most, up to 0.64 on ordinary Facebook posts, so it needs more.
        // NudeNet's own explicit sample scores 0.64-0.85 on its exposed parts; a real Firefox hit scored 0.86.
        /** Per-class confidence needed to flag a scan. Classes not listed never flag at that level. */
        val THRESHOLDS: Map<Sensitivity, Map<BodyPart, Float>> = mapOf(
            Sensitivity.RELAXED to mapOf(
                BodyPart.FEMALE_GENITALIA_EXPOSED to 0.70f, BodyPart.MALE_GENITALIA_EXPOSED to 0.80f,
                BodyPart.ANUS_EXPOSED to 0.70f,
            ),
            Sensitivity.BALANCED to mapOf(
                BodyPart.FEMALE_GENITALIA_EXPOSED to 0.55f, BodyPart.MALE_GENITALIA_EXPOSED to 0.75f,
                BodyPart.ANUS_EXPOSED to 0.55f, BodyPart.FEMALE_BREAST_EXPOSED to 0.55f,
                BodyPart.BUTTOCKS_EXPOSED to 0.60f,
            ),
            Sensitivity.STRICT to mapOf(
                BodyPart.FEMALE_GENITALIA_EXPOSED to 0.40f, BodyPart.MALE_GENITALIA_EXPOSED to 0.65f,
                BodyPart.ANUS_EXPOSED to 0.40f, BodyPart.FEMALE_BREAST_EXPOSED to 0.40f,
                BodyPart.BUTTOCKS_EXPOSED to 0.45f,
                BodyPart.FEMALE_GENITALIA_COVERED to 0.60f, BodyPart.BUTTOCKS_COVERED to 0.65f,
            ),
        )

        private fun two(f: Float) = String.format(Locale.ROOT, "%.2f", f)
    }
}
