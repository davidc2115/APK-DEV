package fr.dd.jarvis.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppelsEcritsTest {
    private fun decoupage() = javaClass.classLoader!!.getResource("decoupage_couple.txt")!!.readText()

    @Test fun appelCommeDansLeChatDeDd() {
        // La réponse telle qu'elle s'est affichée (coupée à la fin, sans guillemet ni parenthèse fermants).
        val r = "video_montage(sujet=\"Histoire Tik Tok de David, Léa et Atos : de la petite dispute en cuisine à la réconciliation tendre avec le chien\", " +
            "duree=\"40\", format=\"vertical\", plans=\"ia\", musique=\"auto\", voix_off=\"auto\", histoire=\"SCÈNE 1 : La femme cuisine, l'homme arrive et l'agace. " +
            "SCÈNE 8 : Près de la porte d'entrée, bisou, câlin et étreinte finale."
        val (nom, a) = AppelsEcrits.lire(r)!!
        assertEquals("video_montage", nom)
        assertEquals("40", a.getString("duree")); assertEquals("vertical", a.getString("format")); assertEquals("ia", a.getString("plans"))
        assertTrue(a.getString("histoire").startsWith("SCÈNE 1 : La femme cuisine, l'homme arrive"))
        assertTrue(a.getString("histoire").endsWith("étreinte finale."))
    }

    @Test fun autresFormes() {
        assertEquals("tiktok_video", AppelsEcrits.lire("print(default_api.tiktok_video(sujet='Les pompiers', duree=30, brouillon=True))")!!.first)
        val (_, a) = AppelsEcrits.lire("```tool_code\nprint(default_api.tiktok_video(sujet='Les pompiers', duree=30, brouillon=True))\n```")!!
        assertEquals(30L, a.getLong("duree")); assertEquals(true, a.getBoolean("brouillon"))
        assertEquals("Les pompiers", AppelsEcrits.lire("<tool_call>{\"name\": \"tiktok_video\", \"arguments\": {\"sujet\": \"Les pompiers\"}}</tool_call>")!!.second.getString("sujet"))
        assertEquals("x", AppelsEcrits.lire("<function=video_montage>{\"sujet\": \"x\"}</function>")!!.second.getString("sujet"))
        assertEquals("y", AppelsEcrits.lire("{\"name\": \"serie_episode\", \"parameters\": {\"consigne\": \"y\"}}")!!.second.getString("consigne"))
        assertEquals("Il a dit \"non\"\net part", AppelsEcrits.lire("chanson_creer(idee=\"Il a dit \\\"non\\\"\\net part\")")!!.second.getString("idee"))
    }

    @Test fun texteNormalOuOutilNonAutorise() {
        assertNull(AppelsEcrits.lire("Je lance la vidéo : video_montage(sujet=\"x\") dans un instant."))   // phrase, pas un appel seul
        assertNull(AppelsEcrits.lire("supprimer_fichier(nom=\"photo.jpg\")"))                           // outil non autorisé
        assertNull(AppelsEcrits.lire("print(\"bonjour\")"))
        assertNull(AppelsEcrits.lire("video_montage(c'est lancé)"))
        assertNull(AppelsEcrits.lire("Voici ta vidéo ✅"))
    }

    @Test fun decoupageCollOuJoint() {
        val d = decoupage()
        assertEquals("", DecoupageDirect.preambule(d))
        assertEquals("Crée la vidéo avec ce prompt :", DecoupageDirect.preambule("Crée la vidéo avec ce prompt :\n\n$d"))
        assertFalse(DecoupageDirect.autreDemande(DecoupageDirect.preambule("Crée la vidéo avec ce prompt :\n\n$d")))
        assertTrue(DecoupageDirect.autreDemande(DecoupageDirect.preambule("Améliore ce prompt :\n\n$d")))
        assertTrue(DecoupageDirect.autreDemande("traduis-le en anglais"))
        val msg = "Crée la vidéo avec ce prompt\n\nFichiers joints à cette conversation : « prompt.txt », « photo.jpg ». Utilise-les pour ma demande avec leur nom exact : …"
        assertEquals(listOf("prompt.txt", "photo.jpg"), DecoupageDirect.fichiersJoints(msg))
        assertEquals("Crée la vidéo avec ce prompt", DecoupageDirect.motsDe(msg))
        assertTrue(DecoupageDirect.demandeVideo("Crée la vidéo avec ce prompt"))
        assertFalse(DecoupageDirect.demandeVideo("Lis ce fichier"))
        assertEquals("LA CUISINE : LE DÉBUT DES PROBLÈMES", DecoupageDirect.titre(d))
    }

    @Test fun promesseSansAction() {
        val r = "C'est parti pour l'épisode 1 de « La Tournée Givrée » : je génère les plans, les voix des personnages (Noël, Cervelas le renne et Pip le lutin) " +
            "et j'assemble le tout en arrière-plan. Le résultat arrive dans un instant"
        assertTrue(PromesseVide.detectee(r, enCours = false))
        assertFalse(PromesseVide.detectee(r, enCours = true))                       // un montage tourne vraiment
        assertFalse(PromesseVide.detectee("Voici ta vidéo : [▶ Lire](jarvis-video-ia:a.mp4)", enCours = false))
        assertFalse(PromesseVide.detectee("Il fait 2 °C à Dijon.", enCours = false))
    }
}
