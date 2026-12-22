package com.erdbau.mdmagent

import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Riporta periodicamente lo stato di questo tablet (seriale, versione del
 * DPC, quali app della flotta risultano installate) in un file dedicato del
 * repo GitHub (status/<seriale>.json) — così non serve più affidarsi alla
 * memoria/alla lista Play per sapere chi ha cosa: basta guardare il repo.
 *
 * ATTENZIONE SICUREZZA (scelta consapevole, non una svista): il repo è
 * pubblico (vedi SelfUpdater) e questa classe ci scrive dentro, quindi porta
 * con sé un token GitHub con permesso di scrittura — imbustato nell'APK, e
 * come ogni segreto nell'APK è recuperabile decompilando (stessa nota già
 * fatta per ADMIN_EXIT_PIN in MainActivity). Chiunque lo estraesse da UN
 * tablet potrebbe scrivere ovunque nel repo, compreso latest.json che
 * SelfUpdater scarica e installa come Device Owner su tutta la flotta: in
 * pratica, compromissione di un tablet -> rischio di compromissione di tutti.
 * Mitigazione minima adottata: il token va creato come "fine-grained PAT"
 * limitato A QUESTO SOLO REPO con permesso "Contents: Read and write" (mai
 * un classic PAT con scope repo su tutto l'account) — vedi
 * app/github_status.properties.example. Non elimina il rischio sopra
 * descritto, lo riduce solo al singolo repo invece che all'intero account.
 */
object StatusReporter {

    private const val TAG = "StatusReporter"

    private const val REPO = "erdbau-projects/mdmagent"
    private const val API_BASE = "https://api.github.com/repos/$REPO/contents"

    // Un check-in alla volta: due PUT in parallelo sullo stesso file fanno
    // fallire il secondo con HTTP 409 (sha non più attuale), visto dal vivo.
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "StatusReporter") }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingContext: Context? = null
    private val delayedReport = Runnable { pendingContext?.let { reportStatus(it) } }

    /**
     * Check-in poco dopo un cambiamento (app installata/rimossa, profilo
     * cambiato): più cambiamenti ravvicinati diventano un solo check-in.
     */
    @Volatile private var failedRetries = 0

    fun reportStatusSoon(context: Context, delayMs: Long = 20_000) {
        pendingContext = context.applicationContext
        mainHandler.removeCallbacks(delayedReport)
        mainHandler.postDelayed(delayedReport, delayMs)
    }

    fun reportStatus(context: Context) {
        val appContext = context.applicationContext
        if (BuildConfig.GITHUB_STATUS_TOKEN.isBlank()) {
            // Build senza app/github_status.properties (es. macchina di un
            // altro sviluppatore, o build debug): salta silenziosamente,
            // stesso spirito di keystore.properties assente per la firma.
            Log.i(TAG, "Nessun token di status configurato, salto il check-in")
            return
        }
        executor.execute {
            try {
                val serial = getSerial(appContext)
                val body = buildStatusJson(appContext, serial)
                publish("status/$serial.json", body, "status: check-in $serial")
                Log.i(TAG, "Check-in di stato inviato per $serial")
                failedRetries = 0
            } catch (e: Exception) {
                // Come SelfUpdater: un fallimento qui (rete assente, API
                // GitHub irraggiungibile, ecc.) non deve mai bloccare il
                // kiosk, solo un log.
                Log.w(TAG, "Check-in di stato fallito (non bloccante): ${e.message}")
                // Si riprova tra 5 minuti (al massimo 6 volte di fila) invece di
                // aspettare il controllo delle 6 ore.
                if (failedRetries < 6) {
                    failedRetries++
                    reportStatusSoon(appContext, 5 * 60_000L)
                }
            }
        }
    }

    /**
     * Build.getSerial() richiederebbe normalmente il permesso runtime
     * READ_PHONE_STATE, ma le app Device Owner ne sono esentate dal sistema
     * (accesso concesso senza dialog) — coerente col fatto che questa classe
     * va invocata solo a Device Owner già confermato (vedi MainActivity).
     */
    /** Id del tablet usato in status/ e nei profili (vedi ProfileManager). */
    internal fun deviceId(context: Context): String = getSerial(context.applicationContext)

    // L'identificativo dei tablet è da sempre ANDROID_ID (Build.getSerial()
    // falliva per mancanza di READ_PHONE_STATE). Dalla 1.5.0 il permesso c'è
    // (SimInfo): l'id resta BLOCCATO su ANDROID_ID per non cambiare identità ai
    // tablet; il seriale vero viaggia a parte nel campo "serialeHW".
    private fun getSerial(context: Context): String =
        android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
            ?: "sconosciuto"

    private fun buildStatusJson(context: Context, serial: String): JSONObject {
        val pm = context.packageManager
        val ownInfo = pm.getPackageInfo(context.packageName, 0)
        val ownVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ownInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION") ownInfo.versionCode.toLong()
        }

        val apps = JSONObject()
        for (pkg in trackedPackageNames(context)) {
            val entry = JSONObject()
            try {
                val info = pm.getPackageInfo(pkg, 0)
                entry.put("installed", true)
                entry.put("versionName", info.versionName ?: "")
            } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
                entry.put("installed", false)
            }
            apps.put(pkg, entry)
        }

        return JSONObject().apply {
            put("serial", serial)
            put("model", Build.MODEL)
            put("dpcVersionCode", ownVersionCode)
            put("dpcVersionName", ownInfo.versionName ?: "")
            put("lastCheckIn", isoTimestampNow())
            put("profilo", ProfileManager.cachedProfileId(context) ?: "integrato")
            // Impostazioni del reparto ricevute e stato reale (posizione, Bluetooth...).
            put("impostazioni", ProfileManager.cachedSettings(context) ?: JSONObject())
            put("stato", DevicePolicies.state(context))
            // 1.5.9: ultima volta che il tablet era acceso alle 03:00 (NightBeacon)
            put("ultimaNotte", NightBeacon.last(context) ?: JSONObject.NULL)
            // Lingua di sistema del tablet (ITA/DEU/ENG per la pagina di gestione).
            try {
                val loc = android.content.res.Resources.getSystem().configuration.locales[0]
                put("lingua", loc.toLanguageTag())
                put("linguaIso3", loc.isO3Language.uppercase(Locale.ROOT))
            } catch (e: Exception) { /* non bloccante */ }
            // Repo pubblico: seriale e SIM (numero, ICCID) viaggiano CIFRATI, li legge solo la VM.
            SimInfo.hardwareSerial(context)
                ?.let { LocationReporter.encryptForVm(JSONObject().put("serialeHW", it).toString()) }
                ?.let { put("serialeCifrato", it) }
            val sims = SimInfo.sims(context)
            put("simCifrate", JSONArray().apply {
                for (i in 0 until sims.length()) LocationReporter.encryptForVm(sims.getJSONObject(i).toString())?.let { put(it) }
            })
            // Solo con "inviaPosizione" nel profilo, e cifrata (vedi LocationReporter).
            LocationReporter.encryptedLocation(context)?.let { put("posizioneCifrata", it) }
            put("apps", apps)
        }
    }

    /** Unione dei package tracciati: le app installate a mano (launcher_apps.json) e quelle spinte in silenzio (managed_apps.json). */
    private fun trackedPackageNames(context: Context): List<String> {
        val names = LinkedHashSet<String>()
        // Con un profilo in cache contano le sue app (più quelle installate in
        // silenzio): la lista integrata launcher_apps.json serve solo finché
        // il tablet non ha mai ricevuto un profilo (prima riportava anche app
        // tolte dal profilo, es. OsmAnd, come "mancanti").
        val profile = ProfileManager.cachedApps(context)
        val assets = if (profile != null) listOf("managed_apps.json") else listOf("launcher_apps.json", "managed_apps.json")
        for (assetName in assets) {
            try {
                val json = context.assets.open(assetName).bufferedReader().use { it.readText() }
                val array = JSONArray(json)
                for (i in 0 until array.length()) {
                    val pkg = array.getJSONObject(i).optString("packageName")
                    if (pkg.isNotBlank() && pkg != "com.esempio.app") names.add(pkg)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Impossibile leggere $assetName per la lista app da tracciare", e)
            }
        }
        profile?.forEach { names.add(it.packageName) }
        return names.toList()
    }

    private fun isoTimestampNow(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    /**
     * Solo la posizione (cifrata), a intervalli scelti nel profilo
     * (intervalloPosizione, vedi LocationScheduler). Va in posizioni/<id>.json,
     * NON in status/: così non fa partire le notifiche su GitHub Actions.
     */
    fun reportLocation(context: Context) {
        val appContext = context.applicationContext
        if (BuildConfig.GITHUB_STATUS_TOKEN.isBlank()) return
        executor.execute {
            try {
                val enc = LocationReporter.encryptedLocation(appContext) ?: return@execute
                val id = getSerial(appContext)
                val body = JSONObject().apply {
                    put("t", isoTimestampNow())
                    put("posizioneCifrata", enc)
                }
                publish("posizioni/$id.json", body, "posizione $id")
                Log.i(TAG, "Posizione inviata per $id")
            } catch (e: Exception) {
                Log.w(TAG, "Invio posizione fallito (non bloccante): ${e.message}")
            }
        }
    }

    /** GET per l'eventuale sha esistente, poi PUT (create o update) — Contents API di GitHub. */
    private fun publish(path: String, body: JSONObject, message: String) {
        val url = "$API_BASE/$path"
        val content = Base64.encodeToString(body.toString(2).toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        // Se nel frattempo il file è cambiato, o GitHub risponde con uno sha non
        // ancora aggiornato (409/422, succede con molte scritture nel repo), si
        // rilegge lo sha e si riprova con attese crescenti (1.5.4: prima erano
        // 2 tentativi immediati, poi si aspettavano 6 ore).
        val waits = longArrayOf(2_000, 4_000, 8_000, 15_000)
        for (attempt in 1..waits.size + 1) {
            val existingSha = fetchExistingSha(url)
            val payload = JSONObject().apply {
                put("message", message)
                put("content", content)
                if (existingSha != null) put("sha", existingSha)
            }
            val connection = openConnection(url, "PUT")
            try {
                connection.doOutput = true
                connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val responseCode = connection.responseCode
                if (responseCode in 200..299) return
                if (responseCode !in setOf(409, 422) || attempt > waits.size) {
                    throw IOException("PUT $path fallito: HTTP $responseCode")
                }
                Log.i(TAG, "Check-in: conflitto $responseCode, riprovo tra ${waits[attempt - 1] / 1000} s")
            } finally {
                connection.disconnect()
            }
            Thread.sleep(waits[attempt - 1])
        }
    }

    private fun fetchExistingSha(url: String): String? {
        val connection = openConnection(url, "GET")
        return try {
            when (connection.responseCode) {
                200 -> {
                    val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    json.optString("sha").ifBlank { null }
                }
                404 -> null // File non ancora creato per questo seriale: prima pubblicazione.
                else -> throw IOException("GET status esistente fallito: HTTP ${connection.responseCode}")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String, method: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 20_000
        connection.readTimeout = 20_000
        connection.setRequestProperty("Authorization", "Bearer ${BuildConfig.GITHUB_STATUS_TOKEN}")
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        connection.setRequestProperty("Cache-Control", "no-cache")
        connection.useCaches = false
        if (method == "PUT") connection.setRequestProperty("Content-Type", "application/json")
        return connection
    }
}
