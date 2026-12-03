package com.zepdriver.pinet.session

import com.zepdriver.pinet.core.PiNetwork
import com.zepdriver.pinet.core.Shell
import com.zepdriver.pinet.core.SshTarget

/**
 * One signed-in Pi. Held by the ViewModel, so it survives rotation and is
 * closed when the activity finishes. [target] keeps the password in memory
 * for reconnecting; it is null in demo mode.
 */
class PiSession(
    val target: SshTarget?,
    val shell: Shell,
    val network: PiNetwork,
    val hostKeyFingerprint: String?,
) {
    val isDemo: Boolean get() = target == null

    fun close() {
        runCatching { shell.close() }
    }
}
