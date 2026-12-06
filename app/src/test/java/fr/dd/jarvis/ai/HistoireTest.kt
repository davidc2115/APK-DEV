package fr.dd.jarvis.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoireTest {
    private fun p(nom: String, description: String, voix: String = "") =
        Personnages.Personnage(nom, description, "original", "", "/x/$nom.png", "/x/$nom.jpg", 0L, "", voix)
    private val bluet = p("Bluet", "a small cheerful spirit in a horizon-blue coat and a striped scarf")
    private val verc = p("Vercingérix", "a bald Gaulish chief with a huge golden moustache and a winged LED helmet")
    private val persos = listOf(bluet, verc)

    private val reponse = """Voici le scénario :
    {"titre": "Le banquet de Noël", "legende": "Le Noël le plus gaulois #noel", "style": "3D animated film",
     "lieux": {"village": "a snowy Gaulish village at dusk", "taverne": "a cosy wooden tavern"},
     "figurants": {"Le tavernier": "a round jolly innkeeper with a red apron"},
     "voix": {"Bluet": "Leda", "Vercingétorix": "Leda", "Le tavernier": "Charon", "narrateur": "Alnilam"},
     "plans": [
       {"lieu": "village", "visuel": "Wide shot: Bluet runs in the snow", "personnages": ["Bluet"], "parle": "", "replique": "", "action": true, "duree": 9},
       {"lieu": "village", "visuel": "Close-up of Vercingétorix, surprised", "personnages": ["vercingétorix"], "parle": "Vercingétorix", "replique": "« Par Toutatis, il neige des cadeaux ! »", "ton": "étonné", "duree": 3},
       {"lieu": "taverne", "visuel": "Le tavernier wipes a glass", "personnages": [], "parle": "le tavernier", "replique": "Deux sangliers, comme d'hab ?", "action": true, "duree": 1},
       {"lieu": "taverne", "visuel": "", "parle": "Bluet", "replique": "Plan sans visuel"},
       {"lieu": "taverne", "visuel": "Bluet laughs", "personnages": ["Bluet"], "parle": "Narrateur", "replique": "Et ce fut le plus beau Noël.", "duree": 3}
     ]}"""

    @Test fun scenarioLuEtNomsRemisAuPropre() {
        val sc = Histoire.lire(reponse, persos)!!
        assertEquals("Le banquet de Noël", sc.titre)
        assertEquals(4, sc.plans.size)                                   // le plan sans visuel est écarté
        val (a, b, c, d) = sc.plans
        assertTrue(a.action); assertEquals("", a.parle); assertEquals(6.0, a.dureeS, 0.0)   // durée bornée à 6 s
        assertEquals("Vercingérix", b.parle)                             // nom dicté / déformé → personnage enregistré
        assertEquals("Par Toutatis, il neige des cadeaux !", b.replique)   // guillemets retirés
        assertEquals(listOf("Vercingérix"), b.personnages)
        assertEquals("Le tavernier", c.parle)                            // figurant (casse ignorée)
        assertFalse("une réplique n'est pas un plan d'action animé", c.action)
        assertEquals(1.5, c.dureeS, 0.0)
        assertEquals(Histoire.NARRATEUR, d.parle)
        assertNull(Histoire.lire("rien d'exploitable", persos))
    }

    @Test fun chacunSaVoix() {
        val sc = Histoire.lire(reponse, persos)!!
        val v = Histoire.voix(sc, persos)
        assertEquals(setOf("Vercingérix", "Le tavernier", Histoire.NARRATEUR), v.keys)
        assertEquals("Charon", v["Le tavernier"])
        assertEquals("Alnilam", v[Histoire.NARRATEUR])
        assertEquals(v.size, v.values.toSet().size)                      // jamais deux personnages avec la même voix
        // La voix retenue pour un personnage enregistré prime sur celle proposée par le scénariste.
        val v2 = Histoire.voix(sc, listOf(bluet, p("Vercingérix", verc.description, voix = "Algenib")))
        assertEquals("Algenib", v2["Vercingérix"])
    }

    @Test fun personnagesFideles() {
        val sc = Histoire.lire(reponse, persos)!!
        // Signalement lu sur la fiche : en tête de la description, une ligne propre et bornée.
        val brut = "\"short spiky crimson hair, faceted ruby skin with a glossy sheen, amber almond eyes,\nblack strapless gown with a silver crossed bodice\""
        val s = Personnages.nettoyerSignalement(brut)
        assertEquals("short spiky crimson hair, faceted ruby skin with a glossy sheen, amber almond eyes, black strapless gown with a silver crossed bodice", s)
        assertTrue(Personnages.nettoyerSignalement("trait, ".repeat(80)).length <= 320)
        val v = Personnages.avecSignalement(verc, s)
        assertTrue(v.description.startsWith("exact look: short spiky crimson hair"))
        assertTrue(v.description.contains(verc.description))
        assertEquals(verc, Personnages.avecSignalement(verc, null))
        assertEquals(v, Personnages.avecSignalement(v, s))                  // jamais ajouté deux fois
        val pr = Histoire.prompt(sc, sc.plans[1], listOf(bluet, v), vertical = true, decor = Histoire.Decor.VIDE,
            nomsReferences = listOf("Vercingérix"), aCorriger = listOf("Vercingérix"))
        assertTrue(pr, pr.contains("short spiky crimson hair"))
        assertTrue(pr, pr.contains("Reference image 1 shows Vercingérix."))
        assertTrue(pr, pr.startsWith("IMPORTANT: Vercingérix must look EXACTLY like the reference image (same face, same hairstyle"))
    }

    @Test fun renduMicroDrama() {
        val sc = Histoire.lire(reponse, persos)!!
        val large = sc.plans[1].copy(visuel = "Wide shot of the village, Vercingérix waves", ton = "joyeux")
        val gros = large.copy(visuel = "Extreme close-up of Vercingérix, shocked", ton = "bouleversé, en larmes")
        assertFalse(Histoire.grosPlan(large.copy(visuel = "Wide shot of the village")))
        assertTrue(Histoire.grosPlan(gros))
        assertTrue(Histoire.emu(gros))
        // Chaque plan reçoit le rendu de cinéma (matières réelles, lumière sur les visages), quel que soit le style.
        val pl = Histoire.prompt(sc, large, persos, vertical = true, decor = Histoire.Decor.VIDE)
        assertTrue(pl, pl.contains("Pixar / Illumination quality") && pl.contains("real material of what they are") && pl.contains("crisp, clean polished low-poly facets") && pl.contains("plain unmarked surfaces"))
        assertTrue(Histoire.promptDecor(sc, large.lieu, true).contains("full of props"))
        assertFalse(pl, pl.contains("bokeh"))
        val pg = Histoire.prompt(sc, gros, persos, vertical = true, decor = Histoire.Decor.AUCUN)
        assertTrue(pg, pg.contains("Close-up: the face fills") && pg.contains("glistening tears") && pg.contains("bokeh"))
        // Animation : lente avancée sur le visage et larmes en gros plan ; mouvement discret sinon.
        assertTrue(Histoire.promptAnimation(gros).contains("slow dramatic push-in on the face, tears rolling down"))
        val anim = Histoire.promptAnimation(large.copy(visuel = "Wide shot of the village", ton = ""))
        assertTrue(anim, anim.contains("slow cinematic dolly-in") && anim.contains("controlled body movements at a moderate, deliberate pace") && anim.contains("keep their exact shape and proportions"))
        assertTrue(Histoire.consigne(persos, 40).contains("ACTION DU CORPS bien visible mais MESURÉE"))
        assertTrue(Histoire.promptAnimation(large.copy(visuel = "Medium shot of Vercingérix", ton = "")).contains("gentle handheld drift"))
        assertTrue(Histoire.promptAnimation(large.copy(visuel = "Vercingérix runs", action = true)).contains("camera follows the action"))
        // Consignes d'image POSITIVES : une négation (« jamais des yeux sur le pare-brise ») faisait dessiner ce qu'elle interdit.
        val img = Histoire.prompt(sc, large, persos, vertical = true, decor = Histoire.Decor.AUCUN)
        assertTrue(img, img.contains("Original character designs only") && img.contains("plain unmarked surfaces"))
        assertFalse(img, img.contains("windshield"))
        // Convoi, foule : les silhouettes du fond sont des figurants différents (pas des clones).
        val convoi = Histoire.prompt(sc, large.copy(visuel = "Wide shot of the whole convoy behind Vercingérix"), persos, vertical = true, decor = Histoire.Decor.AUCUN)
        assertTrue(convoi, convoi.contains("generic extra with a clearly different shape"))
        assertFalse(img.contains("generic extra"))
        // Le scénariste reçoit la formule du micro-drama.
        assertTrue(Histoire.consigne(persos, 40).contains("EN PLEINE SITUATION"))
    }

    @Test fun dureesEtPrompts() {
        val sc = Histoire.lire(reponse, persos)!!
        // Réplique de 2,4 s : le plan dure toute la réplique + une respiration.
        assertEquals(2_850L, Histoire.dureePlan(sc.plans[1], 2_400L))
        assertEquals(2_800L, Histoire.dureePlan(sc.plans[0], null))      // plan muet : bref, jamais un long « blanc »
        val pr = Histoire.prompt(sc, sc.plans[1], persos, vertical = true, decor = Histoire.Decor.PLAN_PRECEDENT)
        assertTrue(pr, pr.contains("a snowy Gaulish village at dusk"))
        assertTrue(pr, pr.contains("huge golden moustache"))             // apparence exacte du personnage
        assertTrue(pr, pr.contains("mouth CLOSED"))                        // sa bouche sera animée
        assertTrue(pr, pr.contains("previous shot of the same place") && pr.contains("do NOT copy the characters"))
        assertTrue(pr, pr.contains("Exactly ONE character in the picture: Vercingérix"))   // jamais de clone
        assertTrue(pr, pr.contains("No text"))
        val pt = Histoire.prompt(sc, sc.plans[2], persos, vertical = true, decor = Histoire.Decor.VIDE, strict = true)
        assertTrue(pt, pt.contains("round jolly innkeeper"))             // figurant décrit
        assertTrue(pt, pt.contains("EMPTY decor of this place") && pt.startsWith("IMPORTANT: each character appears ONLY ONCE"))
        val decor = Histoire.promptDecor(sc, sc.plans[0].lieu, vertical = true)
        assertTrue(decor, decor.contains("NO character") && decor.contains("a snowy Gaulish village at dusk"))
        assertEquals("Exactly 2 characters in the picture: Bluet, Vercingérix — each one shown ONCE; no duplicates, no extra characters. ",
            Histoire.effectif(listOf("Bluet", "Vercingérix")))
        val consigne = Histoire.consigne(persos, 45)
        assertTrue(consigne.contains("Bluet : a small cheerful spirit") && consigne.contains("Leda"))
        assertNotEquals(0, Histoire.nbPlans(45))
    }

    @Test fun pisteAudio() {
        val stereo = byteArrayOf(10, 0, 30, 0, -1, -1, 1, 0)                // (10, 30), (-1, 1)
        assertEquals(listOf<Short>(20, 0), MontagePro.pcmMono(stereo, 2).toList())
        val s = ShortArray(240) { (it * 10).toShort() }
        val r = MontagePro.reechantillonner(s, 24_000, 48_000)
        assertEquals(480, r.size)
        assertEquals(5, r[1].toInt())                                       // interpolé entre 0 et 10
        assertEquals(s.toList(), MontagePro.reechantillonner(s, 24_000, 24_000).toList())
    }

    @Test fun histoireReconnueDansTaPhrase() {
        val dd = "Créer une histoire avec vercingerux et bluet : Épisode 1 : La Terre et les Racines 0-3s (Accroche) : Gros plan sur les mains de " +
            "Vercingétorix plongeant dans la terre, puis il la tend à Bluet. « Tu sais ce que tu tiens là, Bluet ? » 3-20s : Bluet répond naïvement : " +
            "« De la boue, père ? » (Texte à l'écran : Épisode 2 demain)."
        assertEquals(2, Personnages.cites(persos, dd).size)              // « vercingerux » (faute de frappe) reconnu
        assertTrue(Histoire.demandee(dd, 2))
        val dd2 = "utilise les personnage vercingérix et bluet pour créé une vidéo histoire Tik Tok: Épisode 1 : La Terre et les Racines " +
            "0-3s (Accroche): Gros plan sur les mains de Vercingétorix plongeant dans la terre, puis il la tend à Bluet. < Tu sais ce que tu tiens là,bluet ?"
        assertEquals(2, Personnages.cites(persos, dd2).size)
        assertTrue(Histoire.demandee(dd2, 2))
        assertTrue(Histoire.demandee("fais un court-métrage : « Bonjour ! » dit le chat", 0))
        assertFalse(Histoire.demandee("une vidéo sur l'histoire de France et le patrimoine", 0))
        assertFalse(Histoire.demandee("une vidéo TikTok avec Bluet pour Noël", 1))
        assertTrue(Histoire.demandee("Bluet dit « Bonjour » et Vercingérix répond « Salut toi »", 2))
    }

    @Test fun texteALEcranEtAnimation() {
        val sc = Histoire.lire("""{"plans": [
            {"lieu": "foret", "visuel": "Bluet and Vercingérix at a campfire", "personnages": ["Bluet", "Vercingérix"], "parle": "Vercingérix",
             "replique": "On la défend parce que c'est la nôtre.", "ton": "grave", "ecran": "« Épisode 2 demain »"}]}""", persos)!!
        assertEquals("Épisode 2 demain", sc.plans[0].ecran)
        val a = Histoire.promptAnimation(sc.plans[0])
        assertTrue(a, a.contains("Vercingérix is talking to Bluet") && a.contains("mouth opening and closing") && a.contains("Bluet listening"))
        assertTrue(a, a.contains("Keep exactly the same characters"))
    }

    @Test fun clipEtireSansImageFigee() {
        // Clip IA de 5 s (80 images à 16 i/s) : durée naturelle → 150 trames à 30 i/s, dans l'ordre.
        val naturel = Montage.ordreTrames(80, 16.0, null)
        assertEquals(80, naturel.size); assertEquals(150, naturel.sumOf { it.second })
        // Réplique de 5,5 s : léger ralenti, toujours dans l'ordre.
        val ralenti = Montage.ordreTrames(80, 16.0, 5_500L)
        assertEquals((0 until 80).toList(), ralenti.map { it.first }.distinct())
        assertTrue(ralenti.zipWithNext().all { (a, b) -> b.first >= a.first })
        assertEquals(165.0, ralenti.sumOf { it.second }.toDouble(), 3.0)
        // Réplique de 9 s : aller-retour ralenti — le personnage bouge jusqu'au bout, sans saut d'image.
        val allerRetour = Montage.ordreTrames(80, 16.0, 9_000L)
        val ordre = allerRetour.map { it.first }
        assertTrue(ordre.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b) == 1 })
        assertTrue(ordre.indexOf(79) in 1 until ordre.size - 1 && ordre.last() < 79)
        assertEquals(270.0, allerRetour.sumOf { it.second }.toDouble(), 3.0)
    }

    @Test fun barreDeProgression() {
        assertEquals(3 to 9, Montage.avancement("Vidéo 1/2 : 🎨 Plan 3/9 de ton histoire…"))
        assertEquals(2 to 6, Montage.avancement("🎥 Animation IA du plan 2/6 (Hugging Face)…"))
        assertNull(Montage.avancement("✍️ Découpage de ton histoire en plans…"))
        assertNull(Montage.avancement("ratio 16/9"))
    }

    private val decoupageCouple: String by lazy { javaClass.classLoader!!.getResource("decoupage_couple.txt")!!.readText() }

    @Test fun decoupageSuiviALaLettre() {
        // Le découpage de Dd (8 scènes, 17 plans, 40 s) : chaque plan, avec SA durée, sa scène et son décor.
        val ecrits = Histoire.decoupage(decoupageCouple)!!
        assertEquals((1..17).toList(), ecrits.map { it.numero })
        assertEquals(0.0, ecrits.first().debutS, 0.0); assertEquals(2.0, ecrits.first().finS, 0.0)
        assertEquals(40.0, ecrits.last().finS, 0.0)
        assertEquals(3.0, ecrits[1].dureeS, 0.0)                              // Plan 2 : 2 à 5 s
        assertTrue(ecrits.all { it.dureeS in 1.9..3.1 })
        assertTrue(ecrits[0].scene.contains("LA CUISINE") && ecrits[0].decor.contains("meubles verts"))
        assertTrue(ecrits[4].decor.contains("chien noir et blanc"))           // ligne de décor après un saut de ligne
        assertTrue(ecrits[1].texte.contains("lève immédiatement ses deux mains") && ecrits[1].texte.contains("Animation indispensable"))
        assertTrue(ecrits[12].texte.contains("veste marron") && ecrits[12].texte.contains("porte bleue"))   // plan 13 (lignes collées)
        assertTrue(ecrits[16].texte.contains("Fondu progressif vers le noir"))
        assertTrue(ecrits.none { it.aDesRepliques })                         // aucune réplique écrite : rien à faire dire
        assertTrue(ecrits[14].texte.contains("« chut »"))                       // un geste entre guillemets n'est pas une réplique
        // Un découpage = toujours un film fidèle, même sans personnage enregistré cité.
        assertTrue(Histoire.demandee(decoupageCouple, 0))
        // Autre forme : minutage en tête de ligne, avec réplique entre guillemets.
        val court = Histoire.decoupage("Épisode 1\n0-3s (Accroche) : Gros plan sur les mains. « Tu sais ce que tu tiens là ? »\n3-6s : Bluet répond : « De la boue ? »\n6-9 s : Ils rient.")!!
        assertEquals(3, court.size); assertEquals(6.0, court[2].debutS, 0.0); assertTrue(court[0].aDesRepliques && court[0].texte.startsWith("Accroche"))
        assertNull(Histoire.decoupage("Fais une vidéo sur la cuisine avec un plan large puis un gros plan."))
    }

    @Test fun scenarioFideleSansRienInventer() {
        val ecrits = Histoire.decoupage(decoupageCouple)!!
        val plans = (1..17).joinToString(",") { n ->
            """{"n": $n, "lieu": "${if (n <= 2) "cuisine" else "salon"}", "visuel": "Emma and David, shot $n", "animation": "she turns around quickly and frowns",
               "personnages": ["David"], "parle": "Emma", "replique": "Réplique inventée $n", "ton": "", "action": false}"""
        }
        val json = """{"titre": "Couple", "legende": "#couple", "style": "3D", "musique": "playful romantic comedy score, pizzicato strings",
            "lieux": {"cuisine": "green kitchen"}, "figurants": {"Emma": "young woman, long wavy blond hair, blue eyes"}, "voix": {}, "plans": [$plans]}"""
        val persos = listOf(Personnages.Personnage(nom = "David", description = "man with glasses", origine = "", image = "", reference = ""))
        val sc = Histoire.lireFidele(json, persos, ecrits)!!
        assertEquals(17, sc.plans.size)
        assertTrue(sc.plans.all { it.replique.isBlank() && it.parle.isBlank() })   // réplique inventée par l'IA : retirée
        assertTrue(sc.plans.all { it.fixe })
        assertEquals(3_000L, Histoire.dureePlan(sc.plans[1], null))                  // durée exacte du plan 2
        assertEquals(2_000L, Histoire.dureePlan(sc.plans[0], null))
        assertEquals("playful romantic comedy score, pizzicato strings", sc.musique)
        assertTrue(Histoire.promptAnimation(sc.plans[0]).startsWith("Animate this exact image: she turns around quickly and frowns."))
        assertEquals(listOf("Emma"), Histoire.figurantsRecurrents(sc))             // la femme : fiche dessinée une fois
        assertTrue(Histoire.promptFiche(sc, "Emma", true).contains("long wavy blond hair"))
        assertTrue(Histoire.prompt(sc, sc.plans[0], persos, true, Histoire.Decor.AUCUN, figurantsAvecReference = setOf("Emma")).contains("must look EXACTLY the same"))
        // Moins de 80 % des plans traduits : nouvel essai.
        val troncature = json.replace(Regex(""",\s*\{"n": 1[0-7][^}]*\}"""), "")
        assertNull(Histoire.lireFidele(troncature, persos, ecrits))
        // Plans numérotés dans le désordre : chacun retrouve son numéro.
        val consigne = Histoire.consigneFidele(persos, 17, avecRepliques = false)
        assertTrue(consigne.contains("EXACTEMENT 17 plans") && consigne.contains("restent VIDES partout"))
    }

    @Test fun clipDePlanFixeEtire() {
        val p = Histoire.Plan("cuisine", "x", emptyList(), "", "", "", true, 3.0, fixe = true)
        assertEquals(3_000L, Histoire.dureePlan(p, null))
        assertEquals(4_300L, Histoire.dureePlan(p, 4_000L))                          // réplique écrite plus longue : allongé
    }
}
