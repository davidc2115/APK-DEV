package fr.dd.jarvis.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PartiesTest {
    // Phénix ailes déployées (comme repéré par Gemini, sur 0…1000).
    private val reponse = """{"bouche": [330, 440, 345, 480], "parties": [
        {"type": "aile", "boite": [190, 0, 500, 420], "attache": [400, 410]},
        {"type": "Ailes", "boite": [210, 580, 500, 1000], "attache": [400, 590]},
        {"type": "bonnet", "boite": [270, 440, 370, 620], "attache": [320, 470]},
        {"type": "queue", "boite": [560, 590, 720, 930], "attache": [565, 600]},
        {"type": "corps", "boite": [280, 380, 640, 640]},
        {"type": "casque", "boite": [100, 100, 200, 200], "attache": [150, 150]},
        {"type": "bras", "boite": [100, 100, 200, 200], "attache": [900, 900]}]}"""
    private val aspect = 1080f / 1920f

    @Test fun partiesLuesEtTriees() {
        val p = Parties.depuis(reponse)
        // Type inconnu (casque) et attache hors de la boîte (bras) écartés ; les ailes d'abord ; 5 au plus.
        assertEquals(listOf("aile", "aile", "queue", "corps", "chapeau"), p.map { it.type })
        assertEquals(0.41f, p[0].ax, 1e-4f); assertEquals(0.4f, p[0].ay, 1e-4f)
        assertTrue(Parties.depuis("pas de json").isEmpty())
        assertTrue(Parties.depuis("""{"bouche": null, "parties": []}""").isEmpty())
    }

    @Test fun lesAilesBattentEnsembleEtLeCorpsResteEnPlace() {
        val u = Parties.uniformes(Parties.depuis(reponse), aspect)
        val t = 0.25f   // sommet du battement (1 Hz)
        // Bout de l'aile gauche (x 0,05, y 0,25 depuis le haut) et de l'aile droite (x 0,95) : déplacés, dans le même sens vertical.
        val (_, gauche) = Parties.deplacement(u, 0.05f, 1f - 0.25f, t, aspect, 1f)
        val (_, droite) = Parties.deplacement(u, 0.95f, 1f - 0.27f, t, aspect, 1f)
        assertTrue("gauche $gauche", abs(gauche) > 0.02f)
        assertTrue("droite $droite", abs(droite) > 0.02f)
        assertTrue("même sens : $gauche / $droite", gauche * droite > 0f)
        // Une demi-période plus tard : dans l'autre sens.
        val (_, gaucheApres) = Parties.deplacement(u, 0.05f, 1f - 0.25f, 0.75f, aspect, 1f)
        assertTrue(gaucheApres * gauche < 0f)
        // Plus fort quand il parle.
        val (_, calme) = Parties.deplacement(u, 0.05f, 1f - 0.25f, t, aspect, 0.55f)
        assertTrue(abs(calme) < abs(gauche))
        // La tête (côté corps des attaches, hors du bonnet) : immobile, à la respiration près.
        val (tx, ty) = Parties.deplacement(u, 0.51f, 1f - 0.38f, t, aspect, 1f)
        assertTrue("tête $tx $ty", abs(tx) < 1e-3f && abs(ty) < 0.006f)
        // Loin de tout (ciel en haut à droite, neige en bas) : rien ne bouge.
        assertEquals(0f to 0f, Parties.deplacement(u, 0.95f, 1f - 0.03f, t, aspect, 1f))
        assertEquals(0f to 0f, Parties.deplacement(u, 0.2f, 1f - 0.97f, t, aspect, 1f))
    }

    @Test fun leProgrammeGraphiqueFaitLeMemeCalcul() {
        // Mêmes seuils que le calcul en Kotlin (garde-fou si l'un est modifié sans l'autre).
        for (bout in listOf("smoothstep(0.7, 1.0, max(abs(q.x), abs(q.y)))", "smoothstep(-0.05, 0.35, along)", "6.2831853 * pv.w * uG.x + d.w",
            "1.0 + pv.z * s * uG.z * wb", "-pv.z * s * uG.z * w", "texture2D(uTexSampler, clamp(p + dp, 0.0, 1.0))"))
            assertTrue(bout, Parties.FRAGMENT.contains(bout))
        assertEquals(5, Parties.MAX)
        assertEquals(5, Regex("uniform vec4 uB\\d").findAll(Parties.FRAGMENT).count())
    }
}
