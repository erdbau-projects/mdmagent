package com.erdbau.mdmagent

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * "Controlla subito i profili" (1.5.8+): la pagina di gestione scrive
 * {id: ora} in richieste/profilo.json quando un comando deve arrivare in
 * fretta (es. apertura del Play Store). Il tablet guarda quel file ogni
 * POLL_AWAKE_MS mentre il kiosk è acceso e, se c'è una richiesta nuova per
 * lui, riscarica subito i profili firmati invece di aspettare i 30 minuti.
 * Il file NON contiene comandi: solo "ricontrolla"; quello che conta resta
 * nei profili firmati. Richiesta con ETag: le risposte 304 non pesano sui
 * limiti dell'API GitHub.
 */
internal object ProfileRequestPoller {
    private const val TAG = "ProfileRequest"
    private const val URL_REQ =
        "https://api.github.com/repos/erdbau-projects/mdmagent/contents/richieste/profilo.json?ref=main"
    private const val PREFS = "profile_requests"
    private const val KEY_LAST = "lastAnswered"

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var etag: String? = null

    fun pollAsync(context: Context, onRequest: () -> Unit) {
        if (BuildConfig.GITHUB_STATUS_TOKEN.isBlank()) return
        val ctx = context.applicationContext
        executor.execute {
            try { poll(ctx, onRequest) } catch (e: Exception) { Log.w(TAG, "Controllo richieste fallito: ${e.message}") }
        }
    }

    private fun poll(ctx: Context, onRequest: () -> Unit) {
        val c = URL(URL_REQ).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 15_000
        c.setRequestProperty("Authorization", "Bearer ${BuildConfig.GITHUB_STATUS_TOKEN}")
        c.setRequestProperty("Accept", "application/vnd.github.raw")
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        etag?.let { c.setRequestProperty("If-None-Match", it) }
        try {
            when (c.responseCode) {
                304 -> return
                404 -> { etag = null; return }
                200 -> {
                    etag = c.getHeaderField("ETag")
                    val json = JSONObject(c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
                    val req = json.optString(StatusReporter.deviceId(ctx))
                    val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    if (req.isNotEmpty() && req > prefs.getString(KEY_LAST, "")!!) {
                        prefs.edit().putString(KEY_LAST, req).apply()
                        Log.i(TAG, "Richiesta delle $req: ricontrollo i profili")
                        Handler(Looper.getMainLooper()).post(onRequest)
                    }
                }
                else -> Log.w(TAG, "Controllo richieste: HTTP ${c.responseCode}")
            }
        } finally {
            c.disconnect()
        }
    }
}
