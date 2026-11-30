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
        val t = Chanson.lire("""Voici : {"titre": "« Soleil de juillet »", "style": "french pop, upbeat, male vocals, ukulele, 120 bpm", "bpm": 118, "tonalite": "a minor",
            "paroles": "[Verse 1]\nLe soleil se lève\n\n[Chorus]\nC'est l'été"}""", d)!!
        assertEquals("Soleil de juillet", t.titre)
        assertEquals(118, t.bpm); assertEquals("A minor", t.tonalite)            // tonalité ramenée à la liste d'ACE-Step
        assertEquals(t, Chanson.Texte.de(t.json()))                                // reprise de la dernière chanson
        assertEquals("", Chanson.lire("""{"paroles": "la", "tonalite": "H dur", "bpm": 900}""", d)!!.tonalite)
        assertEquals(34, Chanson.TONALITES.size)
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

    @Test fun fileDAttenteEtVraisMotifs() {
        // Point d'appel avec un composant interne (« state ») au milieu : absent de l'API, null dans la file.
        val cfg = JSONObject("""{"components": [{"id": 4, "type": "textbox"}, {"id": 5, "type": "state"}, {"id": 6, "type": "audio"}],
            "dependencies": [{"id": 0, "api_name": "autre", "inputs": []},
                             {"id": 77, "api_name": "generation_wrapper", "inputs": [4, 5, 6], "targets": [[147, "click"]]}]}""")
        val (fn, declencheur, complet) = Gradio.entreesFile(cfg, "generation_wrapper", JSONArray().put("pop").put("x.wav"))!!
        assertEquals(77, fn); assertEquals(147, declencheur)
        assertEquals("pop", complet.get(0)); assertTrue(complet.isNull(1)); assertEquals("x.wav", complet.get(2))
        assertNull(Gradio.entreesFile(cfg, "inexistant", JSONArray()))
        // Motifs réels de ZeroGPU : quota du compte (429), aucun GPU libre (503, réessayer), autre erreur (500).
        val base = "https://ace-music-ace-step-v1-5.hf.space"
        assertEquals(429, Gradio.classer(base, "You have exceeded your ZeroGPU runs limit. Authenticate with a Hugging Face token", "ZeroGPU quota exceeded").code)
        assertEquals(429, Gradio.classer(base, "You have exceeded your free GPU quota (120s requested vs. 45s left). Try again in 3:12:00", "").code)
        assertEquals(503, Gradio.classer(base, "No GPU was available after 60s. Retry later", "").code)
        assertEquals(500, Gradio.classer(base, "Value: None is not in the list of choices", "Error").code)
        assertEquals(500, Gradio.classer(base, null, null).code)
        // Un compte qui garde 45 s n'est pas mis de côté ; « Try again in 3:12:00 » → 4 h.
        assertEquals(45, HfJetons.secondesRestantes("(120s requested vs. 45s left)"))
        assertEquals(4, HfJetons.heuresAvantRetour("Try again in 3:12:00"))
        assertNull(HfJetons.heuresAvantRetour("quota"))
        assertTrue(HfJetons.refusDuCompte(Gradio.classer(base, "You have exceeded your free GPU quota", "").message.orEmpty()))
        assertFalse(HfJetons.refusDuCompte(Gradio.classer(base, "No GPU was available after 60s", "").message.orEmpty()))
    }

    @Test fun musiqueTrouveeDansLesSortiesDACEStep() {
        val base = "https://ace-music-ace-step-v1-5.hf.space"
        // Fin du générateur ACE-Step : les 8 lecteurs ne sont plus que des mises à jour ; la musique est dans la liste n° 8.
        val data = JSONArray()
        repeat(8) { data.put(JSONObject().put("__type__", "update").put("playback_position", 0)) }
        data.put(JSONArray().put(JSONObject().put("path", "/tmp/gradio/abc/infos.json")).put(JSONObject().put("path", "/tmp/gradio/abc/chanson.mp3")
            .put("meta", JSONObject().put("_type", "gradio.FileData"))))
        data.put("Generation Complete")
        val s = Gradio.Sortie(data, emptyList())
        assertEquals("$base/gradio_api/file=/tmp/gradio/abc/chanson.mp3", s.son(base, 0..8))
        // Mise à jour qui porte la valeur, et fichier vu seulement pendant le calcul.
        val maj = Gradio.Sortie(JSONArray().put(JSONObject().put("__type__", "update").put("value", JSONObject().put("url", "https://x/y.wav"))), emptyList())
        assertEquals("https://x/y.wav", maj.son(base, 0..0))
        val vu = Gradio.Sortie(JSONArray().put(JSONObject.NULL), listOf("$base/gradio_api/file=/tmp/a.mp3"))
        assertNull(vu.son(base, 0..0))
        assertEquals("$base/gradio_api/file=/tmp/a.mp3", vu.son(base, 0..0, vusPermis = true))
        assertFalse(Gradio.estSon("https://x/infos.json"))
        // Motif d'un échec d'ACE-Step (« Generation Status ») sous ses différentes formes.
        assertEquals("Error: CUDA out of memory", Gradio.texte("Error: CUDA out of memory"))
        assertEquals("❌ LM generation failed", Gradio.texte(JSONObject().put("__type__", "update").put("value", "❌ LM generation failed")))
        assertEquals("Generation Complete", Gradio.texte(JSONArray().put(JSONArray().put("replace").put(JSONArray()).put("Generation Complete"))))
        assertEquals("", Gradio.texte(JSONObject.NULL))
        // Copie d'ACE-Step en panne (modèle non chargé) : une autre copie prend le relais ; état lu dans sa page.
        assertTrue(Chanson.panneDuService("ACE-Step n'a pas produit de musique : Model not fully initialized. Missing components: ['model', 'vae']"))
        assertFalse(Chanson.panneDuService("ACE-Step : GPU task aborted"))
        val page = JSONObject().put("components", JSONArray()
            .put(JSONObject().put("props", JSONObject().put("label", "Data Status").put("value", "❌ No dataset imported")))
            .put(JSONObject().put("props", JSONObject().put("label", "Status").put("value", "❌ Error initializing model: 401 Client Error"))))
        assertTrue(Gradio.valeurInitiale(page, "Status").startsWith("❌ Error initializing"))
        assertEquals("", Gradio.valeurInitiale(page, "Inconnu"))
        assertTrue(Chanson.ACE15.size >= 5 && Chanson.ACE15.all { it.startsWith("https://") && it.endsWith(".hf.space") && "ace-step" in it })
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

    @Test fun voixPlusRessemblante() {
        // Chanteur généré dans ta tessiture (baryton si ta voix est grave), et en rap si le style est du rap.
        assertEquals("french pop, deep baritone male vocals, clear expressive lead vocal", Chanson.avecVoix("french pop, tenor vocals", "male", 105.0))
        assertEquals("french pop, baritone male vocals, clear expressive lead vocal", Chanson.avecVoix("french pop", "male", 135.0))
        assertEquals("french rap, trap beat, male rap vocals, clear confident rap flow", Chanson.avecVoix("french rap, trap beat", "male", 170.0))
        assertEquals("ballad, female alto vocals, clear expressive lead vocal", Chanson.avecVoix("ballad", "female", 185.0))
        // Octave entière seulement si le chanteur est bien plus haut (ou bas) que toi.
        assertEquals(0, AudioOutils.decalageOctave(220.0, 120.0))           // ≈ 10,5 demi-tons : normal pour du chant
        assertEquals(-12, AudioOutils.decalageOctave(300.0, 110.0))         // ≈ 17 demi-tons : une octave plus bas
        assertEquals(12, AudioOutils.decalageOctave(100.0, 200.0))
        assertEquals(0, AudioOutils.decalageOctave(null, 120.0))
        // Chaîne de la voix : même longueur, grondement retiré, pas de saturation ; référence ramenée à -1 dB.
        val f = 22_050
        val v = ShortArray(f) { (6000 * sin(2 * PI * 220.0 * it / f) + 4000).toInt().toShort() }   // voix + composante continue
        val t = AudioOutils.traiterVoix(v, f)
        assertEquals(v.size, t.size)
        assertTrue("composante continue retirée", kotlin.math.abs(t.takeLast(f / 2).map { it.toDouble() }.average()) < 300)
        val r = AudioOutils.preparerReference(sinus(150.0, f, 1.0, 3000), f)
        assertEquals(0.89 * 32767, r.maxOf { it.toInt() }.toDouble(), 1500.0)
    }

    @Test fun parolesComprises() {
        val paroles = "[Verse 1]\nLa nuit efface nos repères\nTon souffle court sur ma peau\n\n[Chorus]\nPeau à peau, peau à peau"
        // Ce que Whisper a entendu dans « Peau à peau » : une partie des mots, et un passage en anglais.
        val entendu = "La nuit efface nos repères T'en souffle court sur ma porte Don't be worried about love"
        val r = Chanson.ressemblance(entendu, paroles)
        assertTrue("compréhension partielle : $r", r in 0.4..0.75)
        assertEquals(1.0, Chanson.ressemblance("la nuit efface nos repères ton souffle court sur ma peau peau à peau peau à peau", paroles), 0.0)
        assertTrue(Chanson.ressemblance("don't be worried about love", paroles) < 0.1)
        assertTrue("les mots dans le désordre ne doivent pas valider la diction",
            Chanson.ressemblance("peau à peau ton souffle court sur ma peau la nuit efface nos repères", paroles) < 0.75)
        assertEquals(1.0, Chanson.ressemblance("", "[Chorus]"), 0.0)                     // rien à comprendre
        assertTrue(Chanson.styleFrancais("french pop").contains("sung in French") && Chanson.styleFrancais("x").contains("clear French diction"))
        assertTrue(Chanson.consigne(60).contains("COHÉRENCE") && Chanson.consigne(60).contains("pas d'anglais"))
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
