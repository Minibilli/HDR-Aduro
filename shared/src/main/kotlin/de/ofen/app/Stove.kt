package de.ofen.app

import org.json.JSONObject
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

class StoveError(msg: String) : Exception(msg)

/** Gesamte Ofen-Logik: Verbindung, Status, Handbetrieb, Warnungen, Automatik. */
object Stove {
    private lateinit var plat: Platform

    fun init(p: Platform) {
        if (!::plat.isInitialized) {
            plat = p
            Nbe.binder = { sock, a -> plat.bindLocal(sock, a) }
            // „Pellets von der App gestoppt“ überlebt Neustart/Update der App – sonst hält sie den Holzbetrieb für „Warten“
            try { cfg().optJSONObject("early_rt")?.let { early.stopped = it.optBoolean("stopped"); early.msg = it.optString("msg") } } catch (e: Exception) { }
        }
    }

    val platform: Platform get() = plat

    // ------------------------------------------------------------------ Texte
    val STATE_TEXT = mapOf(
        "0" to "Warten", "2" to "Zündung", "4" to "2. Zündung", "5" to "Normalbetrieb", "6" to "Raumtemperatur erreicht",
        "9" to "Holzbetrieb", "11" to "Fallschacht heiß", "13" to "Zündung fehlgeschlagen – Tür öffnen, Brennschale auf Pellets prüfen",
        "14" to "Per Taste gestoppt", "15" to "Rauchgassensor defekt", "17" to "Fallschachtsensor defekt",
        "18" to "Brenner prüfen (gelb)", "19" to "Externe Schnecke defekt", "20" to "Alarm 7: Kein Feuer",
        "23" to "Durch Timer gestoppt", "24" to "Luftklappe geschlossen", "28" to "Tür offen",
        "32" to "Aufheizen", "33" to "CO-Sensor defekt", "34" to "Brennschale prüfen",
        "35" to "Lüfter ohne Stromaufnahme",
    )
    private val SUBSTATE_TEXT = mapOf("0" to "normal", "1" to "warten", "2" to "Startbefüllung", "4" to "Zünder an", "6" to "Reinigung")
    fun stateName(v: String) = STATE_TEXT[v] ?: "?"
    fun substateName(v: String) = SUBSTATE_TEXT[v] ?: "?"
    private val MODE_TEXT = mapOf("0" to "Heizstufe", "1" to "Raumtemperatur", "2" to "Timer")
    private val ALARM_TEXT = mapOf("0" to "OK", "1" to "vom Nutzer gestoppt", "2" to "unerwartet gestoppt")
    val BURNING = setOf("2", "4", "5", "6", "9", "11", "32")
    private val PELLET_RUN = setOf("5", "6")

    // ------------------------------------------------------------------ Konfiguration
    @Synchronized
    fun cfg(): JSONObject = try {
        JSONObject(plat.loadConfig().ifBlank { "{}" })
    } catch (e: Exception) {
        JSONObject()
    }

    @Synchronized
    fun saveCfg(c: JSONObject) {
        plat.saveConfig(c.toString())
    }

    /** Zeitstempel für Schutzzeiten (eigener, dauerhafter Speicher, siehe Platform.timeLoad).
     *  Liegt ein Wert in der Zukunft (Uhr zurückgestellt), zählt er als „jetzt“: lieber zu lange warten als zu früh zünden. */
    private fun timeGet(k: String): Long = minOf(try { plat.timeLoad(k) } catch (e: Exception) { 0L }, System.currentTimeMillis())
    private fun timeSet(k: String, v: Long) { try { plat.timeSave(k, v) } catch (e: Exception) { } }
    /** ungekappt – für Zeitpunkte, die bewusst in der Zukunft liegen dürfen (z. B. „nächste Abschaltung auslassen“) */
    private fun timeRaw(k: String): Long = try { plat.timeLoad(k) } catch (e: Exception) { 0L }
    private fun timeDel(k: String) { try { plat.timeDel(k) } catch (e: Exception) { } }

    private fun need(): Triple<String, String, String> {
        val c = cfg()
        val ip = c.optString("ip"); val ser = c.optString("serial"); val pin = c.optString("pin")
        if (ip.isBlank() || ser.isBlank() || pin.isBlank())
            throw StoveError("Bitte zuerst IP, Seriennummer und PIN unter Einstellungen eintragen.")
        return Triple(ip, ser, pin)
    }

    fun configured(): Boolean = cfg().let { it.optString("ip").isNotBlank() && it.optString("serial").isNotBlank() && it.optString("pin").isNotBlank() }

    // ------------------------------------------------------------------ Kommunikation
    private fun call(fn: Int, payload: String): NbeResponse {
        val (ip, ser, pin) = need()
        return try {
            Nbe.send(ip, ser, pin, fn, payload)
        } catch (e: SocketTimeoutException) {
            // IP geändert? (Router vergibt dynamisch) -> im WLAN nach der Seriennummer suchen und einmal neu versuchen
            if (rediscover()) {
                val (ip2, _, _) = need()
                try { return Nbe.send(ip2, ser, pin, fn, payload) } catch (e2: Exception) { }
            }
            throw StoveError("Ofen antwortet nicht (Zeitüberschreitung)")
        } catch (e: StoveError) {
            throw e
        } catch (e: Exception) {
            throw StoveError("Ofen antwortet nicht (${e.javaClass.simpleName})")
        }
    }

    fun get(fn: Int, path: String): String {
        val r = call(fn, path)
        if (r.status != 0) throw StoveError("Ofen meldet Fehler (Status ${r.status}) bei $path")
        return r.payload
    }

    fun getKv(fn: Int, path: String): Map<String, String> = Nbe.kv(get(fn, path))

    var lastSet = JSONObject()

    /** Zeitpunkt des letzten Stoppbefehls der App – damit ein Stopp am Ofen davon unterschieden werden kann */
    @Volatile private var appStopAt = 0L

    /** Grund für den nächsten Stoppbefehl (wird mit dem Zeitpunkt gespeichert, damit die Startseite zeigen kann,
     *  wer den Ofen gestoppt hat) */
    @Volatile private var stopWhy = ""

    private fun stopBy(why: String) { stopWhy = why; set("misc.stop", "1") }

    fun set(path: String, value: String) {
        if (path == "misc.stop") appStopAt = System.currentTimeMillis()
        val r = call(Nbe.FN_SET, "$path=$value")
        if (path == "misc.stop") try {
            val c = cfg(); c.put("last_stop", JSONObject().put("at", System.currentTimeMillis()).put("why", stopWhy.ifBlank { "von Hand in der App" })); saveCfg(c)
            stopWhy = ""
        } catch (e: Exception) { }
        lastSet = JSONObject().put("status", r.status).put("payload", r.payload.take(120))
        if (r.status != 0) throw StoveError("Ofen hat '$path = $value' abgelehnt (Status ${r.status})")
    }

    // ------------------------------------------------------------------ Ofen im WLAN finden
    /** Broadcast-Adressen der WLAN-Netze (z. B. 192.168.50.255) plus 255.255.255.255 */
    private fun broadcastAddrs(): List<String> {
        val out = try { plat.broadcastAddrs().toMutableList() } catch (e: Exception) { mutableListOf() }
        out += "255.255.255.255"
        return out.distinct()
    }

    private fun normSerial(s: String) = s.trim().trimStart('0').ifBlank { s.trim() }

    /** Brauchbare IPv4-Adresse? (nicht leer, nicht 0.0.0.0, kein Rundruf) */
    fun validIp(ip: String): Boolean {
        val p = ip.trim().split(".")
        if (p.size != 4) return false
        val n = p.map { it.toIntOrNull() ?: return false }
        if (n.any { it !in 0..255 }) return false
        return n[0] != 0 && n[3] != 0 && n[3] != 255 && n[0] < 224
    }

    /** Alle Öfen, die im WLAN auf den Rundruf antworten: Liste aus (IP, Seriennummer).
     *  Maßgeblich ist die Absenderadresse der Antwort; die IP im Inhalt nur, wenn die fehlt. Manche Öfen melden
     *  dort „0.0.0.0“ (z. B. kurz nach dem Wiederverbinden mit dem WLAN) – das darf nie gespeichert werden. */
    fun scan(): List<Pair<String, String>> =
        Nbe.discoverAll(broadcastAddrs()).map { r ->
            var ip = r.address
            var serial = normSerial(r.serial)
            for ((k, v) in Nbe.kv(r.payload)) {
                val kl = k.lowercase()
                if (kl.contains("serial") && v.isNotBlank()) serial = normSerial(v)
                if ((kl == "ip" || kl == "stoveip" || kl == "ip_address") && !validIp(ip) && validIp(v)) ip = v.trim()
            }
            ip to serial
        }.filter { validIp(it.first) }.distinctBy { it.first }

    /** „Ofen suchen“: gefundene Öfen auflisten (speichert nichts) */
    fun discover(): JSONObject {
        val list = try { scan() } catch (e: Exception) { emptyList() }
        if (list.isEmpty()) throw StoveError("Kein Ofen im WLAN gefunden. Ist das Handy im selben WLAN wie der Ofen (VPN aus)?")
        val arr = org.json.JSONArray()
        list.forEach { arr.put(JSONObject().put("ip", it.first).put("serial", it.second)) }
        val mine = normSerial(cfg().optString("serial"))
        val best = list.firstOrNull { it.second == mine } ?: list.first()
        return JSONObject().put("ip", best.first).put("serial", best.second).put("all", arr)
    }

    /** Einrichtung in einem Schritt: Ofen mit dieser Seriennummer im WLAN suchen, IP übernehmen, Verbindung prüfen */
    fun setup(serial0: String, pin: String): JSONObject {
        val c = cfg()
        val serial = normSerial(serial0.ifBlank { c.optString("serial") })
        val pinUse = pin.ifBlank { c.optString("pin") }
        val list = try { scan() } catch (e: Exception) { emptyList() }
        val hit = list.firstOrNull { serial.isNotBlank() && it.second == serial }
            ?: (if (serial.isBlank() && list.size == 1) list.first() else null)
        if (hit == null) {
            val msg = when {
                list.isEmpty() -> "Kein Ofen im WLAN gefunden. Handy ins Heim-WLAN (VPN aus) und Ofen eingeschaltet?"
                else -> "Im WLAN antwortet ${list.joinToString { "Ofen ${it.second} (${it.first})" }} – aber nicht Seriennummer $serial. Seriennummer prüfen."
            }
            throw StoveError(msg)
        }
        val ser = hit.second
        if (pinUse.isBlank()) throw StoveError("Ofen $ser gefunden (${hit.first}), aber das Passwort fehlt.")
        val ok = try {
            Nbe.send(hit.first, ser, pinUse, Nbe.FN_OPERATING, "*").status == 0
        } catch (e: Exception) { false }
        if (!ok) throw StoveError("Ofen $ser gefunden (${hit.first}), aber er nimmt das Passwort nicht an. Passwort prüfen.")
        c.put("ip", hit.first).put("serial", ser).put("pin", pinUse); saveCfg(c)
        return JSONObject().put("ip", hit.first).put("serial", ser)
    }

    /** Dynamische IP: antwortet der Ofen nicht, im WLAN nach seiner Seriennummer suchen und neue IP übernehmen.
     *  Höchstens alle 2 min; geht nur, wenn das Handy im selben WLAN ist (nicht über VPN). */
    @Volatile private var lastRediscover = 0L
    private fun rediscover(): Boolean {
        val now = System.currentTimeMillis()
        val c0 = cfg()
        // Gespeicherte Adresse unbrauchbar (z. B. 0.0.0.0 aus einer früheren Version): letzte gute zurückholen
        if (!validIp(c0.optString("ip")) && validIp(c0.optString("ip_old"))) {
            c0.put("ip", c0.optString("ip_old")); saveCfg(c0); return true
        }
        // mit unbrauchbarer Adresse öfter suchen (alle 20 s statt alle 2 min)
        val wait = if (validIp(c0.optString("ip"))) 2 * 60_000L else 20_000L
        if (now - lastRediscover < wait) return false
        lastRediscover = now
        val c = cfg()
        val ser = normSerial(c.optString("serial"))
        if (ser.isBlank()) return false
        val hit = try { scan().firstOrNull { it.second == ser } } catch (e: Exception) { null } ?: return false
        val old = c.optString("ip")
        if (hit.first == old || !validIp(hit.first)) return false
        c.put("ip", hit.first).put("ip_changed_at", now)
        if (validIp(old)) c.put("ip_old", old)
        saveCfg(c)
        try {
            if (c.optBoolean("notify_state", true))
                plat.notifyState("Ofen hat eine neue IP-Adresse", "$old → ${hit.first} – von der App automatisch übernommen.")
        } catch (e: Exception) { }
        return true
    }

    fun routeInfo(): JSONObject {
        val ip = cfg().optString("ip")
        val vpn = try { plat.vpnActive() } catch (e: Exception) { false }
        // Gerät hängt im lokalen Netz, dessen Adressbereich zum Ofen passt (also zu Hause)
        val homeWifi = ip.isNotBlank() && try { plat.onHomeNet(ip) } catch (e: Exception) { false }
        val wifi = try { plat.wifiAddrs() } catch (e: Exception) { emptyList() }
        val out = JSONObject().put("vpn_if", vpn).put("home_wifi", homeWifi).put("stove_ip", ip)
            .put("wifi_ips", org.json.JSONArray(wifi))
        if (ip.isBlank()) return out.put("route", "none").put("local_ip", "")
        val local = try {
            DatagramSocket().use { s -> s.connect(InetAddress.getByName(ip), 1900); s.localAddress?.hostAddress ?: "" }
        } catch (e: Exception) { "" }
        val same = local.isNotBlank() && local.split(".").take(3) == ip.split(".").take(3)
        val route = when {
            vpn && local.isNotBlank() && !homeWifi -> "vpn"
            same || homeWifi -> "wlan"     // Pakete gehen fest übers WLAN, auch wenn Android mobile Daten bevorzugt
            vpn && local.isNotBlank() -> "vpn"
            else -> "none"
        }
        return out.put("route", route).put("local_ip", local)
    }

    // ------------------------------------------------------------------ Status
    @Volatile var lastStatus: JSONObject? = null

    fun readStatus(): JSONObject {
        if (!appRunning()) throw StoveError("Funktionen sind aus – auf der Hauptseite „Funktionen starten“.")
        val op = getKv(Nbe.FN_OPERATING, "*")
        if (op.isEmpty()) throw StoveError("Unerwartete Antwort vom Ofen")
        if (Control.active() && !Recorder.observing()) manualStuckCheck()
        val s = JSONObject()
        s.put("fixed_power", runCatching { getKv(Nbe.FN_SETTINGS, "regulation.fixed_power")["fixed_power"] }.getOrNull() ?: JSONObject.NULL)
        s.put("target_temp", runCatching { getKv(Nbe.FN_SETTINGS, "boiler.temp")["temp"] }.getOrNull() ?: op["boiler_ref"] ?: JSONObject.NULL)
        val st = op["state"] ?: ""
        val prevState = lastState
        stateChanged(st, op["smoke_temp"], op["boiler_temp"])
        val sub = op["substate"] ?: ""
        val mode = op["operation_mode"] ?: ""
        val alarm = op["off_on_alarm"] ?: ""
        // gestoppt, aber Holz brennt (Pellets von der App oder im Handbetrieb aus) -> nicht „Per Taste gestoppt“ zeigen
        val woodStop = st in setOf("0", "14", "23") && (early.stopped || man.wood)
        s.put("state", st).put("state_text", if (woodStop) "Holzbetrieb (Pellets aus)" else STATE_TEXT[st] ?: "Zustand $st")
        s.put("substate_text", SUBSTATE_TEXT[sub] ?: sub)
        s.put("room_temp", op["boiler_temp"] ?: JSONObject.NULL)
        s.put("smoke_temp", op["smoke_temp"] ?: JSONObject.NULL)
        s.put("shaft_temp", op["shaft_temp"] ?: JSONObject.NULL)
        s.put("power_kw", op["power_kw"] ?: JSONObject.NULL)
        s.put("oxygen", op["oxygen"] ?: JSONObject.NULL)
        s.put("mode", mode).put("mode_text", MODE_TEXT[mode] ?: "–")
        s.put("alarm_text", ALARM_TEXT[alarm] ?: alarm)
        s.put("raw", JSONObject(op))
        routeInfo().let { s.put("route", it.optString("route")).put("home_wifi", it.optBoolean("home_wifi")) }
        // Automatiken schalten nur auf dem Gerät, das gerade die Steuerung hat (Raspi oder Handy)
        // „Nur beobachten“ beim Zündprotokoll: die App greift nicht ein
        val act = Control.active() && !Recorder.observing()
        if (act) try { externalStopCheck(prevState, st) } catch (e: Exception) { }
        try { stopInfo(s, prevState, st) } catch (e: Exception) { }
        haltCheck(s, act)
        try {
            shutoffCheck(s, act)
        } catch (e: Exception) {
            s.optJSONObject("shutoff")?.put("msg", "Abschaltung fehlgeschlagen – neuer Versuch: ${e.message}")
        }
        try {
            schedCheck(s, act)
        } catch (e: Exception) {
            s.put("schedule", schedInfo().put("msg", "Fehler: ${e.message}"))
        }
        try { hopperCheck(s) } catch (e: Exception) { }
        if (!act) {
            try { passiveInfo(s) } catch (e: Exception) { }
            checkWood(s)
        } else {
        try {
            earlyCheck(s)
        } catch (e: Exception) {
            s.put("early", JSONObject().put("enabled", true).put("stopped", early.stopped).put("msg", "Fehler: ${e.message}"))
        }
        checkWood(s)
        try {
            thermoCheck(s)
        } catch (e: Exception) {
            s.put("thermo", JSONObject().put("enabled", true).put("msg", "Fehler: ${e.message}"))
        }
        try { warmGuard(s) } catch (e: Exception) { }
        try { autoPowerCheck(s) } catch (e: Exception) {
            s.put("autopower", JSONObject().put("enabled", true).put("msg", "Fehler: ${e.message}"))
        }
        try {
            valveCheck(s)
        } catch (e: Exception) {
            s.put("valve", JSONObject().put("enabled", true).put("closed", cfg().has("hm_valve_closed")).put("msg", "Fehler: ${e.message}"))
        }
        }
        lastStatusAt = System.currentTimeMillis()
        if (Hmip.connected()) {
            Hmip.refresh()
            s.put("rooms", Hmip.shown()).put("rooms_age", Hmip.ageSeconds()).put("rooms_error", Hmip.error)
        }
        lastStatus = s
        return s
    }

    /** Kurztext für Benachrichtigungen, z. B. „Normalbetrieb · Raum 21,3 °C · Rauchgas 180 °C“ */
    fun summary(s: JSONObject): String = buildString {
        if (s.optBoolean("halted")) append("Ausgeschaltet · ")
        append(if (s.optJSONObject("early")?.optBoolean("stopped") == true) "Holzbetrieb (App)" else s.optString("state_text"))
        s.optString("room_temp").toDoubleOrNull()?.let { append(" · Raum %.1f °C".format(it)) }
        s.optString("smoke_temp").toDoubleOrNull()?.let { append(" · Rauchgas %.0f °C".format(it)) }
    }

    /** Gerät ohne Steuerung: Automatiken nur anzeigen (Meldungen vom steuernden Gerät), nichts schalten */
    private fun passiveInfo(s: JSONObject) {
        val c = cfg()
        val who = Control.passiveMsg()
        fun from(key: String, enabled: Boolean): JSONObject {
            val r = Control.remoteInfo(key)
            val o = if (r != null) JSONObject(r.toString()) else JSONObject()
            if (key != "early" && o.optString("msg").isBlank()) o.put("msg", who)
            return o.put("enabled", enabled).put("remote", true)
        }
        val e = from("early", c.optBoolean("early_stop")).put("stopped", early.stopped)
        if (e.optString("msg").isBlank() && early.stopped) e.put("msg", early.msg)
        s.put("early", e)
        val th = from("thermo", c.optBoolean("hm_ctrl") && c.optBoolean("expert"))
        if (th.optBoolean("enabled")) {
            th.put("target", c.optDouble("hm_ctrl_target", 21.0))
            if (Hmip.connected()) {
                Hmip.refresh()
                Hmip.sensor(c.optString("hm_ctrl_id"))?.let { sen ->
                    val t = sen.optDouble("temp", Double.NaN)
                    th.put("label", sen.optString("label")).put("temp", if (t.isNaN()) JSONObject.NULL else t)
                }
            }
        }
        s.put("thermo", th)
        s.put("autopower", from("autopower", c.optBoolean("auto_power")))
        s.put("valve", from("valve", c.optBoolean("hm_valve")).put("closed", c.has("hm_valve_closed")))
    }

    // ------------------------------------------------------------------ Zustandsänderung melden
    @Volatile private var lastState: String? = null

    private fun stateChanged(st: String, smoke: String?, room: String?) {
        val old = lastState
        lastState = st
        if (old == null || old == st || st.isBlank()) return
        if (!cfg().optBoolean("notify_state", true)) return
        // „Per Taste gestoppt“ hilft nicht, wenn die App selbst gestoppt hat (Holzbetrieb, Ausschalten, Raumsteuerung)
        if (st in setOf("0", "14", "23") && (early.stopped || man.wood)) return   // dazu gibt es schon die Meldung „Pellets gestoppt“
        val byApp = st == "14" && System.currentTimeMillis() - appStopAt < 3 * 60_000L
        val name = when {
            byApp && cfg().optBoolean("halted") -> "Ausgeschaltet (App)"
            byApp -> "von der App gestoppt"
            else -> STATE_TEXT[st] ?: "Zustand $st"
        }
        val before = STATE_TEXT[old] ?: "Zustand $old"
        val extra = buildString {
            room?.toDoubleOrNull()?.let { append("Raum %.1f °C".format(it)) }
            smoke?.toDoubleOrNull()?.let { if (isNotEmpty()) append(" · "); append("Rauchgas %.0f °C".format(it)) }
        }
        plat.notifyState("Ofen: $name", "vorher: $before" + if (extra.isNotEmpty()) "\n$extra" else "")
    }

    private fun smoke(s: JSONObject): Double? = s.optString("smoke_temp").toDoubleOrNull()

    // ------------------------------------------------------------------ Warnung Holzbetrieb
    private var woodArmed = false
    private var woodNotified = false

    private fun checkWood(s: JSONObject) {
        val thr = cfg().optDouble("wood_min", 150.0)
        val wood = s.optString("state") == "9" || man.wood || early.stopped
        s.put("wood_mode", wood).put("wood_min", thr).put("wood_warn", false)
        val t = smoke(s) ?: return
        if (!wood) {
            if (woodNotified) plat.clearAlert(Alerts.WOOD)
            woodArmed = false; woodNotified = false
            return
        }
        if (t >= thr) woodArmed = true // erst scharf, wenn das Feuer einmal richtig brennt
        if (t < thr) {
            s.put("wood_warn", true)
            if (woodArmed && !woodNotified) {
                plat.alert(Alerts.WOOD, "Holz nachlegen", "Rauchgas ${t.toInt()} °C – unter ${thr.toInt()} °C")
                woodNotified = true
            }
        } else if (t >= thr + 5 && woodNotified) {
            plat.clearAlert(Alerts.WOOD)
            woodNotified = false
        }
    }

    // ------------------------------------------------------------------ Pellets früher stoppen
    class Early { var stopped = false; var aboveSince = 0L; var msg = "" }
    val early = Early()
    private const val EARLY_HOLD_MS = 30_000L
    private const val EARLY_RESTART_BELOW = 100.0

    fun cancelEarly() {
        val was = early.stopped || early.msg.isNotEmpty()
        early.stopped = false; early.msg = ""
        if (was) saveEarly()
    }

    /** Zustand „Pellets früher gestoppt“ dauerhaft merken */
    fun saveEarly() {
        try {
            synchronized(this) {
                val c = cfg()
                if (early.stopped) c.put("early_rt", JSONObject().put("stopped", true).put("msg", early.msg)) else c.remove("early_rt")
                saveCfg(c)
            }
        } catch (e: Exception) { }
    }

    private fun earlyCheck(s: JSONObject) {
        val c = cfg()
        val info = JSONObject().put("enabled", c.optBoolean("early_stop")).put("stopped", early.stopped).put("msg", early.msg)
        s.put("early", info)
        if (c.optBoolean("halted") || !c.optBoolean("expert")) { cancelEarly(); early.aboveSince = 0; info.put("stopped", false).put("msg", ""); return }
        val t = smoke(s) ?: return
        val st = s.optString("state")
        if (early.stopped) {
            if (st in PELLET_RUN || st in setOf("2", "4", "32", "9")) {
                cancelEarly() // Ofen läuft wieder (von Hand oder selbst)
            } else if (c.optBoolean("early_restart") && t < c.optDouble("early_restart_temp", EARLY_RESTART_BELOW) && !needHeat(s, c)) {
                // Holz abgebrannt, aber der Raum ist warm: noch nicht starten (die Ofensteuerung würde sonst zünden,
                // danach aber nichts fördern) – erst bei Wärmebedarf
                info.put("msg", "Holz abgebrannt – Pellets starten, sobald der Raum unter das Ziel fällt")
            } else if (c.optBoolean("early_restart") && t < c.optDouble("early_restart_temp", EARLY_RESTART_BELOW) && schedBlocks(c)) {
                info.put("msg", "Holz abgebrannt – Zeitplan: aus bis ${schedInfo().optString("next_text")}")
            } else if (c.optBoolean("early_restart") && t < c.optDouble("early_restart_temp", EARLY_RESTART_BELOW)) {
                set("misc.start", "1")
                cancelEarly()
                plat.alert(Alerts.EARLY, "Pellets starten wieder", "Holz abgebrannt (Rauchgas ${t.toInt()} °C)")
            } else if (!c.optBoolean("early_restart") && t < VALVE_COLD_SMOKE) {
                cancelEarly()   // Feuer aus, kein Neustart gewünscht -> nicht mehr „Holzbetrieb (App)“
            }
            info.put("stopped", early.stopped)
            return
        }
        if (!c.optBoolean("early_stop") || st !in PELLET_RUN) { early.aboveSince = 0; return }
        val thr = c.optDouble("early_temp", 240.0)
        if (t >= thr) {
            if (early.aboveSince == 0L) early.aboveSince = System.currentTimeMillis()
            if (System.currentTimeMillis() - early.aboveSince >= EARLY_HOLD_MS) {
                stopBy("Pellets früher stoppen – Holz brennt")
                early.stopped = true; early.aboveSince = 0
                early.msg = "Pellets bei ${t.toInt()} °C Rauchgas von der App gestoppt"
                saveEarly()
                plat.alert(Alerts.EARLY, "Pellets gestoppt", "Holz brennt – Rauchgas ${t.toInt()} °C über ${thr.toInt()} °C")
                info.put("stopped", true).put("msg", early.msg)
            }
        } else early.aboveSince = 0
    }

    // ------------------------------------------------------------------ Fehler der Ofensteuerung umgehen
    // Nach dem Holz steht der Ofen auf „Warten“ und zündet die Pellets neu, sobald das Rauchgas unter 100 °C fällt –
    // auch wenn der Raum schon wärmer als das Ziel ist. Dann fördert die Schnecke nach der Zündung nicht, das Feuer
    // geht aus und der Ofen geht in Störung. Die App stoppt ihn vorher (Raum warm) und startet die Pellets erst bei
    // Wärmebedarf – mit „Automatischer Pelletstart“; sonst bleibt er aus.
    private const val WARM_STOP_FROM = 100.0      // Fenster vor dem Neustart des Ofens
    private const val WARM_STOP_BELOW = 115.0
    private const val WARM_RESTART_HYST = 0.5     // Neustart, wenn der Raum so weit unter dem Ziel ist
    @Volatile private var woodSeenAt = 0L

    /** Raumtemperatur und Ziel: Homematic-Raum, wenn die Raumsteuerung läuft, sonst Ofen-Fühler */
    private fun roomAndTarget(s: JSONObject, c: JSONObject): Pair<Double, Double>? {
        if (c.optBoolean("hm_ctrl") && c.optBoolean("expert") && Hmip.connected() && Hmip.ageSeconds().let { it in 0..900 }) {
            Hmip.sensor(c.optString("hm_ctrl_id"))?.optDouble("temp", Double.NaN)?.takeIf { !it.isNaN() }
                ?.let { return it to hmTarget(c) }
        }
        val r = s.optString("room_temp").toDoubleOrNull(); val g = s.optString("target_temp").toDoubleOrNull()
        return if (r != null && g != null) r to g else null
    }

    /** Braucht der Raum Wärme? Ohne Temperaturen: im Zweifel ja (Verhalten wie bisher) */
    private fun needHeat(s: JSONObject, c: JSONObject): Boolean = roomAndTarget(s, c)?.let { (r, g) -> r < g } ?: true

    private fun clearWarmHold() { val c = cfg(); if (c.has("warm_hold")) { c.remove("warm_hold"); saveCfg(c) } }

    private fun warmGuard(s: JSONObject) {
        val c = cfg()
        val st = s.optString("state")
        val t = smoke(s)
        val hold = c.optJSONObject("warm_hold")
        if (c.optBoolean("halted")) { if (hold != null) clearWarmHold(); return }
        // automatischer Neustart nur mit „Automatischer Pelletstart“; läuft die Homematic-Raumsteuerung, startet die selbst
        val thermoOn = c.optBoolean("hm_ctrl") && c.optBoolean("expert")
        val autoStart = c.optBoolean("early_restart") && c.optBoolean("expert") && !thermoOn
        if (hold != null) {
            if (st in PELLET_RUN || st in setOf("2", "4", "32")) { clearWarmHold(); return }   // läuft wieder mit Pellets
            val rt = roomAndTarget(s, c)
            val info = JSONObject().put("active", true)
            s.put("warmhold", info).put("state_text", "Bereit – Raum warm")
            if (autoStart && !schedBlocks(c) && rt != null && rt.first < rt.second - WARM_RESTART_HYST && (t == null || t < 100)) {
                set("misc.start", "1")
                clearWarmHold()
                plat.alert(Alerts.EARLY, "Pellets starten", "Raum %.1f °C unter Ziel %.1f °C".format(rt.first, rt.second))
                info.put("active", false); return
            }
            info.put("msg", when {
                thermoOn -> "Neustart nach dem Holz verhindert (Raum war warm) – die Raumsteuerung startet bei Bedarf."
                autoStart -> "Neustart nach dem Holz verhindert, Raum ist warm. Pellets starten, wenn er unter %.1f °C fällt.".format((rt?.second ?: c.optDouble("hm_ctrl_target", 21.0)) - WARM_RESTART_HYST)
                else -> "Neustart nach dem Holz verhindert, Raum war warm. Ofen bleibt aus („Automatischer Pelletstart“ ist aus)."
            })
            return
        }
        // Ende des Holzbetriebs: braucht der Raum überhaupt Wärme? Der Ofen bleibt oft noch unter 100 °C auf
        // „Holzbetrieb“ und geht dann über „Warten“ direkt in die Zündung – deshalb schon im Holzbetrieb
        // eingreifen, sobald das Rauchgas unter 115 °C fällt (Holz fast abgebrannt), und in „Warten“ nach dem Holz.
        if (st == "9") woodSeenAt = System.currentTimeMillis()
        if (t == null || t >= WARM_STOP_BELOW) return
        val afterWood = System.currentTimeMillis() - woodSeenAt < 4 * 3600_000L
        val trigger = st == "9" || (st == "0" && (t >= WARM_STOP_FROM || afterWood))
        if (!trigger) return
        val rt = roomAndTarget(s, c) ?: return
        if (rt.first < rt.second) return   // Wärmebedarf -> der Ofen darf selbst zünden
        stopBy("Neustart nach dem Holz verhindert – Raum warm")
        c.put("warm_hold", JSONObject().put("since", System.currentTimeMillis()).put("room", rt.first).put("target", rt.second))
        saveCfg(c)
        plat.alert(Alerts.EARLY, "Fehlzündung verhindert",
            "Raum %.1f °C, Ziel %.1f °C: Die Ofensteuerung hätte jetzt neu gezündet, ohne danach Pellets zu fördern. ".format(rt.first, rt.second) +
                (if (autoStart) "Die App startet die Pellets, sobald es kälter wird." else if (thermoOn) "Die Raumsteuerung startet bei Bedarf." else "Der Ofen bleibt aus."))
        s.put("warmhold", JSONObject().put("active", true).put("msg", "Neustart nach dem Holz verhindert, Raum ist warm."))
            .put("state_text", "Bereit – Raum warm")
    }

    // ------------------------------------------------------------------ Heizkörper im Ofenraum (Homematic IP)
    // Brennt der Ofen sicher (Rauchgas 5 min über 100 °C), wird die Heizgruppe des Raums auf „manuell“ mit
    // niedriger Solltemperatur gestellt (Ventile zu). Ist der Ofen aus und das Rauchgas auf Raumtemperatur
    // abgekühlt, geht der Raum zurück an Homematic: vorheriger Zustand, meist der Wochenplan.
    // Bewusst nach Rauchgas, nicht nach Ofen-Zustand: der kann nach dem Abbrennen noch „Holzbetrieb“ zeigen.
    class Valve { var offSince = 0L; var lastTry = 0L; var hotSince = 0L }
    val valve = Valve()
    @Volatile var lastStatusAt = 0L
    private const val VALVE_HOT_SMOKE = 100.0          // darüber brennt sicher ein Feuer
    private const val VALVE_CLOSE_HOLD = 5 * 60_000L   // so lange muss es brennen, bevor die Heizkörper zugehen
    private const val VALVE_COLD_MARGIN = 8.0          // „kalt“ = Rauchgas höchstens so viel über Raumtemperatur
    private const val VALVE_COLD_SMOKE = 50.0          // … oder, ohne Raumtemperatur, unter diesem Wert
    private const val VALVE_OPEN_HOLD = 5 * 60_000L    // so lange muss er kalt sein, bevor sie wieder aufgehen
    private const val VALVE_RETRY = 2 * 60_000L

    private fun valveNotify(title: String, text: String) {
        if (cfg().optBoolean("notify_state", true)) plat.notifyState(title, text)
    }

    private fun valveOpen(c: JSONObject, closed: JSONObject) {
        Hmip.restoreValves(closed.optString("id"), closed.optString("mode"), closed.optDouble("set", Double.NaN))
        c.remove("hm_valve_closed"); saveCfg(c); valve.offSince = 0
        valveNotify("Heizkörper wieder auf", "${closed.optString("label")}: zurück auf ${if (closed.optString("mode") == "MANUAL") "%.1f °C".format(closed.optDouble("set")) else "Wochenplan"}")
    }

    /** Vor dem Trennen von Homematic: geschlossene Heizkörper wieder öffnen */
    fun valveRelease() {
        val c = cfg(); val closed = c.optJSONObject("hm_valve_closed") ?: return
        try { valveOpen(c, closed) } catch (e: Exception) { }
    }

    /** Aufruf ohne Ofen-Verbindung: nach 30 min ohne Status die Heizkörper sicherheitshalber öffnen */
    fun valveOfflineCheck() {
        if (!Control.active()) return
        val c = cfg(); val closed = c.optJSONObject("hm_valve_closed") ?: return
        if (lastStatusAt != 0L && System.currentTimeMillis() - lastStatusAt < 30 * 60_000L) return
        if (System.currentTimeMillis() - valve.lastTry < VALVE_RETRY) return
        valve.lastTry = System.currentTimeMillis()
        try { valveOpen(c, closed) } catch (e: Exception) { }
    }

    private fun valveCheck(s: JSONObject) {
        val c = cfg()
        val halted = c.optBoolean("halted")
        val on = c.optBoolean("hm_valve") && !halted
        val closed = c.optJSONObject("hm_valve_closed")
        val info = JSONObject().put("enabled", c.optBoolean("hm_valve")).put("closed", closed != null)
        s.put("valve", info)
        if (halted && closed == null) { if (c.optBoolean("hm_valve")) info.put("msg", "pausiert – Ofen ausgeschaltet"); return }
        if (!on && closed == null) return
        if (!Hmip.connected()) { info.put("msg", "Homematic nicht verbunden"); return }
        val id = c.optString("hm_valve_id")
        val now = System.currentTimeMillis()
        // Funktion ausgeschaltet oder anderer Raum gewählt -> alten Raum sofort zurückstellen
        if (closed != null && (!on || closed.optString("id") != id)) {
            if (now - valve.lastTry < VALVE_RETRY) { info.put("msg", "öffnet gleich wieder"); return }
            valve.lastTry = now
            valveOpen(c, closed); info.put("closed", false).put("msg", "wieder auf"); return
        }
        Hmip.refresh()
        val sen = Hmip.sensor(id)
        info.put("label", sen?.optString("label") ?: closed?.optString("label") ?: "")
        if (sen == null || !id.startsWith("g:")) { info.put("msg", "Raum nicht gefunden"); return }
        val smoke = s.optString("smoke_temp").toDoubleOrNull()
        if (smoke == null) { info.put("msg", "Rauchgastemperatur unbekannt – keine Änderung"); return }
        val room = s.optString("room_temp").toDoubleOrNull()
        val coldAt = room?.let { it + VALVE_COLD_MARGIN } ?: VALVE_COLD_SMOKE
        val pellets = s.optString("state") in PELLET_RUN
        val burning = smoke >= VALVE_HOT_SMOKE
        val cold = !pellets && smoke <= coldAt
        if (closed == null) {
            valve.offSince = 0
            if (!burning) {
                valve.hotSince = 0
                info.put("msg", "auf – schließen, sobald der Ofen sicher brennt (Rauchgas über ${VALVE_HOT_SMOKE.toInt()} °C)"); return
            }
            if (valve.hotSince == 0L) valve.hotSince = now
            val at = valve.hotSince + VALVE_CLOSE_HOLD
            if (now < at) { info.put("msg", "Ofen brennt – Heizkörper schließen um ${hhmm(at)}"); return }
            if (now - valve.lastTry < VALVE_RETRY) { info.put("msg", "schließt gleich – letzter Versuch fehlgeschlagen"); return }
            valve.lastTry = now
            val temp = c.optDouble("hm_valve_temp", 5.0)
            Hmip.closeValves(id, temp)
            // Zustand VOR der Übernahme merken – genau dahin geht es später zurück
            c.put("hm_valve_closed", JSONObject().put("id", id).put("label", sen.optString("label"))
                .put("mode", sen.optString("mode").ifBlank { "AUTOMATIC" })
                .put("set", sen.optDouble("set", Double.NaN).let { if (it.isNaN()) JSONObject.NULL else it }).put("since", now))
            saveCfg(c)
            valveNotify("Heizkörper zu", "${sen.optString("label")}: Ofen brennt – Heizkörper auf %.1f °C".format(temp))
            info.put("closed", true).put("msg", "zu – Ofen heizt")
            return
        }
        valve.hotSince = 0
        if (!cold) {
            valve.offSince = 0
            info.put("msg", if (burning || pellets) "zu seit ${hhmm(closed.optLong("since"))} – Ofen heizt"
                else "zu – Ofen kühlt ab (Rauchgas ${smoke.toInt()} °C), zurück an Homematic bei ${coldAt.toInt()} °C")
            return
        }
        if (valve.offSince == 0L) valve.offSince = now
        val at = valve.offSince + VALVE_OPEN_HOLD
        if (now >= at && now - valve.lastTry >= VALVE_RETRY) {
            valve.lastTry = now
            valveOpen(c, closed); info.put("closed", false).put("msg", "wieder bei Homematic – Ofen kalt")
        } else info.put("msg", "Ofen kalt – zurück an Homematic um ${hhmm(maxOf(at, now))}")
    }

    // ------------------------------------------------------------------ Raumsteuerung (Homematic IP)
    // Startet den Ofen, wenn der gewählte Raum 0,5 °C unter dem Ziel liegt, und stoppt ihn 0,5 °C darüber.
    // Schutz für Ofen und Zünder: mindestens 60 min Laufzeit, mindestens 30 min Pause.
    // Start-/Stoppzeitpunkte müssen einen Neustart der App überstehen, sonst beginnen Mindestpause und
    // Mindestlaufzeit nach jedem Neustart (Android beendet die App, Handy-Neustart, Update) wieder bei null.
    class Thermo {
        var lastStart: Long get() = timeGet("th_last_start"); set(v) = timeSet("th_last_start", v)
        var lastStop: Long get() = timeGet("th_last_stop"); set(v) = timeSet("th_last_stop", v)
        var waitStartSent = 0L
        var lastBoilerSet = 0L
    }
    val thermo = Thermo()
    private const val TH_HYST = 0.5
    private const val TH_MIN_RUN = 60 * 60_000L
    private const val TH_MIN_PAUSE = 30 * 60_000L
    private val TH_STOPPED = setOf("14", "23")

    private fun hhmm(ms: Long) = java.text.SimpleDateFormat("HH:mm", java.util.Locale.GERMANY).format(java.util.Date(ms))

    /** Eigenes Ziel des Ofens mindestens 2 °C über das Homematic-Ziel heben, damit er nicht vorher
     *  von selbst auf kleine Flamme geht. Der alte Wert wird gemerkt (hm_prev_boiler). */
    private fun raiseBoilerTarget(c: JSONObject, s: JSONObject, target: Double) {
        val want = minOf(35, Math.ceil(target + 2.0).toInt())
        val cur = s.optString("target_temp").toDoubleOrNull() ?: return
        val now = System.currentTimeMillis()
        if (cur >= want || now - thermo.lastBoilerSet < 60_000L) return
        thermo.lastBoilerSet = now
        if (!c.has("hm_prev_boiler")) { c.put("hm_prev_boiler", Math.round(cur).toInt()); saveCfg(c) }
        try { set("boiler.temp", want.toString()); s.put("target_temp", want) } catch (e: Exception) { }
    }

    /** Beim Zurückschalten auf den Ofen-Fühler: gemerkte Ofen-Zieltemperatur wiederherstellen.
     *  Der gemerkte Wert wird erst nach erfolgreichem Senden gelöscht; schlägt es fehl (Ofen nicht erreichbar),
     *  versucht thermoCheck() es später erneut. Rückgabe: true = nichts mehr offen. */
    fun restoreBoilerTarget(c: JSONObject): Boolean {
        if (!c.has("hm_prev_boiler")) return true
        val prev = c.optInt("hm_prev_boiler")
        return try {
            set("boiler.temp", prev.toString())
            c.remove("hm_prev_boiler")
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun thermoCheck(s: JSONObject) {
        val c = cfg()
        val info = JSONObject().put("enabled", c.optBoolean("hm_ctrl"))
        s.put("thermo", info)
        if (!c.optBoolean("hm_ctrl") || !c.optBoolean("expert")) {
            // Raumsteuerung aus (oder ohne Expertenmodus nicht erlaubt): ein noch offenes Zurückstellen der
            // Ofen-Zieltemperatur nachholen – höchstens einmal pro Minute versuchen
            val now = System.currentTimeMillis()
            if (c.has("hm_prev_boiler") && now - thermo.lastBoilerSet >= 60_000L) {
                thermo.lastBoilerSet = now
                if (restoreBoilerTarget(c)) saveCfg(c)
            }
            if (!c.optBoolean("hm_ctrl")) return
            info.put("enabled", false).put("msg", "nur im Expertenmodus"); return
        }
        if (c.optBoolean("halted")) { info.put("msg", "pausiert – Ofen ausgeschaltet"); return }
        if (!Hmip.connected()) { info.put("msg", "Homematic nicht verbunden"); return }
        Hmip.refresh()
        val sen = Hmip.sensor(c.optString("hm_ctrl_id"))
        val target = hmTarget(c)
        info.put("target", target)
        raiseBoilerTarget(c, s, target)
        if (sen == null) { info.put("msg", "Raum nicht gefunden"); return }
        val t = sen.optDouble("temp", Double.NaN)
        info.put("label", sen.optString("label")).put("temp", if (t.isNaN()) JSONObject.NULL else t)
        if (t.isNaN()) { info.put("msg", "keine Temperatur"); return }
        if (Hmip.ageSeconds() > 15 * 60) { info.put("msg", "pausiert – Homematic-Werte zu alt"); return }
        val st = s.optString("state")
        if (st == "9" || man.wood || early.stopped) { info.put("msg", "pausiert (Holzbetrieb)"); return }
        if (man.active) { info.put("msg", "pausiert (Handbetrieb)"); return }
        if (schedBlocks(c)) { info.put("msg", "Zeitplan: aus bis ${schedInfo().optString("next_text")}"); return }
        val now = System.currentTimeMillis()
        if (st != "0") thermo.waitStartSent = 0
        when {
            t <= target - TH_HYST && st in TH_STOPPED -> {
                val ok = now - thermo.lastStop >= TH_MIN_PAUSE
                if (ok) {
                    set("misc.start", "1"); thermo.lastStart = now
                    info.put("msg", "Ofen gestartet – Raum zu kalt")
                } else info.put("msg", "zu kalt – Start um ${hhmm(thermo.lastStop + TH_MIN_PAUSE)} (Mindestpause)")
            }
            t >= target + TH_HYST && st in PELLET_RUN -> {
                val ok = now - thermo.lastStart >= TH_MIN_RUN
                if (ok) {
                    stopBy("Raumsteuerung – Raum warm genug"); thermo.lastStop = now
                    info.put("msg", "Ofen gestoppt – Raum warm genug")
                } else info.put("msg", "warm genug – Stopp um ${hhmm(thermo.lastStart + TH_MIN_RUN)} (Mindestlaufzeit)")
            }
            st in TH_STOPPED -> info.put("msg", "aus – startet unter ${"%.1f".format(target - TH_HYST)} °C")
            st in PELLET_RUN || st in setOf("2", "4", "32") -> info.put("msg", "heizt – stoppt ab ${"%.1f".format(target + TH_HYST)} °C")
            // „Warten“: Ofen ist bereit, brennt aber nicht – die App übernimmt Start und Stopp
            st == "0" && t >= target + TH_HYST -> {
                stopBy("Raumsteuerung – Raum warm genug") // brennt nicht -> keine Mindestlaufzeit, keine Pause nötig
                thermo.waitStartSent = 0
                info.put("msg", "Ofen gestoppt – Raum warm genug (war in „Warten“)")
            }
            st == "0" && t <= target - TH_HYST -> {
                when {
                    now - thermo.lastStop < TH_MIN_PAUSE ->
                        info.put("msg", "zu kalt – Start um ${hhmm(thermo.lastStop + TH_MIN_PAUSE)} (Mindestpause)")
                    thermo.waitStartSent == 0L || now - thermo.waitStartSent >= 10 * 60_000L -> {
                        set("misc.start", "1"); thermo.lastStart = now; thermo.waitStartSent = now
                        info.put("msg", "Ofen gestartet – Raum zu kalt (war in „Warten“)")
                    }
                    now - thermo.waitStartSent < 5 * 60_000L ->
                        info.put("msg", "Startbefehl gesendet – warte auf Zündung")
                    else ->
                        info.put("msg", "Ofen startet aus „Warten“ nicht – neuer Versuch um ${hhmm(thermo.waitStartSent + 10 * 60_000L)}")
                }
            }
            st == "0" -> { thermo.waitStartSent = 0; info.put("msg", "Ofen wartet – Raum im Zielbereich") }
            else -> info.put("msg", "wartet – Ofen meldet „${s.optString("state_text")}“")
        }
    }

    // ------------------------------------------------------------------ Automatische Heizstufe
    // Je näher die Raumtemperatur am Ziel ist, desto kleiner die Heizstufe; sinkt sie wieder, geht die Stufe hoch.
    // Abstand zum Ziel: ab 1,5 °C darunter Hoch, ab 0,5 °C Mittel, darüber Niedrig. 0,2 °C Hysterese
    // und mindestens 10 min zwischen zwei Wechseln, damit die Stufe nicht ständig springt.
    private const val AP_HIGH = 1.5
    private const val AP_MID = 0.5
    private const val AP_HYST = 0.2
    private const val AP_MIN_GAP = 10 * 60_000L
    private val AP_PCT = mapOf(1 to "10", 2 to "50", 3 to "100")
    private val AP_NAME = mapOf(1 to "Niedrig", 2 to "Mittel", 3 to "Hoch")
    var apLastSet: Long get() = timeGet("ap_last_set"); set(v) = timeSet("ap_last_set", v)

    fun autoPowerOn() = cfg().optBoolean("auto_power")

    private fun autoPowerCheck(s: JSONObject) {
        val c = cfg()
        val info = JSONObject().put("enabled", c.optBoolean("auto_power"))
        s.put("autopower", info)
        if (!c.optBoolean("auto_power")) return
        if (c.optBoolean("halted")) { info.put("msg", "pausiert – Ofen ausgeschaltet"); return }
        schedWindow(c)?.takeIf { it.f.stufe in 1..3 }?.let { info.put("msg", "pausiert – Zeitplan mit fester Stufe"); return }
        val st = s.optString("state")
        if (st == "9" || man.wood) { info.put("msg", "pausiert (Holzbetrieb)"); return }
        if (man.active) { info.put("msg", "pausiert (Handbetrieb)"); return }
        // Welche Temperatur zählt: Homematic-Raum (wenn die Raumsteuerung aktiv ist) oder Ofen-Fühler
        val th = s.optJSONObject("thermo")
        val hm = c.optBoolean("hm_ctrl") && c.optBoolean("expert") && th != null && th.has("target") &&
            th.opt("temp") is Number && Hmip.ageSeconds() <= 15 * 60
        val t = if (hm) th!!.optDouble("temp") else s.optString("room_temp").toDoubleOrNull()
        val target = if (hm) th!!.optDouble("target") else s.optString("target_temp").toDoubleOrNull()
        if (t == null || target == null || t.isNaN() || target.isNaN()) { info.put("msg", "keine Temperatur"); return }
        val cur = mapOf("10" to 1, "50" to 2, "100" to 3)[s.optString("fixed_power").substringBefore('.')]
        val d = target - t
        // gewünschte Stufe mit Hysterese um die aktuelle herum
        val h = AP_HYST
        val want = when (cur) {
            3 -> if (d < AP_HIGH - h) (if (d < AP_MID - h) 1 else 2) else 3
            2 -> if (d >= AP_HIGH + h) 3 else if (d < AP_MID - h) 1 else 2
            1 -> if (d >= AP_MID + h) (if (d >= AP_HIGH + h) 3 else 2) else 1
            else -> if (d >= AP_HIGH) 3 else if (d >= AP_MID) 2 else 1
        }
        info.put("level", cur ?: JSONObject.NULL).put("want", want)
        val src = if (hm) "Raum" else "Ofen-Fühler"
        val diff = "%.1f".format(java.util.Locale.GERMANY, kotlin.math.abs(d))
        val where = if (d > 0) "$diff °C unter Ziel" else "$diff °C über Ziel"
        if (st !in PELLET_RUN) { info.put("msg", "aktiv, sobald der Ofen heizt"); return }
        if (cur == want) { info.put("msg", "${AP_NAME[want]} – $src $where"); return }
        val now = System.currentTimeMillis()
        if (cur != null && now - apLastSet < AP_MIN_GAP) {
            info.put("msg", "wechselt um ${hhmm(apLastSet + AP_MIN_GAP)} auf ${AP_NAME[want]} – $src $where"); return
        }
        set("regulation.fixed_power", AP_PCT.getValue(want)); apLastSet = now
        s.put("fixed_power", AP_PCT.getValue(want)); info.put("level", want)
        info.put("msg", "auf ${AP_NAME[want]} gestellt – $src $where")
        if (c.optBoolean("notify_state", true) && cur != null)
            try { plat.notifyState("Heizstufe ${AP_NAME[want]}", "$src $where") } catch (e: Exception) { }
    }

    // ------------------------------------------------------------------ Hauptschalter (Ausschalten / Starten)
    // „Ausschalten“ stoppt den Ofen und pausiert ALLE Automatiken der App (Raumsteuerung, Pellet-Neustart nach Holz,
    // Pellets früher stoppen, Heizkörper-Steuerung), bis wieder „Starten“ gedrückt wird. Die Einstellungen bleiben erhalten.
    // Wird der Ofen am Gerät oder in der Aduro-App gestartet, gilt das ebenfalls als „Starten“.
    private val HALT_RUNNING = setOf("2", "4", "5", "6", "32")
    private var haltLastStop = 0L

    fun halted() = cfg().optBoolean("halted")

    /** Stopp-Taste am Ofen (oder in der Aduro-App): Ofen meldet neu „Per Taste gestoppt“ (14), ohne dass die App
     *  in den letzten 5 min einen Stoppbefehl gesendet hat -> wie „Ausschalten“ behandeln. Stopps des Ofens selbst
     *  (Raumtemperatur erreicht -> „Warten“, Alarme) und das Ende des Holzbetriebs (Zustand 9) zählen nicht. */
    /** Wer hat den Ofen gestoppt? Für „Per Taste gestoppt“ / „Durch Timer gestoppt“ auf der Startseite */
    private fun stopInfo(s: JSONObject, prev: String?, st: String) {
        val c0 = cfg()
        if (c0.optBoolean("halted")) {
            // seit wann und warum „Ausgeschaltet“ – sonst rätselt man nach Stunden, woher das kommt
            val ha = c0.optLong("halted_at")
            if (ha > 0) {
                val d = java.util.Date(ha)
                val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.GERMANY).let { it.format(d) == it.format(java.util.Date()) }
                val wann = java.text.SimpleDateFormat(if (today) "'heute' HH:mm" else "dd.MM. HH:mm", java.util.Locale.GERMANY).format(d)
                val ls = c0.optJSONObject("last_stop")
                val why = when {
                    c0.optBoolean("halted_ext") -> "am Ofen gestoppt"
                    ls != null && kotlin.math.abs(ls.optLong("at") - ha) < 2 * 60_000L -> ls.optString("why")
                    else -> ""
                }
                s.put("stop_info", "Ausgeschaltet seit $wann" + (if (why.isNotBlank()) " ($why)" else "") + ".")
            }
            return
        }
        val stopped = st in setOf("14", "23")
        if (!stopped) { if (timeRaw("stopped_at") > 0) timeDel("stopped_at"); return }
        val now = System.currentTimeMillis()
        if (prev != null && prev !in setOf("14", "23")) timeSet("stopped_at", now)
        val since = timeRaw("stopped_at")
        val ls = cfg().optJSONObject("last_stop")
        val at = ls?.optLong("at") ?: 0L
        val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.GERMANY)
        val txt = when {
            // App-Stopp passt zeitlich zum Wechsel auf „gestoppt“
            at > 0 && since > 0 && at in (since - 5 * 60_000L)..(since + 60_000L) ->
                "Gestoppt um ${fmt.format(java.util.Date(at))} durch die App: ${ls!!.optString("why")}"
            since > 0 -> "Gestoppt um ${fmt.format(java.util.Date(since))} – nicht durch diese App (am Ofen, per Aduro-App oder von der Ofensteuerung selbst)"
            at > 0 && now - at < 12 * 3600_000L -> "Zuletzt von der App gestoppt um ${fmt.format(java.util.Date(at))}: ${ls!!.optString("why")}"
            else -> return
        }
        s.put("stop_info", txt)
    }

    private fun externalStopCheck(prev: String?, st: String) {
        // 14 = „Per Taste gestoppt“ (23 = Timer zählt nicht); vorher heizend, „Warten“ oder „Fallschacht heiß“
        if (prev == null || st != "14" || (prev !in HALT_RUNNING && prev !in setOf("0", "11")) || early.stopped) return
        if (System.currentTimeMillis() - appStopAt < 5 * 60_000L) return
        val c = cfg()
        if (c.optBoolean("halted")) return
        cancelEarly(); early.aboveSince = 0
        c.put("halted", true).put("halted_at", System.currentTimeMillis()).put("halted_seen_off", true).put("halted_ext", true)
        saveCfg(c)
        if (man.active || man.deadline.isNotEmpty()) try { manualAllOff() } catch (e: Exception) { }
        valveRelease()
        plat.notifyState("Ofen am Gerät ausgeschaltet",
            "Die App behandelt das wie „Ausschalten“: Automatiken pausiert, nichts startet von selbst. Wieder an mit „Starten“ in der App oder am Ofen.")
    }

    fun halt() {
        cancelEarly(); early.aboveSince = 0; clearWarmHold()
        val c = cfg()
        c.put("halted", true).put("halted_at", System.currentTimeMillis()).put("halted_seen_off", false); c.remove("halted_ext"); saveCfg(c)
        if (man.active || man.deadline.isNotEmpty()) try { manualAllOff() } catch (e: Exception) { }
        if (Control.isHolder()) valveRelease()
        haltLastStop = System.currentTimeMillis()
        stopBy(stopWhy.ifBlank { "Ofen aus" })
    }

    fun resume() {
        cancelEarly(); clearWarmHold()
        val c = cfg()
        for (k in listOf("halted", "halted_at", "halted_seen_off", "halted_ext")) c.remove(k)
        saveCfg(c)
        thermo.lastStart = System.currentTimeMillis()
        set("misc.start", "1")
    }

    /** true = ausgeschaltet; trägt den Zustand in den Status ein */
    private fun haltCheck(s: JSONObject, act: Boolean): Boolean {
        val c = cfg()
        if (!c.optBoolean("halted")) { s.put("halted", false); return false }
        if (!act) {   // Zustand kommt vom steuernden Gerät – hier nur anzeigen
            s.put("halted", true).put("halted_at", c.optLong("halted_at")).put("halted_ext", c.optBoolean("halted_ext"))
            return true
        }
        val st = s.optString("state")
        val now = System.currentTimeMillis()
        if (st !in HALT_RUNNING && st != "9") {
            if (!c.optBoolean("halted_seen_off")) { c.put("halted_seen_off", true); saveCfg(c) }
        } else if (c.optBoolean("halted_seen_off") && st in HALT_RUNNING) {
            // nach dem Stopp von außen (Taste am Ofen / Aduro-App) wieder gestartet -> wie „Starten“
            for (k in listOf("halted", "halted_at", "halted_seen_off", "halted_ext")) c.remove(k)
            saveCfg(c)
            plat.notifyState("Ofen wieder eingeschaltet", "Außerhalb der App gestartet – die Automatiken der App sind wieder aktiv.")
            s.put("halted", false); return false
        } else if (st in HALT_RUNNING && now - haltLastStop > 2 * 60_000L) {
            // Stoppbefehl ist offenbar nicht angekommen -> noch einmal senden
            haltLastStop = now
            try { stopBy("Ofen aus") } catch (e: Exception) { }
        }
        s.put("halted", true).put("halted_at", c.optLong("halted_at")).put("halted_ext", c.optBoolean("halted_ext"))
        return true
    }

    // ------------------------------------------------------------------ Expertenmodus
    // Sicherheitsrelevante Funktionen (Handbetrieb, Ofen-Werte schreiben, Pellets früher stoppen/Neustart,
    // Raumsteuerung mit selbsttätigem Start) gehen nur, wenn der Expertenmodus nach Bestätigung der Hinweise an ist.
    const val EXPERT_TEXT_VERSION = 1

    fun expert() = cfg().optBoolean("expert")

    fun requireExpert() { if (!expert()) throw StoveError("Nur im Expertenmodus möglich (Einstellungen → Expertenmodus).") }

    fun setExpert(on: Boolean, ackVersion: Int) {
        val c = cfg()
        if (on) {
            if (ackVersion < EXPERT_TEXT_VERSION) throw StoveError("Bitte zuerst Sicherheitshinweis und Haftungsausschluss bestätigen.")
            c.put("expert", true).put("expert_ack", JSONObject().put("v", ackVersion).put("at", System.currentTimeMillis()))
            saveCfg(c); return
        }
        // Ausschalten: alles Sicherheitsrelevante beenden und abschalten
        if (man.active || man.deadline.isNotEmpty()) try { manualAllOff() } catch (e: Exception) { }
        cancelEarly(); early.aboveSince = 0
        if (c.optBoolean("hm_ctrl")) restoreBoilerTarget(c)
        c.put("expert", false).put("hm_ctrl", false).put("early_stop", false).put("early_restart", false)
        saveCfg(c)
    }

    // ------------------------------------------------------------------ App ganz beenden
    /** Vor dem Beenden: alles zurückstellen, was ohne die App sonst falsch stehen bliebe. Der Ofen selbst bleibt, wie er ist. */
    fun appQuit() {
        // Hat dieses Handy die Steuerung, geht sie an den Raspi zurück – der macht nahtlos weiter
        try { Control.handOverOnQuit() } catch (e: Exception) { }
        val holder = Control.isHolder()
        if (holder) { cancelEarly(); early.aboveSince = 0 }
        if (man.active || man.deadline.isNotEmpty()) try { manualAllOff() } catch (e: Exception) { }
        if (holder) valveRelease()
        val c = cfg()
        if (holder && c.optBoolean("hm_ctrl")) restoreBoilerTarget(c)
        c.remove("app_off"); c.put("app_on", false); saveCfg(c)
    }

    // ------------------------------------------------------------------ Abschaltzeit
    // Schaltet den Ofen zur eingestellten Zeit aus – genau wie „Ausschalten“ (alle Automatiken pausiert, bis
    // wieder „Ofen an“). Ist der Ofen zur Abschaltzeit nicht erreichbar, wird bis zu 60 min lang nachgeholt.
    // Zeitlogik in Abschaltung.kt (mit Tests); hier nur Speichern, Ausführen und Melden.
    // Ausgeführt wird nur auf dem Gerät mit der Steuerung (Raspi oder Handy).

    fun shutoffPlan(c: JSONObject = cfg()): Abschaltung.Plan {
        val o = c.optJSONObject("shutoff") ?: return Abschaltung.Plan()
        val d = o.optJSONArray("days")
        return Abschaltung.Plan(
            mode = o.optString("mode", "off").takeIf { it in Abschaltung.MODES } ?: "off",
            time = o.optString("time"),
            date = o.optString("date"),
            days = List(7) { d?.optString(it, "") ?: "" },
            warn = o.optBoolean("warn", true),
        )
    }

    private val zone get() = java.time.ZoneId.systemDefault()
    private fun ms(t: java.time.LocalDateTime) = t.atZone(zone).toInstant().toEpochMilli()
    private val SO_KEYS = listOf("shutoff_done", "shutoff_skip", "shutoff_warned", "sched_on_done", "sched_set_done", "sched_off_done")

    /** Zeitstempel der Abschaltzeit für die Übergabe der Steuerung */
    fun shutoffTimes(): JSONObject = JSONObject().also { o -> for (k in SO_KEYS) timeRaw(k).takeIf { it > 0 }?.let { o.put(k, it) } }

    fun applyShutoffTimes(o: JSONObject) {
        for (k in SO_KEYS) if (o.has(k)) timeSet(k, o.optLong(k)) else if (k != "shutoff_done" && k != "sched_off_done") timeDel(k)
    }

    /** Für Oberfläche und Status: Modus, nächste Abschaltung, ausgelassen? */
    fun shutoffInfo(): JSONObject {
        val p = shutoffPlan()
        val now = java.time.LocalDateTime.now(zone)
        val info = JSONObject().put("mode", p.mode).put("warn", p.warn)
        if (p.mode == "off") return info
        val nx = Abschaltung.next(p, now)
        if (nx == null) return info.put("msg", "keine weitere Abschaltung geplant")
        val skipped = timeRaw("shutoff_skip") == ms(nx)
        return info.put("next", ms(nx)).put("next_text", Abschaltung.label(nx, now)).put("skipped", skipped)
    }

    fun setShutoff(b: JSONObject): JSONObject {
        val mode = b.optString("mode")
        if (mode !in Abschaltung.MODES) throw StoveError("Unbekannter Modus")
        val o = JSONObject().put("mode", mode).put("warn", b.optBoolean("warn", true))
        val now = java.time.LocalDateTime.now(zone)
        when (mode) {
            "once", "daily" -> {
                val tm = b.optString("time").trim()
                if (Abschaltung.parseTime(tm) == null) throw StoveError("Bitte eine Uhrzeit wählen")
                o.put("time", tm)
                if (mode == "once") o.put("date", Abschaltung.onceDate(tm, now).toString())
            }
            "week" -> {
                val arr = b.optJSONArray("days")
                val days = List(7) { i ->
                    val v = arr?.optString(i, "")?.trim() ?: ""
                    if (v.isEmpty()) "" else v.takeIf { Abschaltung.parseTime(it) != null }
                        ?: throw StoveError("Ungültige Uhrzeit")
                }
                if (days.all { it.isEmpty() }) throw StoveError("Bitte mindestens einen Tag wählen")
                o.put("days", org.json.JSONArray(days))
            }
        }
        val c = cfg(); c.put("shutoff", o); saveCfg(c)
        // Nur Zeiten ab jetzt zählen – sonst ginge der Ofen sofort aus, wenn man um 22:10 „täglich 22:00“ einstellt
        timeSet("shutoff_done", System.currentTimeMillis())
        timeDel("shutoff_skip"); timeDel("shutoff_warned")
        plat.clearAlert(Alerts.SHUTOFF)
        return shutoffInfo()
    }

    /** Nächste Abschaltung auslassen (on = true) bzw. doch ausführen (on = false) */
    fun shutoffSkip(on: Boolean): JSONObject {
        val nx = Abschaltung.next(shutoffPlan(), java.time.LocalDateTime.now(zone))
            ?: throw StoveError("Keine Abschaltung geplant")
        if (on) timeSet("shutoff_skip", ms(nx)) else timeDel("shutoff_skip")
        plat.clearAlert(Alerts.SHUTOFF)
        return shutoffInfo()
    }

    @Synchronized
    private fun shutoffCheck(s: JSONObject, act: Boolean) {
        val p = shutoffPlan()
        val now = java.time.LocalDateTime.now(zone)
        // Noch nie etwas gespeichert (z. B. erste Version mit Abschaltzeit): nur Zeiten ab jetzt zählen
        if (timeRaw("shutoff_done") <= 0L) timeSet("shutoff_done", System.currentTimeMillis())
        if (act) {
            val due = Abschaltung.due(p, now)
            if (due != null && ms(due) > timeRaw("shutoff_done")) {
                val dueMs = ms(due)
                val hm = "%02d:%02d".format(due.hour, due.minute)
                when {
                    timeRaw("shutoff_skip") == dueMs -> timeSet("shutoff_done", dueMs)   // ausgelassen
                    halted() -> timeSet("shutoff_done", dueMs)                            // ist schon aus
                    else -> {
                        stopWhy = "Abschaltzeit $hm"
                        halt()                               // wirft, wenn der Ofen nicht antwortet -> nächster Durchlauf versucht es erneut
                        timeSet("shutoff_done", dueMs)
                        s.put("halted", true).put("halted_at", System.currentTimeMillis())
                        plat.clearAlert(Alerts.SHUTOFF)
                        plat.notifyState("Ofen um $hm ausgeschaltet",
                            "Abschaltzeit erreicht. Automatiken sind pausiert, bis du „Ofen an“ drückst.")
                    }
                }
                if (p.mode == "once") { val c = cfg(); c.optJSONObject("shutoff")?.put("mode", "off"); saveCfg(c) }
            }
        }
        s.put("shutoff", shutoffInfo())
        if (!act) return
        // Vorwarnung 15 min vorher, einmal je Abschaltzeit
        val w = Abschaltung.warnFor(shutoffPlan(), now) ?: return
        val wMs = ms(w)
        if (halted() || timeRaw("shutoff_skip") == wMs || timeRaw("shutoff_warned") == wMs) return
        timeSet("shutoff_warned", wMs)
        plat.shutoffWarn("%02d:%02d".format(w.hour, w.minute))
    }

    // ------------------------------------------------------------------ Zeitplan (Wochenprogramm)
    // In den Zeitfenstern soll der Ofen laufen (Zieltemperatur, optional feste Heizstufe), außerhalb ist er aus.
    // Startet den Ofen selbsttätig -> nur im Expertenmodus, nur auf dem Gerät mit der Steuerung, nie wenn
    // „Ausgeschaltet“, nie aus Holzbetrieb/Handbetrieb/Alarm (nur aus 14 und 23) und nur bei Rauchgas < 100 °C.
    // Ausschalten am Fensterende ist ein normaler Stopp (kein „Ausgeschaltet“), damit das nächste Fenster wieder startet.
    // Zeitlogik in Zeitplan.kt (mit Tests).

    fun schedPlan(c: JSONObject = cfg()): Zeitplan.Plan {
        val o = c.optJSONObject("schedule") ?: return Zeitplan.Plan()
        val d = o.optJSONArray("days")
        val tage = List(7) { i ->
            val arr = d?.optJSONArray(i) ?: org.json.JSONArray()
            (0 until arr.length()).mapNotNull { j ->
                val f = arr.optJSONObject(j) ?: return@mapNotNull null
                val von = Zeitplan.minuten(f.optString("from"), false) ?: return@mapNotNull null
                val bis = Zeitplan.minuten(f.optString("to"), true) ?: return@mapNotNull null
                Zeitplan.Fenster(von, bis, f.optDouble("temp", 21.0), f.optInt("level", 0))
            }
        }
        return Zeitplan.Plan(o.optBoolean("on"), tage)
    }

    /** Zeitplan wirksam? (an + Expertenmodus) */
    private fun schedOn(c: JSONObject) = c.optBoolean("expert") && schedPlan(c).on

    /** laufendes Zeitfenster, wenn der Zeitplan wirksam ist */
    fun schedWindow(c: JSONObject = cfg()): Zeitplan.Aktiv? =
        if (!schedOn(c)) null else Zeitplan.aktiv(schedPlan(c), java.time.LocalDateTime.now(zone))

    /** Außerhalb der Zeitfenster dürfen keine Automatiken den Ofen starten */
    fun schedBlocks(c: JSONObject = cfg()): Boolean = schedOn(c) && schedWindow(c) == null

    /** Ziel der Homematic-Raumsteuerung: im Zeitfenster dessen Temperatur, sonst die eingestellte */
    private fun hmTarget(c: JSONObject): Double = schedWindow(c)?.f?.temp ?: c.optDouble("hm_ctrl_target", 21.0)

    private val LEVEL_NAME = mapOf(0 to "Stufe wie eingestellt", 1 to "Niedrig", 2 to "Mittel", 3 to "Hoch")

    fun schedInfo(): JSONObject {
        val c = cfg()
        val p = schedPlan(c)
        val info = JSONObject().put("on", p.on).put("expert", c.optBoolean("expert"))
        if (!p.on) return info
        if (!c.optBoolean("expert")) return info.put("msg", "pausiert – nur im Expertenmodus")
        val now = java.time.LocalDateTime.now(zone)
        Zeitplan.aktiv(p, now)?.let { a ->
            info.put("active", true).put("temp", a.f.temp).put("level", a.f.stufe)
                .put("window", "${Zeitplan.text(a.f.von)}–${Zeitplan.text(a.f.bis)}")
        }
        Zeitplan.naechsterWechsel(p, now)?.let { (t, an) ->
            info.put("next_text", Zeitplan.label(t, now)).put("next_on", an)
        }
        return info
    }

    fun setSchedule(b: JSONObject): JSONObject {
        val on = b.optBoolean("on")
        val c = cfg()
        if (on && !c.optBoolean("expert")) throw StoveError("Der Zeitplan startet den Ofen selbsttätig – nur im Expertenmodus")
        val d = b.optJSONArray("days") ?: org.json.JSONArray()
        val out = org.json.JSONArray()
        val WD = listOf("Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag", "Sonntag")
        for (i in 0 until 7) {
            val arr = d.optJSONArray(i) ?: org.json.JSONArray()
            val fs = mutableListOf<Zeitplan.Fenster>()
            val day = org.json.JSONArray()
            for (j in 0 until arr.length()) {
                val f = arr.optJSONObject(j) ?: continue
                val von = Zeitplan.minuten(f.optString("from"), false) ?: throw StoveError("${WD[i]}: ungültige Beginnzeit")
                val bis = Zeitplan.minuten(f.optString("to"), true) ?: throw StoveError("${WD[i]}: ungültige Endzeit")
                val temp = f.optString("temp").replace(',', '.').toDoubleOrNull() ?: throw StoveError("${WD[i]}: Zieltemperatur fehlt")
                val lvl = f.optInt("level", 0)
                fs += Zeitplan.Fenster(von, bis, temp, lvl)
            }
            Zeitplan.pruefen(fs)?.let { throw StoveError("${WD[i]}: $it") }
            for (f in fs.sortedBy { it.von })
                day.put(JSONObject().put("from", Zeitplan.text(f.von)).put("to", Zeitplan.text(f.bis)).put("temp", f.temp).put("level", f.stufe))
            out.put(day)
        }
        if (on && (0 until 7).all { out.optJSONArray(it).length() == 0 }) throw StoveError("Bitte mindestens ein Zeitfenster eintragen")
        c.put("schedule", JSONObject().put("on", on).put("days", out)); saveCfg(c)
        // Nur Wechsel ab jetzt: ein gerade laufendes Fenster startet den Ofen nicht sofort (dafür „Ofen an“),
        // ein Fensterende in der Vergangenheit stoppt ihn nicht nachträglich
        val now = java.time.LocalDateTime.now(zone)
        val a = Zeitplan.aktiv(schedPlan(c), now)
        if (a != null) { timeSet("sched_on_done", ms(a.start)); timeSet("sched_set_done", ms(a.start)) }
        timeSet("sched_off_done", System.currentTimeMillis())
        return schedInfo()
    }

    @Synchronized
    private fun schedCheck(s: JSONObject, act: Boolean) {
        val c = cfg()
        val info = schedInfo()
        s.put("schedule", info)
        if (timeRaw("sched_off_done") <= 0L) timeSet("sched_off_done", System.currentTimeMillis())
        if (!act || !schedOn(c)) return
        if (c.optBoolean("halted")) { info.put("msg", "pausiert – Ofen ausgeschaltet"); return }
        val p = schedPlan(c)
        val now = java.time.LocalDateTime.now(zone)
        val st = s.optString("state")
        val t = smoke(s)
        val notify = c.optBoolean("notify_state", true)
        val a = Zeitplan.aktiv(p, now)
        if (a != null) {
            val ws = ms(a.start)
            val thermoOn = c.optBoolean("hm_ctrl")
            if (timeRaw("sched_set_done") != ws) {
                // Beginn des Fensters: Ziel und Heizstufe einstellen (danach darf man von Hand ändern)
                if (!thermoOn) { set("boiler.temp", a.f.temp.toInt().toString()); s.put("target_temp", a.f.temp.toInt()) }
                if (a.f.stufe in 1..3) { set("regulation.fixed_power", AP_PCT.getValue(a.f.stufe)); s.put("fixed_power", AP_PCT.getValue(a.f.stufe)) }
                timeSet("sched_set_done", ws)
            }
            if (timeRaw("sched_on_done") == ws) return
            when {
                thermoOn -> timeSet("sched_on_done", ws)                       // Raumsteuerung startet selbst
                st in BURNING || st == "0" -> timeSet("sched_on_done", ws)      // läuft schon / Ofen startet selbst
                st !in setOf("14", "23") -> info.put("msg", "startet nicht – Ofen meldet „${s.optString("state_text")}“")
                man.wood || early.stopped || man.active -> info.put("msg", "wartet (Holz- oder Handbetrieb)")
                t == null || t >= 100 -> info.put("msg", "wartet, bis das Rauchgas unter 100 °C ist")
                !needHeat(s, c) -> info.put("msg", "startet, sobald der Raum unter %.1f °C fällt".format(a.f.temp))
                else -> {
                    set("misc.start", "1")
                    clearWarmHold()
                    timeSet("sched_on_done", ws)
                    info.put("msg", "Ofen gestartet")
                    if (notify) plat.notifyState("Zeitplan: Ofen gestartet",
                        "Zeitfenster ${Zeitplan.text(a.f.von)}–${Zeitplan.text(a.f.bis)}, Ziel %.1f °C".format(a.f.temp))
                }
            }
            return
        }
        // außerhalb: am Ende eines Fensters ausschalten (bis 60 min nachholen); Holz brennt von selbst ab
        val end = Zeitplan.letztesEnde(p, now) ?: return
        if (ms(end) <= timeRaw("sched_off_done")) return
        if (st in setOf("0", "2", "4", "5", "6", "32")) {
            stopBy("Zeitplan – Zeitfenster zu Ende")
            if (notify) plat.notifyState("Zeitplan: Ofen aus", "Zeitfenster bis ${"%02d:%02d".format(end.hour, end.minute).replace("00:00", "24:00")} beendet.")
        }
        timeSet("sched_off_done", ms(end))
    }

    /** „Funktionen starten“: erst danach spricht die App mit dem Ofen und die Überwachung läuft */
    fun appOn() {
        val c = cfg()
        c.remove("app_off"); c.put("app_on", true); saveCfg(c)
    }

    /** Laufen die Funktionen? Ab Werk aus – der Nutzer startet sie auf der Hauptseite. */
    fun appRunning() = cfg().optBoolean("app_on")

    // ------------------------------------------------------------------ Pellet-Füllstand
    // Die NBE-Steuerung zählt selbst: hopper.content (kg) wird mit jeder Schneckenumdrehung kleiner
    // (Kalibrierung hopper.auger_capacity = g pro 6 min). Die App setzt den Wert beim Nachfüllen und liest ihn alle 5 min.
    class Hopper { var kg = Double.NaN; var at = 0L; var warned = false }
    val hopper = Hopper()
    private const val HOPPER_EVERY = 5 * 60_000L

    fun hopperRead(force: Boolean = false): Double {
        if (!force && System.currentTimeMillis() - hopper.at < HOPPER_EVERY) return hopper.kg
        val v = getKv(Nbe.FN_SETTINGS, "hopper.content")["content"]?.toDoubleOrNull() ?: Double.NaN
        hopper.kg = v; hopper.at = System.currentTimeMillis()
        return v
    }

    /** Behältergröße, wenn nichts eingestellt ist (Aduro H1: 10 kg) */
    const val HOPPER_CAP = 10.0

    /** Füllstand im Ofen setzen (kg); absolut oder dazuzählen */
    fun hopperSet(kg: Double, add: Boolean): JSONObject {
        val cur = try { hopperRead(true) } catch (e: Exception) { Double.NaN }
        val base = if (add && !cur.isNaN() && cur > 0) cur else 0.0
        val cap = cfg().optDouble("hopper_cap", HOPPER_CAP)
        val v = Math.round((base + kg).coerceIn(0.0, if (add) cap else 999.0)).toInt()
        set("hopper.content", v.toString())
        val back = hopperRead(true)
        if (back.isNaN() || Math.round(back).toInt() != v)
            throw StoveError("Der Ofen hat den Füllstand nicht übernommen (meldet ${if (back.isNaN()) "–" else back.toInt().toString()} kg).")
        hopper.warned = false
        val c = cfg(); c.put("hopper_filled_at", System.currentTimeMillis()).put("hopper_filled_kg", v); saveCfg(c)
        return JSONObject().put("kg", v)
    }

    private fun hopperCheck(s: JSONObject) {
        val c = cfg()
        val cap = c.optDouble("hopper_cap", HOPPER_CAP)
        val warn = c.optDouble("hopper_warn", 3.0)
        val kg = hopperRead()
        val info = JSONObject().put("cap", cap).put("warn", warn)
        s.put("hopper", info)
        if (kg.isNaN()) return
        info.put("kg", kg).put("known", kg >= 0 && c.has("hopper_filled_at"))
        // Restlaufzeit grob aus der aktuellen Leistung (Pellets ca. 4,8 kWh/kg, Wirkungsgrad ca. 90 %)
        val kw = s.optString("power_kw").toDoubleOrNull() ?: 0.0
        if (kw > 0.3 && kg > 0) info.put("hours", kg / (kw / (4.8 * 0.9)))
        if (!info.optBoolean("known") || !c.optBoolean("hopper_notify", true)) return
        if (kg <= warn && !hopper.warned) {
            hopper.warned = true
            plat.alert(Alerts.HOPPER, "Pellets nachfüllen", "Noch etwa ${Math.max(0, kg.toInt())} kg im Behälter")
        } else if (kg > warn + 1) hopper.warned = false
    }

    /** Manueller Stopp in der App: Raumsteuerung aus, damit sie den Ofen nicht wieder startet. */
    fun thermoOffByUser(): Boolean {
        val c = cfg()
        if (!c.optBoolean("hm_ctrl")) return false
        c.put("hm_ctrl", false); saveCfg(c)
        return true
    }

    // ------------------------------------------------------------------ Holzverbrennung Temperatur
    private const val PSTOP_PATH = "boiler.min_return"
    private var pstopRange: JSONObject? = null

    private fun pelletStopRange(): JSONObject {
        pstopRange?.let { return it }
        var lo = 270.0; var hi = 350.0; var src = "Standard"
        try {
            val txt = get(Nbe.FN_RANGE, PSTOP_PATH)
            val nums = Regex("-?\\d+(?:\\.\\d+)?").findAll(txt).map { it.value.toDouble() }.toList()
            if (nums.size >= 2 && nums[0] > 0 && nums[0] < nums[1] && nums[1] <= 1000) { lo = nums[0]; hi = nums[1]; src = "Ofen" }
        } catch (e: Exception) { }
        return JSONObject().put("min", lo.toInt()).put("max", hi.toInt()).put("source", src).also { pstopRange = it }
    }

    private fun readPelletStop(): Double {
        val txt = get(Nbe.FN_SETTINGS, PSTOP_PATH)
        val v = Nbe.kv(txt)["min_return"] ?: txt.substringAfter("=")
        return v.trim().toDouble()
    }

    fun getPelletStop(): JSONObject {
        val rg = pelletStopRange()
        return JSONObject().put("value", readPelletStop()).put("min", rg.getInt("min")).put("max", rg.getInt("max")).put("source", rg.getString("source"))
    }

    fun setPelletStop(v0: Double): JSONObject {
        val v = Math.round(v0).toInt()
        val rg = pelletStopRange()
        if (v < rg.getInt("min") || v > rg.getInt("max"))
            throw StoveError("Der Ofen erlaubt hier nur ${rg.getInt("min")}–${rg.getInt("max")} °C.")
        var back = 0.0
        for (value in listOf("$v", "$v.0")) { // manche Firmware erwartet eine Kommazahl
            set(PSTOP_PATH, value)
            repeat(3) {
                Thread.sleep(1000)
                back = readPelletStop()
                if (Math.round(back).toInt() == v) return JSONObject().put("value", v).put("verified", true)
            }
        }
        throw StoveError("Der Ofen hat $v °C nicht übernommen – er meldet weiterhin ${back.toInt()} °C. " +
            "(Antwort des Ofens: Status ${lastSet.opt("status")}, „${lastSet.opt("payload")}“)")
    }

    // ------------------------------------------------------------------ Handbetrieb
    // manual.manual_mode = 1 schaltet Handbetrieb ein, manual.output_std ist eine Bitmaske der Ausgänge.
    class Man {
        var active = false
        val deadline = mutableMapOf<Int, Long?>() // Bit -> Ende (ms) oder null = ohne Limit
        var lastKeep = 0L
        var error = ""
        var wood = false
    }
    val man = Man()
    private val manLock = Any()
    const val N_OUTPUTS = 8
    private const val MAX_MIN = 240.0
    /** Zustände, in denen der Ofen Pellets zündet oder brennt – dann darf kein Handbetrieb laufen */
    private val PELLET_START = setOf("2", "4", "32", "5", "6")
    /** Nach dem Holz startet der Ofen die Pellets selbst, sobald das Rauchgas unter diesen Wert fällt (Aduro-Anleitung) */
    private const val PELLET_RESTART_SMOKE = 100.0
    @Volatile private var manStuckChecked = false

    /**
     * Einmal nach dem Start der App: Steht die Ofensteuerung noch im Handbetrieb, obwohl die App nichts davon weiß
     * (App wurde z. B. bei laufendem Gebläse aktualisiert oder von Android beendet)? Dann zurück auf Automatik –
     * sonst laufen beim nächsten Pelletstart die Schnecken nicht.
     */
    private fun manualStuckCheck() {
        if (manStuckChecked || man.active || man.deadline.isNotEmpty()) return
        manStuckChecked = true
        try {
            val mm = getKv(Nbe.FN_SETTINGS, "manual.manual_mode")["manual_mode"]
            if (mm == "1") {
                set("manual.output_std", "0"); set("manual.manual_mode", "0")
                plat.alert(Alerts.EARLY, "Handbetrieb beendet", "Die Ofensteuerung stand noch im Handbetrieb – zurück auf Automatik, damit die Schnecken wieder laufen.")
            }
        } catch (e: Exception) { manStuckChecked = false }
    }

    /** Unter diesem Rauchgaswert gilt der Ofen als kalt – erst dann dürfen Schnecke, Zünder usw. von Hand laufen */
    const val MAN_COLD_SMOKE = 60.0

    private fun bits(): Int = man.deadline.keys.fold(0) { acc, b -> acc or (1 shl b) }

    private fun applyMan() {
        val b = bits()
        if (b != 0 && !man.active) { set("manual.manual_mode", "1"); man.active = true }
        set("manual.output_std", b.toString())
        if (b == 0 && man.active) { set("manual.manual_mode", "0"); man.active = false }
        if (b == 0) man.wood = false
        man.lastKeep = System.currentTimeMillis()
    }

    /** Assistent „Ausgänge erkennen“: so lange läuft ein Ausgang beim Probieren */
    const val PROBE_SEC = 10

    /**
     * Ausgang zum Erkennen kurz einschalten – auch unbenannt. Nur bei gestopptem, kaltem Ofen (auch das Gebläse),
     * immer nur ein Ausgang gleichzeitig, fest [PROBE_SEC] Sekunden.
     */
    fun manualProbe(bit: Int) {
        if (bit !in 0 until N_OUTPUTS) throw StoveError("Unbekannter Ausgang")
        if (Recorder.observing()) throw StoveError("Während des Zündprotokolls (nur beobachten) schaltet die App nichts.")
        synchronized(manLock) {
            if (man.wood) throw StoveError("Im Holzbetrieb geht das nicht.")
            val now = readStatus()
            val st = now.optString("state")
            val smoke = now.optString("smoke_temp").toDoubleOrNull()
            if (st in BURNING || st == "9") throw StoveError("Der Ofen läuft – zum Erkennen der Ausgänge muss er gestoppt und kalt sein.")
            if (smoke == null) throw StoveError("Rauchgastemperatur unbekannt – Erkennen nur bei kaltem Ofen.")
            if (smoke >= MAN_COLD_SMOKE) throw StoveError("Der Ofen ist noch heiß (Rauchgas %.0f °C). Erkennen erst unter %.0f °C.".format(smoke, MAN_COLD_SMOKE))
            man.deadline.clear()   // immer nur einer – sonst weiß man nicht, wer was tut
            man.deadline[bit] = System.currentTimeMillis() + PROBE_SEC * 1000L
            applyMan()
            man.error = ""
        }
    }

    fun manualSwitch(bit: Int, on: Boolean, minutes: Double?) {
        if (on && Recorder.observing()) throw StoveError("Während des Zündprotokolls (nur beobachten) schaltet die App nichts.")
        if (bit !in 0 until N_OUTPUTS) throw StoveError("Unbekannter Ausgang")
        val c = cfg()
        val fan = if (c.has("fresh_air_bit")) c.optInt("fresh_air_bit") else -1
        val names = c.optJSONObject("output_names") ?: JSONObject()
        synchronized(manLock) {
            if (on) {
                if (!names.has((bit + 1).toString())) throw StoveError("Nur benannte Ausgänge können geschaltet werden.")
                if (man.wood && bit != fan) throw StoveError("Im Holzbetrieb ist nur das Frischluftgebläse freigegeben.")
                // Bei JEDEM Einschalten prüfen (nicht nur beim ersten): der Ofen kann inzwischen heiß geworden sein
                val now = readStatus()
                val st = now.optString("state")
                val smoke = now.optString("smoke_temp").toDoubleOrNull()
                // Heiß = Feuer oder Glut im Brennraum, egal welchen Zustand die Steuerung meldet (z. B. „Warten“ bei 200 °C)
                val hot = smoke == null || smoke >= MAN_COLD_SMOKE
                if (st == "9") {
                    if (bit != fan) throw StoveError("Im Holzbetrieb ist nur das Frischluftgebläse freigegeben.")
                    man.wood = true
                } else if (st in BURNING) {
                    throw StoveError("Handbetrieb geht nur bei gestopptem Ofen (im Holzbetrieb nur das Frischluftgebläse).")
                } else if (hot && bit != fan) {
                    throw StoveError(if (smoke == null) "Rauchgastemperatur unbekannt – Bauteile nur bei kaltem Ofen schalten."
                        else "Der Ofen ist noch heiß (Rauchgas %.0f °C). Bauteile wie die Schnecke lassen sich erst unter %.0f °C schalten – nur das Frischluftgebläse geht.".format(smoke, MAN_COLD_SMOKE))
                }
                if (minutes == null) {
                    if (bit != fan) throw StoveError("Ohne Zeitlimit darf nur das Frischluftgebläse laufen.")
                    man.deadline[bit] = null
                } else {
                    val m = minutes.coerceIn(0.1, MAX_MIN)
                    man.deadline[bit] = System.currentTimeMillis() + (m * 60_000).toLong()
                }
            } else {
                man.deadline.remove(bit)
            }
            applyMan()
            man.error = ""
        }
    }

    fun manualAllOff() {
        synchronized(manLock) {
            man.deadline.clear()
            try {
                set("manual.output_std", "0")
            } finally {
                set("manual.manual_mode", "0")
                man.active = false
                man.wood = false
            }
        }
    }

    fun manualState(): JSONObject {
        val now = System.currentTimeMillis()
        val c = cfg()
        val running = JSONObject()
        synchronized(manLock) {
            for ((b, d) in man.deadline) running.put(b.toString(), if (d == null) JSONObject.NULL else maxOf(0L, (d - now) / 1000))
        }
        return JSONObject()
            .put("active", man.active).put("error", man.error).put("wood", man.wood)
            .put("fresh_air_bit", if (c.has("fresh_air_bit")) c.get("fresh_air_bit") else JSONObject.NULL)
            .put("names", c.optJSONObject("output_names") ?: JSONObject())
            .put("running", running)
    }

    fun busy(): Boolean = man.active || man.deadline.isNotEmpty() || early.stopped || cfg().optBoolean("early_stop")

    /** alle 2 s: abgelaufene Ausgänge abschalten, Verbindung halten */
    fun manualTick() {
        try {
            synchronized(manLock) {
                if (!man.active && man.deadline.isEmpty()) return
                val now = System.currentTimeMillis()
                // Sicherheitsnetz: wird der Ofen während des Handbetriebs heiß, alles außer dem Frischluftgebläse aus
                val c = cfg(); val fan = if (c.has("fresh_air_bit")) c.optInt("fresh_air_bit") else -1
                val smoke = lastStatus?.optString("smoke_temp")?.toDoubleOrNull()
                // Pellets starten (oder gleich: Ofen wartet nach dem Holz auf Rauchgas < 100 °C) -> Handbetrieb sofort
                // beenden. Solange die Steuerung im Handbetrieb ist, laufen die Schnecken nicht -> keine Pellets,
                // Zündung schlägt fehl, Ofen geht in Störung.
                val st = lastStatus?.optString("state") ?: ""
                val pelletStart = st in PELLET_START
                val aboutToStart = st == "0" && smoke != null && smoke < PELLET_RESTART_SMOKE + 5
                if ((man.active || man.deadline.isNotEmpty()) && (pelletStart || aboutToStart)) {
                    man.deadline.clear()
                    applyMan()
                    man.error = if (pelletStart) "Pellets starten – Handbetrieb beendet, damit die Schnecken laufen."
                        else "Ofen startet gleich die Pellets – Handbetrieb beendet, damit die Schnecken laufen."
                    return
                }
                if (smoke != null && smoke >= MAN_COLD_SMOKE && man.deadline.keys.any { it != fan }) {
                    man.deadline.keys.filter { it != fan }.forEach { man.deadline.remove(it) }
                    applyMan()
                    man.error = "Ofen heiß geworden (Rauchgas %.0f °C) – Bauteile ausgeschaltet.".format(smoke)
                    return
                }
                val expired = man.deadline.filter { (_, d) -> d != null && d <= now }.keys
                expired.forEach { man.deadline.remove(it) }
                if (expired.isNotEmpty()) applyMan()
                else if (man.active && now - man.lastKeep > 10_000) {
                    set("manual.keep_alive", "1"); man.lastKeep = now
                }
            }
        } catch (e: Exception) {
            man.error = e.message ?: "Fehler"
        }
    }
}
