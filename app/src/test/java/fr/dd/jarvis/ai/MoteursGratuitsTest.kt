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

    @Test fun clesModal() {
        val a = ModalVideo.acces("dd2115 wk-AbC123xyz ws-ZyX987abc")!!
        assertEquals("https://dd2115--jarvis-video.modal.run", a.url)
        assertEquals("wk-AbC123xyz", a.cle); assertEquals("ws-ZyX987abc", a.secret)
        assertEquals("https://mon-espace--jarvis-video.modal.run", ModalVideo.acces("https://mon-espace--jarvis-video.modal.run/ wk-AbC123xyz ws-ZyX987abc")!!.url)
        // Jeton d'un seul bloc, comme l'affiche Modal, avec des libellés autour.
        val b = ModalVideo.acces("davidc2115 wk-AbC123xyz.ws-ZyX987abc")!!
        assertEquals("https://davidc2115--jarvis-video.modal.run", b.url); assertEquals("wk-AbC123xyz", b.cle); assertEquals("ws-ZyX987abc", b.secret)
        assertEquals("https://davidc2115--jarvis-video.modal.run", ModalVideo.acces("Token ID: wk-AbC123xyz Token secret: ws-ZyX987abc espace : davidc2115")!!.url)
        assertNull(ModalVideo.acces("wk-AbC123xyz.ws-ZyX987abc"))
        assertTrue(ModalVideo.diagnostic("wk-AbC123xyz.ws-ZyX987abc")!!.contains("nom de ton espace"))
        assertFalse(ModalVideo.diagnostic("wk-AbC123xyz.ws-ZyX987abc")!!.contains("wk-… »"))
        assertTrue(ModalVideo.diagnostic("ak-123456:as-789012")!!.contains("MODAL_TOKENS"))
        assertTrue(ModalVideo.diagnostic("davidc2115 wk-AbC123xyz")!!.contains("ws-"))
        assertNull(ModalVideo.acces("dd2115 wk-AbC123xyz"))
        assertNull(ModalVideo.acces("wk-AbC123xyz ws-ZyX987abc"))
        assertNull(MoteursVideo.formatCle(MoteursVideo.MODAL, "dd2115 wk-AbC123xyz ws-ZyX987abc"))
        assertNotNull(MoteursVideo.formatCle(MoteursVideo.MODAL, "ak-123:as-456"))
        val c = ModalVideo.corps("QUJD", "x".repeat(2000), 9, vertical = true)
        assertEquals(5, c.getInt("secondes")); assertEquals(1500, c.getString("prompt").length); assertTrue(c.getBoolean("vertical"))
    }

    @Test fun demandeDEtat() {
        for (p in listOf("Teste mes clés Kaggle et Modal", "est-ce que Kaggle marche ?", "état des moteurs", "Vérifie les moteurs vidéo",
                "il me reste combien de quota sur Kaggle", "teste ma clé modal", "Etat des moteurs vidéo"))
            assertTrue(p, MoteursVideo.demandeEtat(p))
        for (p in listOf("fais une vidéo TikTok sur le Père Noël", "teste mes clés Groq", "lance l'épisode 2 de ma série", "crée un modal de connexion"))
            assertFalse(p, MoteursVideo.demandeEtat(p))
    }

    @Test fun etatsEnDirect() {
        assertEquals("https://dd2115--jarvis-video-etat.modal.run", ModalVideo.urlEtat("https://dd2115--jarvis-video.modal.run"))
        assertEquals("https://x--autre-etat.modal.run", ModalVideo.urlEtat("https://x--autre.modal.run"))
        assertEquals("https://dd2115--jarvis-retouche.modal.run", ModalVideo.urlPoint("https://dd2115--jarvis-video.modal.run", "jarvis-retouche"))
        assertEquals(151.5, Kaggle.secondesDe("151.500s")!!, 0.001)
        assertNull(Kaggle.secondesDe(null))
        assertEquals("30 h 00", Kaggle.heures(108_000.0)); assertEquals("1 h 05", Kaggle.heures(3_900.0)); assertEquals("0 h 00", Kaggle.heures(-5.0))
    }

    @Test fun ordreAvecModalEtKaggle() {
        val tous = setOf(MoteursVideo.HF, MoteursVideo.NVIDIA, MoteursVideo.MODAL, MoteursVideo.KAGGLE)
        assertEquals(listOf("wan14b", "ltx23", "cosmos", "modal", "ltxfast", "kaggle"), MoteursVideo.aEssayer(tous, emptyMap(), 1_000).map { it.id })
        // Montage d'une histoire : moteurs rapides d'abord, Kaggle reprend le reste par lot.
        assertEquals(listOf("wan14b", "ltx23", "cosmos", "modal", "ltxfast"), MoteursVideo.aEssayer(tous, emptyMap(), 1_000, lents = false).map { it.id })
        assertEquals(listOf("modal", "kaggle"), MoteursVideo.aEssayer(setOf(MoteursVideo.MODAL, MoteursVideo.KAGGLE), emptyMap(), 1_000).map { it.id })
        assertEquals("quota", MoteursVideo.nature(429, "Modal : crédits du mois épuisés"))
        assertEquals("cle", MoteursVideo.nature(401, "Kaggle (401) : clé Kaggle refusée"))
        assertEquals(24 * 3_600_000L, MoteursVideo.pauseQuota(MoteursVideo.KAGGLE, "quota"))
    }

    @Test fun scriptKaggle() {
        assertEquals(97, Kaggle.images(4)); assertEquals(49, Kaggle.images(1)); assertEquals(121, Kaggle.images(9))
        assertTrue((1..9).all { (Kaggle.images(it) - 1) % 8 == 0 })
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

    @Test fun voixWav() {
        val f = File.createTempFile("voix", ".wav")
        val pcm = ShortArray(1000) { (it * 37 - 5000).toShort() }
        ProjetsVideo.ecrireWav(pcm, 24_000, f)
        val (lu, frequence) = ProjetsVideo.lireWav(f)!!
        assertEquals(24_000, frequence); assertArrayEquals(pcm, lu)
        f.delete()
    }
}
