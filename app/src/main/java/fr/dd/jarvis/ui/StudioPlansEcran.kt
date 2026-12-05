package fr.dd.jarvis.ui

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import fr.dd.jarvis.JarvisApp
import fr.dd.jarvis.ai.ProjetsVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Navigateur d'ordinateur annoncé au site (sa version complète, pas « télécharge l'appli »). */
private const val AGENT_ORDINATEUR = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

/** Google Flow : ouvert dans Chrome (Google refuse sa connexion dans les applis). */
private const val FLOW = "https://flow.google.com/"
/** Kling : ouvert DANS JARVIS (connexion par e-mail), le clip téléchargé arrive tout seul dans le plan. */
private const val KLING = "https://app.klingai.com/global/"

/**
 * STUDIO DES PLANS : les plans d'une histoire (ou d'un épisode) restés en image fixe s'animent avec le quota gratuit de
 * Google Flow ou de Kling — JARVIS prépare la consigne et l'image, récupère le clip, puis remonte la vidéo à l'identique.
 */
@Composable
fun StudioPlansEcran(app: JarvisApp, onFermer: () -> Unit) {
    val ctx = LocalContext.current
    val accent = LocalAccent.current
    val presse = LocalClipboardManager.current
    val portee = rememberCoroutineScope()
    var tour by remember { mutableStateOf(0) }
    var projets by remember { mutableStateOf<List<ProjetsVideo.Projet>?>(null) }
    var choisi by remember { mutableStateOf(ProjetsVideo.enAttente()?.first ?: "") }
    var message by remember { mutableStateOf("") }
    var cible by remember { mutableStateOf(-1) }
    var site by remember { mutableStateOf<Int?>(null) }
    var aSupprimer by remember { mutableStateOf(false) }
    LaunchedEffect(tour) {
        projets = withContext(Dispatchers.IO) { ProjetsVideo.liste(app) }
        if (projets?.none { it.id == choisi } == true) choisi = projets?.firstOrNull()?.id.orEmpty()
    }
    val projet = projets?.firstOrNull { it.id == choisi }

    fun importer(uri: Uri, i: Int) {
        val pr = projet ?: return
        portee.launch {
            message = withContext(Dispatchers.IO) {
                runCatching {
                    val ext = ctx.contentResolver.getType(uri)?.substringAfterLast('/') ?: "mp4"
                    ProjetsVideo.importer(app, pr.id, i, ctx.contentResolver.openInputStream(uri) ?: throw IllegalStateException("fichier illisible"), ext)
                    "✅ Clip importé pour le plan ${i + 1}."
                }.getOrElse { "❌ Import du plan ${i + 1} : ${it.message}" }
            }
            tour++
        }
    }
    val choisir = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null && cible >= 0) importer(uri, cible) }

    // ---------------------------------------------------------------- Kling dans JARVIS
    val ouvert = site
    if (projet != null && ouvert != null) {
        SiteVideo(app, KLING, projet, ouvert, onFermer = { m -> site = null; if (m.isNotBlank()) message = m; tour++ })
        return
    }

    fun copier(i: Int) {
        val pr = projet ?: return
        presse.setText(AnnotatedString(ProjetsVideo.prompt(pr.scenario.plans[i])))
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("🎬 STUDIO DES PLANS", color = accent, fontSize = 16.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                letterSpacing = 2.sp, modifier = Modifier.weight(1f))
            HudButton("↻") { tour++ }
            Spacer(Modifier.width(6.dp))
            HudButton("Fermer", onClick = onFermer)
        }
        Text("Anime toi-même les plans restés en image fixe avec le quota gratuit de Google Flow (≈ 5 clips Veo par jour) ou de Kling, " +
            "puis remonte la vidéo : mêmes voix, même musique, mêmes plans. Kling s'ouvre ici (connecte-toi par e-mail) : touche « Télécharger » " +
            "sur ta vidéo et elle arrive dans le plan. Flow s'ouvre dans Chrome (Google bloque sa connexion dans les applis) : la consigne est copiée, " +
            "l'image rangée dans ta galerie ; télécharge le clip puis « Partager → JARVIS », ou « Importer ».", color = HudDim, fontSize = 12.sp)
        if (message.isNotBlank()) Text(message, color = HudText, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))

        val l = projets
        when {
            l == null -> Text("Chargement…", color = HudDim, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
            l.isEmpty() -> Text("Aucun projet pour l'instant : les histoires et épisodes de série que JARVIS monte apparaissent ici.",
                color = HudDim, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
            else -> {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (p in l) HudButton((if (p.id == choisi) "● " else "") + p.titre.take(28), filled = p.id == choisi) { choisi = p.id; message = "" }
                }
                if (projet != null) {
                    val date = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.FRENCH).format(java.util.Date(projet.creeLe))
                    Text("${projet.titre} — $date · ${projet.plans.size} plans · ${projet.clips.size} animés par JARVIS · ${projet.imports.size} importés",
                        color = HudText, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
                    for (i in projet.plans) {
                        val p = projet.scenario.plans[i]
                        val etat = when {
                            ProjetsVideo.animeParKaggle(projet, i) -> "🎥 animé par Kaggle"
                            i in projet.imports -> "📥 clip importé"
                            i in projet.clips -> "🎥 animé par JARVIS"
                            else -> "🖼️ image fixe"
                        }
                        HudPanel(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                            Row {
                                projet.images[i]?.let { Vignette(it, Modifier.size(width = 72.dp, height = 110.dp)) {} }
                                Column(Modifier.padding(start = 10.dp).weight(1f)) {
                                    Text("Plan ${i + 1} · ${ProjetsVideo.secondes(projet, i)} s · $etat", color = HudText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                    if (p.replique.isNotBlank()) Text("${p.parle} : « ${p.replique} »", color = HudDim, fontSize = 11.sp)
                                    Text(ProjetsVideo.prompt(p).take(220), color = HudDim, fontSize = 10.sp)
                                }
                            }
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                HudButton("Kling") { copier(i); ProjetsVideo.attendre(projet.id, i); site = i }
                                HudButton("Flow") {
                                    copier(i)
                                    ProjetsVideo.attendre(projet.id, i)
                                    val enGalerie = projet.images[i]?.let { rangerImage(ctx, it, "plan_${i + 1}") } == true
                                    message = "📋 Consigne du plan ${i + 1} copiée" + (if (enGalerie) ", image rangée dans ta galerie (album JARVIS)" else "") +
                                        ". C'est toi qui lances la génération dans Flow : connecte-toi avec ton compte Google › nouveau projet › mode image vers vidéo " +
                                        "(« Frames to Video ») › ajoute l'image du plan › colle la consigne › Générer. Une fois prête : Télécharger, puis Partager › JARVIS " +
                                        "(elle va dans le plan ${i + 1}). Flow s'affiche mal ? Menu ⋮ de Chrome › « Version pour ordinateur »."
                                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(FLOW)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                }
                                HudButton("📋 Consigne") { copier(i); message = "📋 Consigne du plan ${i + 1} copiée." }
                                HudButton("🖼️ Image") {
                                    message = if (projet.images[i]?.let { rangerImage(ctx, it, "plan_${i + 1}") } == true) "🖼️ Image du plan ${i + 1} rangée dans ta galerie (Images › JARVIS)."
                                        else "❌ Image non enregistrée."
                                }
                                HudButton("📥 Importer") { cible = i; choisir.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }
                                if (i in projet.imports) HudButton(if (ProjetsVideo.animeParKaggle(projet, i)) "✖ Clip Kaggle" else "✖ Import") { ProjetsVideo.retirerImport(app, projet.id, i); tour++ }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    val nFixes = projet.fixes.size
                    HudButton("🎥 Réanimer avec Kaggle ($nFixes plan${if (nFixes > 1) "s" else ""} fixe${if (nFixes > 1) "s" else ""})",
                        filled = true, enabled = nFixes > 0) {
                        val r = ProjetsVideo.reanimer(app, projet.id)
                        message = if (r.startsWith("❌") || r.startsWith("✅")) r else r + "\nLes plans fixes partent sur le GPU gratuit de Kaggle " +
                            "(≈ ${5 + nFixes * 4} min), puis la vidéo est remontée : elle arrive en notification et dans le chat."
                    }
                    Spacer(Modifier.height(8.dp))
                    HudButton("🔁 Remonter la vidéo (${projet.imports.size} clip${if (projet.imports.size > 1) "s" else ""} importé${if (projet.imports.size > 1) "s" else ""})",
                        filled = true, enabled = projet.imports.isNotEmpty()) {
                        message = ProjetsVideo.remonter(app, projet.id) + "\nLa nouvelle vidéo arrive en notification et dans le chat."
                    }
                    Spacer(Modifier.height(8.dp))
                    HudButton("🗑️ Supprimer ce projet") { aSupprimer = true }
                }
            }
        }
    }
    if (aSupprimer && projet != null) AlertDialog(
        onDismissRequest = { aSupprimer = false },
        title = { Text("Supprimer « ${projet.titre} » ?") },
        text = { Text("Ses plans, clips et voix seront effacés (la vidéo déjà montée reste dans ta galerie).") },
        confirmButton = { TextButton(onClick = { ProjetsVideo.supprimer(app, projet.id); aSupprimer = false; choisi = ""; tour++ }) { Text("Supprimer") } },
        dismissButton = { TextButton(onClick = { aSupprimer = false }) { Text("Annuler") } },
    )
}

/** Image d'un plan dans la galerie (Images › JARVIS), pour l'envoyer à Flow ou Kling. */
private fun rangerImage(ctx: android.content.Context, f: File, nom: String): Boolean = runCatching {
    val mime = if (f.extension.lowercase() == "png") "image/png" else "image/jpeg"
    val v = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "${nom}_${System.currentTimeMillis()}.${if (mime == "image/png") "png" else "jpg"}")
        put(MediaStore.Images.Media.MIME_TYPE, mime)
        if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/JARVIS")
    }
    val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return false
    ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } } ?: return false
    true
}.getOrDefault(false)

/** Pont JavaScript : une vidéo « blob: » du site, lue en data URL. */
private class PontClip(private val surRecu: (String) -> Unit, private val surErreur: (String) -> Unit) {
    @JavascriptInterface fun recu(dataUrl: String) = surRecu(dataUrl)
    @JavascriptInterface fun erreur(m: String) = surErreur(m)
}

/**
 * Site vidéo (Kling) DANS JARVIS : la connexion reste mémorisée ; quand le site demande une image, celle du plan est
 * proposée ; le clip téléchargé est rangé dans le plan.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SiteVideo(app: JarvisApp, url: String, projet: ProjetsVideo.Projet, i: Int, onFermer: (String) -> Unit) {
    val ctx = LocalContext.current
    val accent = LocalAccent.current
    val presse = LocalClipboardManager.current
    val portee = rememberCoroutineScope()
    var web by remember { mutableStateOf<WebView?>(null) }
    var demandeFichier by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var parametres by remember { mutableStateOf<WebChromeClient.FileChooserParams?>(null) }
    var etat by remember { mutableStateOf("C'est toi qui lances la génération sur Kling : 1) connecte-toi (e-mail) ; 2) « Image to Video » ; 3) ajoute l'image " +
        "(JARVIS propose celle du plan ${i + 1}) ; 4) colle la consigne (déjà copiée, bouton 📋) ; 5) « Generate » ; 6) une fois prête, « Download » : " +
        "elle arrive toute seule dans le plan. Page incomplète ou « télécharge l'appli » : touche 🖥️ (version ordinateur).") }
    // Version ordinateur du site : la version mobile de Kling renvoie souvent vers son appli au lieu de l'éditeur.
    var ordinateur by remember { mutableStateOf(ctx.getSharedPreferences("studio_plans", android.content.Context.MODE_PRIVATE).getBoolean("ordinateur", true)) }
    val prompt = ProjetsVideo.prompt(projet.scenario.plans[i])
    LaunchedEffect(Unit) { presse.setText(AnnotatedString(prompt)) }
    BackHandler { if (web?.canGoBack() == true) web?.goBack() else onFermer("") }

    val autreFichier = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        demandeFichier?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data)); demandeFichier = null
    }

    fun garder(octets: ByteArray) {
        portee.launch {
            val m = withContext(Dispatchers.IO) {
                runCatching { ProjetsVideo.importer(app, projet.id, i, octets.inputStream()); "✅ Clip de Kling reçu pour le plan ${i + 1}." }
                    .getOrElse { "❌ Clip reçu mais pas enregistré : ${it.message}" }
            }
            if (m.startsWith("✅")) onFermer(m) else etat = m
        }
    }

    fun telecharger(lien: String, agent: String?) {
        etat = "⏬ Récupération du clip…"
        when {
            lien.startsWith("blob:") -> web?.evaluateJavascript("(function(){fetch(${org.json.JSONObject.quote(lien)}).then(function(r){return r.blob()})" +
                ".then(function(b){var f=new FileReader();f.onloadend=function(){JarvisClip.recu(f.result)};f.readAsDataURL(b)})" +
                ".catch(function(e){JarvisClip.erreur(String(e))})})()", null)
            lien.startsWith("data:") -> garder(android.util.Base64.decode(lien.substringAfter(','), android.util.Base64.DEFAULT))
            else -> portee.launch {
                val octets = withContext(Dispatchers.IO) {
                    runCatching {
                        val req = okhttp3.Request.Builder().url(lien).apply {
                            agent?.let { header("User-Agent", it) }
                            CookieManager.getInstance().getCookie(lien)?.let { header("Cookie", it) }
                        }.build()
                        okhttp3.OkHttpClient.Builder().callTimeout(5, java.util.concurrent.TimeUnit.MINUTES).build().newCall(req).execute().use { r ->
                            if (!r.isSuccessful) throw IllegalStateException("téléchargement refusé (${r.code})")
                            r.body?.bytes() ?: ByteArray(0)
                        }
                    }
                }
                octets.onSuccess { garder(it) }.onFailure { etat = "❌ ${it.message}" }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            HudButton("← Studio") { onFermer("") }
            Text("Kling · plan ${i + 1}", color = accent, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            HudButton("📋") { presse.setText(AnnotatedString(prompt)); etat = "📋 Consigne copiée : colle-la dans le champ de texte de Kling (appui long › Coller)." }
            HudButton(if (ordinateur) "🖥️ ✓" else "🖥️") {
                ordinateur = !ordinateur
                ctx.getSharedPreferences("studio_plans", android.content.Context.MODE_PRIVATE).edit().putBoolean("ordinateur", ordinateur).apply()
                web?.let { w -> w.settings.userAgentString = if (ordinateur) AGENT_ORDINATEUR else null; w.reload() }
                etat = if (ordinateur) "🖥️ Version ordinateur du site (zoome avec deux doigts)." else "📱 Version mobile du site."
            }
        }
        Text(etat, color = HudDim, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 10.dp))
        AndroidView(modifier = Modifier.fillMaxSize().padding(top = 4.dp), factory = { c ->
            WebView(c).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = true
                settings.databaseEnabled = true
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                // Fenêtres ouvertes par le site (connexion, aperçu) : dans la même vue, au lieu d'être bloquées.
                settings.javaScriptCanOpenWindowsAutomatically = true
                settings.setSupportMultipleWindows(false)
                if (ordinateur) settings.userAgentString = AGENT_ORDINATEUR
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                webViewClient = WebViewClient()
                webChromeClient = object : WebChromeClient() {
                    override fun onShowFileChooser(w: WebView?, cb: ValueCallback<Array<Uri>>?, p: FileChooserParams?): Boolean {
                        demandeFichier?.onReceiveValue(null)
                        demandeFichier = cb; parametres = p
                        return true
                    }
                }
                addJavascriptInterface(PontClip(
                    surRecu = { d -> garder(android.util.Base64.decode(d.substringAfter(','), android.util.Base64.DEFAULT)) },
                    surErreur = { m -> post { etat = "❌ Clip illisible : $m" } }), "JarvisClip")
                setDownloadListener { lien, agent, _, _, _ -> post { telecharger(lien, agent) } }
                loadUrl(url)
                web = this
            }
        })
    }

    val cb = demandeFichier
    if (cb != null) AlertDialog(
        onDismissRequest = { cb.onReceiveValue(null); demandeFichier = null },
        title = { Text("Image à envoyer à Kling") },
        text = { Text("L'image du plan ${i + 1} (le premier plan du clip), ou un autre fichier ?") },
        confirmButton = {
            TextButton(onClick = {
                val img = projet.images[i]
                val uri = img?.let { runCatching { FileProvider.getUriForFile(ctx, ctx.packageName + ".files", it) }.getOrNull() }
                cb.onReceiveValue(uri?.let { arrayOf(it) }); demandeFichier = null
            }) { Text("Image du plan") }
        },
        dismissButton = {
            TextButton(onClick = {
                val intent = parametres?.createIntent()
                if (intent != null) runCatching { autreFichier.launch(intent) }.onFailure { cb.onReceiveValue(null); demandeFichier = null }
                else { cb.onReceiveValue(null); demandeFichier = null }
            }) { Text("Autre fichier") }
        },
    )
}
