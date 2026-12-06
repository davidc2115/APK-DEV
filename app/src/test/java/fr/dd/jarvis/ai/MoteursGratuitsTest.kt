package fr.dd.jarvis.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MoteursGratuitsTest {
    private val cle = "0123456789abcdef0123456789abcdef"

    @Test fun clesKaggle() {
        assertEquals(Kaggle.Identifiants("dd2115", cle), Kaggle.identifiants("{\"username\":\"dd2115\",\"key\":\"$cle\"}"))
        assertEquals(Kaggle.Identifiants("dd2115", cle), Kaggle.identifiants("dd2115:$cle"))
        assertEquals(Kaggle.Identifiants("dd2115", cle), Kaggle.identifiants("  $cle dd2115 "))
        assertEquals("KGAT_abcdefghijklmnopqrstu", Kaggle.identifiants("dd2115 KGAT_abcdefghijklmnopqrstu")?.cle)
        // Jeton récent seul (Generate New Token) : le nom d'utilisateur est demandé à Kaggle.
        assertEquals(Kaggle.Identifiants("", "KGAT_0a1b2c3d4e5f6a7b8c9d"), Kaggle.identifiants("KGAT_0a1b2c3d4e5f6a7b8c9d"))
        assertEquals(Kaggle.Identifiants("", "KGAT_0a1b2c3d4e5f6a7b8c9d"), Kaggle.identifiants("export KAGGLE_API_TOKEN=KGAT_0a1b2c3d4e5f6a7b8c9d"))
        assertNull(MoteursVideo.formatCle(MoteursVideo.KAGGLE, " KGAT_0a1b2c3d4e5f6a7b8c9d "))
        assertNull(Kaggle.identifiants(cle))
        assertTrue(Kaggle.diagnostic(cle)!!.contains("nom d'utilisateur"))
        assertNull(Kaggle.identifiants("dd2115:pas-une-cle"))
        assertNull(MoteursVideo.formatCle(MoteursVideo.KAGGLE, "{\"username\": \"dd2115\", \"key\": \"$cle\"}"))
        assertTrue(MoteursVideo.formatCle(MoteursVideo.KAGGLE, "n'importe quoi")!!.contains("kaggle.json"))
    }

    @Test fun demandeDEtat() {
        for (p in listOf("Teste mes clés Kaggle", "est-ce que Kaggle marche ?", "état des moteurs", "Vérifie les moteurs vidéo",
                "il me reste combien de quota sur Kaggle", "teste ma clé kaggle", "Etat des moteurs vidéo"))
            assertTrue(p, MoteursVideo.demandeEtat(p))
        for (p in listOf("fais une vidéo TikTok sur le Père Noël", "teste mes clés Groq", "lance l'épisode 2 de ma série", "crée un modal de connexion"))
            assertFalse(p, MoteursVideo.demandeEtat(p))
    }

    @Test fun kaggleSlugEtComptesHf() {
        assertEquals("jarvis-video", Kaggle.slugDe("/code/jarvis2135/jarvis-video"))
        assertEquals("jarvis-video-2", Kaggle.slugDe("jarvis2135/jarvis-video-2"))
        assertEquals("jarvis-video", Kaggle.slugDe(null))
        assertEquals("jarvis-video", Kaggle.slugDe("null"))
        // Jetons regroupés par compte : 3 jetons d'un même compte ne font qu'un quota.
        val g = HfJetons.parCompte(listOf("a" to "dd1", "b" to "dd1", "c" to "dd2", "d" to null, "e" to "dd1"))
        assertEquals(listOf(1, 2, 5), g["dd1"])
        assertEquals(listOf(3), g["dd2"])
        assertEquals(listOf(4), g["jeton 4 (compte non lu)"])
        // « État des moteurs » aussi pour les comptes Hugging Face.
        for (p in listOf("teste mes comptes Hugging Face", "il reste du quota Hugging Face ?", "état des moteurs"))
            assertTrue(p, MoteursVideo.demandeEtat(p))
        assertFalse(MoteursVideo.demandeEtat("fais une image avec Hugging Face"))
    }

    @Test fun demandeDeReanimation() {
        for (p in listOf("Réanime les plans", "réanime l'épisode avec Kaggle", "Tu peux ré-animer les images fixes ?", "réanimation des plans de la vidéo"))
            assertTrue(p, ProjetsVideo.demandeReanimer(p))
        for (p in listOf("Teste mes clés Kaggle", "anime les plans", "fais une vidéo d'animation", "la réanimation cardiaque c'est quoi"))
            assertFalse(p, ProjetsVideo.demandeReanimer(p))
        // Pas d'interférence avec la vérification des moteurs.
        assertFalse(MoteursVideo.demandeEtat("réanime les plans restants avec Kaggle"))
    }

    @Test fun etatsEnDirect() {
        assertEquals(151.5, Kaggle.secondesDe("151.500s")!!, 0.001)
        assertNull(Kaggle.secondesDe(null))
        assertEquals("30 h 00", Kaggle.heures(108_000.0)); assertEquals("1 h 05", Kaggle.heures(3_900.0)); assertEquals("0 h 00", Kaggle.heures(-5.0))
    }

    @Test fun ordreAvecKaggle() {
        val tous = setOf(MoteursVideo.HF, MoteursVideo.NVIDIA, MoteursVideo.KAGGLE)
        assertEquals(listOf("wan14b", "ltx23", "cosmos", "ltxfast", "kaggle"), MoteursVideo.aEssayer(tous, emptyMap(), 1_000).map { it.id })
        // Montage d'une histoire : moteurs rapides d'abord, Kaggle reprend le reste par lot.
        assertEquals(listOf("wan14b", "ltx23", "cosmos", "ltxfast"), MoteursVideo.aEssayer(tous, emptyMap(), 1_000, lents = false).map { it.id })
        assertEquals(listOf("kaggle"), MoteursVideo.aEssayer(setOf(MoteursVideo.KAGGLE), emptyMap(), 1_000).map { it.id })
        assertEquals("cle", MoteursVideo.nature(401, "Kaggle (401) : clé Kaggle refusée"))
        assertEquals(24 * 3_600_000L, MoteursVideo.pauseQuota(MoteursVideo.KAGGLE, "quota"))
    }

    @Test fun scriptKaggle() {
        assertEquals(97, Kaggle.images(4)); assertEquals(49, Kaggle.images(1)); assertEquals(217, Kaggle.images(9)); assertEquals(241, Kaggle.images(12))
        assertTrue((1..12).all { (Kaggle.images(it) - 1) % 8 == 0 })
        val s = Kaggle.script(listOf(Triple(3, "QUJD", "the fox runs" to 97)), vertical = true, jeton = "jeton-123")
        assertTrue(s.contains("JETON = \"jeton-123\"")); assertTrue(s.contains("VERTICAL = True")); assertTrue(s.contains(Kaggle.MODELE))
        val paquet = Regex("b64decode\\(\"([A-Za-z0-9+/=]+)\"\\)").find(s)!!.groupValues[1]
        val plans = JSONArray(String(java.util.Base64.getDecoder().decode(paquet)))
        assertEquals(3, plans.getJSONObject(0).getInt("id")); assertEquals("the fox runs", plans.getJSONObject(0).getString("prompt"))
        assertEquals(97, plans.getJSONObject(0).getInt("images"))
        assertFalse(s.contains("\$"))   // aucune variable Kotlin oubliée dans le script Python
        // Le script, pour vérification de la syntaxe Python hors des tests.
        File("build/kaggle_script_test.py").apply { parentFile?.mkdirs(); writeText(s) }
        assertEquals("ligne 1 | ligne 2", Kaggle.finJournal("[{\"stream_name\":\"stdout\",\"data\":\"ligne 1\\n\"},{\"stream_name\":\"stderr\",\"data\":\"ligne 2\\n\"}]"))
        assertEquals("", Kaggle.finJournal(null))
    }

    @Test fun projetAllerRetour() {
        val d = Montage.Demande(sujet = "Noël", script = "s", dureeS = 42, format = "vertical", nombre = 2, musique = "douce", paroles = "p", voixOff = "v",
            textes = false, sources = "a;b", garderSon = true, tiktok = false, plans = "ia", sousTitres = true, brouillon = true, style = "st", signature = "sg",
            personnages = listOf("Pip", "Noël"), demande = "ma phrase", suitLaChaine = false, formatCreatif = "fc", avatar = "av", voixAvatar = "Kore",
            styleAvatar = "sa", decor = "dc", histoire = "SCÈNE 1", serie = "s123", episode = 2, projet = "p9")
        assertEquals(d, ProjetsVideo.demandeDe(JSONObject(ProjetsVideo.demandeJson(d).toString())))
        val vide = Montage.Demande(sujet = "x")
        assertEquals(vide, ProjetsVideo.demandeDe(JSONObject(ProjetsVideo.demandeJson(vide).toString())))
        val sc = Histoire.Scenario("Titre", "lég", "style", mapOf("atelier" to "atelier du Père Noël"), mapOf("lutin2" to "un lutin"), mapOf("Pip" to "Puck"),
            listOf(Histoire.Plan("atelier", "Pip emballe", listOf("Pip"), "Pip", "Vite !", "joyeux", true, 3.5, "Texte", "Pip wraps a gift", fixe = true),
                Histoire.Plan("ciel", "le traîneau vole", emptyList(), "", "", "", false, 2.0)), "piano")
        assertEquals(sc, ProjetsVideo.scenarioDe(JSONObject(ProjetsVideo.scenarioJson(sc).toString())))
    }

    @Test fun raisonsCourtes() {
        assertEquals("quota épuisé (7 comptes)", MoteursVideo.court("quota GPU gratuit épuisé sur tes 7 comptes Hugging Face (quelques minutes de GPU par jour)"))
        val nv = "NVIDIA Cosmos : service indisponible chez NVIDIA (404, panne connue de leur API vidéo) — tes clés n'y sont pour rien"
        assertTrue(MoteursVideo.horsService(nv)); assertEquals("service indisponible chez NVIDIA (404, panne connue de leur API vidéo)", MoteursVideo.court(nv))
        assertEquals("panne", MoteursVideo.nature(503, nv))
    }

    @Test fun scenesEnVol() {
        for (p in listOf("Le traîneau pique du nez au-dessus des nuages", "Accroche-toi bien, Pip. Le vide est immense sous nous.",
                "Santa's sleigh flying above the clouds", "Panique en altitude", "le traîneau s'envole", "le traîneau vole au-dessus des toits"))
            assertTrue(p, Histoire.enVol(p))
        for (p in listOf("Le Grinch vole les cadeaux", "Pip lève les bras en l'air", "Noël travaille dans l'atelier", "les rennes attendent devant le traîneau"))
            assertFalse(p, Histoire.enVol(p))
    }

    @Test fun fileKaggleBloquee() {
        assertEquals("attendre", Kaggle.decisionFile(4, false))
        assertEquals("relancer", Kaggle.decisionFile(Kaggle.FILE_MAX_MIN.toLong(), false))
        assertEquals("attendre", Kaggle.decisionFile(3, true))
        assertEquals("abandonner", Kaggle.decisionFile(16, true))
        val msg = "Kaggle : GPU en file d'attente depuis 31 min, file bloquée côté Kaggle (même après un renvoi) — réessaie plus tard"
        assertEquals("panne", MoteursVideo.nature(503, msg))
        assertTrue(msg.length <= 160)
    }

    @Test fun voixWav() {
        val f = File.createTempFile("voix", ".wav")
        val pcm = ShortArray(1000) { (it * 37 - 5000).toShort() }
        ProjetsVideo.ecrireWav(pcm, 24_000, f)
        val (lu, frequence) = ProjetsVideo.lireWav(f)!!
        assertEquals(24_000, frequence); assertArrayEquals(pcm, lu)
        f.delete()
    }
}
