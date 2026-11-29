package fr.dd.jarvis.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlaySettings
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Montage « pro » des vidéos TikTok :
 *  - bouche de l'AVATAR synchronisée sur la voix : deux images de la même pose (bouche fermée / ouverte), seule la zone de
 *    la bouche change, ouverte quand la voix parle (enveloppe du son, syllabe par syllabe) ;
 *  - sous-titres calés sur les pauses réelles de la voix, 1 à 3 mots, mot dit surligné, apparition « pop » ;
 *  - transitions (zoom « punch », glissé, flash), accroche secouée, petit rebond sur la voix, étalonnage, vignettage,
 *    barre de progression ;
 *  - sons : « whoosh » à chaque coupe, impact sur l'accroche, nappe d'ambiance discrète quand il n'y a pas de musique.
 */
object MontagePro {
    const val PAS_MS = 10

    // ------------------------------------------------------------------ voix : enveloppe, pauses, bouche

    /** PCM 16 bits d'un WAV (premier canal), avec sa fréquence ; null si ce n'est pas un WAV PCM 16 bits. */
    internal fun lireWav(f: File): Pair<ShortArray, Int>? = runCatching {
        RandomAccessFile(f, "r").use { r ->
            val tete = ByteArray(12); r.readFully(tete)
            if (String(tete, 0, 4) != "RIFF" || String(tete, 8, 4) != "WAVE") return null
            var frequence = 0; var canaux = 1; var bits = 16
            while (r.filePointer < r.length()) {
                val id = ByteArray(4); r.readFully(id)
                val taille = Integer.reverseBytes(r.readInt()).toLong() and 0xffffffffL
                when (String(id)) {
                    "fmt " -> {
                        val b = ByteArray(taille.toInt()); r.readFully(b)
                        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
                        if (bb.getShort(0).toInt() != 1) return null
                        canaux = bb.getShort(2).toInt(); frequence = bb.getInt(4); bits = bb.getShort(14).toInt()
                    }
                    "data" -> {
                        if (bits != 16 || frequence <= 0) return null
                        val n = min(taille, r.length() - r.filePointer).toInt()
                        val b = ByteArray(n); r.readFully(b)
                        val sb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val tous = ShortArray(sb.remaining()); sb.get(tous)
                        val mono = if (canaux <= 1) tous else ShortArray(tous.size / canaux) { tous[it * canaux] }
                        return mono to frequence
                    }
                    else -> r.seek(r.filePointer + taille + (taille and 1))
                }
            }
            null
        }
    }.getOrNull()

    /** Énergie (RMS, 0…1) de la voix par pas de [pasMs] ms. */
    internal fun enveloppePcm(s: ShortArray, frequence: Int, pasMs: Int = PAS_MS): FloatArray {
        val pas = max(1, frequence * pasMs / 1000)
        val n = (s.size + pas - 1) / pas
        return FloatArray(n) { k ->
            var somme = 0.0
            val a = k * pas; val b = min(s.size, a + pas)
            for (i in a until b) { val v = s[i] / 32768.0; somme += v * v }
            sqrt(somme / max(1, b - a)).toFloat()
        }
    }

    /** Enveloppe de toute la voix off (fichiers mis bout à bout, comme au montage) ; null si un fichier n'est pas un WAV. */
    fun enveloppe(voix: List<File>): FloatArray? {
        if (voix.isEmpty()) return null
        val morceaux = voix.map { f -> lireWav(f)?.let { (s, fr) -> enveloppePcm(s, fr) } ?: return null }
        val out = FloatArray(morceaux.sumOf { it.size }); var p = 0
        morceaux.forEach { m -> m.copyInto(out, p); p += m.size }
        return out
    }

    /** Seuil « la voix parle » : une fraction du niveau de parole habituel (90e centile), jamais sous le bruit de fond. */
    internal fun seuilParole(env: FloatArray): Float {
        if (env.isEmpty()) return 1f
        val tri = env.sortedArray()
        val haut = tri[(tri.size * 0.9).toInt().coerceAtMost(tri.size - 1)]
        val bas = tri[(tri.size * 0.1).toInt()]
        return max(haut * 0.18f, bas * 2.5f).coerceAtLeast(0.004f)
    }

    /** Pauses de la voix (début, fin en ms) d'au moins [minMs] ms. */
    internal fun pauses(env: FloatArray, minMs: Int = 160, pasMs: Int = PAS_MS): List<Pair<Long, Long>> {
        val seuil = seuilParole(env)
        val out = mutableListOf<Pair<Long, Long>>()
        var debut = -1
        for (k in 0..env.size) {
            val silence = k < env.size && env[k] < seuil
            if (silence && debut < 0) debut = k
            if (!silence && debut >= 0) {
                if ((k - debut) * pasMs >= minMs) out += debut.toLong() * pasMs to k.toLong() * pasMs
                debut = -1
            }
        }
        return out
    }

    /**
     * Durées des phrases recalées sur les vraies pauses de la voix : chaque fin de phrase estimée (proportionnelle à sa
     * longueur) est déplacée au milieu de la pause la plus proche (à 1,5 s près). Sous-titres en phase avec la voix.
     */
    internal fun alignerPhrases(estimees: List<Long>, pauses: List<Pair<Long, Long>>, totalMs: Long): List<Long> {
        if (estimees.size <= 1 || pauses.isEmpty()) return estimees
        val fins = mutableListOf<Long>()
        var cumul = 0L
        var precedente = 0L
        for ((i, d) in estimees.withIndex()) {
            cumul += d
            if (i == estimees.lastIndex) { fins += max(totalMs, precedente + 1); break }
            val proche = pauses.map { (a, b) -> (a + b) / 2 }.filter { it > precedente + 300 }.minByOrNull { abs(it - cumul) }
            val fin = if (proche != null && abs(proche - cumul) <= 1_500) proche else cumul
            fins += max(fin, precedente + 300)
            precedente = fins.last()
        }
        return fins.mapIndexed { i, f -> f - (if (i == 0) 0L else fins[i - 1]) }
    }

    /**
     * Bouche ouverte ou fermée à chaque pas de 10 ms : ouverte quand la voix parle (seuil avec hystérésis), au moins 60 ms ;
     * elle se referme dans le creux entre deux syllabes et brièvement sur une voyelle très longue (comme une vraie bouche qui articule).
     */
    internal fun etatsBouche(env: FloatArray): BooleanArray {
        if (env.isEmpty()) return BooleanArray(0)
        val lisse = FloatArray(env.size) { k -> (env[max(0, k - 1)] + env[k] * 2 + env[min(env.size - 1, k + 1)]) / 4f }
        val seuil = seuilParole(env)
        val ouvre = seuil * 1.6f; val ferme = seuil * 1.1f
        val out = BooleanArray(env.size)
        var ouverte = false; var depuis = 0; var pic = 0f
        for (k in env.indices) {
            val v = lisse[k]
            pic = max(v, pic * 0.97f)   // sommet récent (syllabe en cours), qui retombe en ~0,2 s
            if (ouverte) {
                // Se referme dans le creux entre deux syllabes, à la fin de la parole, ou brièvement sur une voyelle très longue.
                if (depuis >= 6 && (v < ferme || v < pic * 0.5f || depuis >= 28)) { ouverte = false; depuis = 0 } else depuis++
            } else {
                if (depuis >= 4 && v > ouvre && v > pic * 0.6f) { ouverte = true; depuis = 0 } else depuis++
            }
            out[k] = ouverte
        }
        return out
    }

    /** Niveau de voix (0…1, normalisé) à l'instant [ms] : pour le léger rebond de l'avatar quand il parle. */
    internal fun niveau(env: FloatArray?, ms: Long): Float {
        if (env == null || env.isEmpty()) return 0f
        val k = (ms / PAS_MS).toInt()
        if (k < 0 || k >= env.size) return 0f
        val ref = seuilParole(env) / 0.18f
        return (env[k] / ref).coerceIn(0f, 1f)
    }

    // ------------------------------------------------------------------ bouche : zone qui change entre les deux images

    /**
     * Zone de la bouche sur une grille [w]×[h] de différences entre l'image « bouche fermée » et « bouche ouverte » :
     * la fenêtre où la différence est la plus concentrée. null si le changement n'est pas localisé (les deux images
     * diffèrent partout : la bouche ne bougerait pas proprement). Renvoie (x0, y0, x1, y1) en cases de la grille.
     */
    internal fun zoneBouche(diff: FloatArray, w: Int, h: Int): IntArray? {
        if (diff.size != w * h || w < 8 || h < 8) return null
        val total = diff.sum().toDouble().coerceAtLeast(1e-6)
        // Somme sur toute fenêtre en temps constant (image intégrale).
        val integ = DoubleArray((w + 1) * (h + 1))
        for (y in 0 until h) for (x in 0 until w)
            integ[(y + 1) * (w + 1) + x + 1] = diff[y * w + x] + integ[y * (w + 1) + x + 1] + integ[(y + 1) * (w + 1) + x] - integ[y * (w + 1) + x]
        fun somme(x0: Int, y0: Int, x1: Int, y1: Int) = integ[y1 * (w + 1) + x1] - integ[y0 * (w + 1) + x1] - integ[y1 * (w + 1) + x0] + integ[y0 * (w + 1) + x0]
        var meilleur: IntArray? = null; var meilleurScore = 0.0
        for (fw in listOf(0.12, 0.18, 0.26)) {
            val ww = max(3, (w * fw).toInt()); val hh = max(3, (ww * 0.8).toInt().coerceAtMost(h / 3))
            for (y in 0..h - hh) for (x in 0..w - ww) {
                val s = somme(x, y, x + ww, y + hh)
                val densite = s / (ww * hh)
                val dehors = (total - s) / max(1, w * h - ww * hh)
                val score = s / total * (densite / (dehors + 1e-6)).coerceAtMost(50.0)
                if (score > meilleurScore) { meilleurScore = score; meilleur = intArrayOf(x, y, x + ww, y + hh) }
            }
        }
        val z = meilleur ?: return null
        val dedans = somme(z[0], z[1], z[2], z[3]) / ((z[2] - z[0]) * (z[3] - z[1]))
        val dehors = (total - somme(z[0], z[1], z[2], z[3])) / max(1, w * h - (z[2] - z[0]) * (z[3] - z[1]))
        // Changement net et localisé : la zone change au moins 4 fois plus que le reste, et nettement.
        return z.takeIf { dedans >= 4 * dehors && dedans > 0.035 }
    }

    /**
     * Transparence du morceau « bouche ouverte » : opaque là où l'image change vraiment (écart de couleur), fondu ailleurs,
     * dans une ellipse aux bords doux. Un léger écart partout (re-dessin, lumière) reste transparent : pas de carré.
     */
    internal fun masque(ecarts: FloatArray, w: Int, h: Int): FloatArray {
        fun lisse(v: Float, a: Float, b: Float) = ((v - a) / (b - a)).coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }
        var m = FloatArray(w * h) { lisse(ecarts[it], 0.07f, 0.2f) }
        // Flou (deux passes) : la bouche entière, sans pixels isolés, bord progressif.
        val r = max(2, min(w, h) / 14)
        repeat(2) {
            val t = FloatArray(w * h)
            for (y in 0 until h) { var s = 0f; for (x in -r..r) s += m[y * w + x.coerceIn(0, w - 1)]
                for (x in 0 until w) { t[y * w + x] = s / (2 * r + 1); s += m[y * w + (x + r + 1).coerceAtMost(w - 1)] - m[y * w + (x - r).coerceAtLeast(0)] } }
            val u = FloatArray(w * h)
            for (x in 0 until w) { var s = 0f; for (y in -r..r) s += t[y.coerceIn(0, h - 1) * w + x]
                for (y in 0 until h) { u[y * w + x] = s / (2 * r + 1); s += t[(y + r + 1).coerceAtMost(h - 1) * w + x] - t[(y - r).coerceAtLeast(0) * w + x] } }
            m = u
        }
        return FloatArray(w * h) { i ->
            val x = i % w; val y = i / w
            val dx = (x - (w - 1) / 2f) / (w / 2f); val dy = (y - (h - 1) / 2f) / (h / 2f)
            val ellipse = lisse(1f - (dx * dx + dy * dy), 0f, 0.45f)
            (m[i] * 2.2f).coerceIn(0f, 1f) * ellipse
        }
    }

    /** Morceau « bouche ouverte » prêt à incruster : image à bords fondus, centre en coordonnées −1…1 de l'image. */
    data class Bouche(val patch: Bitmap, val centreX: Float, val centreY: Float)

    /**
     * Compare la pose « bouche fermée » et sa jumelle « bouche ouverte » : si seule la bouche change, renvoie le morceau à
     * incruster ; sinon null (la pose garde la bouche fermée, avec le rebond sur la voix).
     */
    fun bouche(fermee: File, ouverte: File): Bouche? = runCatching {
        val a = BitmapFactory.decodeFile(fermee.absolutePath) ?: return null
        val b0 = BitmapFactory.decodeFile(ouverte.absolutePath) ?: return null
        val b = if (b0.width == a.width && b0.height == a.height) b0 else Bitmap.createScaledBitmap(b0, a.width, a.height, true)
        val gw = 64; val gh = max(8, gw * a.height / a.width)
        val pa = IntArray(gw * gh); val pb = IntArray(gw * gh)
        Bitmap.createScaledBitmap(a, gw, gh, true).getPixels(pa, 0, gw, 0, 0, gw, gh)
        Bitmap.createScaledBitmap(b, gw, gh, true).getPixels(pb, 0, gw, 0, 0, gw, gh)
        // Différence des couleurs, moyenne globale retirée (une image un peu plus claire ne compte pas).
        fun lum(p: Int) = (Color.red(p) * 0.3f + Color.green(p) * 0.59f + Color.blue(p) * 0.11f) / 255f
        val decalage = (pb.indices.sumOf { (lum(pb[it]) - lum(pa[it])).toDouble() } / pb.size).toFloat()
        val diff = FloatArray(gw * gh) { i ->
            val pA = pa[i]; val pB = pb[i]
            (abs(Color.red(pA) - Color.red(pB)) + abs(Color.green(pA) - Color.green(pB)) + abs(Color.blue(pA) - Color.blue(pB))) / 765f * 0.5f +
                abs(lum(pB) - lum(pA) - decalage) * 0.5f
        }
        val z = zoneBouche(diff, gw, gh) ?: return null
        // Zone agrandie de 25 %, en pixels de l'image.
        val sx = a.width / gw.toFloat(); val sy = a.height / gh.toFloat()
        val mx = (z[2] - z[0]) * 0.25f; val my = (z[3] - z[1]) * 0.25f
        val x0 = ((z[0] - mx) * sx).toInt().coerceIn(0, a.width - 2); val y0 = ((z[1] - my) * sy).toInt().coerceIn(0, a.height - 2)
        val x1 = ((z[2] + mx) * sx).toInt().coerceIn(x0 + 2, a.width); val y1 = ((z[3] + my) * sy).toInt().coerceIn(y0 + 2, a.height)
        val pw = x1 - x0; val ph = y1 - y0
        val ferme = IntArray(pw * ph); val ouvert = IntArray(pw * ph)
        a.getPixels(ferme, 0, pw, x0, y0, pw, ph)
        b.getPixels(ouvert, 0, pw, x0, y0, pw, ph)
        // Teinte : l'écart moyen sur le pourtour de la zone (ce qui n'est pas la bouche) est retiré de l'image ouverte.
        var nr = 0.0; var ng = 0.0; var nb = 0.0; var n = 0
        for (y in 0 until ph) for (x in 0 until pw) {
            if (x > pw / 8 && x < pw - pw / 8 && y > ph / 8 && y < ph - ph / 8) continue
            val i = y * pw + x
            nr += Color.red(ouvert[i]) - Color.red(ferme[i]); ng += Color.green(ouvert[i]) - Color.green(ferme[i]); nb += Color.blue(ouvert[i]) - Color.blue(ferme[i]); n++
        }
        val dr = (nr / max(1, n)).toInt(); val dg = (ng / max(1, n)).toInt(); val db = (nb / max(1, n)).toInt()
        val corrige = IntArray(pw * ph) { i ->
            val p = ouvert[i]
            Color.rgb((Color.red(p) - dr).coerceIn(0, 255), (Color.green(p) - dg).coerceIn(0, 255), (Color.blue(p) - db).coerceIn(0, 255))
        }
        // Seuls les pixels qui changent vraiment (la bouche) sont posés, bords fondus en ellipse : plus de carré visible.
        val ecarts = FloatArray(pw * ph) { i ->
            (abs(Color.red(corrige[i]) - Color.red(ferme[i])) + abs(Color.green(corrige[i]) - Color.green(ferme[i])) + abs(Color.blue(corrige[i]) - Color.blue(ferme[i]))) / 765f
        }
        val alpha = masque(ecarts, pw, ph)
        if (alpha.average() < 0.015) return null
        val px = IntArray(pw * ph) { i -> (corrige[i] and 0x00ffffff) or ((alpha[i] * 255).toInt().coerceIn(0, 255) shl 24) }
        val patch = Bitmap.createBitmap(px, pw, ph, Bitmap.Config.ARGB_8888)
        Bouche(patch, (x0 + pw / 2f) / a.width * 2f - 1f, 1f - (y0 + ph / 2f) / a.height * 2f)
    }.getOrNull()

    // ------------------------------------------------------------------ mouvements (transitions, accroche, rebond)

    /** Zoom « punch » d'entrée de plan : de [depart] à 1 en [dureeMs] ms, freinage doux. */
    internal fun punch(tMs: Long, depart: Float = 1.18f, dureeMs: Long = 260): Float {
        if (tMs >= dureeMs) return 1f
        val p = (tMs.toFloat() / dureeMs).coerceIn(0f, 1f)
        val e = 1f - (1f - p) * (1f - p) * (1f - p)
        return depart + (1f - depart) * e
    }

    /** Glissé d'entrée : décalage horizontal (unités −1…1) qui revient à 0 en [dureeMs] ms. */
    internal fun glisse(tMs: Long, depart: Float = 0.35f, dureeMs: Long = 230): Float {
        if (tMs >= dureeMs) return 0f
        val p = (tMs.toFloat() / dureeMs).coerceIn(0f, 1f)
        return depart * (1f - p) * (1f - p)
    }

    /** Secousse de l'accroche : petit tremblement qui s'éteint en [dureeMs] ms. */
    internal fun secousse(tMs: Long, dureeMs: Long = 600): Pair<Float, Float> {
        if (tMs >= dureeMs) return 0f to 0f
        val force = 0.018f * (1f - tMs.toFloat() / dureeMs)
        return force * sin(tMs / 17.0).toFloat() to force * sin(tMs / 23.0 + 1.3).toFloat()
    }

    /**
     * Matrice d'un plan à l'instant [tMs] (depuis son début) : mouvement de fond (zoom / travelling), transition d'entrée
     * selon le rang (punch, glissé, punch + légère rotation), secousse de l'accroche, rebond sur la voix (avatar).
     */
    fun matrice(rang: Int, tMs: Long, dureeMs: Long, image: Boolean, avatar: Boolean, niveauVoix: Float): Matrix {
        val p = if (dureeMs > 0) (tMs.toFloat() / dureeMs).coerceIn(0f, 1f) else 0f
        val m = Matrix()
        if (image) {
            if (avatar) {
                // Avatar : cadrage large / serré en alternance (comme deux caméras), très lente dérive.
                val base = if (rang % 2 == 0) 1.04f else 1.32f
                val z = base + 0.05f * p
                m.setScale(z, z)
                if (rang % 2 == 1) m.postTranslate(0f, -0.18f)   // plan serré : on monte vers le visage
            } else when (rang % 4) {
                0 -> { val z = 1f + 0.22f * p; m.setScale(z, z) }
                1 -> { val z = 1.22f - 0.2f * p; m.setScale(z, z) }
                2 -> { m.setScale(1.18f, 1.18f); m.postTranslate(0.1f * (2f * p - 1f), 0f) }
                else -> { m.setScale(1.18f, 1.18f); m.postTranslate(0f, 0.08f * (1f - 2f * p)) }
            }
        }
        // Rebond : l'avatar « vit » avec la voix.
        if (avatar && niveauVoix > 0f) { val r = 1f + 0.018f * niveauVoix; m.postScale(r, r) }
        // Transitions d'entrée (pas sur le tout premier plan, qui a l'accroche).
        if (rang == 0) {
            val z = punch(tMs, 1.28f, 420); m.postScale(z, z)
            val (dx, dy) = secousse(tMs); m.postTranslate(dx, dy)
        } else when (rang % 3) {
            0 -> { val z = punch(tMs); m.postScale(z, z) }
            1 -> m.postTranslate(glisse(tMs, if (rang % 2 == 0) 0.35f else -0.35f), 0f)
            else -> { val z = punch(tMs, 1.1f, 320); m.postScale(z, z); m.postTranslate(0f, glisse(tMs, 0.12f, 260)) }
        }
        return m
    }

    // ------------------------------------------------------------------ incrustations

    /** Vignettage : bords assombris (regard au centre, rendu « cinéma »). */
    fun vignette(largeur: Int, hauteur: Int): Bitmap {
        val bmp = Bitmap.createBitmap(largeur, hauteur, Bitmap.Config.ARGB_8888)
        val r = sqrt((largeur * largeur + hauteur * hauteur).toFloat()) / 2f
        Canvas(bmp).drawRect(0f, 0f, largeur.toFloat(), hauteur.toFloat(), Paint().apply {
            shader = RadialGradient(largeur / 2f, hauteur / 2f, r, intArrayOf(0x00000000, 0x00000000, 0x8C000000.toInt()), floatArrayOf(0f, 0.62f, 1f), Shader.TileMode.CLAMP)
        })
        return bmp
    }

    /** Morceaux de sous-titres (1 à 3 mots) et le mot dit à l'instant [ms] (index dans le morceau). */
    internal fun motDit(texte: String, debutMs: Long, finMs: Long, ms: Long): Int {
        val mots = texte.split(' ').filter { it.isNotBlank() }
        if (mots.size <= 1 || finMs <= debutMs) return 0
        val poids = mots.map { it.length + 1 }
        val total = poids.sum()
        var cumul = 0
        val t = ((ms - debutMs).toDouble() / (finMs - debutMs)).coerceIn(0.0, 0.999)
        for ((i, p) in poids.withIndex()) { cumul += p; if (t < cumul.toDouble() / total) return i }
        return mots.lastIndex
    }

    /** Sous-titres « TikTok » : gros, blancs à contour noir, le mot dit en jaune, apparition « pop ». */
    @OptIn(UnstableApi::class)
    class OverlayLegende(private val reperes: List<SousTitres.Repere>, private val debutUs: Long, private val largeur: Int) : BitmapOverlay() {
        private var premier: Long? = null
        private val vide = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        private val cache = HashMap<Pair<SousTitres.Repere, Int>, Bitmap>()
        private var courant: SousTitres.Repere? = null
        private var debutRepere = 0L
        private fun global(t: Long): Long { val p = premier ?: t.also { premier = it }; return if (debutUs > 0 && p >= debutUs - 100_000) t else t + debutUs }
        override fun getBitmap(presentationTimeUs: Long): Bitmap {
            val ms = global(presentationTimeUs) / 1000
            val r = SousTitres.a(reperes, ms) ?: return vide.also { courant = null }
            if (r != courant) { courant = r; debutRepere = ms }
            val k = motDit(r.texte, r.debutMs, r.finMs, ms)
            return cache.getOrPut(r to k) { legende(r.texte.uppercase(), k, largeur) }
        }
        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
            val depuis = global(presentationTimeUs) / 1000 - debutRepere
            val s = if (courant == null) 1f else punch(depuis, 0.82f, 140).let { if (it < 1f) it else 1f }
            return OverlaySettings.Builder().setBackgroundFrameAnchor(0f, -0.42f).setScale(s, s).build()
        }
    }

    private fun legende(texte: String, motActif: Int, largeur: Int): Bitmap {
        val taille = largeur * 0.088f
        val fond = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = taille; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            style = Paint.Style.STROKE; strokeWidth = taille * 0.2f; color = Color.BLACK; strokeJoin = Paint.Join.ROUND
            setShadowLayer(taille * 0.12f, 0f, taille * 0.06f, 0x99000000.toInt())
        }
        val plein = TextPaint(fond).apply { style = Paint.Style.FILL; color = Color.WHITE; clearShadowLayer() }
        val colore = SpannableString(texte)
        val mots = texte.split(' ')
        var pos = 0
        mots.forEachIndexed { i, m ->
            if (i == motActif && m.isNotBlank()) colore.setSpan(ForegroundColorSpan(Color.rgb(255, 214, 0)), pos, pos + m.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            pos += m.length + 1
        }
        val utile = (largeur * 0.86f).toInt()
        val lf = StaticLayout.Builder.obtain(texte, 0, texte.length, fond, utile).setAlignment(Layout.Alignment.ALIGN_CENTER).setLineSpacing(0f, 1.0f).build()
        val lp = StaticLayout.Builder.obtain(colore, 0, colore.length, plein, utile).setAlignment(Layout.Alignment.ALIGN_CENTER).setLineSpacing(0f, 1.0f).build()
        val marge = (taille * 0.5f).toInt()
        val bmp = Bitmap.createBitmap(largeur, lf.height + 2 * marge, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply { translate((largeur - utile) / 2f, marge.toFloat()); lf.draw(this); lp.draw(this) }
        return bmp
    }

    /** Bouche de l'avatar : le morceau « bouche ouverte » n'apparaît que quand la voix parle. */
    @OptIn(UnstableApi::class)
    class OverlayBouche(private val b: Bouche, private val etats: BooleanArray, private val debutUs: Long) : BitmapOverlay() {
        private var premier: Long? = null
        private val vide = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        private val reglages = OverlaySettings.Builder().setBackgroundFrameAnchor(b.centreX, b.centreY).build()
        private fun global(t: Long): Long { val p = premier ?: t.also { premier = it }; return if (debutUs > 0 && p >= debutUs - 100_000) t else t + debutUs }
        override fun getBitmap(presentationTimeUs: Long): Bitmap {
            val k = (global(presentationTimeUs) / 1000 / PAS_MS).toInt()
            return if (k in etats.indices && etats[k]) b.patch else vide
        }
        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = reglages
    }

    /** Flash blanc bref à l'entrée d'un plan. */
    @OptIn(UnstableApi::class)
    class OverlayFlash(private val blanc: Bitmap, private val debutUs: Long) : BitmapOverlay() {
        private var premier: Long? = null
        private fun local(t: Long): Long { val p = premier ?: t.also { premier = it }; return (if (debutUs > 0 && p >= debutUs - 100_000) t else t + debutUs) - debutUs }
        override fun getBitmap(presentationTimeUs: Long): Bitmap = blanc
        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
            val ms = local(presentationTimeUs) / 1000
            val a = if (ms >= 160) 0f else 0.7f * (1f - ms / 160f)
            return OverlaySettings.Builder().setAlphaScale(a).build()
        }
    }

    /** Barre de progression fine en haut (on regarde jusqu'au bout). */
    @OptIn(UnstableApi::class)
    class OverlayProgression(private val debutUs: Long, private val totalUs: Long, private val largeur: Int, private val epaisseur: Int) : BitmapOverlay() {
        private var premier: Long? = null
        private val cache = HashMap<Int, Bitmap>()
        private val reglages = OverlaySettings.Builder().setBackgroundFrameAnchor(0f, 0.995f).setOverlayFrameAnchor(0f, 1f).build()
        private fun global(t: Long): Long { val p = premier ?: t.also { premier = it }; return if (debutUs > 0 && p >= debutUs - 100_000) t else t + debutUs }
        override fun getBitmap(presentationTimeUs: Long): Bitmap {
            val pas = ((global(presentationTimeUs).toDouble() / totalUs.coerceAtLeast(1)) * 200).toInt().coerceIn(0, 200)
            return cache.getOrPut(pas) {
                Bitmap.createBitmap(largeur, epaisseur, Bitmap.Config.ARGB_8888).apply {
                    Canvas(this).apply {
                        drawRect(0f, 0f, largeur.toFloat(), epaisseur.toFloat(), Paint().apply { color = 0x40FFFFFF })
                        drawRect(0f, 0f, largeur * pas / 200f, epaisseur.toFloat(), Paint().apply { color = Color.WHITE })
                    }
                }
            }
        }
        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = reglages
    }

    // ------------------------------------------------------------------ sons : whoosh, impact, nappe

    /** Piste d'effets sonores (mono 16 bits) : impact sur l'accroche, « whoosh » à chaque coupe. */
    internal fun genererEffets(totalMs: Long, coupesMs: List<Long>, frequence: Int = 44_100, hasard: kotlin.random.Random = kotlin.random.Random(7)): ShortArray {
        val n = (totalMs * frequence / 1000).toInt().coerceAtLeast(1)
        val out = FloatArray(n)
        // Impact : basse qui chute (70 → 40 Hz) + souffle bref.
        val dureeImpact = (0.7 * frequence).toInt()
        var phase = 0.0; var bruitFiltre = 0f
        for (i in 0 until min(n, dureeImpact)) {
            val t = i.toDouble() / frequence
            phase += 2 * PI * (40 + 30 * exp(-t * 8)) / frequence
            val bruit = hasard.nextFloat() * 2 - 1
            bruitFiltre += 0.12f * (bruit - bruitFiltre)
            out[i] += (0.55 * sin(phase) * exp(-t * 6.5) + 0.35 * bruitFiltre * exp(-t * 30)).toFloat()
        }
        // Whoosh : souffle filtré qui monte puis redescend, centré sur la coupe.
        for (c in coupesMs) {
            val longueur = (0.38 * frequence).toInt()
            val debut = (c * frequence / 1000).toInt() - longueur * 2 / 3
            var lp = 0f
            for (j in 0 until longueur) {
                val i = debut + j
                if (i < 0 || i >= n) continue
                val p = j.toFloat() / longueur
                val enveloppe = sin(PI * p).toFloat().let { it * it }
                val coupure = 0.02f + 0.35f * enveloppe
                lp += coupure * ((hasard.nextFloat() * 2 - 1) - lp)
                out[i] += 0.32f * enveloppe * lp * 2.2f
            }
        }
        return ShortArray(n) { (out[it].coerceIn(-1f, 1f) * 32767).toInt().toShort() }
    }

    /**
     * Nappe d'ambiance discrète (accord mineur doux, lente respiration, fondus d'entrée et de sortie) : sous la voix
     * quand aucune musique n'est donnée ; jamais une musique prise ailleurs.
     */
    internal fun genererNappe(totalMs: Long, frequence: Int = 22_050): ShortArray {
        val n = (totalMs * frequence / 1000).toInt().coerceAtLeast(1)
        val notes = doubleArrayOf(110.0, 130.81, 164.81, 220.0, 329.63)
        val niveaux = doubleArrayOf(0.30, 0.22, 0.22, 0.14, 0.06)
        val fondu = 1.8 * frequence
        return ShortArray(n) { i ->
            val t = i.toDouble() / frequence
            var v = 0.0
            for (k in notes.indices) {
                val desaccord = 1.0 + 0.0025 * sin(2 * PI * 0.07 * t + k)
                v += niveaux[k] * (sin(2 * PI * notes[k] * t * desaccord) + 0.5 * sin(2 * PI * notes[k] * 1.003 * t))
            }
            val respiration = 0.75 + 0.25 * sin(2 * PI * t / 9.0)
            val f = min(1.0, min(i / fondu, (n - i) / fondu))
            (v * 0.16 * respiration * f * 32767).toInt().coerceIn(-32767, 32767).toShort()
        }
    }

    /** Écrit une piste mono 16 bits en WAV. */
    fun ecrireMono(s: ShortArray, frequence: Int, f: File): File {
        val b = ByteBuffer.allocate(s.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        s.forEach { b.putShort(it) }
        Montage.ecrireWav(b.array(), frequence, 1, f)
        return f
    }
}
