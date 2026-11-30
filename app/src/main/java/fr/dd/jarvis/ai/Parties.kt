package fr.dd.jarvis.ai

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Animation du personnage-avatar sur une image fixe : ses ailes battent, sa queue et son bonnet se balancent, il respire —
 * plus fort quand il parle. Gemini repère les parties mobiles sur chaque pose (boîte + point d'attache au corps) ; un petit
 * programme de carte graphique fait tourner chaque partie autour de son attache, image par image. Rien ne bouge du côté
 * du corps (derrière l'attache) : la tête et la bouche restent en place.
 */
object Parties {
    /** Partie mobile : [type] normalisé, boîte et point d'attache en coordonnées 0…1 de l'image (origine en haut à gauche). */
    data class Partie(val type: String, val x0: Float, val y0: Float, val x1: Float, val y1: Float, val ax: Float, val ay: Float)

    /**
     * Mouvement de chaque type : amplitude (radians ; échelle pour le corps), fréquence (Hz), déphasage, et marge autour de
     * la boîte où la partie peut aller en bougeant (grande pour une aile, petite pour un bonnet posé sur le visage).
     */
    private class Mouvement(val amplitude: Float, val frequence: Float, val phase: Float, val marge: Float)
    private val MOUVEMENTS = mapOf(
        "aile" to Mouvement(0.13f, 1.0f, 0f, 1.5f),
        "queue" to Mouvement(0.10f, 0.7f, 2.1f, 1.4f),
        "chapeau" to Mouvement(0.07f, 0.9f, 0.4f, 1.15f),
        "oreille" to Mouvement(0.08f, 1.3f, 0.7f, 1.2f),
        "cheveux" to Mouvement(0.05f, 0.9f, 2.6f, 1.15f),
        "cape" to Mouvement(0.06f, 0.8f, 1.9f, 1.25f),
        "bras" to Mouvement(0.07f, 0.55f, 1.3f, 1.35f),
        "corps" to Mouvement(0.014f, 0.33f, 0f, 1.1f),
    )
    private val PRIORITE = listOf("aile", "queue", "corps", "chapeau", "oreille", "cheveux", "cape", "bras")
    const val MAX = 5

    private val SYNONYMES = mapOf(
        "aile" to "aile", "ailes" to "aile", "wing" to "aile", "wings" to "aile",
        "queue" to "queue", "tail" to "queue",
        "chapeau" to "chapeau", "bonnet" to "chapeau", "hat" to "chapeau", "pompon" to "chapeau",
        "oreille" to "oreille", "oreilles" to "oreille", "ear" to "oreille", "ears" to "oreille",
        "cheveux" to "cheveux", "plumes" to "cheveux", "crete" to "cheveux", "hair" to "cheveux", "meche" to "cheveux", "aigrette" to "cheveux",
        "cape" to "cape", "echarpe" to "cape", "scarf" to "cape", "manteau" to "cape", "foulard" to "cape",
        "bras" to "bras", "main" to "bras", "arm" to "bras", "hand" to "bras", "patte" to "bras",
        "corps" to "corps", "body" to "corps", "torse" to "corps",
    )

    private fun norme(t: String) = java.text.Normalizer.normalize(t.trim().lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z]"), "")

    const val CONSIGNE = "et \"parties\" : les parties du personnage principal qui peuvent bouger quand il parle — ailes (une entrée par aile), " +
        "queue, bonnet ou chapeau, oreilles, cheveux ou plumes de tête, cape ou écharpe, bras, et \"corps\" (tout le corps). Pour chacune : " +
        "{\"type\": \"aile\", \"boite\": [ymin, xmin, ymax, xmax], \"attache\": [y, x]} — boîte serrée autour de la partie, « attache » = le point " +
        "où elle rejoint le corps (épaule pour une aile ou un bras, base de la queue, haut de la tête pour un bonnet). Coordonnées sur 0…1000. " +
        "Seulement les parties bien visibles ; [] s'il n'y en a pas."

    /** Parties lues dans la réponse de Gemini ({"parties": [...]}), vérifiées, au plus [MAX], les ailes d'abord. */
    internal fun depuis(reponse: String): List<Partie> = runCatching {
        val o = JSONObject(reponse.substring(reponse.indexOf('{'), reponse.lastIndexOf('}') + 1))
        val a = o.optJSONArray("parties") ?: return emptyList()
        val lues = (0 until a.length()).mapNotNull { i ->
            val p = a.optJSONObject(i) ?: return@mapNotNull null
            val type = SYNONYMES[norme(p.optString("type"))] ?: return@mapNotNull null
            val b = p.optJSONArray("boite") ?: p.optJSONArray("box_2d") ?: return@mapNotNull null
            if (b.length() != 4) return@mapNotNull null
            val v = (0 until 4).map { b.optDouble(it, Double.NaN).toFloat() / 1000f }
            if (v.any { it.isNaN() || it < 0f || it > 1f }) return@mapNotNull null
            val y0 = minOf(v[0], v[2]); val y1 = maxOf(v[0], v[2]); val x0 = minOf(v[1], v[3]); val x1 = maxOf(v[1], v[3])
            if (x1 - x0 < 0.02f || y1 - y0 < 0.02f || (x1 - x0) * (y1 - y0) > 0.8f) return@mapNotNull null
            if (type == "corps") return@mapNotNull Partie(type, x0, y0, x1, y1, (x0 + x1) / 2, y1)
            val at = p.optJSONArray("attache") ?: return@mapNotNull null
            if (at.length() != 2) return@mapNotNull null
            val ay = at.optDouble(0, Double.NaN).toFloat() / 1000f; val ax = at.optDouble(1, Double.NaN).toFloat() / 1000f
            // Attache dans la boîte (ou tout près) : sinon la partie tournerait autour d'un point au hasard.
            if (ax.isNaN() || ay.isNaN() || ax < x0 - 0.06f || ax > x1 + 0.06f || ay < y0 - 0.06f || ay > y1 + 0.06f) return@mapNotNull null
            Partie(type, x0, y0, x1, y1, ax, ay)
        }
        val ailes = lues.filter { it.type == "aile" }.take(2)
        (ailes + lues.filter { it.type != "aile" }).sortedBy { PRIORITE.indexOf(it.type) }.take(MAX)
    }.getOrDefault(emptyList())

    /**
     * Réglages du programme graphique : pour chaque partie (au plus [MAX]), 3 × 4 nombres en coordonnées de texture
     * (x à droite, y vers le HAUT) : boîte (centre, demi-taille élargie de sa marge), pivot (x, y, amplitude signée, fréquence),
     * direction (x, y, longueur ; longueur < 0 = respiration du corps, phase). [aspect] = largeur / hauteur de l'image.
     */
    internal fun uniformes(parties: List<Partie>, aspect: Float): FloatArray {
        val u = FloatArray(MAX * 12)
        for ((i, p) in parties.take(MAX).withIndex()) {
            val m = MOUVEMENTS[p.type] ?: continue
            val gx0 = p.x0; val gx1 = p.x1; val gy0 = 1f - p.y1; val gy1 = 1f - p.y0
            val cx = (gx0 + gx1) / 2; val cy = (gy0 + gy1) / 2
            val o = i * 12
            u[o] = cx; u[o + 1] = cy; u[o + 2] = (gx1 - gx0) / 2 * m.marge; u[o + 3] = (gy1 - gy0) / 2 * m.marge
            if (p.type == "corps") {
                u[o + 4] = cx; u[o + 5] = gy0; u[o + 6] = m.amplitude; u[o + 7] = m.frequence
                u[o + 8] = 0f; u[o + 9] = 0f; u[o + 10] = -1f; u[o + 11] = m.phase
                continue
            }
            val px = p.ax; val py = 1f - p.ay
            var dx = (cx - px) * aspect; var dy = cy - py
            val n = sqrt(dx * dx + dy * dy)
            if (n < 1e-4f) { dx = 0f; dy = 1f } else { dx /= n; dy /= n }
            var l = 0.02f
            for (kx in listOf(gx0, gx1)) for (ky in listOf(gy0, gy1)) l = max(l, (kx - px) * aspect * dx + (ky - py) * dy)
            // Les deux ailes battent ensemble (vers le haut en même temps) : sens de rotation selon le côté.
            val sens = if (dx < -0.15f) -1f else 1f
            u[o + 4] = px; u[o + 5] = py; u[o + 6] = m.amplitude * sens; u[o + 7] = m.frequence
            u[o + 8] = dx; u[o + 9] = dy; u[o + 10] = l; u[o + 11] = m.phase
        }
        return u
    }

    private fun lisse(a: Float, b: Float, x: Float): Float { val t = ((x - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3 - 2 * t) }

    /**
     * Même calcul que le programme graphique ([FRAGMENT]), pour les essais : déplacement (du, dv) à appliquer au point
     * de texture (x, y) pour lire l'image d'origine. [force] : 0,55 au repos, 1 quand la voix est forte.
     */
    internal fun deplacement(u: FloatArray, x: Float, y: Float, temps: Float, aspect: Float, force: Float): Pair<Float, Float> {
        var du = 0f; var dv = 0f
        for (i in 0 until MAX) {
            val o = i * 12
            if (u[o + 6] == 0f) continue
            val qx = (x - u[o]) / u[o + 2]; val qy = (y - u[o + 1]) / u[o + 3]
            val wb = 1f - lisse(0.7f, 1.0f, max(kotlin.math.abs(qx), kotlin.math.abs(qy)))
            if (wb <= 0f) continue
            val s = sin(2f * PI.toFloat() * u[o + 7] * temps + u[o + 11])
            val ex = (x - u[o + 4]) * aspect; val ey = y - u[o + 5]
            if (u[o + 10] < 0f) {
                val k = 1f + u[o + 6] * s * force * wb
                dv += (u[o + 5] + ey / k) - y
                continue
            }
            val along = (ex * u[o + 8] + ey * u[o + 9]) / u[o + 10]
            val w = wb * lisse(-0.05f, 0.35f, along)
            val a = -u[o + 6] * s * force * w
            val c = cos(a); val sn = sin(a)
            val rx = c * ex - sn * ey; val ry = sn * ex + c * ey
            du += (u[o + 4] + rx / aspect) - x; dv += (u[o + 5] + ry) - y
        }
        return du to dv
    }

    private const val VERTEX = """
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
}
"""

    /** Programme graphique : exactement le calcul de [deplacement], pour chaque pixel de chaque image. */
    internal const val FRAGMENT = """
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform vec4 uG;
uniform vec4 uB0; uniform vec4 uP0; uniform vec4 uD0;
uniform vec4 uB1; uniform vec4 uP1; uniform vec4 uD1;
uniform vec4 uB2; uniform vec4 uP2; uniform vec4 uD2;
uniform vec4 uB3; uniform vec4 uP3; uniform vec4 uD3;
uniform vec4 uB4; uniform vec4 uP4; uniform vec4 uD4;
varying vec2 vTexSamplingCoord;
vec2 bouger(vec2 p, vec4 b, vec4 pv, vec4 d) {
  if (pv.z == 0.0) return vec2(0.0);
  vec2 q = (p - b.xy) / b.zw;
  float wb = 1.0 - smoothstep(0.7, 1.0, max(abs(q.x), abs(q.y)));
  if (wb <= 0.0) return vec2(0.0);
  float s = sin(6.2831853 * pv.w * uG.x + d.w);
  vec2 e = vec2((p.x - pv.x) * uG.y, p.y - pv.y);
  if (d.z < 0.0) {
    float k = 1.0 + pv.z * s * uG.z * wb;
    return vec2(0.0, (pv.y + e.y / k) - p.y);
  }
  float along = dot(e, d.xy) / d.z;
  float w = wb * smoothstep(-0.05, 0.35, along);
  float a = -pv.z * s * uG.z * w;
  float c = cos(a);
  float sn = sin(a);
  vec2 r = vec2(c * e.x - sn * e.y, sn * e.x + c * e.y);
  return vec2(pv.x + r.x / uG.y, pv.y + r.y) - p;
}
void main() {
  vec2 p = vTexSamplingCoord;
  vec2 dp = bouger(p, uB0, uP0, uD0) + bouger(p, uB1, uP1, uD1) + bouger(p, uB2, uP2, uD2)
          + bouger(p, uB3, uP3, uD3) + bouger(p, uB4, uP4, uD4);
  gl_FragColor = texture2D(uTexSampler, clamp(p + dp, 0.0, 1.0));
}
"""

    /** Effet Media3 : les parties de cette pose bougent ; [enveloppe] (voix) les fait bouger plus fort quand il parle. */
    @OptIn(UnstableApi::class)
    class Effet(private val parties: List<Partie>, private val enveloppe: FloatArray?, private val debutUs: Long) : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = Programme(useHdr, parties, enveloppe, debutUs)
    }

    @OptIn(UnstableApi::class)
    private class Programme(useHdr: Boolean, private val parties: List<Partie>, private val enveloppe: FloatArray?, private val debutUs: Long) :
        BaseGlShaderProgram(useHdr, 1) {
        private val programme: GlProgram = try { GlProgram(VERTEX, FRAGMENT) } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        private var u = FloatArray(MAX * 12)
        private var aspect = 1f
        private var premier: Long? = null
        private val noms = (0 until MAX).flatMap { listOf("uB$it", "uP$it", "uD$it") }
        private var places: IntArray? = null

        init {
            programme.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            aspect = inputWidth.toFloat() / inputHeight.coerceAtLeast(1)
            u = uniformes(parties, aspect)
            return Size(inputWidth, inputHeight)
        }

        private fun global(t: Long): Long { val p = premier ?: t.also { premier = it }; return if (debutUs > 0 && p >= debutUs - 100_000) t else t + debutUs }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                programme.use()
                programme.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                programme.bindAttributesAndUniforms()
                val p = places ?: IntArray(noms.size + 1) { k -> programme.getUniformLocation(if (k == noms.size) "uG" else noms[k]) }.also { places = it }
                val force = 0.55f + 0.45f * MontagePro.niveau(enveloppe, global(presentationTimeUs) / 1000)
                GLES20.glUniform4f(p[noms.size], (presentationTimeUs / 1_000_000.0).toFloat(), aspect, force, 0f)
                for (k in noms.indices) GLES20.glUniform4fv(p[k], 1, u, (k / 3) * 12 + (k % 3) * 4)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e, presentationTimeUs) }
        }

        override fun release() {
            super.release()
            try { programme.delete() } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        }
    }
}
