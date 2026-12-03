package com.zepdriver.pinet.data

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import java.util.UUID

/** One user name / password pair the app can try when signing in to a Pi. */
data class Credential(
    val id: String,
    val username: String,
    val password: String,
    /** A name for the list, such as "Raspberry Pi OS (legacy default)"; null for user entries. */
    val label: String?,
    /** A default shipped with the app, rather than one the user added. */
    val builtIn: Boolean,
    val enabled: Boolean,
) {
    /** What to show in the list and while trying it. */
    val display: String get() = label?.takeIf { it.isNotBlank() } ?: username
}

/** The same, without the password, for the management screen. */
data class CredentialView(
    val id: String,
    val username: String,
    val label: String?,
    val builtIn: Boolean,
    val enabled: Boolean,
) {
    val display: String get() = label?.takeIf { it.isNotBlank() } ?: username
}

/**
 * The credentials tried automatically when a Pi is found, before the user is
 * asked to sign in by hand. Two kinds live here:
 *
 *  - Built-in defaults: the well-known factory logins of boards people own
 *    (Raspberry Pi OS, DietPi, …). They are public knowledge, so they are kept
 *    in code, and each can be turned off.
 *  - User entries: added from the sign-in screen or the management screen. The
 *    user names and labels sit in private preferences; the passwords are
 *    encrypted in [PasswordVault], the same as remembered sign-in passwords.
 *
 * Entries are tried user ones first (newest first), then the built-in defaults,
 * skipping any that are turned off.
 */
class CredentialLibrary(context: Context, private val vault: PasswordVault) {
    private val prefs = context.applicationContext.getSharedPreferences("pinet_cred_library", Context.MODE_PRIVATE)

    /** Whether to try the library automatically when a Pi is found. */
    var autoTryEnabled: Boolean
        get() = prefs.getBoolean(AUTO_TRY, true)
        set(value) = prefs.edit { putBoolean(AUTO_TRY, value) }

    /** Everything in the library, user entries first, for the management screen. */
    fun view(): List<CredentialView> {
        val disabled = disabledIds()
        val user = userIds().map { id ->
            CredentialView(id, prefs.getString("user|$id", "").orEmpty(), prefs.getString("label|$id", null), builtIn = false, enabled = id !in disabled)
        }
        val builtIn = BUILTINS.map { CredentialView(it.id, it.username, it.label, builtIn = true, enabled = it.id !in disabled) }
        return user + builtIn
    }

    /** The enabled credentials to try, in order; passwords included. */
    fun credentialsToTry(): List<Credential> {
        val disabled = disabledIds()
        val user = userIds().map { id ->
            Credential(
                id = id,
                username = prefs.getString("user|$id", "").orEmpty(),
                password = vault.load(libAccount(id)).orEmpty(),
                label = prefs.getString("label|$id", null),
                builtIn = false,
                enabled = id !in disabled,
            )
        }
        val builtIn = BUILTINS.map {
            Credential(it.id, it.username, it.password, it.label, builtIn = true, enabled = it.id !in disabled)
        }
        return toTry(user, builtIn)
    }

    /**
     * Adds a user entry, or returns the existing one with the same user name and
     * password (and makes sure it is on). New entries go to the front, so the
     * most recently used login is tried first. Returns the entry's id.
     */
    fun add(username: String, password: String, label: String?): String {
        val user = username.trim()
        userIds().firstOrNull { prefs.getString("user|$it", "") == user && vault.load(libAccount(it)) == password }?.let { existing ->
            setEnabled(existing, true)
            return existing
        }
        val id = "u:" + UUID.randomUUID()
        vault.save(libAccount(id), password)
        prefs.edit {
            putString("user|$id", user)
            if (!label.isNullOrBlank()) putString("label|$id", label.trim())
            putString(ORDER, writeList(listOf(id) + userIds()))
        }
        setEnabled(id, true)
        return id
    }

    /** Removes a user entry. Built-in defaults can only be turned off, not removed. */
    fun remove(id: String) {
        if (id.startsWith("u:")) {
            vault.forget(libAccount(id))
            prefs.edit {
                remove("user|$id")
                remove("label|$id")
                putString(ORDER, writeList(userIds().filterNot { it == id }))
            }
        }
        setEnabled(id, true) // Drop it from the disabled set so a reused id starts clean.
    }

    fun setEnabled(id: String, enabled: Boolean) {
        val set = disabledIds().toMutableSet()
        if (enabled) set.remove(id) else set.add(id)
        prefs.edit { putString(DISABLED, writeList(set.toList())) }
    }

    private fun userIds(): List<String> = readList(prefs.getString(ORDER, null))
    private fun disabledIds(): Set<String> = readList(prefs.getString(DISABLED, null)).toSet()

    private fun readList(stored: String?): List<String> {
        if (stored.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(stored)
            (0 until array.length()).map { array.getString(it) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun writeList(ids: List<String>): String = JSONArray().apply { ids.forEach(::put) }.toString()

    private fun libAccount(id: String) = "lib|$id"

    private class BuiltIn(val id: String, val username: String, val password: String, val label: String)

    companion object {
        private const val ORDER = "order"
        private const val DISABLED = "disabled"
        private const val AUTO_TRY = "autotry_enabled"

        // Public factory logins of common single-board-computer images. Nothing
        // secret; these are documented defaults the owner of the board already knows.
        private val BUILTINS = listOf(
            BuiltIn("builtin:pi-raspberry", "pi", "raspberry", "Raspberry Pi OS (legacy default)"),
            BuiltIn("builtin:root-raspberry", "root", "raspberry", "root / raspberry"),
            BuiltIn("builtin:dietpi-root", "root", "dietpi", "DietPi (root)"),
            BuiltIn("builtin:ubuntu", "ubuntu", "ubuntu", "Ubuntu Server (first boot)"),
            BuiltIn("builtin:root-root", "root", "root", "root / root"),
        )

        /** Enabled entries to try, user first then the built-in defaults. Pure, for tests. */
        fun toTry(userCreds: List<Credential>, builtIns: List<Credential>): List<Credential> =
            (userCreds + builtIns).filter { it.enabled }
    }
}
