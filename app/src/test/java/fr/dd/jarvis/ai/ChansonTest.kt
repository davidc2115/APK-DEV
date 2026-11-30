package fr.dd.jarvis.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class ChansonTest {
    @Test fun phrasesReconnues() {
        assertEquals("creer", Chanson.intention("Fais-moi une chanson rock sur l'été avec ma voix"))
        assertEquals("creer", Chanson.intention("crée une chanson avec ma propre voix dans un style reggae sur ma fille"))
        assertEquals("creer", Chanson.intention("je voudrais un rap sur mon métier d'électricien, avec ma voix"))
        // La phrase de Dd : une vidéo citée, mais c'est bien une chanson avec sa voix (et pas un montage).
        assertEquals("creer", Chanson.intention("enregistrer ma vidéo pour créer une chanson avec ma propre voix mais chanter dans un style thème"))
        assertEquals("etat", Chanson.intention("où en est ma chanson ?"))
        assertEquals("annuler", Chanson.intention("annule la chanson"))
        assertEquals("reprendre", Chanson.intention("remets ma voix sur la chanson"))
        assertEquals("importer", Chanson.intention("c'est ma voix"))
        assertEquals("importer", Chanson.intention("utilise cette note vocale comme ma voix"))
        assertEquals("enregistrer", Chanson.intention("enregistre ma voix"))
        // Pas des chansons avec ta voix : écouter, créer une vidéo avec musique, parler de sa voix.
        assertNull(Chanson.intention("mets la chanson Imagine de John Lennon"))
        assertNull(Chanson.intention("crée une vidéo TikTok avec une musique pop"))
        assertNull(Chanson.intention("j'ai mal à la gorge, ma voix est cassée"))
        assertEquals(90, Chanson.dureeDans("une chanson de 1 min 30 avec ma voix"))
        assertEquals(45, Chanson.dureeDans("45 secondes"))
        assertNull(Chanson.dureeDans("une chanson avec ma voix"))
    }

    @Test fun parolesEtStyle() {
        val d = Chanson.Demande("fais une chanson pop sur l'été avec ma voix")
        val t = Chanson.lire("""Voici : {"titre": "« Soleil de juillet »", "style": "french pop, upbeat, male vocals, ukulele, 120 bpm",
            "paroles": "[Verse 1]\nLe soleil se lève\n\n[Chorus]\nC'est l'été"}""", d)!!
        assertEquals("Soleil de juillet", t.titre)
        assertTrue(t.paroles.startsWith("[Verse 1]"))
        assertNull(Chanson.lire("pas de JSON", d))
        // Paroles données sans balises : couplet / refrain ajoutés d'après les strophes.
        assertEquals("[Verse 1]\nA\nB\n\n[Chorus]\nC\nD\n\n[Verse 2]\nE", Chanson.structurer("A\nB\n\nC\nD\n\nE"))
        assertEquals("[Verse 1]\nune seule strophe", Chanson.structurer("une seule strophe"))
        // Registre chanté : celui demandé, sinon celui de ta voix ; la voix décrite par l'agent est remplacée.
        assertEquals("male", Chanson.registre(118.0, "une chanson"))
        assertEquals("female", Chanson.registre(210.0, "une chanson"))
        assertEquals("female", Chanson.registre(118.0, "une chanson avec une voix féminine"))
        assertEquals("french pop, upbeat, ukulele, 120 bpm, male vocals, clear expressive lead vocal", Chanson.avecVoix(t.style, "male"))
        val consigne = Chanson.consigne(90)
        assertTrue(consigne.contains("[Bridge]") && consigne.contains("MOT POUR MOT") && consigne.contains("jamais de nom propre"))
    }

    @Test fun parametresGradio() {
        val ps = JSONArray("""[{"label": "Prompt", "parameter_name": "param_4", "parameter_default": null},
            {"label": "BPM (optional)", "parameter_name": "param_6", "parameter_default": 0},
            {"label": "batch size", "parameter_name": "param_16", "parameter_default": 2},
            {"label": "Source Audio / 源音频", "parameter_name": "source_audio_path", "parameter_has_default": false}]""")
        val fichier = JSONObject().put("path", "/tmp/a.wav")
        val d = Gradio.donnees(ps, mapOf("prompt" to "pop", "batch size" to 1, "source_audio_path" to fichier, "Inconnu" to 3), obligatoires = setOf("prompt"))
        assertEquals("pop", d.get(0)); assertEquals(0, d.get(1)); assertEquals(1, d.get(2)); assertEquals("/tmp/a.wav", d.getJSONObject(3).getString("path"))
        assertEquals(4, d.length())                                       // paramètre facultatif inconnu : ignoré
        assertEquals("x", Gradio.donnees(ps, mapOf("#1" to "x")).get(1))
        val erreur = runCatching { Gradio.donnees(ps, mapOf("Lyrics" to "la")) }.exceptionOrNull()
        assertTrue(erreur is ApiException)                                // paramètre obligatoire absent : le Space a changé
        val info = JSONObject().put("named_endpoints", JSONObject()
            .put("/predict", JSONObject().put("parameters", JSONArray().put(JSONObject().put("label", "Intelligibility CFG Rate"))))
            .put("/predict_1", JSONObject().put("parameters", JSONArray().put(JSONObject().put("label", "Use F0 conditioned model / 启用F0输入")))))
        assertEquals("predict_1", Gradio.pointAvec(info, "f0 conditioned"))
        val base = "https://plachta-seed-vc.hf.space"
        assertEquals("$base/gradio_api/file=/tmp/x.wav", Gradio.url(base, JSONObject().put("path", "/tmp/x.wav")))
        assertEquals("https://h/y.mp3", Gradio.url(base, JSONObject().put("url", "https://h/y.mp3").put("path", "/tmp/y.mp3")))
        assertNull(Gradio.url(base, JSONObject.NULL))
    }

    private fun sinus(hz: Double, freq: Int, secondes: Double, amplitude: Int = 8000) =
        ShortArray((freq * secondes).toInt()) { i -> (amplitude * sin(2 * PI * hz * i / freq)).toInt().toShort() }

    @Test fun hauteurDeLaVoix() {
        val grave = AudioOutils.hauteurMediane(sinus(120.0, 44_100, 2.0), 44_100)!!
        assertEquals(120.0, grave, 4.0)
        val aigue = AudioOutils.hauteurMediane(sinus(220.0, 22_050, 2.0), 22_050)!!
        assertEquals(220.0, aigue, 6.0)
        assertNull(AudioOutils.hauteurMediane(ShortArray(44_100), 44_100))   // silence : pas de hauteur
    }

    @Test fun voixUtileSansSilences() {
        val f = 16_000
        val s = ShortArray(f * 6)                                           // 1 s de voix, 2 s de silence, 1 s de voix, 2 s de silence
        sinus(150.0, f, 1.0).copyInto(s, 0); sinus(150.0, f, 1.0).copyInto(s, f * 3)
        val u = AudioOutils.voixUtile(s, f, 30_000L)
        assertTrue("silences retirés : ${u.size}", u.size in (f * 2)..(f * 2 + f / 2))
        assertTrue(AudioOutils.voixUtile(s, f, 1_000L).size <= f + f / 10)  // durée maximale respectée
    }

    @Test fun mixageEquilibre() {
        val instru = ShortArray(2_000) { if (it % 2 == 0) 3000 else -3000 }   // stéréo
        val voixOrigine = ShortArray(1_000) { 4000 }
        val maVoix = ShortArray(1_000) { 1000 }                               // trop faible : remontée au niveau d'origine
        val m = AudioOutils.mixer(instru, maVoix, voixOrigine)
        assertEquals(2_000, m.size)
        assertTrue(m.all { it in -32767..32767 })
        assertTrue("voix au niveau d'origine", m[0] > m[1] && m[0] - m[1] > 4_000)
        assertEquals(4, AudioOutils.reechantillonnerStereo(shortArrayOf(1, 2, 3, 4), 1, 2).size / 2 * 1)
        assertFalse(AudioOutils.rmsAudible(ShortArray(10)) > 0)
    }
}
