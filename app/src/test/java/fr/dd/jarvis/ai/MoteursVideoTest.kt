package fr.dd.jarvis.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MoteursVideoTest {
    private val tous = setOf(MoteursVideo.HF, MoteursVideo.NVIDIA)

    @Test fun ordreEtRelais() {
        // Tout est prêt : la plus belle animation d'abord.
        assertEquals(listOf("wan14b", "ltx23", "cosmos", "ltxfast"), MoteursVideo.aEssayer(tous, emptyMap(), 1_000).map { it.id })
        // Seulement Hugging Face configuré : ses trois Spaces.
        assertEquals(listOf("wan14b", "ltx23", "ltxfast"), MoteursVideo.aEssayer(setOf(MoteursVideo.HF), emptyMap(), 1_000).map { it.id })
        // Quota Hugging Face épuisé sur tous les comptes : les autres réserves prennent le relais.
        assertEquals(listOf("cosmos"), MoteursVideo.aEssayer(tous - MoteursVideo.HF, emptyMap(), 1_000).map { it.id })
        // Un Space en panne (lui seul, jusqu'à 5 000) et plus aucune clé NVIDIA libre.
        val pauses = mapOf("wan14b" to 5_000L)
        assertEquals(listOf("ltx23", "ltxfast"), MoteursVideo.aEssayer(tous - MoteursVideo.NVIDIA, pauses, 1_000).map { it.id })
        assertEquals(4, MoteursVideo.aEssayer(tous, pauses, 6_000).size)   // panne terminée
    }

    @Test fun formatDesCles() {
        assertNull(MoteursVideo.formatCle(MoteursVideo.NVIDIA, "nvapi-" + "a".repeat(40)))
        assertTrue(MoteursVideo.formatCle(MoteursVideo.NVIDIA, "sk-" + "a".repeat(40))!!.contains("nvapi-"))
        assertTrue(MoteursVideo.formatCle(MoteursVideo.NVIDIA, "nvapi-abc")!!.contains("incomplète"))
        assertTrue(MoteursVideo.formatCle(MoteursVideo.NVIDIA, "nvapi-" + "a".repeat(20) + " b") != null)
    }

    @Test fun natureDesRefus() {
        assertEquals("cle", MoteursVideo.nature(401, "NVIDIA Cosmos (401) : Unauthorized"))
        assertEquals("cle", MoteursVideo.nature(0, "jeton Hugging Face refusé"))
        assertEquals("quota", MoteursVideo.nature(429, "quota GPU gratuit épuisé pour ce compte"))
        assertEquals("quota", MoteursVideo.nature(0, "You have exceeded your free ZeroGPU quota (120s requested vs. 84s left)"))
        assertEquals("quota", MoteursVideo.nature(402, "payment required"))
        assertEquals("contenu", MoteursVideo.nature(422, "input rejected by safety screening"))
        assertEquals("panne", MoteursVideo.nature(500, "LTX-2.3 : CUDA out of memory"))
        assertEquals("panne", MoteursVideo.nature(0, "timeout"))
        assertTrue(MoteursVideo.transitoire("Wan 2.2 14B (Hugging Face): stream was reset: INTERNAL_ERROR"))
        assertFalse(MoteursVideo.transitoire("quota GPU gratuit épuisé"))
        assertEquals(10 * 60_000L, MoteursVideo.pauseQuota(MoteursVideo.NVIDIA, "rate limit exceeded"))
        assertEquals(12 * 3_600_000L, MoteursVideo.pauseQuota(MoteursVideo.NVIDIA, "quota"))
    }

    @Test fun nvidiaCosmos() {
        assertEquals(97, MoteursVideo.imagesCosmos(4))
        assertEquals(25, MoteursVideo.imagesCosmos(1))
        assertEquals(121, MoteursVideo.imagesCosmos(10))
        assertTrue((1..10).all { (MoteursVideo.imagesCosmos(it) - 1) % 4 == 0 })
        val c = MoteursVideo.corpsCosmos("QUJD", "the strawberry waves", 3, vertical = true)
        assertEquals("image2video", c.getString("model_mode"))
        assertEquals("data:image/jpeg;base64,QUJD", c.getString("input_reference"))
        assertEquals("720_9_16", c.getString("resolution")); assertEquals(73, c.getInt("num_frames")); assertEquals(24, c.getInt("fps"))
        assertEquals("the strawberry waves", c.getString("prompt"))
        assertFalse(MoteursVideo.corpsCosmos("QUJD", "x", 3, vertical = false, avecPrompt = false).has("prompt"))
        assertEquals("720_16_9", MoteursVideo.corpsCosmos("QUJD", "x", 3, vertical = false).getString("resolution"))
        val mp4 = "fake-mp4-bytes".toByteArray()
        val b64 = java.util.Base64.getEncoder().encodeToString(mp4)
        assertArrayEquals(mp4, MoteursVideo.videoCosmos(JSONObject().put("b64_video", b64)))
        assertArrayEquals(mp4, MoteursVideo.videoCosmos(JSONObject().put("artifacts", JSONArray().put(JSONObject().put("b64_video", b64)))))
        assertNull(MoteursVideo.videoCosmos(JSONObject().put("status", "ok")))
    }

    @Test fun erreursLisibles() {
        assertEquals("invalid key", MoteursVideo.erreurJson("{\"error\":{\"code\":\"1001\",\"message\":\"invalid key\"}}"))
        assertEquals("Not Found", MoteursVideo.erreurJson("{\"detail\":\"Not Found\"}"))
        assertEquals("plain text", MoteursVideo.erreurJson("plain   text"))
    }

    @Test fun dimensionsLtx() {
        assertEquals(1024 to 1536, MoteursVideo.dimensionsLtx23(true))
        val (w, h) = MoteursVideo.dimensionsLtxFast(true)
        assertTrue(w % 32 == 0 && h % 32 == 0 && h <= 1280 && kotlin.math.abs(w.toDouble() / h - 9.0 / 16) < 0.01)
    }
}
