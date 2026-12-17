package aio.app.mdmclient.dpc.net

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clear an app's data (0.19.18, 17 Dec 2026; the device page's Clear app data): as Device Owner,
 * DevicePolicyManager.clearApplicationUserData (Android 9+). The app is stopped and starts as
 * if just installed (sign-in, settings, cache gone); the installed APK stays.
 *
 * Clearing only the cache needs DELETE_CACHE_FILES, a privileged permission a Device Owner can't
 * hold; a preinstalled (vendor kit) agent could, but requesting it in an APK whose image doesn't
 * allowlist it can stop a device from booting, so it is not requested yet (kit list reserves it).
 */
object AppData {
    fun canClearData(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java) ?: return false
        return dpm.isDeviceOwnerApp(ctx.packageName)
    }

    /** Clears pkg's data; returns null on success, else why not. Waits up to 30 s. */
    fun clearData(ctx: Context, admin: ComponentName, pkg: String): String? {
        if (pkg == ctx.packageName) return "refused: that is the MDM client itself"
        if (!canClearData(ctx)) return "needs Android 9+ and Device Owner"
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java) ?: return "no device policy service"
        try {
            ctx.packageManager.getPackageInfo(pkg, 0)
        } catch (e: Exception) {
            return "$pkg is not installed"
        }
        val done = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val exec = Executors.newSingleThreadExecutor()
        return try {
            dpm.clearApplicationUserData(admin, pkg, exec) { _, succeeded ->
                ok.set(succeeded)
                done.countDown()
            }
            if (!done.await(30, TimeUnit.SECONDS)) "no answer from Android in 30 s"
            else if (ok.get()) null else "Android refused to clear $pkg"
        } catch (e: Exception) {
            "clear failed: ${e.message}"
        } finally {
            exec.shutdown()
        }
    }
}
