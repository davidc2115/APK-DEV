package fr.dd.jarvis.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class MontageProTest {
    private val sr = 16_000

    /** Voix synthétique : [morceaux] = (durée ms, parle ?) ; « parole » = son modulé à 5 Hz comme des syllabes. */
    private fun voix(vararg morceaux: Pair<Int, Boolean>): ShortArray {
        val out = mutableListOf<Short>()
        var t = 0
        for ((ms, parle) in morceaux) repeat(ms * sr / 1000) {
            val s = t.toDouble() / sr
            val syllabe = 0.55 + 0.45 * sin(2 * PI * 5 * s)
            out += (if (parle) 9000 * syllabe * sin(2 * PI * 180 * s) else 40 * sin(2 * PI * 50 * s)).toInt().toShort()
            t++
        }
        return out.toShortArray()
    }

    @Test fun enveloppeEtPauses() {
        val v = voix(1_000 to true, 400 to false, 1_500 to true, 300 to false, 800 to true)
        val env = MontagePro.enveloppePcm(v, sr)
        assertEquals(400, env.size)                                   // 4 s par pas de 10 ms
        val p = MontagePro.pauses(env)
        assertEquals(2, p.size)
        assertTrue(p[0].toString(), abs(p[0].first - 1_000) <= 60 && abs(p[0].second - 1_400) <= 60)
        assertTrue(p[1].toString(), abs(p[1].first - 2_900) <= 60 && abs(p[1].second - 3_200) <= 60)
    }

    @Test fun sousTitresCalesSurLesPauses() {
        // Estimation (proportionnelle) décalée ; les vraies fins de phrase sont dans les pauses (1,2 s et 3,05 s).
        val est = listOf(1_600L, 1_300L, 1_100L)
        val pauses = listOf(1_000L to 1_400L, 2_900L to 3_200L)
        val d = MontagePro.alignerPhrases(est, pauses, 4_000)
        assertEquals(listOf(1_200L, 1_850L, 950L), d)
        assertEquals(4_000L, d.sum())
        // Sans pause trouvée à moins de 1,5 s : l'estimation est gardée.
        assertEquals(listOf(1_000L, 3_000L), MontagePro.alignerPhrases(listOf(1_000L, 3_000L), listOf(3_500L to 3_700L), 4_000))
    }

    @Test fun boucheSuitLaVoix() {
        val v = voix(500 to false, 1_200 to true, 600 to false, 1_000 to true)
        val e = MontagePro.etatsBouche(MontagePro.enveloppePcm(v, sr))
        fun part(a: Int, b: Int) = (a / 10 until b / 10).count { e[it] }.toDouble() / ((b - a) / 10)
        assertTrue("fermée dans le silence", part(0, 450) < 0.05)
        assertTrue("ouverte en parlant", part(550, 1_650) > 0.4)
        assertTrue("fermée pendant la pause", part(1_800, 2_250) < 0.05)
        assertTrue("ouverte en reparlant", part(2_350, 3_250) > 0.4)
        // Elle articule : elle se referme aussi pendant la parole (pas une bouche ouverte d'un bloc).
        assertTrue("articule", part(550, 1_650) < 0.95)
    }

    @Test fun zoneDeLaBoucheLocalisee() {
        val w = 64; val h = 112
        val diff = FloatArray(w * h) { 0.01f }
        for (y in 60 until 68) for (x in 28 until 38) diff[y * w + x] = 0.5f
        val z = MontagePro.zoneBouche(diff, w, h)
        assertNotNull(z)
        assertTrue(z!!.joinToString(), z[0] <= 30 && z[2] >= 36 && z[1] <= 62 && z[3] >= 66)
        // Les deux images diffèrent partout : pas de bouche fiable.
        assertNull(MontagePro.zoneBouche(FloatArray(w * h) { 0.2f + (it % 7) * 0.01f }, w, h))
        // Aucune différence : pas de bouche non plus.
        assertNull(MontagePro.zoneBouche(FloatArray(w * h), w, h))
    }

    @Test fun mouvements() {
        assertEquals(1.18f, MontagePro.punch(0), 0.001f)
        assertEquals(1f, MontagePro.punch(400), 0.0f)
        assertTrue(MontagePro.punch(100) in 1.0f..1.18f)
        assertEquals(0f, MontagePro.glisse(300), 0f)
        assertEquals(0f to 0f, MontagePro.secousse(700))
        assertEquals(0, MontagePro.motDit("UN MOT", 0, 1_000, 100))
        assertEquals(2, MontagePro.motDit("LA FRANCE RENAÎT", 0, 1_500, 1_400))
    }

    @Test fun sonsDuMontage() {
        val e = MontagePro.genererEffets(3_000, listOf(1_500L), 8_000)
        assertEquals(24_000, e.size)
        fun energie(a: Int, b: Int) = (a until b).sumOf { abs(e[it].toInt()).toLong() } / (b - a)
        assertTrue("impact au début", energie(0, 1_600) > 1_000)
        assertTrue("whoosh autour de la coupe", energie(10_400, 12_000) > 300)
        assertTrue("silence ailleurs", energie(16_000, 24_000) == 0L)
        val n = MontagePro.genererNappe(5_000, 8_000)
        assertEquals(40_000, n.size)
        assertEquals(0, n[0].toInt())                                       // fondu d'entrée
        assertTrue(n.maxOf { abs(it.toInt()) } in 2_000..20_000)           // discrète, jamais saturée
    }

    @Test fun lectureDUnWav() {
        val f = File.createTempFile("voix", ".wav")
        try {
            val s = voix(300 to true)
            MontagePro.ecrireMono(s, sr, f)
            val (lu, frequence) = MontagePro.lireWav(f)!!
            assertEquals(sr, frequence)
            assertEquals(s.toList(), lu.toList())
            assertEquals(30, MontagePro.enveloppe(listOf(f, f))!!.size / 2)
            assertFalse(MontagePro.enveloppe(emptyList()) != null)
        } finally { f.delete() }
    }

    @Test fun masqueSansCarre() {
        val w = 60; val h = 50
        // Bouche au centre (gros écart), léger écart partout ailleurs (re-dessin, lumière).
        val ecarts = FloatArray(w * h) { i -> val x = i % w; val y = i / w; if (x in 24..36 && y in 20..30) 0.5f else 0.04f }
        val a = MontagePro.masque(ecarts, w, h)
        assertTrue("bouche opaque", a[25 * w + 30] > 0.9f)
        // Coins et bords : transparents (plus de carré visible).
        for (k in listOf(0, w - 1, (h - 1) * w, w * h - 1, 25 * w, 25 * w + w - 1, 30, (h - 1) * w + 30)) assertTrue("bord $k = ${a[k]}", a[k] < 0.02f)
        // Un léger écart uniforme ne pose rien.
        assertTrue(MontagePro.masque(FloatArray(w * h) { 0.05f }, w, h).all { it < 0.01f })
    }

    @Test fun plusieursClesStock() {
        val essayees = mutableListOf<String>()
        // 1re clé : limite atteinte (429), 2e : réponse.
        val j = Stock.avecCles(listOf("cle-A-0000000000000", "cle-B-0000000000000"), false) { c ->
            essayees += c; if (c.startsWith("cle-A")) 429 to null else 200 to org.json.JSONObject("{\"ok\":true}")
        }
        assertEquals(listOf("cle-A-0000000000000", "cle-B-0000000000000"), essayees)
        assertTrue(j!!.optBoolean("ok"))
        // Panne du service (500) : les autres clés ne sont pas usées.
        essayees.clear()
        assertNull(Stock.avecCles(listOf("cle-C-0000000000000", "cle-D-0000000000000"), true) { c -> essayees += c; 500 to null })
        assertEquals(1, essayees.size)
    }
    /** Visage synthétique 120 × 160 : peau, lèvres (rangées 54-65), ligne des lèvres sombre (rangée 59), repère bleu (rangée 80). */
    private fun visage(): IntArray {
        val w = 120; val h = 160
        fun rgb(r: Int, g: Int, b: Int) = (0xff shl 24) or (r shl 16) or (g shl 8) or b
        return IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            when {
                y == 59 && x in 40..80 -> rgb(120, 40, 40)
                y in 54..65 && x in 40..80 -> rgb(200, 100, 100)
                y == 80 && x in 30..90 -> rgb(20, 40, 230)
                else -> rgb(230, 190, 160)
            }
        }
    }
    private fun lumi(p: Int) = (((p shr 16) and 0xff) * 0.3f + ((p shr 8) and 0xff) * 0.59f + (p and 0xff) * 0.11f) / 255f

    @Test fun boucheDessineeSansGenerateur() {
        val w = 120; val h = 160
        val px = visage()
        val boite = intArrayOf(40, 54, 80, 66)
        assertEquals(59.5f, MontagePro.ligneDesLevres(px, w, h, boite), 0.01f)
        val o = MontagePro.ouvrirBouche(px, w, h, boite, 1f)!!
        val mi = MontagePro.ouvrirBouche(px, w, h, boite, 0.5f)!!
        // Même zone retouchée, quelle que soit l'ouverture (les deux morceaux se posent au même endroit).
        assertEquals(listOf(o.x0, o.y0, o.largeur, o.hauteur), listOf(mi.x0, mi.y0, mi.largeur, mi.hauteur))
        fun pixel(a: MontagePro.Ouverture, x: Int, y: Int) = a.pixels[(y - a.y0) * a.largeur + (x - a.x0)]
        fun opacite(a: MontagePro.Ouverture, x: Int, y: Int) = a.alpha[(y - a.y0) * a.largeur + (x - a.x0)]
        // Grande ouverte : intérieur sombre au milieu, sous la ligne des lèvres.
        assertTrue(lumi(pixel(o, 60, 65)) < 0.15f)
        assertTrue(lumi(pixel(o, 60, 68)) < 0.3f)
        assertTrue(opacite(o, 60, 65) > 0.99f)
        // Entrouverte : plus petite (lèvre du bas déjà là en 68), mais ouverte quand même.
        assertTrue(lumi(pixel(mi, 60, 68)) > 0.4f)
        assertTrue(lumi(pixel(mi, 60, 63)) < 0.15f)
        // Coins de la bouche : fermés (ligne des lèvres intacte).
        assertEquals(px[59 * w + 40], pixel(o, 40, 59))
        // Le menton descend : le repère bleu (rangée 80) se retrouve plus bas au milieu, pas sur les côtés.
        fun bleuite(p: Int) = (p and 0xff) - ((p shr 16) and 0xff)
        val bleu = (o.y0 until o.y0 + o.hauteur).maxByOrNull { y -> bleuite(pixel(o, 60, y)) }!!
        assertTrue("repère en $bleu", bleu in 88..97 && bleuite(pixel(o, 60, bleu)) > 40)
        assertTrue((pixel(o, 30, 80) and 0xff) > 150)
        // Bords de la zone : transparents (aucun carré, aucune couture).
        for (x in 0 until o.largeur) { assertTrue(o.alpha[x] < 0.05f); assertTrue(o.alpha[(o.hauteur - 1) * o.largeur + x] < 0.05f) }
        for (y in 0 until o.hauteur) { assertTrue(o.alpha[y * o.largeur] < 0.05f); assertTrue(o.alpha[y * o.largeur + o.largeur - 1] < 0.05f) }
        // Boîte impossible : rien.
        assertNull(MontagePro.ouvrirBouche(px, w, h, intArrayOf(40, 54, 43, 56)))
        assertNull(MontagePro.ouvrirBouche(px, w, h, intArrayOf(40, 54, 200, 66)))
    }

    @Test fun boiteDeLaBoucheLueDansLaReponse() {
        assertEquals(listOf(400, 450, 600, 500), MontagePro.boiteBouche("{\"bouche\": [450, 400, 500, 600]}", 1000, 1000)!!.toList())
        assertEquals(listOf(200, 450, 300, 500), MontagePro.boiteBouche("[{\"box_2d\": [450, 400, 500, 600], \"label\": \"mouth\"}]", 500, 1000)!!.toList())
        assertNull(MontagePro.boiteBouche("{\"bouche\": null}", 1000, 1000))
        assertNull(MontagePro.boiteBouche("{\"bouche\": [0, 0, 900, 1000]}", 1000, 1000))        // toute l'image : invraisemblable
        assertNull(MontagePro.boiteBouche("{\"bouche\": [450, 400, 451, 402]}", 1000, 1000))     // minuscule
    }

    @Test fun boucheSOuvrePeuAPeu() {
        val v = voix(500 to false, 1_500 to true, 500 to false)
        val env = MontagePro.enveloppePcm(v, sr)
        val n = MontagePro.niveauxBouche(env)
        val e = MontagePro.etatsBouche(env)
        assertEquals(e.size, n.size)
        for (k in n.indices) assertEquals("pas $k", e[k], n[k] > 0)
        assertTrue("grande ouverte sur les syllabes", n.count { it.toInt() == 2 } > 10)
        assertTrue("entrouverte en montant / retombant", n.count { it.toInt() == 1 } > 5)
    }

    @Test fun comptesCloudflareCompteParCompte() {
        val r = ImageGen.bilan(3, listOf(1, 3), mapOf(2 to ("abc123" to "Cloudflare 401 (authentification refusée). Ce n'est pas un jeton API valide")), null, "01:00")
        assertTrue(r, r.contains("compte Cloudflare n° 2 (abc123…) refusé : Ce n'est pas un jeton API valide"))
        assertTrue(r, r.contains("quota du jour épuisé sur les comptes n° 1, 3"))
        assertTrue(ImageGen.bilan(2, listOf(1, 2), emptyMap(), null, "01:00").contains("tes 2 comptes"))
        assertEquals("Cloudflare 500 : panne", ImageGen.bilan(2, emptyList(), emptyMap(), "Cloudflare 500 : panne", "01:00"))
        assertEquals("aucun compte Cloudflare", ImageGen.bilan(0, emptyList(), emptyMap(), null, "01:00"))
        assertTrue(ImageGen.refusFiltre("Cloudflare 400 : {\"errors\":[{\"message\":\"AiError: Input prompt contains NSFW content (flagged)\"}]}"))
        assertFalse(ImageGen.refusFiltre("Cloudflare 401 (authentification refusée). Ce n'est pas un jeton API valide"))
    }
    @Test fun texturesSansPremultiplication() {
        // Couleur gardée telle quelle même à moitié transparente (prémultipliée, elle deviendrait 80 10 08 : traits sombres).
        val o = MontagePro.rgbaDroit(intArrayOf(0x80FF2010.toInt(), 0x00ABCDEF))
        assertEquals(listOf(0xFF, 0x20, 0x10, 0x80, 0xAB, 0xCD, 0xEF, 0x00), o.map { it.toInt() and 0xff })
    }
}
