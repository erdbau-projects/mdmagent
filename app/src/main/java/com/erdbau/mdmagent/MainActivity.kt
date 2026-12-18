package com.erdbau.mdmagent

import android.app.ActivityManager
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.app.admin.SystemUpdatePolicy
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import java.lang.ref.WeakReference

/** Un'app installata manualmente da Play Store, mostrata come icona nel launcher del kiosk. */
internal data class LauncherApp(val packageName: String, val displayName: String,
                                 val permissions: List<String> = emptyList())

/**
 * Activity di ingresso, e anche il "launcher" del kiosk: mostra una griglia
 * di pulsanti per le app installate manualmente (assets/launcher_apps.json),
 * e blocca il device in Lock Task Mode su quell'insieme di app.
 *
 * Prevede una via di uscita per manutenzione: 7 tap ravvicinati sullo stato
 * a schermo aprono un prompt PIN; con il PIN corretto si esce dal lock task
 * (stopLockTask()) senza rimuovere lo stato di Device Owner, e si riabilita
 * temporaneamente la gestione account (per poter aggiornare/installare app
 * da Play Store), per poi rientrare in kiosk mode dal pulsante dedicato.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var dpm: DevicePolicyManager
    private lateinit var adminComponent: ComponentName

    /** true mentre siamo intenzionalmente fuori dal kiosk per manutenzione. */
    private var maintenanceMode = false

    private var tapCount = 0
    private var firstTapTimestamp = 0L

    /**
     * Ricontrolla periodicamente l'aggiornamento del DPC mentre il kiosk resta
     * acceso e in uso (vedi SelfUpdater.PERIODIC_CHECK_INTERVAL_MS): senza
     * questo, un tablet lasciato acceso e mai riavviato non vedrebbe mai un
     * nuovo aggiornamento, perché SelfUpdater viene altrimenti invocato solo
     * all'avvio (onCreate/boot).
     */
    private val updateCheckHandler = Handler(Looper.getMainLooper())
    private val periodicUpdateCheck = object : Runnable {
        override fun run() {
            SelfUpdater.checkAndUpdate(this@MainActivity)
            // Stesso ritmo dell'auto-update: ogni ricontrollo periodico è
            // anche un check-in di stato, così il file status/<seriale>.json
            // nel repo resta aggiornato per tutta la vita del kiosk, non solo
            // all'avvio.
            StatusReporter.reportStatus(this@MainActivity)
            updateCheckHandler.postDelayed(this, SelfUpdater.PERIODIC_CHECK_INTERVAL_MS)
        }
    }

    /**
     * Profili ricontrollati ogni PROFILE_CHECK_INTERVAL_MS (molto più spesso
     * dell'auto-update): dopo "Pubblica" nella pagina di gestione un tablet
     * acceso cambia griglia entro mezz'ora. Il file è di ~2 KB.
     */
    // "Chiedi posizione adesso": controllo frequente finché il kiosk è acceso.
    private val periodicLocationRequestCheck = object : Runnable {
        override fun run() {
            LocationRequestPoller.pollAsync(this@MainActivity)
            // 1.5.8: "ricontrolla subito i profili" (es. Play Store aperto dalla pagina di gestione)
            ProfileRequestPoller.pollAsync(this@MainActivity) { current?.get()?.refreshProfile() }
            updateCheckHandler.postDelayed(this, LocationRequestPoller.POLL_AWAKE_MS)
        }
    }

    // Scadenza del Play Store aperto a tempo: lo toglie dalla whitelist (Android chiude
    // da solo i task non più ammessi) e riporta in primo piano il kiosk.
    private val playStoreExpiry = Runnable {
        if (maintenanceMode || isFinishing || isDestroyed) return@Runnable
        Log.i(TAG, "Play Store: tempo scaduto, torno al kiosk")
        enterKioskMode()
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        StatusReporter.reportStatusSoon(this)
    }

    private val periodicProfileCheck = object : Runnable {
        override fun run() {
            refreshProfile()
            LocationScheduler.ensure(this@MainActivity)
            // Riapplica le impostazioni (es. Bluetooth spento a mano, volume abbassato).
            if (!maintenanceMode && ::dpm.isInitialized && dpm.isDeviceOwnerApp(packageName)) {
                DevicePolicies.apply(this@MainActivity, dpm, adminComponent,
                    loadLauncherApps().filter { isInstalled(it.packageName) }, ProfileManager.cachedSettings(this@MainActivity))
            }
            updateCheckHandler.postDelayed(this, PROFILE_CHECK_INTERVAL_MS)
        }
    }

    /**
     * Riascolta l'esito delle installazioni silenziose (SilentAppInstaller)
     * e, se un'app appena installata è tra quelle del launcher, ricostruisce
     * subito la griglia — senza serve riavviare l'app per vederla comparire.
     */
    private val installStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            if (status == PackageInstaller.STATUS_SUCCESS) {
                val pkg = intent.getStringExtra(SilentAppInstaller.EXTRA_PACKAGE_NAME)
                Log.i(TAG, "Installazione silenziosa completata ($pkg), aggiorno la griglia")
                if (!maintenanceMode) enterKioskMode()
            }
        }
    }

    /**
     * App installate o rimosse da fuori (Play Store, anche da remoto dal sito
     * play.google.com): se riguardano il profilo del tablet, ricostruisce
     * subito kiosk e griglia, senza aspettare il riavvio dell'app. Gli
     * aggiornamenti di un'app già presente (EXTRA_REPLACING) non cambiano la
     * griglia e vengono ignorati.
     */
    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val pkg = intent.data?.schemeSpecificPart ?: return
            if (loadLauncherApps().none { it.packageName == pkg }) return
            val update = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            // Check-in poco dopo ogni installazione, rimozione o AGGIORNAMENTO
            // di un'app del profilo, anche in manutenzione: la pagina di
            // gestione vede subito le versioni nuove (più aggiornamenti
            // ravvicinati, es. "Aggiorna tutto", diventano un solo check-in).
            StatusReporter.reportStatusSoon(this@MainActivity)
            // La griglia cambia solo per installazioni/rimozioni, e non in manutenzione.
            if (!update && !maintenanceMode) {
                Log.i(TAG, "App del profilo ${intent.action?.substringAfterLast('.')}: $pkg, aggiorno la griglia")
                enterKioskMode()
            }
        }
    }

    /**
     * Aggiorna l'indicatore batteria in alto a destra. ACTION_BATTERY_CHANGED
     * è una sticky broadcast: registrarsi consegna subito lo stato corrente,
     * poi il sistema la reinvia da solo ad ogni variazione — non serve
     * pollare.
     */
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) return
            val percent = level * 100 / scale
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val icon = if (isCharging) "⚡" else "🔋"
            findViewById<TextView>(R.id.batteryText).text = "$icon $percent%"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = WeakReference(this)
        setContentView(R.layout.activity_main)
        enableImmersiveFullscreen()

        dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        adminComponent = MdmDeviceAdminReceiver.getComponentName(this)

        findViewById<TextView>(R.id.versionText).text = "v${BuildConfig.VERSION_NAME}"
        findViewById<TextView>(R.id.statusText).setOnClickListener { onStatusTextTapped() }
        findViewById<Button>(R.id.exitMaintenanceButton).setOnClickListener { reenterKioskFromMaintenance() }
        findViewById<Button>(R.id.enableWriteSettingsButton).setOnClickListener {
            // Apre direttamente la schermata di sistema con l'interruttore
            // per QUESTA app già in evidenza: basta un tocco su "Consenti",
            // senza bisogno di adb — pensata per i tablet già in mano a un
            // collega, non raggiungibili via USB (vedi applyScreenOffTimeout()).
            startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
        }
        ContextCompat.registerReceiver(
            this,
            installStatusReceiver,
            IntentFilter(SilentAppInstaller.ACTION_INSTALL_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            this,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        // Broadcast di sistema: arrivano anche con RECEIVER_NOT_EXPORTED.
        ContextCompat.registerReceiver(
            this,
            packageChangeReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        if (dpm.isDeviceOwnerApp(packageName)) {
            enterKioskMode()
            // Installa in background le eventuali app interne gestite
            // (assets/managed_apps.json, distribuite via URL diretto — non
            // le app Play Store, quelle sono installate a mano prima del
            // kiosk e solo elencate in launcher_apps.json). La griglia si
            // aggiorna da sola via installStatusReceiver quando finiscono.
            SilentAppInstaller.installAllManagedApps(this)
            // E toglie quelle non più volute (assets/apps_da_rimuovere.json).
            SilentAppInstaller.uninstallRemovedApps(this)
            // Controlla se esiste una versione più recente del DPC stesso
            // (vedi SelfUpdater per il formato del manifest remoto). Non
            // bloccante: un fallimento qui non impedisce mai l'uso del kiosk.
            SelfUpdater.checkAndUpdate(this)
            // Check-in di stato (seriale, versione, app installate) nel repo
            // GitHub: vedi StatusReporter per il formato e la nota di
            // sicurezza sul token imbustato nell'APK.
            StatusReporter.reportStatus(this)
            // Profilo del reparto (quali app mostra il kiosk): vedi ProfileManager.
            refreshProfile()
            LocationScheduler.ensure(this)
            NightBeacon.schedule(this)
            // E ricontrolla periodicamente finché il kiosk resta acceso, così
            // un tablet mai riavviato riceve comunque i nuovi aggiornamenti
            // (e resta aggiornato anche il suo status/<seriale>.json).
            updateCheckHandler.postDelayed(periodicUpdateCheck, SelfUpdater.PERIODIC_CHECK_INTERVAL_MS)
            updateCheckHandler.postDelayed(periodicProfileCheck, PROFILE_CHECK_INTERVAL_MS)
            updateCheckHandler.postDelayed(periodicLocationRequestCheck, LocationRequestPoller.POLL_AWAKE_MS)
        } else {
            Log.w(TAG, "App non è Device Owner: kiosk mode non avviato.")
            findViewById<TextView>(R.id.statusText).setText(R.string.status_not_device_owner)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(installStatusReceiver)
        unregisterReceiver(batteryReceiver)
        unregisterReceiver(packageChangeReceiver)
        updateCheckHandler.removeCallbacks(periodicUpdateCheck)
        updateCheckHandler.removeCallbacks(periodicProfileCheck)
        updateCheckHandler.removeCallbacks(periodicLocationRequestCheck)
    }

    override fun onResume() {
        super.onResume()
        current = WeakReference(this)
        // Se per qualche motivo l'app risulta ancora Device Owner ma non è
        // (più) in lock task mode, ci rientra — a meno che l'uscita sia
        // intenzionale (modalità manutenzione in corso).
        if (maintenanceMode) {
            // Si torna qui anche subito dopo la schermata di sistema aperta
            // da enableWriteSettingsButton: aggiorna la sua visibilità (e
            // applica subito il timeout se il permesso è appena stato dato,
            // senza aspettare il prossimo "Rientra in modalità kiosk").
            updateWriteSettingsButtonVisibility()
            return
        }
        if (::dpm.isInitialized && dpm.isDeviceOwnerApp(packageName)) {
            val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            if (am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) {
                enterKioskMode()
            }
        }
    }

    /**
     * Mostra enableWriteSettingsButton solo se il permesso WRITE_SETTINGS
     * non è ancora stato concesso (Settings.System.canWrite) — sui tablet
     * dove è già stato dato via adb in fase di provisioning, il pulsante non
     * compare mai. Se il permesso risulta appena concesso, applica subito il
     * timeout schermo invece di aspettare il prossimo ingresso in kiosk.
     */
    private fun updateWriteSettingsButtonVisibility() {
        val alreadyGranted = Settings.System.canWrite(this)
        if (alreadyGranted) applyScreenOffTimeout()
        findViewById<Button>(R.id.enableWriteSettingsButton).visibility =
            if (alreadyGranted) View.GONE else View.VISIBLE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Rientra in fullscreen ogni volta che la finestra riprende il focus
        // (es. dopo un dialog, o se l'utente riuscisse a far comparire
        // temporaneamente le barre di sistema con uno swipe).
        if (hasFocus) enableImmersiveFullscreen()
    }

    @Suppress("DEPRECATION")
    private fun enableImmersiveFullscreen() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    // --- Kiosk mode ----------------------------------------------------------

    private fun enterKioskMode() {
        // Non è più uno stato di manutenzione, qualunque sia l'esito qui
        // sotto: il pulsante "abilita timeout" non ha senso fuori da lì.
        findViewById<Button>(R.id.enableWriteSettingsButton).visibility = View.GONE

        if (isInMultiWindowMode) {
            // Caso raro ma reale (visto su Tab S9 FE+): si rientra in kiosk
            // mentre la Modalità Desktop di Samsung è ancora attiva (es.
            // dimenticata aperta dopo la manutenzione, per installare app da
            // Play Store). Controllo fatto PRIMA di toccare qualunque
            // impostazione DPM: se lanciassimo comunque startLockTask() con
            // LOCK_TASK_FEATURE_NONE (niente barra di stato/notifiche) mentre
            // il task è ancora in finestra flottante, l'utente resterebbe
            // bloccato senza alcun modo di raggiungere i controlli di sistema
            // per chiudere la Modalità Desktop — un vicolo cieco risolvibile
            // solo con adb (visto dal vivo: serve un riavvio per uscirne).
            // Meglio restare "sbloccati" — barra di stato/notifiche ancora
            // disponibili — finché l'utente non chiude la Modalità Desktop e
            // ripreme il pulsante. Non esiste un'API pubblica per chiuderla
            // da codice.
            Log.w(TAG, "In multi-window/freeform (probabile Modalità Desktop): kiosk non avviato per non bloccare l'uscita")
            findViewById<TextView>(R.id.statusText).text = getString(R.string.status_desktop_mode_warning)
            findViewById<Button>(R.id.exitMaintenanceButton).visibility = View.VISIBLE
            return
        }

        val apps = loadLauncherApps().filter { isInstalled(it.packageName) }
        // Più i pacchetti di sistema voluti dalle impostazioni del reparto
        // (es. app Telefono e schermata chiamate, vedi DevicePolicies).
        val extra = DevicePolicies.extraLockTaskPackages(this, ProfileManager.cachedSettings(this))
        // Play Store aperto a tempo dalla pagina di gestione (vedi PlayStoreWindow): solo
        // finché non scade, poi playStoreExpiry rifà il kiosk senza.
        val playFino = PlayStoreWindow.untilMs(ProfileManager.cachedSettings(this))
            .takeIf { it > 0 && isInstalled(PlayStoreWindow.PKG) } ?: 0L
        updateCheckHandler.removeCallbacks(playStoreExpiry)
        if (playFino > 0) updateCheckHandler.postDelayed(playStoreExpiry, playFino - System.currentTimeMillis() + 1_000)
        val playExtra = if (playFino > 0) listOf(PlayStoreWindow.PKG) else emptyList()
        val lockedPackages = (listOf(packageName) + apps.map { it.packageName } + extra + playExtra).distinct().toTypedArray()
        dpm.setLockTaskPackages(adminComponent, lockedPackages)

        // Ci registriamo come home/launcher di sistema, imposto dal Device
        // Owner: al boot il sistema entra direttamente nella nostra app
        // (nessun passaggio dall'home Samsung prima che il kiosk prenda il
        // controllo). BootCompletedReceiver resta comunque come rete di
        // sicurezza aggiuntiva.
        val homeFilter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        dpm.addPersistentPreferredActivity(adminComponent, homeFilter, ComponentName(this, MainActivity::class.java))
        // Niente barra di stato/notifiche, niente overview durante il lock
        // task. Vale per tutte le app nella whitelist, non solo la nostra —
        // così anche RENTRI e le altre restano sempre a schermo intero.
        // GLOBAL_ACTIONS è l'eccezione voluta: senza, tenendo premuto il
        // tasto power il sistema non può mostrare il menu Spegni/Riavvia
        // (bloccato come tutto il resto) e forza invece un riavvio brutale
        // — segnalato dall'utente. Con questa feature abilitata, il tasto
        // power torna a offrire la scelta vera (verificato via dumpsys:
        // mFlags=16 applicato correttamente). Non esiste un modo per
        // spegnere il device via codice, nemmeno da Device Owner: resta
        // l'unica via, non c'è un pulsante equivalente nel kiosk.
        // setLockTaskFeatures richiede API 28+: sui tablet più vecchi (24-27)
        // la feature semplicemente non si abilita e il tasto power si
        // comporta come da comportamento di default del lock task su quelle
        // versioni — nessun altro effetto collaterale.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dpm.setLockTaskFeatures(adminComponent, DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS)
        }

        // L'utente non deve poter aggiungere/rimuovere/toccare l'account
        // Google mentre il tablet è in uso normale: l'account resta attivo
        // in background (Play Store continua ad aggiornare le app), ma la
        // sua gestione è raggiungibile solo in modalità manutenzione.
        dpm.setAccountManagementDisabled(adminComponent, "com.google", true)
        // Blocco extra: nessuna installazione da fonti diverse da Play Store.
        dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
        applyScreenOffTimeout()
        applySystemUpdatePolicy()
        // Impostazioni del reparto e permessi delle app (vedi DevicePolicies).
        DevicePolicies.apply(this, dpm, adminComponent, apps, ProfileManager.cachedSettings(this))

        try {
            startLockTask()
            Log.i(TAG, "Lock Task Mode avviata (${lockedPackages.size} pacchetti in whitelist, profilo ${ProfileManager.cachedProfileId(this) ?: "integrato"})")
            findViewById<TextView>(R.id.statusText).text = kioskStatusText()
            findViewById<Button>(R.id.exitMaintenanceButton).visibility = View.GONE
            populateAppGrid(if (playFino > 0)
                apps + LauncherApp(PlayStoreWindow.PKG, getString(R.string.play_store_tile, PlayStoreWindow.label(playFino)))
                else apps)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Impossibile avviare Lock Task Mode", e)
        }
    }

    /**
     * Allunga il timeout di spegnimento schermo (SCREEN_OFF_TIMEOUT è in
     * millisecondi). ATTENZIONE: essere Device Owner NON basta per questa
     * scrittura — richiede il permesso WRITE_SETTINGS concesso via adb, una
     * tantum per device (vedi skill provisiona-tablet, step 6: `adb shell
     * appops set com.erdbau.mdmagent WRITE_SETTINGS allow`). Senza quel
     * passaggio va in SecurityException ogni volta (verificato dal vivo) —
     * gestita qui sotto senza bloccare mai l'ingresso in kiosk, ma il
     * timeout resta quello di default del sistema finché non viene concesso.
     */
    private fun applyScreenOffTimeout() {
        // Da Android 9 il Device Owner lo imposta direttamente: niente più
        // permesso WRITE_SETTINGS via adb (necessario per il provisioning da QR).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && ::dpm.isInitialized && dpm.isDeviceOwnerApp(packageName)) {
            try {
                dpm.setSystemSetting(adminComponent, Settings.System.SCREEN_OFF_TIMEOUT, SCREEN_OFF_TIMEOUT_MS.toString())
                return
            } catch (e: Exception) {
                Log.w(TAG, "setSystemSetting timeout fallito, provo con WRITE_SETTINGS: ${e.message}")
            }
        }
        try {
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, SCREEN_OFF_TIMEOUT_MS)
        } catch (e: SecurityException) {
            Log.w(TAG, "Impossibile impostare il timeout schermo (non bloccante)", e)
        }
    }

    /**
     * Aggiornamenti di sistema (OTA Android/Samsung) installati in automatico,
     * ma solo nella finestra notturna: così un riavvio per update non arriva
     * mai mentre il tablet è in uso. Fuori finestra l'OTA resta in attesa
     * fino alla notte successiva. Non tocca gli aggiornamenti delle app dal
     * Play Store, che si gestiscono dalle impostazioni del Play Store stesso.
     */
    private fun applySystemUpdatePolicy() {
        try {
            dpm.setSystemUpdatePolicy(
                adminComponent,
                SystemUpdatePolicy.createWindowedInstallPolicy(UPDATE_WINDOW_START_MIN, UPDATE_WINDOW_END_MIN)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Impossibile impostare la policy di aggiornamento di sistema (non bloccante)", e)
        }
    }

    /** App del profilo del tablet (ProfileManager), altrimenti la lista integrata. */
    private fun loadLauncherApps(): List<LauncherApp> =
        ProfileManager.cachedApps(this) ?: loadBundledLauncherApps()

    private fun loadBundledLauncherApps(): List<LauncherApp> {
        return try {
            val json = assets.open("launcher_apps.json").bufferedReader().use { it.readText() }
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.getJSONObject(i)
                val pkg = obj.optString("packageName")
                if (pkg.isBlank() || pkg == "com.esempio.app") {
                    null // voce di esempio/placeholder, saltata
                } else {
                    LauncherApp(pkg, obj.optString("displayName", pkg))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Impossibile leggere launcher_apps.json", e)
            emptyList()
        }
    }

    /** Scarica il profilo; se è cambiato rifà kiosk e griglia (non in manutenzione). */
    private fun refreshProfile() {
        // L'avviso va alla schermata ATTIVA (current), non a questa: uscendo
        // dalle finestre multiple Android ricrea l'activity, e la vecchia
        // istanza (già distrutta) ignorava il cambio di profilo.
        ProfileManager.refresh(this) { current?.get()?.onProfileChanged() }
    }

    private fun onProfileChanged() {
        if (isFinishing || isDestroyed) return
        LocationScheduler.ensure(this)  // intervallo posizione eventualmente cambiato
        if (maintenanceMode) {
            // In manutenzione si aggiorna solo la scritta; kiosk e griglia al rientro.
            return
        }
        Log.i(TAG, "Profilo o nome cambiati, ricostruisco kiosk e griglia")
        enterKioskMode()
        // Un'app uscita dal profilo può ora essere rimossa (apps_da_rimuovere.json).
        SilentAppInstaller.uninstallRemovedApps(this)
        StatusReporter.reportStatusSoon(this)
    }

    /**
     * "Modalità kiosk attiva · v1.3.0". Il nome del profilo NON va mostrato
     * a chi usa il tablet (scelta dell'utente): si vede nella pagina di gestione.
     */
    private fun kioskStatusText(): String {
        // Nome del tablet dal catalogo (vedi ProfileManager), non la versione:
        // quella si vede nella pagina di gestione. Mai il nome del profilo.
        val base = getString(R.string.status_kiosk_active).trimEnd('.')
        val name = ProfileManager.cachedTabletName(this)
        return if (name.isNullOrBlank()) base else "$base  ·  $name"
    }

    private fun isInstalled(pkg: String): Boolean = try {
        packageManager.getPackageInfo(pkg, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        Log.w(TAG, "App configurata ma non installata, salto dalla griglia: $pkg")
        false
    }

    private fun populateAppGrid(apps: List<LauncherApp>) {
        val grid = findViewById<GridLayout>(R.id.appGrid)
        grid.removeAllViews()

        val density = resources.displayMetrics.density
        val iconSizePx = (72 * density).toInt()
        val cellPaddingPx = (12 * density).toInt()
        val cellMarginPx = (8 * density).toInt()

        val touchFeedback = TypedValue().also {
            theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true)
        }

        for (app in apps) {
            val icon = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(iconSizePx, iconSizePx)
                setImageDrawable(
                    try {
                        packageManager.getApplicationIcon(app.packageName)
                    } catch (e: PackageManager.NameNotFoundException) {
                        packageManager.defaultActivityIcon
                    }
                )
            }
            val label = TextView(this).apply {
                text = app.displayName
                textSize = 12f
                gravity = Gravity.CENTER
                maxLines = 2
                setPadding(0, (6 * density).toInt(), 0, 0)
            }
            // Cella "icona da home screen": immagine sopra, etichetta sotto,
            // l'intera colonna è cliccabile e apre l'app.
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(cellPaddingPx, cellPaddingPx, cellPaddingPx, cellPaddingPx)
                isClickable = true
                isFocusable = true
                setBackgroundResource(touchFeedback.resourceId)
                addView(icon)
                addView(label)
                setOnClickListener {
                    packageManager.getLaunchIntentForPackage(app.packageName)?.let { startActivity(it) }
                }
            }
            val params = GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(cellMarginPx, cellMarginPx, cellMarginPx, cellMarginPx)
            }
            grid.addView(cell, params)
        }
    }

    // --- Uscita per manutenzione -------------------------------------------

    private fun onStatusTextTapped() {
        val now = SystemClock.elapsedRealtime()
        if (now - firstTapTimestamp > TAP_WINDOW_MS) {
            // Finestra scaduta: si riparte a contare da questo tap.
            tapCount = 0
            firstTapTimestamp = now
        }
        tapCount++
        if (tapCount >= TAPS_REQUIRED) {
            tapCount = 0
            showAdminPinDialog()
        }
    }

    private fun showAdminPinDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.maintenance_pin_title)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val pin = input.text.toString()
                // PIN di emergenza fisso oppure PIN del mese (vedi RotatingPin).
                if (pin == ADMIN_EXIT_PIN ||
                    RotatingPin.isValid(pin, ROTATING_PIN_SECRET, regen = ProfileManager.pinRegen(this))) {
                    enterMaintenanceMode()
                } else {
                    Toast.makeText(this, R.string.maintenance_pin_wrong, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun enterMaintenanceMode() {
        maintenanceMode = true
        try {
            stopLockTask()
            Log.i(TAG, "Lock Task Mode sospesa per manutenzione")
        } catch (e: IllegalArgumentException) {
            // Può capitare se per qualche motivo non eravamo già in lock task:
            // non è un problema, proseguiamo comunque in modalità manutenzione.
            Log.w(TAG, "stopLockTask() ha lanciato eccezione (probabilmente non eravamo in lock task)", e)
        }
        // Riabilita temporaneamente la gestione account, per poter installare/
        // aggiornare app da Play Store durante la manutenzione.
        dpm.setAccountManagementDisabled(adminComponent, "com.google", false)
        // Via anche i blocchi del reparto (reset, data/ora, posizione, rete):
        // in manutenzione si può per esempio resettare il tablet dalle
        // Impostazioni. Tornano al rientro in kiosk.
        DevicePolicies.relaxForMaintenance(dpm, adminComponent)

        findViewById<TextView>(R.id.statusText).setText(R.string.status_maintenance_mode)
        findViewById<Button>(R.id.exitMaintenanceButton).visibility = View.VISIBLE
        findViewById<GridLayout>(R.id.appGrid).removeAllViews()
        updateWriteSettingsButtonVisibility()
    }

    private fun reenterKioskFromMaintenance() {
        maintenanceMode = false
        enterKioskMode()
        // In manutenzione di solito si installano o aggiornano app: check-in
        // all'uscita, così la pagina di gestione è subito allineata.
        StatusReporter.reportStatusSoon(this, 5_000)
    }

    companion object {
        private const val TAG = "MainActivity"

        // Schermata del kiosk attualmente attiva (vedi refreshProfile).
        @Volatile private var current: WeakReference<MainActivity>? = null

        private const val TAPS_REQUIRED = 7

        // Controllo profili (vedi periodicProfileCheck): ogni 30 minuti.
        private const val PROFILE_CHECK_INTERVAL_MS = 30 * 60 * 1000L
        private const val TAP_WINDOW_MS = 3000L

        // Timeout di spegnimento schermo del kiosk (vedi applyScreenOffTimeout()).
        private const val SCREEN_OFF_TIMEOUT_MS = 10 * 60 * 1000

        // Finestra notturna per gli update di sistema, in minuti dalla
        // mezzanotte (ora locale del tablet): 01:00-05:00.
        private const val UPDATE_WINDOW_START_MIN = 1 * 60
        private const val UPDATE_WINDOW_END_MIN = 5 * 60

        // PIN letto da app/kiosk.properties (non versionato, vedi
        // build.gradle.kts): così non finisce in chiaro nel repo pubblico.
        // Resta comunque leggibile decompilando l'APK.
        private const val ADMIN_EXIT_PIN = BuildConfig.ADMIN_EXIT_PIN

        // Segreto del PIN mensile (stesso file, stessa esposizione: leggibile
        // decompilando l'APK, come il PIN fisso).
        private const val ROTATING_PIN_SECRET = BuildConfig.ROTATING_PIN_SECRET
    }
}
