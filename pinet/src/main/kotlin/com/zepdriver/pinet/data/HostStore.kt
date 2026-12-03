package com.zepdriver.pinet.data

import android.content.Context
import androidx.core.content.edit

/**
 * What the app remembers about the Pis it has met: SSH host key fingerprints
 * (trust on first use), the last user name per host, and the last host.
 * Nothing secret; passwords are in [PasswordVault].
 */
class HostStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("pinet_hosts", Context.MODE_PRIVATE)

    /** The fingerprint recorded for [hostId] ("host:port"), or null on first contact. */
    fun knownFingerprint(hostId: String): String? = prefs.getString("key|$hostId", null)

    fun saveFingerprint(hostId: String, fingerprint: String) = prefs.edit { putString("key|$hostId", fingerprint) }

    fun lastUser(host: String): String? = prefs.getString("user|$host", null)

    /** The user name of the most recent sign-in to any host; a fair guess for a Pi on a new address. */
    fun lastUserAnywhere(): String? = prefs.getString("user", null)

    fun lastHost(): String? = prefs.getString("host", null)

    fun rememberSignIn(host: String, user: String) = prefs.edit {
        putString("user|$host", user)
        putString("user", user)
        putString("host", host)
    }
}
