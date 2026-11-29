package fr.dd.jarvis.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MontageCreatifTest {
    private val niche = "Soutien aux forces vives de la nation (pompiers, agriculteurs), défense du patrimoine français, symboles comme le phénix et le drapeau tricolore"

    @Test fun laChaineNEstImposeeQueSiLaDemandeEnParle() {
        assertFalse(MontageCreatif.lieeALaChaine("est-ce que tu peux me créer une vidéo Tik Tok avec le personnage vercingérix", niche))
        assertFalse(MontageCreatif.lieeALaChaine("une vidéo drôle sur les forces de la nature et un chat", niche))
        assertTrue(MontageCreatif.lieeALaChaine("une vidéo sur le patriotisme français avec un phénix", niche))
        assertTrue(MontageCreatif.lieeALaChaine("hommage aux pompiers volontaires", niche))
        assertTrue(MontageCreatif.lieeALaChaine("une vidéo dans mon style habituel", niche))
        assertTrue(MontageCreatif.lieeALaChaine("", niche))   // aucune phrase : la chaîne s'applique
    }

    @Test fun formatDifferentDesDernieres() {
        val recents = MontageCreatif.FORMATS.take(4)
        repeat(30) { s -> assertFalse(MontageCreatif.choisirFormat(recents, kotlin.random.Random(s)) in recents) }
        assertTrue(MontageCreatif.choisirFormat(emptyList()) in MontageCreatif.FORMATS)
    }

    @Test fun repetitionsReperees() {
        val traces = listOf(MontageCreatif.Trace("Le phénix", "bande-annonce de film épique",
            listOf("LE DERNIER ROI ?", "HISTOIRE DE FRANCE", "TU EN PENSES QUOI ?"), "La France ne meurt jamais, elle renaît toujours de ses cendres.", "FIERTÉ · FRANCE", ""))
        // Deux textes repris (accents, ponctuation et casse ignorés) : trop répétitif.
        val repris = MontageCreatif.repetitions(listOf("Histoire de France", "UN NOUVEAU TEXTE", "tu en penses quoi"), "Une voix neuve.", traces)
        assertEquals(listOf("Histoire de France", "tu en penses quoi"), repris)
        assertTrue(MontageCreatif.tropRepetitif(listOf("Histoire de France", "UN NOUVEAU TEXTE", "tu en penses quoi"), "Une voix neuve.", traces))
        // L'accroche (1er texte) reprise : trop répétitif aussi.
        assertTrue(MontageCreatif.tropRepetitif(listOf("Le dernier roi ?", "AUTRE", "ENCORE"), "Une voix neuve.", traces))
        // Même début de voix off.
        assertTrue(MontageCreatif.tropRepetitif(listOf("A", "B"), "La France ne meurt jamais, elle renaît encore", traces))
        // Tout est neuf.
        assertFalse(MontageCreatif.tropRepetitif(listOf("QUI ÉTAIT VERCINGÉRIX ?", "LE BANQUET INTERDIT", "TON PLAT GAULOIS ?"),
            "Personne n'a jamais su ce qu'il cachait sous son casque.", traces))
        val consigne = MontageCreatif.consigneHistorique(traces)
        assertTrue(consigne, consigne.contains("INTERDIT") && consigne.contains("LE DERNIER ROI ?"))
        assertEquals("", MontageCreatif.consigneHistorique(emptyList()))
    }

    @Test fun fichesDePersonnagesHorsDeLaBanque() {
        assertTrue(ImageGen.estFichePersonnage("Character design of ONE original character named Bluet: a small spirit"))
        assertTrue(ImageGen.estFichePersonnage("Character reference sheet of ONE original character named X"))
        assertFalse(ImageGen.estFichePersonnage("a majestic phoenix over Paris"))
        assertNotEquals("", MontageCreatif.normaliser("Fierté éternelle !"))
    }

    @Test fun voixJamaisCoupee() {
        assertEquals(0L, Montage.allongement(28_000, 30_000))             // la voix tient (avec 0,6 s de marge)
        assertEquals(1_600L, Montage.allongement(31_000, 30_000))         // 31 s de voix → vidéo de 31,6 s
        assertEquals(12_000L, Montage.allongement(60_000, 30_000))        // 12 s de plus au maximum
        assertEquals(0L, Montage.allongement(0, 30_000))
        assertEquals(25_600L, Montage.allongement(55_000, 30_000, maximum = 60_000))   // avatar : tout le texte est dit
    }
}
