package com.oecm.southbound.transport.netconf

/** Performs KEX, host-key verification, password auth, and NETCONF subsystem open, then closes. */
object NetconfCredentialProbe {
    fun authenticate(config: NetconfConnectConfig) {
        val channel = SshNetconfChannelFactory(config).open()
        channel.close()
    }
}
