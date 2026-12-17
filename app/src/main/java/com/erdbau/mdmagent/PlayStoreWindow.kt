package com.erdbau.mdmagent

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * "Apri Play Store per aggiornare" dalla pagina di gestione (1.5.8+).
 *
 * L'amministratore apre il Play Store su UN tablet per qualche minuto, per
 * esempio quando un'app (RENTRI) pretende un aggiornamento e il tablet non se
 * lo scarica da solo. Il comando viaggia nei profili FIRMATI:
 *     "tabletImpostazioni": { "<id>": { "playStoreFino": "2026-12-17T08:10:00Z" } }
 * Finché l'ora non è passata il Play Store entra nella whitelist del kiosk e
 * compare come icona; alla scadenza il kiosk lo toglie e torna in primo piano.
 * Un orario oltre MAX_MS da adesso viene ignorato (limite di sicurezza).
 */
internal object PlayStoreWindow {
    const val PKG = "com.android.vending"
    private const val MAX_MS = 60 * 60_000L

    /** Scadenza in ms se la finestra è aperta adesso, altrimenti 0. */
    fun untilMs(settings: JSONObject?): Long {
        val s = settings?.optString("playStoreFino").orEmpty()
        if (s.isBlank()) return 0
        return try {
            val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            val t = f.parse(s)?.time ?: return 0
            val now = System.currentTimeMillis()
            if (t > now && t - now <= MAX_MS) t else 0
        } catch (e: Exception) { 0 }
    }

    /** "08:10" (ora locale del tablet). */
    fun label(ms: Long): String = SimpleDateFormat("HH:mm", Locale.ITALY).format(ms)
}
