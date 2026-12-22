package com.erdbau.mdmagent

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Segnale notturno (1.5.9+): ogni notte alle 03:00 (ora del tablet) una sveglia
 * "allow while idle" annota l'ora e prova un check-in. Se a quell'ora la rete
 * non c'è, l'ora resta salvata e parte con il check-in successivo
 * (campo "ultimaNotte" nello stato). Serve a sapere quali tablet restano accesi
 * di notte, cioè quelli che possono installare gli aggiornamenti di sistema
 * nella finestra 02:00-05:00. Un tablet spento non suona: niente "ultimaNotte".
 * In standby Android può ritardare la sveglia di qualche minuto: va bene così.
 */
internal object NightBeacon {
    private const val TAG = "NightBeacon"
    private const val PREFS = "night_beacon"
    private const val KEY_LAST = "ultima"
    const val ACTION = "com.erdbau.mdmagent.NIGHT_BEACON"
    private const val ORA = 3

    fun last(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST, null)

    /** Programma la prossima sveglia delle 03:00 (le sveglie si perdono al riavvio: si richiama all'avvio del kiosk). */
    fun schedule(context: Context) {
        val ctx = context.applicationContext
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val c = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, ORA); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 60_000) add(Calendar.DAY_OF_YEAR, 1)
        }
        val pi = PendingIntent.getBroadcast(ctx, 3, Intent(ctx, NightBeaconReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, c.timeInMillis, pi)
    }

    fun fired(context: Context) {
        val now = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_LAST, now).apply()
        Log.i(TAG, "Segnale notturno: acceso alle $now")
    }
}

class NightBeaconReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != NightBeacon.ACTION) return
        NightBeacon.fired(context)
        NightBeacon.schedule(context)
        StatusReporter.reportStatus(context)
    }
}
