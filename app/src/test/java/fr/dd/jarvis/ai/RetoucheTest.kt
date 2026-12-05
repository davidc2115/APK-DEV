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
