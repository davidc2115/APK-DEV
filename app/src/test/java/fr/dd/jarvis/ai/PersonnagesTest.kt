package fr.dd.jarvis.ai

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonnagesTest {
    private fun p(nom: String, description: String = "an old Gaulish chief with a grey beard") =
        Personnages.Personnage(nom, description, "original", "", "/x/image.png", "/x/reference.jpg")

    @Test fun personnagesProtegesReperesEtExpliques() {
        assertEquals(listOf("Astérix", "Obélix"), Personnages.proteges("une vidéo avec le phénix et Astérix et Obélix les Gaulois"))
        assertEquals(listOf("Pikachu"), Personnages.proteges("fais danser pikachu"))
        // Mythologie, histoire, noms courants : pas protégés.
        assertTrue(Personnages.proteges("Vercingétorix, Jeanne d'Arc, Thor et Hercule, Marianne et le capitaine Nemo").isEmpty())
        val refus = Personnages.refusProteges(listOf("Astérix", "Obélix"))
        assertTrue(refus, refus.contains("Astérix et Obélix sont des personnages protégés") && refus.contains("guerriers gaulois ORIGINAUX"))
        assertTrue(Personnages.refusProteges(listOf("Mickey")).contains("ses images"))
        assertEquals("", Personnages.refusProteges(emptyList()))
    }

    @Test fun remplacementDansLesPrompts() {
        assertEquals("a phoenix next to original ancient Gaulish warriors of our own design",
            Personnages.remplacerProteges("a phoenix next to Astérix and Obélix"))
        assertEquals("original characters of our own design dancing", Personnages.remplacerProteges("Pikachu dancing"))
        assertEquals("a phoenix over Paris", Personnages.remplacerProteges("a phoenix over Paris"))
    }

    @Test fun personnagesCitesEtDecrits() {
        val l = listOf(p("Brennos"), p("Jeanne d'Arc", "a young medieval French heroine in armour"))
        assertEquals(listOf("Brennos"), Personnages.cites(l, "Une vidéo TikTok avec BRENNOS devant le phénix").map { it.nom })
        assertEquals(listOf("Jeanne d'Arc"), Personnages.cites(l, "jeanne d'arc à cheval").map { it.nom })
        assertTrue(Personnages.cites(l, "Brennosaure géant").isEmpty())   // mot entier seulement
        assertEquals("Brennos (an old Gaulish chief with a grey beard) raises his sword", Personnages.decrire("Brennos raises his sword", listOf(l[0])))
        assertEquals("jeanne-d-arc", Personnages.slug("Jeanne d'Arc"))
    }

    @Test fun selectionPourImageRetrouveLesFichesEnregistrees() {
        val bluet = p("Bluet", "a small blue bird wearing a red knitted hat")
        val vercingerix = p("Vercingérix", "an old Gaulish chief with a grey beard")
        val liste = listOf(bluet, vercingerix)
        assertEquals(listOf("Bluet"), Personnages.pourImage(liste, "Dessine Bluet dans une forêt").map { it.nom })
        // La sélection conserve l'ordre du catalogue enregistré (Bluet précède Vercingérix).
        assertEquals(listOf("Bluet", "Vercingérix"),
            Personnages.pourImage(liste, "Dessine Vercingétorix et bleuet dans la neige").map { it.nom })
        assertEquals(listOf("Bluet", "Vercingérix"),
            Personnages.pourImage(liste, "Dessine mes personnages sauvegardés").map { it.nom })
        assertEquals(listOf("Bluet"), Personnages.pourImage(listOf(bluet), "Dessine mon personnage enregistré").map { it.nom })
        assertTrue(Personnages.pourImage(liste, "Dessine un paysage de montagne").isEmpty())
    }

    @Test fun selectionExplicitePourImageEstValidee() {
        val liste = listOf(p("Bluet"), p("Brennos"))
        assertEquals(listOf("Brennos", "Bluet"),
            Personnages.pourImage(liste, "un paysage", "Brennos et Bluet").map { it.nom })
        try {
            Personnages.pourImage(liste, "un paysage", "Inconnu")
            throw AssertionError("Un nom inconnu ne doit pas être ignoré")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("Inconnu"))
        }
        try {
            Personnages.pourImage(liste, "dessine mon personnage")
            throw AssertionError("Une sélection singulière ambiguë doit demander un nom")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("Plusieurs personnages"))
        }
    }

    @Test fun nomsDeformesParLaDictee() {
        val l = listOf(p("Vercingérix"), p("Bluet"), p("Gallix"))
        // « Vercingétorix » (dicté, avec majuscule) et « bleuet » (après « et ») désignent bien ses personnages.
        assertEquals(listOf("Vercingérix", "Bluet"),
            Personnages.cites(l, "Crée-moi une vidéo TikTok de Noël avec Vercingétorix et bleuet").map { it.nom })
        assertEquals(listOf("Vercingérix", "Bluet"), Personnages.cites(l, "une vidéo avec le personnage vercingetorix et bleuet").map { it.nom })
        // Un mot courant proche, qui ne désigne pas un personnage : rien.
        assertTrue(Personnages.cites(l, "une vidéo sur les blues de Noël").isEmpty())
        assertTrue(Personnages.cites(l, "une fleur bleue dans le pré").isEmpty())
        assertEquals(2, Personnages.distance("vercingetorix", "vercingerix"))
    }

    @Test fun seulementLesImagesLibres() {
        assertTrue(Personnages.licenceLibre("pd", "Public domain"))
        assertTrue(Personnages.licenceLibre("cc0", "CC0"))
        assertTrue(Personnages.licenceLibre("", "Public domain"))
        assertFalse(Personnages.licenceLibre("cc-by-sa-4.0", "CC BY-SA 4.0"))
        assertFalse(Personnages.licenceLibre("cc-by-3.0", "CC BY 3.0"))
        val reponse = JSONObject("""{"query":{"pages":[
          {"title":"File:Statue.jpg","index":2,"imageinfo":[{"mime":"image/jpeg","width":1600,"height":1200,"thumburl":"https://t/statue.jpg","descriptionurl":"https://c/statue",
            "extmetadata":{"License":{"value":"cc-by-sa-2.0-fr"},"LicenseShortName":{"value":"CC BY-SA 2.0 fr"}}}]},
          {"title":"File:Lionel Royer - Vercingetorix.jpg","index":3,"imageinfo":[{"mime":"image/jpeg","width":2204,"height":1469,"thumburl":"https://t/royer.jpg","descriptionurl":"https://c/royer",
            "extmetadata":{"License":{"value":"pd"},"LicenseShortName":{"value":"Public domain"},"Artist":{"value":"<bdi><a href=\"x\">Lionel Royer</a></bdi>"}}}]},
          {"title":"File:Gravure.png","index":1,"imageinfo":[{"mime":"image/png","width":900,"height":1300,"thumburl":"https://t/gravure.png","descriptionurl":"https://c/gravure",
            "extmetadata":{"License":{"value":"pd"},"LicenseShortName":{"value":"Public domain"}}}]},
          {"title":"File:Minuscule.jpg","index":4,"imageinfo":[{"mime":"image/jpeg","width":120,"height":90,"thumburl":"https://t/m.jpg",
            "extmetadata":{"License":{"value":"pd"}}}]}
        ]}}""")
        val c = Personnages.candidats(reponse)
        assertEquals(listOf("Gravure", "Lionel Royer - Vercingetorix"), c.map { it.titre })   // ordre de pertinence, libres seulement
        assertEquals("Lionel Royer", c[1].auteur)
        assertEquals("https://t/royer.jpg", c[1].url)
    }

    @Test fun personnagesNeSontPlusInterditsDansLImage() {
        assertFalse(Montage.interdits("Brennos (an old Gaulish chief) raises his sword", avecPersonnages = true).contains("no people"))
        assertFalse(Montage.interdits("original ancient Gaulish warriors of our own design beside a phoenix").contains("no people"))
    }

    @Test fun designsDuCreateur() {
        val brut = """Voici : {"personnages":[
          {"nom":"Brennos","resume":"Vieux chef bougon au grand cœur","description":"an old stocky Gaulish chief with a long grey beard, bear-fur cloak, bronze torc"},
          {"nom":"Pikachu bis","resume":"copie","description":"a yellow electric mouse creature exactly like a famous one"},
          {"nom":"Sella","resume":"Jeune archère rusée","description":"a slim young Gaulish archer with auburn hair in a single plait, green wool tunic"},
          {"nom":"brennos","resume":"doublon","description":"another design with the same name as the first one"},
          {"nom":"Toto","resume":"trop vague","description":"court"}
        ]} Bonne création !"""
        val d = Personnages.lireDesigns(brut, 4)
        assertEquals(listOf("Brennos", "Sella"), d.map { it.nom })
        assertEquals(1, Personnages.lireDesigns(brut, 1).size)
        assertTrue(Personnages.lireDesigns("pas de JSON", 4).isEmpty())
    }

    @Test fun demandePreciseToujoursRespectee() {
        // Ce que la demande impose (phénix tricolore, bonnet de Noël) est dans CHAQUE design, et le décor est gardé à part.
        val brut = """{"imposes":"a majestic phoenix bird with blue, white and red plumage like the French flag, wearing a red Santa Claus hat",
          "scene":"flying above Santa Claus's sleigh in a snowy night sky",
          "personnages":[{"nom":"Flamboël","resume":"Phénix fier et protecteur","description":"3D animation style, wings wide open, proud expression"},
                         {"nom":"Tricolis","resume":"Phénix espiègle","description":"painted storybook illustration, playful wink"}]}"""
        val d = Personnages.lireDesigns(brut, 4)
        assertEquals(2, d.size)
        assertTrue(d.all { it.description.startsWith("a majestic phoenix bird with blue, white and red plumage") && it.description.contains("Santa Claus hat") })
        assertEquals("flying above Santa Claus's sleigh in a snowy night sky", d[0].scene)
        val p = Personnages.prompt(d[0].nom, d[0].description, d[0].scene)
        assertTrue(p, p.contains("phoenix") && p.contains("above Santa Claus's sleigh") && !p.contains("standing") && !p.contains("costume"))
        assertTrue(Personnages.prompt("X", "a fox").contains("plain light neutral background"))
    }

    @Test fun controleDesDesigns() {
        assertEquals(setOf(1, 3), Personnages.lireControle("""{"trop_proches":[1],"hors_demande":[3]}"""))
        assertTrue(Personnages.lireControle("rien").isEmpty())
    }

    @Test fun personnageDesigneParSonEspece() {
        val phenix = Personnages.Personnage("Flamboël", "a majestic phoenix bird with blue, white and red plumage like the French flag, wearing a red Santa Claus hat",
            "original", "", "/x/i.png", "/x/r.jpg", resume = "Phénix fier et protecteur")
        val chef = Personnages.Personnage("Brennos", "an old stocky Gaulish chief with a long grey beard", "original", "", "/x/b.png", "/x/b.jpg")
        assertEquals("phoenix", Personnages.espece(phenix))
        assertEquals("chief", Personnages.espece(chef))
        // « the phoenix » dans un plan désigne le phénix demandé ; un renne ou le Père Noël, non.
        assertEquals(listOf("Flamboël"), Personnages.duPlan(listOf(phenix, chef), "The phoenix soars above Santa's sleigh at night").map { it.nom })
        assertTrue(Personnages.duPlan(listOf(phenix), "A snowy village at night, reindeers and Santa Claus").isEmpty())
        assertEquals(listOf("Brennos"), Personnages.duPlan(listOf(phenix, chef), "Brennos raises his torch").map { it.nom })
        // L'espèce est remplacée par le personnage décrit (sinon le modèle dessine « un » phénix quelconque).
        val v = Personnages.decrire("The phoenix soars above Santa's sleigh", listOf(phenix))
        assertTrue(v, v.startsWith("Flamboël (a majestic phoenix bird with blue, white and red plumage") && v.endsWith("soars above Santa's sleigh"))
    }

    @Test fun texteDeLAvatar() {
        assertEquals("Salut à tous ! Joyeux Noël, et prenez soin de vous.",
            Personnages.texteCite("Fais dire à Bluet, en avatar face caméra : « Salut à tous ! Joyeux Noël, et prenez soin de vous. »"))
        assertEquals("Bonjour la France", Personnages.texteCite("fais parler Flamboël : \"Bonjour la France\""))
        assertEquals("", Personnages.texteCite("fais parler Flamboël"))
        // ≈ 2,3 mots par seconde : 23 mots → 11 s ; jamais moins de 6 s.
        assertEquals(11, Personnages.dureeAvatar((1..23).joinToString(" ") { "mot" }))
        assertEquals(6, Personnages.dureeAvatar("Coucou !"))
    }
}
