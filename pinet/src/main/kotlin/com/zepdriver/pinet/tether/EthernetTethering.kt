package com.zepdriver.pinet.tether

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.Executor

/** What the app can do about Ethernet tethering on this phone. */
enum class TetherAbility {
    /** Before Android 11 there is no Ethernet tethering. */
    UNSUPPORTED,

    /** Android 11 to 15: the app can switch it on once "Modify system settings" is allowed. */
    PROGRAMMATIC,

    /** Android 16 and later: only the user can, in the system settings. */
    SETTINGS_ONLY,
}

sealed interface TetherStartResult {
    data object Started : TetherStartResult

    /** [code] is a TetheringManager.TETHER_ERROR_* value, or null when the call itself failed. */
    data class Failed(val code: Int?, val detail: String) : TetherStartResult
}

/**
 * Switches Android's Ethernet tethering on without being a system app, where that is possible.
 *
 * Checked against AOSP packages/modules/Connectivity (Tethering module):
 *
 *  - TetheringManager.startTethering(TetheringRequest, Executor, StartTetheringCallback) exists
 *    from API 30 with TETHERING_ETHERNET = 5. It is @SystemApi until API 36, so on 30–35 it is
 *    reached by reflection after exempting the class from the hidden-API list.
 *  - TetheringService.hasTetherChangePermission, Android 11–15: TETHER_PRIVILEGED, or, when the
 *    carrier does not require tether provisioning, Settings.checkAndNoteWriteSettingsOperation,
 *    i.e. the user-granted "Modify system settings" access. A request that sets
 *    exemptFromEntitlementCheck or an interface name is privileged-only, so we set neither.
 *    Without permission the callback gets TETHER_ERROR_NO_CHANGE_TETHERING_PERMISSION (14).
 *  - Android 16: the same method returns false ahead of the WRITE_SETTINGS check when
 *    isTetheringWithSoftApConfigEnabled(), which TetheringDependencies defines as
 *    SdkLevel.isAtLeastB() ("prevent third-party apps from being able to change tethering with
 *    only WRITE_SETTINGS"). The only non-privileged callers left are device owners and
 *    carrier apps, for Wi-Fi. The check is on the OS level, not the module version, so a module
 *    update does not change Android 11–15.
 *  - Tethering.setEthernetTethering only registers a request with EthernetManager and returns
 *    NO_ERROR; the interface is served when (and whenever) an adapter is present.
 *
 * Every failure, whatever its type, comes back as [TetherStartResult.Failed] so the caller can
 * fall back to the settings screen.
 */
class EthernetTethering(context: Context) {
    private val app = context.applicationContext
    private val mainExecutor: Executor = ContextCompat.getMainExecutor(app)

    val ability: TetherAbility
        get() = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> TetherAbility.UNSUPPORTED
            Build.VERSION.SDK_INT >= 36 -> TetherAbility.SETTINGS_ONLY
            else -> TetherAbility.PROGRAMMATIC
        }

    /** Whether the user has allowed "Modify system settings" for this app. */
    fun canWriteSettings(): Boolean = Settings.System.canWrite(app)

    /** The screen where the user allows "Modify system settings" for this app. */
    fun writeSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, "package:${app.packageName}".toUri())

    /** Asks for Ethernet tethering. [onResult] runs on the main thread, exactly once. */
    @SuppressLint("PrivateApi", "WrongConstant")
    fun start(onResult: (TetherStartResult) -> Unit) {
        var delivered = false
        fun deliver(result: TetherStartResult) {
            mainExecutor.execute {
                if (!delivered) {
                    delivered = true
                    onResult(result)
                }
            }
        }
        if (ability != TetherAbility.PROGRAMMATIC || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            deliver(TetherStartResult.Failed(null, "not available on this Android version"))
            return
        }
        try {
            val manager = tetheringManager()
            val managerClass = Class.forName(MANAGER)
            val requestClass = Class.forName("$MANAGER\$TetheringRequest")
            val builderClass = Class.forName("$MANAGER\$TetheringRequest\$Builder")
            val callbackClass = Class.forName("$MANAGER\$StartTetheringCallback")

            val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(TETHERING_ETHERNET)
            val request = builderClass.getMethod("build").invoke(builder)
            // StartTetheringCallback is an interface with two default methods, so a proxy can stand in.
            val callback = Proxy.newProxyInstance(callbackClass.classLoader, arrayOf(callbackClass)) { proxy, method, args ->
                when (method.name) {
                    "onTetheringStarted" -> deliver(TetherStartResult.Started)
                    "onTetheringFailed" -> {
                        val code = args?.firstOrNull() as? Int
                        deliver(TetherStartResult.Failed(code, "tethering error $code"))
                    }
                    "hashCode" -> return@newProxyInstance System.identityHashCode(proxy)
                    "equals" -> return@newProxyInstance (proxy === args?.firstOrNull())
                    "toString" -> return@newProxyInstance "PiNetStartTetheringCallback"
                }
                null
            }
            managerClass.getMethod("startTethering", requestClass, Executor::class.java, callbackClass)
                .invoke(manager, request, mainExecutor, callback)
        } catch (t: Throwable) {
            // SecurityException, NoSuchMethodException, ClassNotFoundException, hidden-API
            // refusals, OEM surprises: all mean "use the settings screen".
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            Log.w(TAG, "startTethering failed", cause)
            deliver(TetherStartResult.Failed(null, cause.javaClass.simpleName + ": " + cause.message))
        }
    }

    /**
     * Switches Ethernet tethering off again (TetheringManager.stopTethering(int), same permission
     * rule as starting). Returns false when the call could not be made.
     */
    @SuppressLint("PrivateApi", "WrongConstant")
    fun stop(): Boolean {
        if (ability != TetherAbility.PROGRAMMATIC || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return try {
            Class.forName(MANAGER).getMethod("stopTethering", Int::class.javaPrimitiveType)
                .invoke(tetheringManager(), TETHERING_ETHERNET)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "stopTethering failed", t)
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    @SuppressLint("WrongConstant")
    private fun tetheringManager(): Any {
        // Android 9+ refuses reflection on non-SDK members; exempt this one class (and its
        // nested classes) first. Signature prefix as in VMRuntime.setHiddenApiExemptions.
        HiddenApiBypass.addHiddenApiExemptions("Landroid/net/TetheringManager")
        // Context.TETHERING_SERVICE, itself @SystemApi before API 36.
        return app.getSystemService("tethering") ?: error("no tethering service")
    }

    /**
     * Opens the system screen that has the "Ethernet tethering" switch (Settings > Network &
     * internet > Hotspot & tethering), trying the most specific route first. Returns false when
     * not even the top-level settings would open.
     */
    fun openTetherSettings(context: Context): Boolean {
        val candidates = listOf(
            // Hidden Settings.ACTION_TETHER_SETTINGS; AOSP Settings exports
            // Settings$TetherSettingsActivity for it (packages/apps/Settings AndroidManifest.xml).
            Intent("android.settings.TETHER_SETTINGS"),
            // The exported ".TetherSettings" alias AOSP keeps "for old shortcuts".
            Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.TetherSettings")),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (e: ActivityNotFoundException) {
                continue
            } catch (e: SecurityException) {
                continue // Some OEM builds leave the activity unexported.
            }
        }
        return false
    }

    companion object {
        private const val TAG = "PiNetTether"
        private const val MANAGER = "android.net.TetheringManager"

        /** TetheringManager.TETHERING_ETHERNET. */
        const val TETHERING_ETHERNET = 5

        /** TetheringManager.TETHER_ERROR_NO_CHANGE_TETHERING_PERMISSION. */
        const val ERROR_NO_CHANGE_PERMISSION = 14
    }
}
