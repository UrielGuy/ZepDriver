package com.zepdriver.pinet

import com.zepdriver.pinet.core.JschSshConnector
import com.zepdriver.pinet.core.NmPiNetwork
import com.zepdriver.pinet.core.PiNetwork
import com.zepdriver.pinet.core.Shell
import com.zepdriver.pinet.core.SshConnector
import com.zepdriver.pinet.core.SubnetScanner
import com.zepdriver.pinet.core.TcpSubnetScanner

/**
 * The one place the app picks its :pinet-core implementations. Everything
 * else codes against the interfaces. Demo mode (demo/) bypasses this.
 */
object PiNetDeps {
    fun sshConnector(): SshConnector = JschSshConnector()
    fun subnetScanner(): SubnetScanner = TcpSubnetScanner()
    fun piNetwork(shell: Shell): PiNetwork = NmPiNetwork(shell)
}
