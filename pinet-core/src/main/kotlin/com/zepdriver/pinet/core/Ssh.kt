package com.zepdriver.pinet.core

import java.io.IOException
import java.net.InetAddress
import javax.net.SocketFactory

data class SshTarget(
    val host: String,
    val port: Int = 22,
    val username: String,
    val password: String,
)

/** The key a server presented. [fingerprint] is OpenSSH style: `SHA256:base64`. */
data class HostKey(val host: String, val type: String, val fingerprint: String)

/**
 * Decides whether to go on with a server key. Called on the connecting
 * thread, once per connection; returning false aborts with [HostKeyRejectedException].
 */
fun interface HostKeyVerifier {
    fun accept(key: HostKey): Boolean
}

class AuthFailedException(message: String) : IOException(message)
class HostKeyRejectedException(val key: HostKey) : IOException("Host key rejected for ${key.host}")

/** Opens SSH sessions. The implementation is `JschSshConnector`. */
interface SshConnector {
    /**
     * Logs in with the target's password (password or keyboard-interactive
     * auth) and returns a [Shell] over that session.
     *
     * @param socketFactory makes the TCP socket, so Android can bind it to a
     *   particular network. Null uses the default.
     * @throws AuthFailedException wrong user name or password.
     * @throws HostKeyRejectedException [verifier] said no.
     * @throws IOException anything else (unreachable, timeout, protocol).
     */
    @Throws(IOException::class)
    fun connect(
        target: SshTarget,
        verifier: HostKeyVerifier,
        socketFactory: SocketFactory? = null,
        timeoutMs: Int = 10_000,
    ): Shell
}

/** A machine on the link that answers on the SSH port. */
data class SshCandidate(
    val address: InetAddress,
    /** The server's identification line, such as `SSH-2.0-OpenSSH_9.2p1 Debian-2+deb12u3`; null if it sent none in time. */
    val banner: String?,
)

/** Finds SSH servers on a directly attached subnet. The implementation is `TcpSubnetScanner`. */
interface SubnetScanner {
    /**
     * Tries [port] on every host address of the subnet [local]/[prefixLength],
     * except [local] itself, in parallel. Subnets larger than /22 are
     * scanned as the /24 around [local]. Blocks until done (a few seconds at
     * most) and returns the hosts that accepted, lowest address first.
     */
    fun scan(
        local: InetAddress,
        prefixLength: Int,
        port: Int = 22,
        socketFactory: SocketFactory? = null,
        connectTimeoutMs: Int = 400,
    ): List<SshCandidate>
}
