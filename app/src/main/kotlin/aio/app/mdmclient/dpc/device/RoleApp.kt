package aio.app.mdmclient.dpc.device

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * The role app (the app this device is there to run: Kiosk, Menu boards, POS…), reported as
 * extra.host_app in the firmware client's shape (HostApp.java): the variant in use at the top
 * level (package, version_name, version_code, running), every installed variant under
 * "variants". The server names the app in the config as host_app_pattern ("aio.app.kiosk,
 * aio.app.kiosk.*": a trailing * is a prefix). It feeds the server's "Role app not running"
 * alert (role_app_down, 0.19.5).
 *
 * How "running" is read, and why: the firmware client is the system uid and lists every
 * process (getRunningAppProcesses). This agent is an ordinary app: since Android 5.1 that call
 * returns only its own processes, and a Device Owner gets no way round it (no DPM call lists
 * another app's processes, and REAL_GET_TASKS / DUMP are signature permissions). What it can
 * read without any new permission is the usage event stream, through the GET_USAGE_STATS
 * appop that tools/enroll-adb.sh already grants for the DropBox crash reports
 * (PACKAGE_USAGE_STATS is declared already). So "running" here is: an activity of the app is
 * resumed, or it was the one in front when the screen went off, or it holds a foreground
 * service. For a role app, which is meant to be in front all service long, that is the
 * question that matters.
 *
 * When the appop is not granted (a device enrolled by QR or a vendor kit without adb), or the
 * stream says nothing about the app in its window, running is left out: the server then never
 * takes the app for stopped. Variants are sent only with the appop, so the dashboard keeps its
 * derived card rather than drawing every variant as "Stopped".
 */
object RoleApp {
    private const val TAG = "RoleApp"
    private const val PREFS = "mdm_role_app"
    private const val KEY_PATTERN = "pattern"
    private const val REFRESH_MS = 60_000L
    // First read: ten days back, about what Android keeps (0.19.23; was three, which left an app on
    // screen for longer with no event to show for it: 76 prod devices said no_events, 17 Dec 2026).
    private const val HISTORY_MS_DEFAULT = 10L * 24 * 60 * 60 * 1000
    private var HISTORY_MS = HISTORY_MS_DEFAULT
    private const val KEY_STATE = "state" // the folded usage state, kept across client restarts (0.19.23)
    // Android's day-rollover markers (hidden constants): an activity in front when the day's stats
    // rolled over gets END_OF_DAY in the old bucket and CONTINUE_PREVIOUS_DAY in the new one.
    private const val END_OF_DAY = 3
    private const val CONTINUE_PREVIOUS_DAY = 4
    // Queries end this far ahead (0.19.21, 17 Dec 2026, ADRB0AAMY00058): a box that boots on a stale
    // clock and then jumps forward gets Android's current usage bucket moved into the future by the
    // jump, and a query ending "now" never reaches it (UserUsageStatsService.queryStats adds the
    // in-memory bucket only when endTime > its beginTime). Years, since the jump is however long
    // the box sat unplugged. Anything stamped later than now is ignored.
    private const val QUERY_AHEAD_MS = 5L * 365 * 24 * 60 * 60 * 1000
    private const val FUTURE_SLACK_MS = 60_000L
    // "Didn't open after a restart" (0.19.22, 17 Dec 2026; the user: alert when a board restarts and
    // its menu never opens): after this long up, with usage events readable since boot and none
    // for the role app (any variant), it reports running false. Only while the whole boot fits the
    // event history (HISTORY_MS): an app on screen since before that has no event to show for it.
    private const val BOOT_GRACE_MS = 5 * 60_000L
    private const val MAX_VARIANTS = 8
    private const val SCREEN_OFF_SLACK_MS = 3_000L

    // UsageEvents.Event types by value: several are API 29 and minSdk is 28.
    private const val ACTIVITY_RESUMED = 1 // MOVE_TO_FOREGROUND before API 29
    private const val ACTIVITY_PAUSED = 2  // MOVE_TO_BACKGROUND before API 29
    private const val SCREEN_INTERACTIVE = 15
    private const val SCREEN_NON_INTERACTIVE = 16
    private const val FOREGROUND_SERVICE_START = 19
    private const val FOREGROUND_SERVICE_STOP = 20
    private const val ACTIVITY_STOPPED = 23
    private const val DEVICE_SHUTDOWN = 26
    private const val DEVICE_STARTUP = 27

    private class PkgState {
        val resumed = HashSet<String>() // activity classes resumed now
        var fgServices = 0
        var leftFrontAt = 0L
        var frontAtScreenOff = false
        var lastEventAt = 0L
    }

    // Guarded by this object's monitor.
    private val states = HashMap<String, PkgState>()
    private var screenOff = false
    private var readUntil = 0L // wall clock the event stream has been read to
    private var lastAnyEventAt = 0L // newest usage event of any app, to tell the stream works since boot
    private var cached: JSONObject? = null
    private var cachedPattern = ""
    private var cachedAt = 0L

    /**
     * Where the pattern lives: device-protected storage, whatever context the caller holds
     * (0.19.19). The config code saves through the agent's device-protected context and the
     * check-in read through the service's normal one: two different files, so no Standard
     * device ever sent host_app (17 Dec 2026, 0 of 416 on prod).
     */
    private fun prefs(ctx: Context) =
        ctx.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Stores the server's host_app_pattern ("" = the role names no app: stop reporting). */
    fun savePattern(ctx: Context, pattern: String) {
        val p = pattern.trim()
        val sp = prefs(ctx)
        if (p == sp.getString(KEY_PATTERN, "")) return
        sp.edit().putString(KEY_PATTERN, p).apply()
        synchronized(this) { cachedAt = 0 }
        Log.i(TAG, "role app pattern: \"$p\"")
    }

    /** The host_app report, or null when no app is named or none of it is installed. */
    @Synchronized
    fun report(ctx: Context): JSONObject? {
        val pattern = prefs(ctx).getString(KEY_PATTERN, "")!!
        if (pattern.isEmpty()) return null
        val now = SystemClock.elapsedRealtime()
        if (pattern == cachedPattern && cachedAt != 0L && now - cachedAt < REFRESH_MS) return cached
        val snap = runCatching { collect(ctx, pattern) }
            .onFailure { Log.w(TAG, "role app report failed: ${it.message}") }
            .getOrElse { if (pattern == cachedPattern) cached else null }
        cached = snap
        cachedPattern = pattern
        cachedAt = now
        return snap
    }

    internal fun matches(pattern: String, pkg: String): Boolean = pattern.split(',').any {
        val p = it.trim()
        p.isNotEmpty() && if (p.endsWith("*")) pkg.startsWith(p.dropLast(1)) else pkg == p
    }

    private var loaded = false

    /** The boot this state belongs to: a reboot ends every activity. */
    private fun bootId(): String = runCatching { java.io.File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrDefault("")

    /** Restores the folded state saved by [saveState] (once per process). */
    private fun loadState(ctx: Context) {
        if (loaded) return
        loaded = true
        var dropKept = false
        if (aio.app.mdmclient.dpc.BuildConfig.DEBUG) {
            // debug builds only, to test the kept state: empty files the shell can make in the app's
            // own external dir (Android/data/<pkg>/files): debug_history_<seconds> (a shorter first
            // read) and debug_drop_state (start as if nothing was kept).
            val dir = ctx.getExternalFilesDir(null)
            // the value is in the name (debug_history_60 = 60 s): a file the shell wrote can't be read
            dir?.list()?.firstOrNull { it.startsWith("debug_history_") }?.removePrefix("debug_history_")?.toLongOrNull()
                ?.takeIf { it > 0 }?.let { HISTORY_MS = it * 1000 }
            dropKept = java.io.File(dir, "debug_drop_state").exists()
            Log.i(TAG, "debug: history ${HISTORY_MS / 1000} s, drop kept state $dropKept (dir $dir)")
        }
        val raw = if (dropKept) "" else prefs(ctx).getString(KEY_STATE, "") ?: ""
        if (raw.isEmpty()) return
        runCatching {
            val o = JSONObject(raw)
            val sameBoot = o.optString("boot") == bootId() && bootId().isNotEmpty()
            val now = System.currentTimeMillis()
            val until = o.optLong("until")
            if (until <= 0 || until > now + FUTURE_SLACK_MS) return
            readUntil = until
            lastAnyEventAt = o.optLong("any")
            screenOff = sameBoot && o.optBoolean("off")
            val ss = o.optJSONObject("s") ?: JSONObject()
            for (pkg in ss.keys()) {
                val j = ss.getJSONObject(pkg)
                val st = PkgState()
                st.lastEventAt = j.optLong("at")
                st.leftFrontAt = j.optLong("left")
                if (sameBoot) { // what is open now does not outlive a reboot
                    val r = j.optJSONArray("r")
                    if (r != null) for (i in 0 until r.length()) st.resumed.add(r.getString(i))
                    st.fgServices = j.optInt("fg")
                    st.frontAtScreenOff = j.optBoolean("fso")
                }
                states[pkg] = st
            }
            if (aio.app.mdmclient.dpc.BuildConfig.DEBUG) Log.i(TAG, "debug: kept state restored, ${states.size} apps, same boot $sameBoot")
        }.onFailure { Log.w(TAG, "kept state: ${it.message}") }
    }

    /** Keeps the folded state, so a client restart or update reads on from it (0.19.23). */
    private fun saveState(ctx: Context, pattern: String) {
        runCatching {
            val ss = JSONObject()
            for ((pkg, st) in states) {
                if (st.resumed.isEmpty() && st.fgServices == 0 && !st.frontAtScreenOff && !matches(pattern, pkg)) continue
                ss.put(pkg, JSONObject().put("at", st.lastEventAt).put("left", st.leftFrontAt)
                    .put("r", JSONArray(st.resumed.toList())).put("fg", st.fgServices).put("fso", st.frontAtScreenOff))
            }
            val o = JSONObject().put("boot", bootId()).put("until", readUntil).put("any", lastAnyEventAt)
                .put("off", screenOff).put("s", ss)
            prefs(ctx).edit().putString(KEY_STATE, o.toString()).apply()
        }.onFailure { Log.w(TAG, "keep state: ${it.message}") }
    }

    private fun collect(ctx: Context, pattern: String): JSONObject? {
        val pkgs = ctx.packageManager.getInstalledPackages(0)
            .filter { matches(pattern, it.packageName) }
            .take(MAX_VARIANTS)
        if (pkgs.isEmpty()) return null
        val usage = usageAccess(ctx)
        if (usage) {
            loadState(ctx)
            readEvents(ctx)
            saveState(ctx, pattern)
        }
        // Android's per-app totals (0.19.20, 17 Dec 2026): on some boxes (HK1 menu boards) the usage
        // event log stops at boot while the totals keep counting, so "running" can't be read from
        // events. The last time each app was in front still can: the server compares it with a
        // crash's time (came back after it, or not).
        val lastUsed = if (usage) lastUsedByPackage(ctx, pkgs.map { it.packageName }) else emptyMap()

        val variants = JSONArray()
        var active: JSONObject? = null
        var activeRank = Long.MIN_VALUE
        for (pi in pkgs) {
            val v = JSONObject()
            v.put("package", pi.packageName)
            v.put("version_name", pi.versionName ?: "")
            v.put("version_code", pi.longVersionCode) // API 28, the minSdk
            val st = if (usage) states[pi.packageName] else null
            lastUsed[pi.packageName]?.let { v.put("last_used_ms", it) }
            var running = false
            var fg = false
            if (st != null) {
                fg = st.resumed.isNotEmpty() && !screenOff
                running = st.resumed.isNotEmpty() || st.fgServices > 0 || (screenOff && st.frontAtScreenOff)
                v.put("running", running)
                v.put("foreground", fg)
            }
            variants.put(v)
            // The variant in use: the one in front, then a running one, then the one used last.
            val rank = (if (fg) 2L shl 60 else 0L) + (if (running) 1L shl 60 else 0L) +
                maxOf(st?.lastEventAt ?: 0L, lastUsed[pi.packageName] ?: 0L)
            if (rank > activeRank) {
                activeRank = rank
                active = v
            }
        }
        val a = active ?: return null
        // No event for any variant since this boot, though the stream shows others since then.
        val now = System.currentTimeMillis()
        val up = SystemClock.elapsedRealtime()
        val bootAt = now - up
        val notOpened = usage && !a.has("running") && up in BOOT_GRACE_MS until HISTORY_MS &&
            lastAnyEventAt >= bootAt && pkgs.none { (states[it.packageName]?.lastEventAt ?: 0L) >= bootAt }
        return JSONObject().apply {
            put("pattern", pattern)
            put("package", a.getString("package"))
            put("version_name", a.optString("version_name"))
            put("version_code", a.optLong("version_code"))
            if (a.has("running")) put("running", a.getBoolean("running"))
            else if (notOpened) {
                put("running", false)
                put("running_why", "not_opened_since_restart")
                put("up_since_ms", bootAt)
            }
            // Why there is no running flag (0.19.20): no usage access, or no usage events for it.
            else put("running_why", if (!usage) "no_usage_access" else "no_events")
            // Each variant's last time in front (epoch ms), whatever the event log holds.
            if (lastUsed.isNotEmpty()) put("last_used", JSONObject().apply { lastUsed.forEach { (k, t) -> put(k, t) } })
            // Variants only when the one in use has a known state: without it the dashboard's
            // card would draw it as stopped.
            if (a.has("running")) put("variants", variants)
        }
    }

    /**
     * The last time each of pkgs was in front (epoch ms): the larger of lastTimeUsed and
     * lastTimeVisible (Android 10+) over the last [HISTORY_MS]. Totals, not events: they keep
     * counting where the event log doesn't.
     */
    private fun lastUsedByPackage(ctx: Context, pkgs: List<String>): Map<String, Long> = runCatching {
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return emptyMap()
        val end = System.currentTimeMillis()
        val all = usm.queryAndAggregateUsageStats(end - HISTORY_MS, end + QUERY_AHEAD_MS) ?: return emptyMap()
        val out = HashMap<String, Long>()
        for (p in pkgs) {
            val u = all[p] ?: continue
            // a time later than now is the shifted bucket's start, not a use
            val ok = { x: Long -> if (x in 1..(end + FUTURE_SLACK_MS)) x else 0L }
            var t = ok(u.lastTimeUsed)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) t = maxOf(t, ok(u.lastTimeVisible))
            if (t > 0) out[p] = t
        }
        out
    }.onFailure { Log.w(TAG, "usage totals: ${it.message}") }.getOrDefault(emptyMap())

    /** Folds the usage events since the last read into [states]. */
    private fun readEvents(ctx: Context) {
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return
        val end = System.currentTimeMillis()
        val start = if (readUntil == 0L || readUntil > end) end - HISTORY_MS else readUntil
        val events = usm.queryEvents(start, end + QUERY_AHEAD_MS) ?: return
        // Read them all, then fold them in time order: with the end years ahead, Android hands the
        // events back bucket by bucket, and after a clock jump a moved bucket's events can come after
        // newer ones (0.19.21).
        class Ev(val type: Int, val pkg: String?, val cls: String?, val ts: Long)
        val list = ArrayList<Ev>()
        val raw = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(raw)
            if (raw.timeStamp > end + FUTURE_SLACK_MS) continue // the shifted bucket's, not a real event
            list.add(Ev(raw.eventType, raw.packageName, raw.className, raw.timeStamp))
        }
        list.sortBy { it.ts }
        list.lastOrNull()?.let { lastAnyEventAt = maxOf(lastAnyEventAt, it.ts) }
        for (e in list) {
            when (e.type) {
                SCREEN_NON_INTERACTIVE -> {
                    screenOff = true
                    for (st in states.values) {
                        st.frontAtScreenOff = st.resumed.isNotEmpty() ||
                            (st.leftFrontAt > 0 && e.ts - st.leftFrontAt <= SCREEN_OFF_SLACK_MS)
                    }
                }
                SCREEN_INTERACTIVE -> {
                    screenOff = false
                    for (st in states.values) st.frontAtScreenOff = false
                }
                DEVICE_SHUTDOWN, DEVICE_STARTUP -> {
                    // Nothing survives a reboot; the app counts again once it starts.
                    for (st in states.values) {
                        st.resumed.clear(); st.fgServices = 0; st.frontAtScreenOff = false
                    }
                    screenOff = false
                }
                ACTIVITY_RESUMED, ACTIVITY_PAUSED, ACTIVITY_STOPPED, FOREGROUND_SERVICE_START, FOREGROUND_SERVICE_STOP, CONTINUE_PREVIOUS_DAY -> {
                    val pkg = e.pkg ?: continue
                    val st = states.getOrPut(pkg) { PkgState() }
                    st.lastEventAt = e.ts
                    val cls = e.cls ?: ""
                    when (e.type) {
                        // still in front at the day's rollover: as good as resumed (0.19.23)
                        ACTIVITY_RESUMED, CONTINUE_PREVIOUS_DAY -> st.resumed.add(cls)
                        ACTIVITY_PAUSED, ACTIVITY_STOPPED -> if (st.resumed.remove(cls) && st.resumed.isEmpty()) st.leftFrontAt = e.ts
                        FOREGROUND_SERVICE_START -> st.fgServices++
                        FOREGROUND_SERVICE_STOP -> st.fgServices = (st.fgServices - 1).coerceAtLeast(0)
                    }
                }
            }
        }
        readUntil = end
    }

    /** Whether this agent holds the GET_USAGE_STATS appop (granted by adb at enrollment). */
    private fun usageAccess(ctx: Context): Boolean = runCatching {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        }
        // MODE_DEFAULT defers to the permission (a `pm grant` rather than `appops set`).
        mode == AppOpsManager.MODE_ALLOWED || (mode == AppOpsManager.MODE_DEFAULT &&
            ctx.checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED)
    }.getOrDefault(false)
}
