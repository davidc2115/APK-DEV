package fr.dd.jarvis.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import fr.dd.jarvis.JarvisApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * KAGGLE : GPU gratuit (≈ 30 h par semaine et par compte vérifié par téléphone), par l'API officielle des notebooks.
 *
 * JARVIS envoie un script Python (les images des plans et leurs consignes y sont incluses) dans un notebook privé
 * « jarvis-video » du compte, avec le GPU (T4) et Internet activés ; le notebook télécharge LTX-Video 0.9.5 (Lightricks,
 * licence ouverte), anime chaque plan et range les clips dans sa sortie, que JARVIS récupère.
 *
 * Plus lent que Hugging Face (le modèle se charge à chaque lancement, quelques minutes, puis 2 à 5 min par plan) : il
 * sert donc par LOTS — tous les plans restants d'une histoire en un seul lancement — quand les moteurs rapides n'ont
 * plus de quota. Plusieurs comptes : chacun sa clé, à tour de rôle (Kaggle n'autorise qu'un compte par personne).
 */
object Kaggle {
    private const val API = "https://api.kaggle.com/v1/kernels.KernelsApiService/"
    const val SLUG = "jarvis-video"
    const val MODELE = "Lightricks/LTX-Video-0.9.5"
    /** Plans par lancement (la taille du script reste raisonnable). */
    const val PAR_LOT = 10
    /**
     * File d'attente GPU au-delà de laquelle on la considère bloquée (souci connu côté Kaggle : une version reste
     * « Queued » pour de bon) : le notebook est renvoyé une fois, puis abandonné.
     */
    const val FILE_MAX_MIN = 15

    /** Que faire d'une session encore en file après [minutes] : attendre, la renvoyer (une fois) ou abandonner. */
    internal fun decisionFile(minutes: Long, dejaRelance: Boolean): String = when {
        minutes < FILE_MAX_MIN -> "attendre"
        !dejaRelance -> "relancer"
        else -> "abandonner"
    }

    /** [utilisateur] vide : jeton d'API récent (« KGAT_… »), le nom est demandé à Kaggle (voir [utilisateur]). */
    data class Identifiants(val utilisateur: String, val cle: String)
    data class Plan(val id: Int, val image: File, val prompt: String, val secondes: Int)

    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS).build()
    private val JSON = "application/json".toMediaType()
    /** Un lancement à la fois (un seul notebook « jarvis-video » par compte). */
    private val verrou = Mutex()

    // ------------------------------------------------------------------ clé

    private val CLE = Regex("^[0-9a-fA-F]{32}$")
    private val UTILISATEUR = Regex("^[A-Za-z0-9_.-]{2,40}$")

    /** Jeton d'API récent (« Generate New Token » : KGAT_…), utilisable seul. */
    private fun estJeton(s: String) = s.startsWith("KGAT_", ignoreCase = true) && s.length >= 20 && Regex("^[A-Za-z0-9_.-]+$").matches(s)
    private fun estCle(s: String) = CLE.matches(s) || estJeton(s)

    /**
     * Identifiants Kaggle : le jeton « KGAT_… » seul (Settings › API › Generate New Token), le contenu de kaggle.json,
     * « utilisateur:clé » ou « utilisateur clé ». null si illisible.
     */
    fun identifiants(texte: String): Identifiants? {
        val t = texte.trim().trim('"', '\'', '`')
        if (t.startsWith("{")) return runCatching { JSONObject(t) }.getOrNull()?.let { o ->
            val u = o.optString("username").trim(); val k = o.optString("key").trim()
            when { UTILISATEUR.matches(u) && estCle(k) -> Identifiants(u, k); estJeton(k) -> Identifiants("", k); else -> null }
        }
        val parts = t.split(Regex("[\\s:;,|=\"']+")).filter { it.isNotBlank() && !it.equals("KAGGLE_API_TOKEN", true) && !it.equals("export", true) }
        if (parts.size == 1) return if (estJeton(parts[0])) Identifiants("", parts[0]) else null
        if (parts.size != 2) return parts.firstOrNull { estJeton(it) }?.let { Identifiants("", it) }
        val (u, k) = if (estCle(parts[0]) && !estCle(parts[1])) parts[1] to parts[0] else parts[0] to parts[1]
        return when { UTILISATEUR.matches(u) && estCle(k) -> Identifiants(u, k); estJeton(k) -> Identifiants("", k); else -> null }
    }

    /** Ce qui ne va pas dans une clé Kaggle collée (null si elle est bonne). */
    fun diagnostic(texte: String): String? = when {
        identifiants(texte) != null -> null
        CLE.matches(texte.trim()) -> "Il manque ton nom d'utilisateur Kaggle devant cette ancienne clé : « nom_utilisateur:clé » (ou génère plutôt un jeton KGAT_… : Settings › API › Generate New Token)."
        else -> "Colle le jeton « KGAT_… » (kaggle.com › Settings › API › Generate New Token), ou le contenu du fichier kaggle.json."
    }

    private fun autorisation(id: Identifiants) = if (!CLE.matches(id.cle)) "Bearer ${id.cle}"
        else "Basic " + java.util.Base64.getEncoder().encodeToString("${id.utilisateur}:${id.cle}".toByteArray())

    private val noms = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Le nom d'utilisateur d'un jeton KGAT_…, demandé à Kaggle une fois (il sert à nommer le notebook). */
    internal suspend fun utilisateur(id: Identifiants): String {
        if (id.utilisateur.isNotBlank()) return id.utilisateur
        noms[id.cle]?.let { return it }
        val rep = withContext(Dispatchers.IO) {
            val req = Request.Builder().url("https://api.kaggle.com/v1/security.OAuthService/IntrospectToken").header("Authorization", "Bearer ${id.cle}")
                .header("User-Agent", "kaggle-api/v1.7.0").post(JSONObject().put("token", id.cle).toString().toRequestBody(JSON)).build()
            http.newCall(req).execute().use { r -> r.code to r.body?.string().orEmpty() }
        }
        val o = runCatching { JSONObject(rep.second) }.getOrNull()
        val u = o?.optString("username").orEmpty()
        if (rep.first !in 200..299 || o?.optBoolean("active", true) == false || u.isBlank())
            throw ApiException(401, "Kaggle : jeton refusé ou expiré (${rep.first}) — génère-en un nouveau (Settings › API › Generate New Token)")
        noms[id.cle] = u
        return u
    }

    /** Durée Kaggle (« 151.500s ») en secondes. */
    internal fun secondesDe(s: String?): Double? = s?.trim()?.removeSuffix("s")?.toDoubleOrNull()

    /** « 12 h 05 » */
    internal fun heures(secondes: Double): String { val m = (secondes / 60).toLong().coerceAtLeast(0); return "${m / 60} h ${"%02d".format(m % 60)}" }

    /** État en direct d'un compte : nom, GPU restant cette semaine (vérifie aussi que la clé est acceptée). */
    suspend fun etat(id0: Identifiants): String {
        val id = id0.copy(utilisateur = utilisateur(id0))
        val r = appel(id, "GetAcceleratorQuotaStatistics", JSONObject())
        val g = r.optJSONObject("gpuQuota")
        val total = secondesDe(g?.optString("totalTimeAllowed"))
        val pris = (secondesDe(g?.optString("timeUsed")) ?: 0.0) + (secondesDe(g?.optString("timeReserved")) ?: 0.0)
        val renouvele = runCatching { java.time.Instant.parse(r.optString("quotaRefreshTime")) }.getOrNull()?.let {
            java.time.format.DateTimeFormatter.ofPattern("EEEE d MMM HH:mm", java.util.Locale.FRENCH).withZone(java.time.ZoneId.systemDefault()).format(it) }
        return "✅ compte « ${id.utilisateur} » — " + when {
            total == null -> "clé acceptée"
            total <= 0.0 -> "pas de GPU sur ce compte : vérifie ton numéro de téléphone sur kaggle.com"
            else -> "${heures(total - pris)} de GPU restantes sur ${heures(total)}" + (renouvele?.let { " (renouvelé $it)" } ?: "")
        }
    }

    // ------------------------------------------------------------------ script du notebook

    /** Images d'un clip LTX (24 i/s) : 8k + 1, de 49 (2 s) à 241 (10 s, scène longue des séries). */
    internal fun images(secondes: Int): Int = ((secondes.coerceIn(2, 10) * 24) / 8) * 8 + 1

    /** Script Python du notebook : [plans] = (id, image JPEG en base64, consigne anglaise, nombre d'images). */
    internal fun script(plans: List<Triple<Int, String, Pair<String, Int>>>, vertical: Boolean, jeton: String): String {
        val donnees = JSONArray(plans.map { (id, b64, pr) -> JSONObject().put("id", id).put("image", b64).put("prompt", pr.first.take(1200)).put("images", pr.second) })
        val paquet = java.util.Base64.getEncoder().encodeToString(donnees.toString().toByteArray())
        return """
# JARVIS : animation de plans (LTX-Video, Lightricks) sur le GPU gratuit de Kaggle. Script généré par l'appli JARVIS.
import base64, io, json, os, subprocess, sys, time, traceback
JETON = "$jeton"
MODELE = "$MODELE"
VERTICAL = ${if (vertical) "True" else "False"}
PLANS = json.loads(base64.b64decode("$paquet").decode("utf-8"))
NEG = "worst quality, inconsistent motion, blurry, jittery, distorted, deformed face, extra limbs, morphing, melting body, warped shapes, motion blur smear, text, watermark"
OUT = "/kaggle/working"
resultat = {"jeton": JETON, "ok": [], "erreurs": {}}
def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)
def ecrire():
    with open(os.path.join(OUT, "resultat.json"), "w") as f:
        json.dump(resultat, f)
ecrire()
def installer():
    # diffusers déjà présent avec LTX ? (vérifié dans un autre processus : un module importé ici ne serait pas mis à jour)
    deja = subprocess.run([sys.executable, "-c", "from diffusers import LTXConditionPipeline"], capture_output=True).returncode == 0
    subprocess.run([sys.executable, "-m", "pip", "install", "-q", "imageio", "imageio-ffmpeg", "sentencepiece"], capture_output=True)
    if deja:
        log("diffusers déjà installé avec LTX")
        return
    erreur = ""
    for paquet in ("diffusers>=0.33,<0.36", "diffusers"):
        r = subprocess.run([sys.executable, "-m", "pip", "install", "-q", "-U", paquet], capture_output=True, text=True)
        if r.returncode == 0:
            log("installé :", paquet)
            return
        erreur = (r.stderr or r.stdout or "").strip()
        log("pip", paquet, "a échoué :", erreur[-600:])
    if any(m in erreur for m in ("Could not resolve", "Temporary failure in name resolution", "Network is unreachable", "No address associated", "ConnectionError")):
        raise RuntimeError("Internet coupé dans le notebook : vérifie ton numéro de téléphone sur kaggle.com (Settings › Phone verification)")
    raise RuntimeError("installation de diffusers impossible : " + (erreur.splitlines()[-1] if erreur else "erreur inconnue")[:300])
try:
    installer()
    import torch
    # T4 (avant Ampere) : l'attention économe en mémoire de PyTorch ne prend pas le bf16, qui retombe sur le calcul
    # naïf (matrice complète : ~9 Gio pour 5 s de vidéo -> CUDA out of memory). On la fait donc en fp16 sur ces cartes.
    if torch.cuda.is_available() and torch.cuda.get_device_capability(0)[0] < 8:
        _sdpa = torch.nn.functional.scaled_dot_product_attention
        def _demi(x):
            return x.half() if torch.is_tensor(x) and x.dtype == torch.bfloat16 else x
        def _sdpa_t4(*a, **kw):
            ref = a[0] if a else kw.get("query")
            if torch.is_tensor(ref) and ref.is_cuda and ref.dtype == torch.bfloat16:
                return _sdpa(*[_demi(x) for x in a], **{k: _demi(v) for k, v in kw.items()}).to(torch.bfloat16)
            return _sdpa(*a, **kw)
        torch.nn.functional.scaled_dot_product_attention = _sdpa_t4
        log("attention fp16 (GPU sans bf16 rapide)")
    from PIL import Image
    from diffusers import LTXConditionPipeline
    from diffusers.pipelines.ltx.pipeline_ltx_condition import LTXVideoCondition
    from diffusers.utils import export_to_video
    nb = torch.cuda.device_count()
    log("GPU :", nb, torch.cuda.get_device_name(0) if nb else "aucun")
    if nb == 0:
        try:
            smi = subprocess.run(["nvidia-smi", "-L"], capture_output=True, text=True, timeout=20)
            vu = (smi.stdout or smi.stderr or "").strip().splitlines()[0][:120] if (smi.stdout or smi.stderr) else "rien"
        except Exception as e:
            vu = "nvidia-smi absent"
        raise RuntimeError("la session Kaggle n'a pas de GPU (nvidia-smi : %s ; torch %s, CUDA %s ; CUDA_VISIBLE_DEVICES=%s). "
                           "Ouvre le notebook « jarvis-video » sur kaggle.com (Your Work › Code), panneau Session options › Accelerator : "
                           "choisis « GPU T4 x2 » et enregistre (Save Version)"
                           % (vu, torch.__version__, torch.version.cuda, os.environ.get("CUDA_VISIBLE_DEVICES", "-")))
    pipe = None
    if nb >= 2:
        try:
            pipe = LTXConditionPipeline.from_pretrained(MODELE, torch_dtype=torch.bfloat16, device_map="balanced")
        except Exception as e:
            log("répartition sur 2 GPU impossible :", e)
            pipe = None
    if pipe is None:
        pipe = LTXConditionPipeline.from_pretrained(MODELE, torch_dtype=torch.bfloat16)
        pipe.enable_model_cpu_offload()
    pipe.vae.enable_tiling()
    pipe.vae.use_framewise_decoding = True    # décodage par tranches de 16 images (sinon plusieurs Gio d'un coup)
    l, h = (480, 832) if VERTICAL else (832, 480)
    def generer(img, p, n):
        cond = LTXVideoCondition(image=img, frame_index=0)
        return pipe(conditions=[cond], prompt=p["prompt"], negative_prompt=NEG, width=l, height=h, num_frames=n,
                    num_inference_steps=30, guidance_scale=3.0, decode_timestep=0.05, image_cond_noise_scale=0.025,
                    generator=torch.Generator().manual_seed(1000 + int(p["id"]))).frames[0]
    for p in PLANS:
        try:
            t0 = time.time()
            img = Image.open(io.BytesIO(base64.b64decode(p["image"]))).convert("RGB")
            r = l / h
            w0, h0 = img.size
            if w0 / h0 > r:
                nw = int(h0 * r); img = img.crop(((w0 - nw) // 2, 0, (w0 - nw) // 2 + nw, h0))
            else:
                nh = int(w0 / r); img = img.crop((0, (h0 - nh) // 2, w0, (h0 - nh) // 2 + nh))
            img = img.resize((l, h))
            # Mémoire GPU insuffisante : on réessaie avec un clip plus court (32 images de moins, 65 au minimum) plutôt que d'abandonner.
            n = int(p["images"])
            while True:
                try:
                    frames = generer(img, p, n)
                    break
                except torch.cuda.OutOfMemoryError:
                    torch.cuda.empty_cache()
                    if n <= 65:
                        raise
                    n = max(65, n - 32)
                    log("plan", p["id"], ": mémoire GPU insuffisante, nouvel essai avec", n, "images")
            export_to_video(frames, os.path.join(OUT, "plan_%d.mp4" % int(p["id"])), fps=24)
            resultat["ok"].append(int(p["id"]))
            log("plan", p["id"], "fait en", int(time.time() - t0), "s (", n, "images)")
        except Exception as e:
            traceback.print_exc()
            resultat["erreurs"][str(p["id"])] = str(e)[:300]
        torch.cuda.empty_cache()
        ecrire()
except Exception as e:
    traceback.print_exc()
    resultat["fatal"] = str(e)[:500]
    ecrire()
""".trimStart()
    }

    // ------------------------------------------------------------------ API

    private suspend fun appel(id: Identifiants, methode: String, corps: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(API + methode).header("Authorization", autorisation(id)).header("User-Agent", "kaggle-api/v1.7.0")
            .post(corps.toString().toRequestBody(JSON)).build()
        http.newCall(req).execute().use { r ->
            val b = r.body?.string().orEmpty()
            val o = runCatching { JSONObject(b) }.getOrNull()
            val code = o?.optInt("code", 0) ?: 0
            if (!r.isSuccessful || code >= 400) {
                val c = if (!r.isSuccessful) r.code else code
                val msg = MoteursVideo.erreurJson(b).take(220)
                throw ApiException(c, "Kaggle ($c) : " + if (c == 401 || c == 403) "clé Kaggle refusée ($msg)" else msg)
            }
            o ?: JSONObject()
        }
    }

    private suspend fun telecharger(url: String): ByteArray = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw ApiException(r.code, "Kaggle : sortie illisible (${r.code})")
            r.body?.bytes() ?: ByteArray(0)
        }
    }

    /** L'image en JPEG réduit (832 px au plus), en base64. */
    private fun imageB64(f: File): String {
        val b = BitmapFactory.decodeFile(f.absolutePath) ?: return java.util.Base64.getEncoder().encodeToString(f.readBytes())
        val k = 832.0 / maxOf(b.width, b.height)
        val r = if (k < 1) Bitmap.createScaledBitmap(b, (b.width * k).toInt(), (b.height * k).toInt(), true) else b
        val o = ByteArrayOutputStream()
        r.compress(Bitmap.CompressFormat.JPEG, 82, o)
        if (r !== b) r.recycle()
        b.recycle()
        return java.util.Base64.getEncoder().encodeToString(o.toByteArray())
    }

    /** Slug réel du notebook d'après la réponse de SaveKernel (« /code/utilisateur/slug » ou « utilisateur/slug »). */
    internal fun slugDe(ref: String?, defaut: String = SLUG): String =
        ref?.trim()?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() && it != "null" } ?: defaut

    /**
     * Supprime le notebook [slug] : c'est le seul moyen, par l'API, d'arrêter ses versions restées en file ou en cours
     * (sinon une file bloquée finit parfois par démarrer des heures plus tard et consomme le quota GPU pour rien).
     */
    private suspend fun supprimer(id: Identifiants, slug: String): Boolean = runCatching {
        appel(id, "DeleteKernel", JSONObject().put("userName", id.utilisateur).put("kernelSlug", slug)); true
    }.getOrDefault(false)

    /** Une session d'un essai abandonné est encore en file ou en cours : on l'arrête avant d'en lancer une nouvelle. */
    private suspend fun nettoyer(id: Identifiants) {
        for (slug in listOf(SLUG, "$SLUG-2")) {
            val s = runCatching { appel(id, "GetKernelSessionStatus", JSONObject().put("userName", id.utilisateur).put("kernelSlug", slug)) }.getOrNull() ?: continue
            val st = s.optString("status").uppercase()
            if (st.isBlank() || st.contains("QUEUED") || st.contains("RUNNING")) { if (supprimer(id, slug)) delay(10_000) }
        }
    }

    /** Envoi, avec un autre nom si « jarvis-video » est encore réservé (notebook supprimé il y a peu). */
    private suspend fun pousserOuAutreNom(id: Identifiants, corps: JSONObject): String = try { pousser(id, corps) }
        catch (e: ApiException) {
            if (e.code == 401 || e.code == 403 || e.code == 429) throw e
            pousser(id, JSONObject(corps.toString()).put("slug", "${id.utilisateur}/$SLUG-2").put("newTitle", "$SLUG-2"))
        }

    /** Envoie le notebook (nouvelle version, lancée aussitôt) ; rend son slug réel. */
    private suspend fun pousser(id: Identifiants, corps: JSONObject): String {
        val rep = appel(id, "SaveKernel", corps)
        rep.optString("error").takeIf { it.isNotBlank() && it != "null" }?.let { err ->
            val c = when {
                Regex("(?i)phone|verif").containsMatchIn(err) -> 403
                Regex("(?i)quota|limit|exceed").containsMatchIn(err) -> 429
                else -> 500
            }
            throw ApiException(c, "Kaggle : " + if (c == 403) "vérifie ton numéro de téléphone sur kaggle.com (obligatoire pour le GPU et Internet) — $err" else err)
        }
        return slugDe(rep.optString("ref"))
    }

    /** Fin du journal du notebook (texte lisible), pour expliquer un échec. */
    internal fun finJournal(log: String?, max: Int = 260): String {
        if (log.isNullOrBlank()) return ""
        val texte = runCatching {
            val a = JSONArray(log)
            (0 until a.length()).joinToString("") { a.optJSONObject(it)?.optString("data").orEmpty() }
        }.getOrDefault(log)
        return texte.lines().map { it.trim() }.filter { it.isNotBlank() }.takeLast(4).joinToString(" | ").takeLast(max)
    }

    /**
     * Anime [plans] sur le compte [id] (lots de [PAR_LOT]) ; clips mp4 par id de plan. [suivi] reçoit l'avancement.
     * Quota GPU de la semaine épuisé : ApiException 429.
     */
    suspend fun animer(id0: Identifiants, plans: List<Plan>, vertical: Boolean, suivi: (String) -> Unit = {}): Map<Int, ByteArray> = verrou.withLock {
        val id = id0.copy(utilisateur = utilisateur(id0))
        val out = LinkedHashMap<Int, ByteArray>()
        nettoyer(id)
        for ((k, lot) in plans.chunked(PAR_LOT).withIndex()) {
            val jeton = java.util.UUID.randomUUID().toString()
            val texte = script(lot.map { Triple(it.id, imageB64(it.image), it.prompt to images(it.secondes)) }, vertical, jeton)
            val etiquette = if (plans.size > PAR_LOT) " (lot ${k + 1}/${(plans.size + PAR_LOT - 1) / PAR_LOT})" else ""
            suivi("Kaggle : envoi de ${lot.size} plan${if (lot.size > 1) "s" else ""}$etiquette…")
            val corps = JSONObject().put("slug", "${id.utilisateur}/$SLUG").put("newTitle", SLUG).put("text", texte)
                .put("language", "python").put("kernelType", "script").put("isPrivate", true).put("enableGpu", true).put("enableTpu", false)
                .put("enableInternet", true).put("machineShape", "NvidiaTeslaT4").put("dockerImagePinningType", "latest").put("datasetDataSources", JSONArray()).put("kernelDataSources", JSONArray())
                .put("competitionDataSources", JSONArray()).put("modelDataSources", JSONArray()).put("categoryIds", JSONArray())
            var slug = pousserOuAutreNom(id, corps)
            // Attente : file d'attente GPU (souvent quelques minutes), chargement du modèle, puis 2 à 5 min par plan.
            // La durée d'exécution n'est comptée qu'une fois la session démarrée. Une file bloquée (souci connu chez Kaggle) :
            // le notebook est supprimé puis recréé une fois (un simple renvoi restait coincé derrière l'ancienne version),
            // puis abandonné — et supprimé, pour qu'il ne démarre pas des heures plus tard en consommant le quota.
            val debut = System.currentTimeMillis()
            var debutFile = debut
            var demarre = 0L
            var relance = false
            delay(30_000)
            var fini = false
            while (true) {
                val maintenant = System.currentTimeMillis()
                // Temps d'exécution : ~7 min par clip de 5 s (une scène de 10 s compte double).
                if (demarre > 0 && maintenant > demarre + (20 + lot.sumOf { maxOf(7, it.secondes * 7 / 5) }) * 60_000L) {
                    supprimer(id, slug)
                    throw ApiException(503, "Kaggle : notebook trop long (plus de ${(maintenant - demarre) / 60_000} min d'exécution)")
                }
                if (demarre == 0L) when (decisionFile((maintenant - debutFile) / 60_000, relance)) {
                    "relancer" -> {
                        relance = true
                        suivi("Kaggle : file bloquée depuis $FILE_MAX_MIN min, nouveau notebook$etiquette…")
                        supprimer(id, slug)
                        delay(15_000)
                        slug = runCatching { pousserOuAutreNom(id, corps) }.getOrNull() ?: slug
                        debutFile = System.currentTimeMillis()
                        delay(30_000)
                        continue
                    }
                    "abandonner" -> {
                        supprimer(id, slug)
                        throw ApiException(503, "Kaggle : GPU en file d'attente depuis ${(maintenant - debut) / 60_000} min, " +
                            "file bloquée côté Kaggle (même avec un nouveau notebook) — réessaie plus tard")
                    }
                }
                val essai = runCatching { appel(id, "GetKernelSessionStatus", JSONObject().put("userName", id.utilisateur).put("kernelSlug", slug)) }
                essai.exceptionOrNull()?.let { e -> if (e is ApiException && (e.code == 401 || e.code == 403)) throw e }
                val s = essai.getOrNull()
                if (s == null) { delay(20_000); continue }
                val statut = s.optString("status").uppercase()
                // Seul RUNNING compte comme démarrage (un COMPLETE peut encore être celui de la version précédente).
                if (demarre == 0L && statut.contains("RUNNING")) demarre = System.currentTimeMillis()
                val minutes = (System.currentTimeMillis() - (if (demarre > 0) demarre else debut)) / 60_000
                when {
                    // Juste après un renvoi, l'ancienne version bloquée peut apparaître annulée : ce n'est pas un échec.
                    statut.contains("CANCEL") && relance && System.currentTimeMillis() - debutFile < 3 * 60_000L -> {}
                    statut.contains("ERROR") || statut.contains("CANCEL") -> {
                        val sortie = runCatching { appel(id, "ListKernelSessionOutput", JSONObject().put("userName", id.utilisateur).put("kernelSlug", slug)) }.getOrNull()
                        val raison = (s.optString("failureMessage").takeIf { it.isNotBlank() && it != "null" } ?: "") + finJournal(sortie?.optString("log")).let { if (it.isBlank()) "" else " — $it" }
                        throw ApiException(if (Regex("(?i)quota|exceed").containsMatchIn(raison)) 429 else 500, "Kaggle : le notebook a échoué${if (raison.isBlank()) "" else " ($raison)"}")
                    }
                    statut.contains("COMPLETE") -> {
                        val sortie = appel(id, "ListKernelSessionOutput", JSONObject().put("userName", id.utilisateur).put("kernelSlug", slug))
                        val fichiers = sortie.optJSONArray("files") ?: JSONArray()
                        val liens = (0 until fichiers.length()).mapNotNull { fichiers.optJSONObject(it) }.associate { it.optString("fileName") to it.optString("url") }
                        val resultat = liens["resultat.json"]?.let { runCatching { JSONObject(String(telecharger(it))) }.getOrNull() }
                        if (resultat == null || resultat.optString("jeton") != jeton) { delay(20_000); continue }   // encore l'ancienne version du notebook
                        resultat.optString("fatal").takeIf { it.isNotBlank() }?.let { f ->
                            throw ApiException(if (Regex("(?i)quota|exceed").containsMatchIn(f)) 429 else 500, "Kaggle : $f")
                        }
                        for (p in lot) liens["plan_${p.id}.mp4"]?.let { u -> runCatching { telecharger(u) }.getOrNull()?.takeIf { it.size > 10_000 }?.let { out[p.id] = it } }
                        val erreurs = resultat.optJSONObject("erreurs")
                        if (out.isEmpty() && erreurs != null && erreurs.length() > 0)
                            throw ApiException(500, "Kaggle : " + erreurs.optString(erreurs.keys().next()).take(200))
                        fini = true
                    }
                    else -> suivi("Kaggle : ${if (statut.contains("RUNNING")) "animation en cours" else "en file d'attente"}$etiquette ($minutes min)…")
                }
                if (fini) break
                delay(20_000)
            }
        }
        out
    }

    /** Lot via les comptes Kaggle de JARVIS, à tour de rôle (un compte à court de quota GPU passe la main). */
    suspend fun animerLot(app: JarvisApp, plans: List<Plan>, vertical: Boolean, suivi: (String) -> Unit = {}): Map<Int, ByteArray> =
        MoteursVideo.avecCles(app, MoteursVideo.KAGGLE) { cle ->
            animer(identifiants(cle) ?: throw ApiException(401, "clé Kaggle illisible"), plans, vertical, suivi)
        }
}
