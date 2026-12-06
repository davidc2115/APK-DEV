package fr.dd.jarvis.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RetoucheTest {
    @Test fun phrasesDeRetouche() {
        assertTrue(Retouche.demandee("Recrée cette vidéo mais sans la barbe de l'homme"))
        assertTrue(Retouche.demandee("refais la vidéo à l'identique en mettant une robe rouge à la femme"))
        assertTrue(Retouche.demandee("Dans la vidéo, enlève les lunettes et change sa tenue"))
        assertTrue(Retouche.demandee("même vidéo mais avec les cheveux blonds"))
        assertTrue(Retouche.demandee("Modifie la vidéo que je t'ai envoyée : mets-lui un costume bleu"))
        // Créer une nouvelle vidéo, ou un découpage : pas une retouche.
        assertFalse(Retouche.demandee("Crée une vidéo TikTok sur une femme qui change de robe"))
        assertFalse(Retouche.demandee("refais la vidéo d'hier avec plus de musique"))
        assertFalse(Retouche.demandee("SCÈNE 1\nPlan 1 – 0 à 2 secondes\nLa femme met sa robe.\nPlan 2 – 2 à 4 secondes\nIl change de veste dans la vidéo.\nPlan 3 – 4 à 6 secondes\nFin."))
    }

    @Test fun morceauxDe37s() {
        // 89 images à 24 i/s par morceau : 3 708 ms, le dernier plus court, marge de 150 ms pour l'envoi.
        val m = Retouche.decouper(10_000L)
        assertEquals(3, m.size)
        assertEquals(0L, m[0].debutMs); assertEquals(3_708L, m[0].finMs); assertEquals(3_858L, m[0].envoiMs)
        assertEquals(7_417L, m[2].debutMs); assertEquals(10_000L, m[2].finMs); assertEquals(10_000L, m[2].envoiMs)
        assertEquals(10_000L, m.sumOf { it.dureeMs })
        // Reste de moins d'une demi-seconde : laissé de côté ; au-delà d'une minute : la première minute.
        assertEquals(1, Retouche.decouper(3_900L).size)
        assertEquals(17, Retouche.decouper(120_000L).size)
        assertEquals(60_000L, Retouche.decouper(120_000L).last().finMs)
        assertEquals(89, Math.round(m[0].dureeMs / 1000.0 * 24).toInt())   // ce que le Space recalcule : 89 images
    }

    @Test fun morceauxPlanParPlan() {
        // Plans de 0 à 4,2 s, 4,2 à 5 s, puis 5 à 12 s : aucun morceau ne mélange deux plans, 3,7 s au plus, sans trou.
        val m = Retouche.decouperScenes(12_000L, listOf(5_000L, 4_200L))
        assertEquals(listOf(0, 0, 1, 2, 2), m.map { it.scene })
        assertTrue(m.all { it.dureeMs <= Retouche.MORCEAU_MS + 1 })
        assertEquals(12_000L, m.sumOf { it.dureeMs })
        assertTrue(m.zipWithNext().all { (a, b) -> a.finMs == b.debutMs })
        assertEquals(4_200L, m[2].debutMs); assertEquals(5_000L, m[2].finMs)
        assertEquals(2_100L, m[0].dureeMs)                                    // plan de 4,2 s : deux morceaux égaux
        assertFalse(m[2].garder)
        // Plan de 0,3 s : rattaché au précédent (pas d'éclair non retouché) ; coupes collées aux bords ignorées.
        val court = Retouche.decouperScenes(6_000L, listOf(3_000L, 3_300L, 100L))
        assertEquals(listOf(0, 1), court.map { it.scene }.distinct())
        assertTrue(court.none { it.garder })
        assertEquals(listOf(0L, 3_000L), court.filter { k -> court.first { it.scene == k.scene } == k }.map { it.debutMs })
        assertTrue(Retouche.decouperScenes(400L, emptyList()).single().garder)   // vidéo minuscule : laissée d'origine
        // Le modèle rend des paquets de 8 images : de quoi couvrir tout le morceau.
        assertEquals(89, Retouche.imagesEnvoyees(3_708L))
        assertEquals(57, Retouche.imagesEnvoyees(2_100L))   // 50 images voulues → 57
        assertEquals(1, Retouche.imagesEnvoyees(10L))
        assertTrue(m.all { it.envoiMs >= it.debutMs + Retouche.imagesEnvoyees(it.dureeMs) * 1000L / 24 || it.envoiMs == 12_000L })
    }

    @Test fun changementsDePlan() {
        fun uni(argb: Int) = IntArray(32 * 18) { argb }
        val bleu = uni(0xFF2040C0.toInt()); val rouge = uni(0xFFC03020.toInt())
        val bleuBouge = IntArray(32 * 18) { if (it % 7 == 0) 0xFF2448C8.toInt() else 0xFF2040C0.toInt() }
        assertEquals(0.0, Retouche.ecart(bleu, bleu), 1e-9)
        assertTrue(Retouche.ecart(bleu, bleuBouge) < Retouche.SEUIL_COUPE)   // léger mouvement : même plan
        assertTrue(Retouche.ecart(bleu, rouge) > Retouche.SEUIL_COUPE)       // autre plan
        assertEquals(listOf(400L), Retouche.coupes(listOf(0L, 200L, 400L, 600L), listOf(bleu, bleuBouge, rouge, rouge)))
        // Deux sauts rapprochés (transition) : une seule coupe, la plus forte ; deux coupes éloignées : deux.
        val gris = uni(0xFF808080.toInt())
        assertEquals(1, Retouche.coupes(listOf(0L, 200L, 400L, 600L), listOf(bleu, bleu, rouge, gris)).size)
        assertEquals(1, Retouche.coupes(listOf(0L, 200L, 400L), listOf(bleu, rouge, gris)).size)
        assertEquals(2, Retouche.coupes(listOf(0L, 200L, 1_000L), listOf(bleu, rouge, bleu)).size)
        // Vision : plan sans personnage, visages bien visibles.
        assertEquals(false to 0, Retouche.lirePlan("PERSONNES=NON ; VISAGES=0"))
        assertEquals(true to 8, Retouche.lirePlan("PERSONNES=OUI ; VISAGES=8"))
        assertEquals(true to 5, Retouche.lirePlan(null))
        // Ancre : le plus long morceau du plan où les visages se voient le mieux.
        val ms = Retouche.decouperScenes(12_000L, listOf(4_200L, 5_000L))
        assertEquals(3, Retouche.ancre(ms, mapOf(0 to 3, 1 to 4, 2 to 9)).let { ms[it!!].scene + 1 })
        assertEquals("Remove the beard. The main characters must look exactly the same in every shot: the man: short dark hair.",
            Retouche.consigneAvecApparence("Remove the beard.", "the man: short dark hair."))
        assertEquals("Remove the beard.", Retouche.consigneAvecApparence("Remove the beard.", null))
    }

    @Test fun consigneEtDimensions() {
        assertEquals("Remove the man's beard. Keep everything else identical.", Retouche.lireConsigne("\"Remove the man's beard. Keep everything else identical.\"").first)
        val (c, refus) = Retouche.lireConsigne("REFUS: la demande déshabille quelqu'un")
        assertNull(c); assertEquals("la demande déshabille quelqu'un", refus)
        assertNull(Retouche.lireConsigne("  ").first)
        assertTrue(Retouche.consigne().contains("Keep everything else identical") && Retouche.consigne().contains("REFUS"))
        assertEquals(720 to 1280, Retouche.dimensions(1080, 1920, 1280))
        assertEquals(1280 to 720, Retouche.dimensions(1920, 1080, 1280))
        assertEquals(960 to 1280, Retouche.dimensions(1536, 2048, 1280))
    }
}
