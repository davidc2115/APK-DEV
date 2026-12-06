package fr.dd.jarvis.ai

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SerieTest {
    private val meta = "female anthropomorphic strawberry, glossy red skin with tiny golden seeds, leafy green crown as hair, big brown eyes with long lashes, " +
        "slim human body, pink satin slip dress, gold hoop earrings"

    private fun bibleJson(voix2: String = "Kore") = JSONObject().put("titre", "Pépins de cœur").put("pitch", "Une fraise découvre une trahison. Rien ne sera plus comme avant.")
        .put("style", "short").put("lieux", JSONObject().put("Villa Salon", "bright modern villa living room, white sofas, pool view, golden hour light"))
        .put("personnages", org.json.JSONArray()
            .put(JSONObject().put("nom", "Fraisette").put("fruit", "fraise").put("role", "l'épouse trompée").put("caractere", "Douce mais fière.").put("voix", "Kore").put("meta", meta))
            .put(JSONObject().put("nom", "Pêchou").put("espece", "pêche").put("role", "la meilleure amie").put("caractere", "Charmeuse.").put("voix", voix2)
                .put("meta", "female anthropomorphic peach, soft fuzzy orange-pink skin, small green leaf on top, hazel eyes, curvy body, yellow sundress, white sneakers"))
            .put(JSONObject().put("nom", "Pikachu").put("fruit", "citron").put("role", "x").put("caractere", "x").put("voix", "Puck").put("meta", meta))
            .put(JSONObject().put("nom", "Bananou").put("fruit", "banane").put("role", "le mari infidèle").put("caractere", "Menteur.").put("voix", "Inconnue")
                .put("meta", "male anthropomorphic banana, smooth yellow peel with brown freckles, tall slim body, cheeky grin, open blue linen shirt, white shorts, sunglasses on head")))
        .put("arc", org.json.JSONArray(listOf("Mise en place.", "Doutes.", "Révélation.", "Confrontation.", "Dénouement."))).toString()

    @Test fun intentions() {
        assertEquals("creer", Serie.intention("Crée une fruit story sur une fraise trompée par son mari banane", false))
        assertEquals("creer", Serie.intention("Lance une nouvelle série TikTok avec des fruits en 5 épisodes", false))
        assertNull(Serie.intention("Fais une série de 3 vidéos sur les pompiers", false))
        assertNull(Serie.intention("crée une vidéo histoire avec Bluet : épisode 1, il trouve un trésor", false))
        assertEquals("episode", Serie.intention("Épisode suivant", true))
        assertNull(Serie.intention("Épisode suivant", false))
        assertEquals("episode", Serie.intention("la suite", true))
        assertEquals("episode", Serie.intention("continue la série : Fraisette se venge", true))
        assertNull(Serie.intention("envoie la suite du mail à Paul", true))
        assertEquals("finale", Serie.intention("Dernier épisode de la série", true))
        assertEquals("finale", Serie.intention("termine l'histoire", true))
        assertEquals("refaire", Serie.intention("refais l'épisode 2", true))
        assertEquals("etat", Serie.intention("où en est ma série ?", false))
        assertEquals("abandonner", Serie.intention("abandonne la série", true))
        assertEquals("abandonner", Serie.intention("annule la série", true))
        assertEquals("supprimer", Serie.intention("supprime la série Magie Givrée", true))
        assertEquals("supprimer", Serie.intention("efface complètement ma série", false))
        assertEquals("episode", Serie.intention("très bien est-ce que tu peux lancer la création du premier épisode", true))
        assertEquals("episode", Serie.intention("Lance l'épisode 2 de ma série « La Tournée Givrée »", true))
        // Avant Plex : la série nommée, ou Plex pas configuré ; Plex garde « épisode suivant sur la télé ».
        assertTrue(Serie.prioritaireSurPlex("Épisode suivant de la série", plexConfigure = true, active = true))
        assertTrue(Serie.prioritaireSurPlex("très bien est-ce que tu peux lancer la création du premier épisode", true, true))
        assertFalse(Serie.prioritaireSurPlex("épisode suivant", plexConfigure = true, active = true))
        assertTrue(Serie.prioritaireSurPlex("épisode suivant", plexConfigure = false, active = true))
        assertFalse(Serie.prioritaireSurPlex("épisode suivant de la série sur la télé", true, true))
        assertFalse(Serie.prioritaireSurPlex("Épisode suivant de la série", true, active = false))
        assertEquals("", Serie.consigneUtile("Lance l'épisode 2 de ma série « La Tournée Givrée »"))
        assertEquals("ils se disputent", Serie.consigneUtile("Lance l'épisode 2 de ma série « La Tournée Givrée » : ils se disputent"))
        assertEquals("ecran", Serie.intention("ouvre mes séries", false))
        // « épisode 2 avec Bluet » (personnage hors série) : une histoire classique.
        assertNull(Serie.intention("épisode 2 avec Bluet", true, autresPersonnages = true))
    }

    @Test fun parametresDeLIdee() {
        assertEquals(6 to 60, Serie.parametres("une fruit story en 6 épisodes de 1 minute"))
        assertEquals(8 to 40, Serie.parametres("8 épisodes de 40 s"))
        assertEquals(null to null, Serie.parametres("une fraise et une banane"))
        assertEquals(12 to 90, Serie.parametres("30 épisodes de 3 minutes"))
    }

    @Test fun episodesEclairDeDixSecondes() {
        assertEquals(5 to 10, Serie.parametres("une fruit story en 5 épisodes de 10 secondes"))
        assertFalse(Serie.scenesLonguesDemandees("5 épisodes de 10 secondes"))           // la durée de l'épisode, pas des scènes
        assertEquals(10, Serie.parametres("des épisodes de 5 s")?.second)               // 10 s au minimum
        val b = Serie.lireBible(bibleJson(voix2 = "Kore"), "s1", "idée", 5, 10, false)!!
        val c = Serie.consigneEpisode(b, 2, false)
        assertTrue(c, c.contains("ÉPISODE ÉCLAIR d'environ 10 s") && c.contains("2 ou 3 répliques très courtes"))
        assertFalse(c, c.contains("Change de lieu au moins une fois"))
        assertTrue(Serie.consigneEpisode(b.copy(scenesLongues = true), 2, false).contains("UNE seule scène continue de 10 s"))
        assertEquals(2, Histoire.nbPlans(10)); assertEquals(6, Histoire.nbPlans(20)); assertEquals(8, Histoire.nbPlans(30))
        assertEquals(10, Serie.demandeMontage(b, Serie.Episode(1, "t", "r", "c", "x".repeat(50), false, creeLe = 1)).dureeS)
    }

    @Test fun humanoidesDemandes() {
        val camion = Serie.Membre("Goliath", "humanoïde camion", "Père Noël", "jovial", "an anthropomorphic heavy-duty red semi-truck with a chrome grille and big headlights", "Algenib")
        // Humanoïdes demandés, méta d'un camion sur ses roues : le corps humanoïde passe en tête.
        val h = Serie.humanoide(camion, "une série de Noël avec des humanoïdes camions")
        assertTrue(h.meta, h.meta.startsWith("a living camion come to life as a cartoon creature standing upright on two legs with two arms and hands; its head IS a camion"))
        // Méta qui dit « humanoid » sans faire de la tête l'objet (dessiné en personne en armure) : corrigée aussi.
        val armure = camion.copy(meta = "a humanoid truck character with a glossy red metallic body and chrome arms")
        assertTrue(Serie.humanoide(armure, "humanoïdes camions").meta.contains("its head IS a camion"))
        val bonne = camion.copy(meta = "a living little red truck come to life; his head IS the front of a small red truck cab")
        assertEquals(bonne, Serie.humanoide(bonne, "humanoïdes camions"))
        assertTrue(h.meta.endsWith(camion.meta))
        assertEquals(h, Serie.humanoide(h, "humanoïdes camions"))                        // jamais deux fois
        assertEquals(camion, Serie.humanoide(camion, "une série avec des camions"))      // pas demandé : inchangé
        // La consigne du showrunner explique ce qu'est un humanoïde, et la fiche ne porte plus le nom (écrit sur le camion).
        assertTrue(Serie.consigneBible(3, emptyList()).contains("CORPS HUMANOÏDE debout sur deux jambes"))
        val b = Serie.lireBible(bibleJson(voix2 = "Kore"), "s1", "idée", 5, 50, false)!!
        val fiche = Serie.promptFiche(b, b.membres[0])
        assertFalse(fiche, fiche.contains(b.membres[0].nom))
        assertTrue(fiche.contains("Plain unmarked surfaces without any writing"))
    }

    @Test fun scenesDeDixSecondes() {
        // L'option se lit dans la demande, sans être prise pour la durée de l'épisode.
        assertTrue(Serie.scenesLonguesDemandees("Crée une fruit story — en 5 épisodes de 50 s, avec des scènes de 10 secondes"))
        assertTrue(Serie.scenesLonguesDemandees("passe la série en scènes de 10 s"))
        assertTrue(Serie.scenesLonguesDemandees("10 secondes par scène"))
        assertFalse(Serie.scenesLonguesDemandees("une série de 5 épisodes de 50 s"))
        assertFalse(Serie.scenesLonguesDemandees("sans les scènes de 10 secondes"))
        assertTrue(Serie.scenesCourtesDemandees("reviens aux scènes courtes"))
        assertEquals(5 to 50, Serie.parametres("Crée une fruit story — en 5 épisodes de 50 s, avec des scènes de 10 secondes"))
        assertEquals(null to null, Serie.parametres("une série avec des scènes de 10 secondes"))
        // Bible : réglage gardé, et l'épisode s'écrit en scènes continues ; le montage reçoit des plans longs.
        val b = Serie.lireBible(bibleJson(voix2 = "Kore"), "s1", "idée", 5, 50, false)!!.copy(scenesLongues = true)
        assertEquals(b, Serie.Bible.de(b.json()))
        assertTrue(Serie.consigneEpisode(b, 1, false).contains("5 SCÈNES CONTINUES d'environ 10 s"))
        val ep = Serie.Episode(1, "Le message", "Elle trouve un message.", "Qui est P. ?", "x".repeat(200), false, creeLe = 1)
        assertTrue(Serie.demandeMontage(b, ep).plansLongs)
        assertFalse(Serie.demandeMontage(b.copy(scenesLongues = false), ep).plansLongs)
        // Durée d'une scène longue : 8 à 10 s, allongée par une longue réplique.
        val p = Histoire.Plan("salon", "Wide shot", listOf("Fraisette"), "", "", "", false, 10.0, long = true)
        assertEquals(10_000L, Histoire.dureePlan(p, null))
        assertEquals(10_000L, Histoire.dureePlan(p, 6_000L))
        assertEquals(11_600L, Histoire.dureePlan(p, 11_000L))
        assertEquals(8_000L, Histoire.dureePlan(p.copy(dureeS = 3.0), null))
        assertTrue(Histoire.REGLES_SCENES_LONGUES.contains("SCÈNE CONTINUE d'environ 10 s"))
    }

    @Test fun bibleLueEtVerrouillee() {
        val b = Serie.lireBible(bibleJson(voix2 = "Kore"), "s1", "idée", 5, 50, false)
        assertNotNull(b); b!!
        assertEquals(listOf("Fraisette", "Pêchou", "Bananou"), b.membres.map { it.nom })   // personnage protégé écarté
        assertEquals(3, b.membres.map { it.voix }.distinct().size)                       // jamais deux fois la même voix
        assertTrue(b.membres.all { it.voix in fr.dd.jarvis.voice.VoixNaturelle.CATALOGUE })
        assertEquals("femme", fr.dd.jarvis.voice.VoixNaturelle.CATALOGUE[b.membres[1].voix]?.first)   // Pêchou garde une voix de femme
        assertEquals(Serie.STYLE_DEFAUT, b.style)                                          // style trop court : celui par défaut
        assertEquals(setOf("villa-salon"), b.lieux.keys)
        assertEquals(5, b.total); assertEquals(1, b.prochain); assertEquals(Serie.CASTING, b.statut); assertFalse(b.verrouillee)
        val mp = Serie.metaPrompt(b)
        assertTrue(mp.contains("never change") && mp.contains("- Fraisette (fraise): $meta"))
        assertTrue(mp.contains("villa-salon") && mp.contains(Serie.STYLE_DEFAUT))
        // Aller-retour JSON : rien ne se perd.
        assertEquals(b, Serie.Bible.de(b.json()))
        val enCours = b.copy(statut = Serie.EN_COURS, episodes = listOf(Serie.Episode(1, "Le message", "Elle trouve un message.", "Qui est P. ?", "x".repeat(200), false, creeLe = 1)))
        assertTrue(enCours.verrouillee); assertEquals(2, enCours.prochain); assertTrue(enCours.active)
        assertFalse(enCours.copy(statut = Serie.TERMINEE).active)
    }

    @Test fun natureDesPersonnagesSelonLaDemande() {
        // « fruit story » est le format, pas la nature : des fruits seulement si la demande en parle.
        val c = Serie.consigneBible(3, emptyList())
        assertTrue(c.contains("PAS la nature des personnages") && c.contains("Des fruits SEULEMENT si la demande parle de fruits"))
        assertTrue(c.contains("\"espece\""))
        assertFalse(Serie.STYLE_DEFAUT.contains("fruit"))
        // Ancienne bible (clé « fruit ») relue ; nouvelle (clé « espece »).
        val b = Serie.lireBible(bibleJson(), "s3", "idée", 5, 50, false)!!
        assertEquals("fraise", b.membres.first { it.nom == "Fraisette" }.espece)
        assertEquals("pêche", b.membres.first { it.nom == "Pêchou" }.espece)
        val pere = Serie.Membre("Gérard Nöel", "humain", "le Père Noël", "jovial", "a jolly elderly human man with a long white beard, red velvet coat with white fur trim", "Charon")
        val fiche = Serie.promptFiche(b.copy(style = Serie.STYLE_DEFAUT), pere)
        assertTrue(fiche.contains("a jolly elderly human man")); assertFalse(fiche.contains("anthropomorphic"))
        // Prénom seul dans le scénario : le personnage de la série (s'il est le seul à le porter).
        val cast = listOf(pere.personnage(), Serie.Membre("Pépita", "lutin", "cheffe des lutins", "", "a small elf girl", "Leda").personnage())
        assertEquals("Gérard Nöel", Histoire.canonique("Gérard", cast, emptyList()))
        assertEquals("Gérard Nöel", Histoire.canonique("Gérard Noël", cast, emptyList()))
        assertEquals("Gérard", Histoire.canonique("Gérard", cast + Serie.Membre("Gérard Petit", "renne", "", "", "a reindeer", "Puck").personnage(), emptyList()))
        // Un personnage de la série nommé dans le visuel est présent (sa fiche est donnée au dessin), même oublié de la liste.
        val sc = Histoire.lire("""{"titre":"t","style":"s","plans":[{"lieu":"atelier","visuel":"Gérard Nöel looks out of the window at the storm","personnages":[],"duree":3}]}""", cast)!!
        assertEquals(listOf("Gérard Nöel"), sc.plans[0].personnages)
    }

    @Test fun personnageReprisGardeSaBible() {
        val ancienne = Serie.Membre("Fraisette", "fraise", "héroïne", "fière", "OLD META " + meta, "Leda", "/x/image.jpg", "/x/reference.jpg")
        val b = Serie.lireBible(bibleJson(), "s2", "idée", 5, 50, false, reprises = listOf(ancienne))!!
        val f = b.membres.first { it.nom == "Fraisette" }
        assertEquals("OLD META $meta", f.meta); assertEquals("Leda", f.voix); assertEquals("/x/reference.jpg", f.reference)
        assertEquals(1, b.membres.count { it.nom == "Fraisette" })
    }

    @Test fun episodes() {
        val b = Serie.lireBible(bibleJson(), "s1", "idée", 5, 50, false)!!.copy(statut = Serie.EN_COURS,
            episodes = listOf(Serie.Episode(1, "Le message", "Fraisette trouve un message de Pêchou.", "Bananou entre : « Tu fouilles mon téléphone ? »", "x".repeat(200), false, creeLe = 1)))
        val d = Serie.demandeEpisode(b, 2, false, "Épisode suivant de la série : Fraisette fait semblant de rien")
        assertTrue(d.contains("Fraisette trouve un message") && d.contains("CLIFFHANGER") && d.contains("Doutes."))
        assertTrue(d.contains("CONSIGNE DE L'UTILISATEUR (prioritaire sur le synopsis) : Fraisette fait semblant de rien"))
        assertFalse(Serie.demandeEpisode(b, 2, false, "épisode suivant").contains("CONSIGNE"))
        assertEquals("", Serie.consigneUtile("Épisode final de la série"))
        assertEquals("elle se venge", Serie.consigneUtile("la suite : elle se venge"))
        assertTrue(Serie.consigneEpisode(b, 5, true).contains("FINAL"))
        val script = "[villa-salon] Fraisette pose le téléphone.\nFraisette (froide) : « Tu m'expliques ? »\nBananou (gêné) : « C'est pas ce que tu crois… »\nPêchou (entrant) : « Je dérange ? »"
        val e = Serie.lireEpisode(JSONObject().put("titre", "Face à face").put("resume", "Fraisette confronte Bananou.").put("cliffhanger", "Pêchou arrive.").put("texte", script).toString(), 2, false)
        assertNotNull(e); assertEquals("Pêchou arrive.", e!!.cliffhanger)
        assertEquals("", Serie.lireEpisode(JSONObject().put("titre", "Fin").put("resume", "r").put("cliffhanger", "x").put("texte", script).toString(), 5, true)!!.cliffhanger)
        assertNull(Serie.lireEpisode("{\"titre\":\"x\",\"texte\":\"trop court\"}", 2, false))
        val m = Serie.demandeMontage(b, e)
        assertEquals("s1", m.serie); assertEquals(2, m.episode); assertEquals(script, m.histoire); assertTrue(m.tiktok)
        assertEquals(listOf("Fraisette", "Pêchou", "Bananou"), m.personnages)
        assertEquals("retouche_1.mp4", Serie.videoDe("🎬 « x »\n\n[▶ Lire la vidéo](jarvis-video-ia:retouche_1.mp4)\n📁 coffre"))
        assertNull(Serie.videoDe("❌ montage impossible"))
    }
}
