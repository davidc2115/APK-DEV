package fr.dd.jarvis.ai

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Outils audio sans service externe : décodage de n'importe quel fichier lisible par Android (mp3, m4a, flac, wav,
 * piste son d'une vidéo…) en PCM 16 bits, hauteur de voix, découpe des silences, mixage voix + musique.
 */
object AudioOutils {
    /** PCM 16 bits entrelacé. */
    class Pcm(val ech: ShortArray, val frequence: Int, val canaux: Int) {
        val dureeMs: Long get() = if (frequence <= 0 || canaux <= 0) 0 else ech.size * 1000L / (frequence.toLong() * canaux)
    }

    /** Décode la première piste audio de [f] (WAV lu directement, le reste par les décodeurs du téléphone). Bloquant. */
    fun decoder(f: File, maxMs: Long = 10 * 60_000L): Pcm {
        if (f.length() > 12) {
            val tete = ByteArray(12).also { b -> f.inputStream().use { it.read(b) } }
            if (String(tete, 0, 4, Charsets.US_ASCII) == "RIFF" && String(tete, 8, 4, Charsets.US_ASCII) == "WAVE") {
                fr.dd.jarvis.voice.VoixNaturelle.decoder(f.readBytes())?.let { a ->
                    val s = ShortArray(a.pcm.size / 2)
                    java.nio.ByteBuffer.wrap(a.pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s)
                    return Pcm(s, a.frequence, a.canaux)
                }
            }
        }
        val ex = MediaExtractor()
        try {
            ex.setDataSource(f.absolutePath)
            val piste = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: throw IllegalStateException("aucune piste son dans ${f.name}")
            ex.selectTrack(piste)
            val format = ex.getTrackFormat(piste)
            var frequence = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var canaux = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var flottant = false
            val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            val sortie = Tampon()
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var finEntree = false
                var finSortie = false
                var vide = 0
                while (!finSortie) {
                    if (!finEntree) {
                        val i = codec.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                            if (n < 0 || ex.sampleTime > maxMs * 1000) {
                                codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); finEntree = true
                            } else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        o >= 0 -> {
                            vide = 0
                            val buf = codec.getOutputBuffer(o)!!.apply { position(info.offset); limit(info.offset + info.size) }.order(ByteOrder.LITTLE_ENDIAN)
                            if (flottant) { val fb = buf.asFloatBuffer(); while (fb.hasRemaining()) sortie.ajouter((fb.get().coerceIn(-1f, 1f) * 32767f).toInt().toShort()) }
                            else { val sb = buf.asShortBuffer(); while (sb.hasRemaining()) sortie.ajouter(sb.get()) }
                            codec.releaseOutputBuffer(o, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) finSortie = true
                        }
                        o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val nf = codec.outputFormat
                            frequence = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            canaux = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            flottant = nf.containsKey(MediaFormat.KEY_PCM_ENCODING) && nf.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        }
                        o == MediaCodec.INFO_TRY_AGAIN_LATER && finEntree -> if (++vide > 300) finSortie = true   // décodeur bloqué : on garde ce qui est lu
                    }
                }
            } finally { runCatching { codec.stop() }; codec.release() }
            if (sortie.taille == 0) throw IllegalStateException("son illisible dans ${f.name}")
            return Pcm(sortie.tableau(), frequence, canaux.coerceIn(1, 8))
        } finally { ex.release() }
    }

    private class Tampon {
        private var t = ShortArray(1 shl 16)
        var taille = 0; private set
        fun ajouter(s: Short) { if (taille == t.size) t = t.copyOf(t.size * 2); t[taille++] = s }
        fun tableau(): ShortArray = t.copyOf(taille)
    }

    /** Mono (moyenne des canaux). */
    fun mono(p: Pcm): ShortArray = if (p.canaux == 1) p.ech else ShortArray(p.ech.size / p.canaux) { i ->
        var s = 0; for (c in 0 until p.canaux) s += p.ech[i * p.canaux + c]; (s / p.canaux).toShort()
    }

    /** Stéréo (mono dupliqué, ou deux premiers canaux). */
    fun stereo(p: Pcm): ShortArray = when (p.canaux) {
        2 -> p.ech
        1 -> ShortArray(p.ech.size * 2) { p.ech[it / 2] }
        else -> ShortArray(p.ech.size / p.canaux * 2) { i -> p.ech[(i / 2) * p.canaux + (i % 2)] }
    }

    /** Écrit un WAV 16 bits. */
    fun ecrireWav(s: ShortArray, frequence: Int, canaux: Int, f: File): File {
        val b = java.nio.ByteBuffer.allocate(s.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.asShortBuffer().put(s)
        Montage.ecrireWav(b.array(), frequence, canaux, f)
        return f
    }

    /**
     * Garde la voix utile d'un enregistrement : les passages parlés ou chantés (fenêtres de 50 ms au-dessus du bruit de
     * fond), mis bout à bout avec 0,15 s de silence entre eux, jusqu'à [maxMs].
     */
    internal fun voixUtile(s: ShortArray, frequence: Int, maxMs: Long): ShortArray {
        val fen = max(1, frequence / 20)
        val n = s.size / fen
        if (n == 0) return s
        val rms = DoubleArray(n) { k -> var e = 0.0; for (i in k * fen until (k + 1) * fen) e += s[i].toDouble() * s[i]; sqrt(e / fen) }
        val tri = rms.sorted()
        val seuil = max(tri[(n * 0.2).toInt().coerceAtMost(n - 1)] * 2.5, 300.0)
        val garde = BooleanArray(n) { rms[it] > seuil }
        // Une fenêtre de part et d'autre de chaque passage (attaques et fins de mots).
        val elargie = BooleanArray(n) { k -> garde[k] || (k > 0 && garde[k - 1]) || (k + 1 < n && garde[k + 1]) }
        val limite = (maxMs * frequence / 1000).toInt()
        val pause = frequence * 15 / 100
        val out = Tampon()
        var k = 0
        while (k < n && out.taille < limite) {
            if (!elargie[k]) { k++; continue }
            if (out.taille > 0) repeat(pause) { out.ajouter(0) }
            while (k < n && elargie[k] && out.taille < limite) { for (i in k * fen until (k + 1) * fen) out.ajouter(s[i]); k++ }
        }
        return if (out.taille < frequence) s.copyOf(min(s.size, limite)) else out.tableau()
    }

    /**
     * Hauteur médiane de la voix (Hz) par autocorrélation sur les passages voisés ; null si trop peu de voix.
     * Sert à choisir une voix chantée masculine ou féminine de la même tessiture.
     */
    internal fun hauteurMediane(s: ShortArray, frequence: Int, fMax: Int = 400): Double? {
        val pas = max(1, frequence / 11_025)
        val f = frequence.toDouble() / pas
        val x = FloatArray(s.size / pas) { i -> var t = 0f; for (j in 0 until pas) t += s[i * pas + j]; t / pas }
        val fen = (f * 0.046).toInt()
        val lagMin = (f / fMax).toInt().coerceAtLeast(2)
        val lagMax = (f / 70).toInt()
        val hauteurs = mutableListOf<Double>()
        var debut = 0
        while (debut + fen + lagMax < x.size) {
            var e = 0.0
            for (i in debut until debut + fen) e += x[i].toDouble() * x[i]
            if (sqrt(e / fen) > 500) {
                var meilleur = 0.0; var lag = 0
                for (l in lagMin..lagMax) {
                    var c = 0.0; var e2 = 0.0
                    for (i in debut until debut + fen) { c += x[i].toDouble() * x[i + l]; e2 += x[i + l].toDouble() * x[i + l] }
                    val r = c / sqrt(e * e2 + 1e-9)
                    if (r > meilleur) { meilleur = r; lag = l }
                }
                if (meilleur > 0.6 && lag > 0) hauteurs += f / lag
            }
            debut += fen / 2
        }
        if (hauteurs.size < 8) return null
        return hauteurs.sorted()[hauteurs.size / 2]
    }

    /**
     * Décalage d'octave à appliquer à la voix chantée générée pour qu'elle tombe dans TA tessiture : 0 la plupart du
     * temps (même registre demandé au compositeur), -12 si elle chante bien plus haut que toi, +12 bien plus bas. Toujours
     * une octave entière : la voix reste juste sur la musique.
     */
    internal fun decalageOctave(hauteurIa: Double?, hauteurMoi: Double?): Int {
        if (hauteurIa == null || hauteurMoi == null || hauteurIa <= 0 || hauteurMoi <= 0) return 0
        val ecart = 12 * kotlin.math.ln(hauteurIa / hauteurMoi) / kotlin.math.ln(2.0)
        return when { ecart > 14 -> -12; ecart < -10 -> 12; else -> 0 }
    }

    // ---- traitement de la voix (filtres « biquad » classiques)

    private fun biquad(x: FloatArray, b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double): FloatArray {
        val y = FloatArray(x.size)
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        for (i in x.indices) {
            val v = (b0 * x[i] + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2) / a0
            x2 = x1; x1 = x[i].toDouble(); y2 = y1; y1 = v
            y[i] = v.toFloat()
        }
        return y
    }

    /** Passe-haut 12 dB/octave (grondement, souffle de micro sous [fc] Hz). */
    internal fun passeHaut(x: FloatArray, frequence: Int, fc: Double): FloatArray {
        val w = 2 * Math.PI * fc / frequence; val c = kotlin.math.cos(w); val a = kotlin.math.sin(w) / (2 * 0.7071)
        return biquad(x, (1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + a, -2 * c, 1 - a)
    }

    /** Plateau aigu : +[gainDb] dB au-dessus de [fc] Hz (présence, articulation). */
    internal fun plateauAigu(x: FloatArray, frequence: Int, fc: Double, gainDb: Double): FloatArray {
        val A = Math.pow(10.0, gainDb / 40); val w = 2 * Math.PI * fc / frequence
        val c = kotlin.math.cos(w); val al = kotlin.math.sin(w) / 2 * sqrt(2.0); val r = 2 * sqrt(A) * al
        return biquad(x, A * ((A + 1) + (A - 1) * c + r), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - r),
            (A + 1) - (A - 1) * c + r, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - r)
    }

    /** Compresseur doux (niveau plus régulier, la voix reste devant la musique). */
    internal fun compresser(x: FloatArray, frequence: Int, seuil: Float, ratio: Float): FloatArray {
        val att = kotlin.math.exp(-1.0 / (0.005 * frequence)).toFloat(); val rel = kotlin.math.exp(-1.0 / (0.08 * frequence)).toFloat()
        var env = 0f
        return FloatArray(x.size) { i ->
            val a = abs(x[i])
            env = if (a > env) att * env + (1 - att) * a else rel * env + (1 - rel) * a
            if (env > seuil && env > 0f) x[i] * (seuil + (env - seuil) / ratio) / env else x[i]
        }
    }

    /** Réverbération légère (Schroeder : 4 filtres en peigne + 2 passe-tout) mêlée à [humide]. */
    internal fun reverb(x: FloatArray, frequence: Int, humide: Float): FloatArray {
        val wet = FloatArray(x.size)
        for ((ms, g) in listOf(29.7 to 0.77f, 37.1 to 0.75f, 41.1 to 0.73f, 43.7 to 0.71f)) {
            val d = (ms * frequence / 1000).toInt(); val buf = FloatArray(x.size)
            for (i in x.indices) { buf[i] = x[i] + if (i >= d) g * buf[i - d] else 0f; wet[i] += buf[i] / 4 }
        }
        var y = wet
        for (ms in listOf(5.0, 1.7)) {
            val d = (ms * frequence / 1000).toInt(); val out = FloatArray(y.size); val g = 0.7f
            for (i in y.indices) out[i] = -g * y[i] + (if (i >= d) y[i - d] + g * out[i - d] else 0f)
            y = out
        }
        return FloatArray(x.size) { i -> x[i] + humide * y[i] }
    }

    /** Chaîne de la voix chantée convertie : passe-haut 90 Hz, compression, présence +2,5 dB, réverbération légère. */
    internal fun traiterVoix(v: ShortArray, frequence: Int): ShortArray {
        if (v.isEmpty()) return v
        var x = FloatArray(v.size) { v[it].toFloat() }
        x = passeHaut(x, frequence, 90.0)
        val niveau = rmsAudible(v).toFloat().coerceAtLeast(300f)
        x = compresser(x, frequence, niveau * 1.4f, 3f)
        x = plateauAigu(x, frequence, 3_000.0, 2.5)
        x = reverb(x, frequence, 0.12f)
        return ShortArray(x.size) { x[it].toInt().coerceIn(-32768, 32767).toShort() }
    }

    /** Ta voix de référence pour la conversion : sans grondement (passe-haut 70 Hz), crête ramenée à -1 dB. */
    internal fun preparerReference(v: ShortArray, frequence: Int): ShortArray {
        if (v.isEmpty()) return v
        val x = passeHaut(FloatArray(v.size) { v[it].toFloat() }, frequence, 70.0)
        val crete = x.maxOf { abs(it) }.coerceAtLeast(1f)
        val g = 0.89f * 32767f / crete
        return ShortArray(x.size) { (x[it] * g).toInt().coerceIn(-32768, 32767).toShort() }
    }

    /** RMS des passages audibles (le silence ne compte pas). */
    internal fun rmsAudible(s: ShortArray): Double {
        var e = 0.0; var n = 0
        for (v in s) if (abs(v.toInt()) > 200) { e += v.toDouble() * v; n++ }
        return if (n == 0) 0.0 else sqrt(e / n)
    }

    /**
     * Mixage d'une chanson : [instru] stéréo + [voix] mono (même fréquence), la voix réglée au niveau de [voixReference]
     * (la voix d'origine de la chanson, donc la balance voulue par le compositeur), puis limiteur doux sans saturation.
     */
    internal fun mixer(instru: ShortArray, voix: ShortArray, voixReference: ShortArray?): ShortArray {
        // Niveau de la voix d'origine (+1 dB : ta voix un peu devant la musique).
        val cible = (voixReference?.let { rmsAudible(it) }?.takeIf { it > 0 } ?: (rmsAudible(instru) * 1.2)) * 1.12
        val actuel = rmsAudible(voix).takeIf { it > 0 } ?: 1.0
        val gain = (cible / actuel).coerceIn(0.2, 6.0)
        val trames = max(instru.size / 2, voix.size)
        val m = FloatArray(trames * 2)
        var crete = 1f
        for (t in 0 until trames) {
            val v = if (t < voix.size) (voix[t] * gain).toFloat() else 0f
            for (c in 0..1) {
                val i = t * 2 + c
                val x = (if (i < instru.size) instru[i].toFloat() else 0f) + v
                m[i] = x; crete = max(crete, abs(x))
            }
        }
        // Normalisation à -1 dB puis limiteur doux (tanh) sur les rares crêtes.
        val norme = 0.89f * 32767f / crete
        val n = if (norme < 1f) 1f else norme.coerceAtMost(1.6f)
        return ShortArray(m.size) { i ->
            val y = m[i] * n / 32767f
            val lim = if (abs(y) < 0.8f) y else (0.8f + 0.2f * tanh(((abs(y) - 0.8f) / 0.2f).toDouble()).toFloat()) * (if (y < 0) -1f else 1f)
            (lim * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** Rééchantillonnage d'un signal stéréo entrelacé. */
    internal fun reechantillonnerStereo(s: ShortArray, de: Int, vers: Int): ShortArray {
        if (de == vers) return s
        val g = MontagePro.reechantillonner(ShortArray(s.size / 2) { s[it * 2] }, de, vers)
        val d = MontagePro.reechantillonner(ShortArray(s.size / 2) { s[it * 2 + 1] }, de, vers)
        return ShortArray(g.size * 2) { i -> if (i % 2 == 0) g[i / 2] else d.getOrElse(i / 2) { 0 } }
    }
}
