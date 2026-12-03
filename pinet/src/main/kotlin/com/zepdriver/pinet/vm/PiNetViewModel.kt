package com.zepdriver.pinet.vm

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zepdriver.pinet.PiNetDeps
import com.zepdriver.pinet.R
import com.zepdriver.pinet.core.AuthFailedException
import com.zepdriver.pinet.core.DeviceType
import com.zepdriver.pinet.core.HostKey
import com.zepdriver.pinet.core.HostKeyRejectedException
import com.zepdriver.pinet.core.HostKeyVerifier
import com.zepdriver.pinet.core.Ipv4Method
import com.zepdriver.pinet.core.PiCommandException
import com.zepdriver.pinet.core.PiNetwork
import com.zepdriver.pinet.core.SshTarget
import com.zepdriver.pinet.core.WifiNetwork
import com.zepdriver.pinet.data.HostStore
import com.zepdriver.pinet.data.PasswordVault
import com.zepdriver.pinet.demo.FakePiNetwork
import com.zepdriver.pinet.demo.FakeShell
import com.zepdriver.pinet.link.LinkMode
import com.zepdriver.pinet.link.LinkMonitor
import com.zepdriver.pinet.link.LinkState
import com.zepdriver.pinet.session.PiSession
import com.zepdriver.pinet.tether.EthernetTethering
import com.zepdriver.pinet.tether.TetherAbility
import com.zepdriver.pinet.tether.TetherStartResult
import com.zepdriver.pinet.util.isHostOrAddress
import com.zepdriver.pinet.util.isPort
import com.zepdriver.pinet.util.parseIpv4
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import javax.net.SocketFactory
import kotlin.concurrent.thread

/**
 * Holds the connect flow and the SSH session. Activity-scoped, so both
 * survive rotation; the session is closed when the activity finishes
 * ([onCleared]). Every call to the Pi blocks, so it runs on [Dispatchers.IO],
 * one at a time.
 */
class PiNetViewModel(app: Application) : AndroidViewModel(app) {
    private val monitor = LinkMonitor(app)
    private val tethering = EthernetTethering(app)
    private val hosts = HostStore(app)
    private val vault = PasswordVault(app)
    private val connector by lazy { PiNetDeps.sshConnector() }
    private val scanner by lazy { PiNetDeps.subnetScanner() }

    private val _connect = MutableStateFlow(
        ConnectUi(tetherAbility = tethering.ability, user = hosts.lastUserAnywhere().orEmpty()),
    )
    val connect: StateFlow<ConnectUi> = _connect

    private val _session = MutableStateFlow<SessionUi?>(null)
    val session: StateFlow<SessionUi?> = _session

    private val _hostKeyPrompt = MutableStateFlow<HostKeyPrompt?>(null)
    val hostKeyPrompt: StateFlow<HostKeyPrompt?> = _hostKeyPrompt

    private var piSession: PiSession? = null
    private val commandLock = Mutex()

    private var linkSince = 0L
    private var autoStartTried = false
    private var hostEdited = false
    private var userEdited = false
    private var scanKey: List<String> = emptyList()
    private var scanJob: Job? = null
    private var signInJob: Job? = null
    @Volatile private var pendingHostKeyAnswer: CompletableDeferred<Boolean>? = null

    init {
        viewModelScope.launch { monitor.state.collect(::onLink) }
    }

    private fun string(id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)

    // ---- Link and tethering ----

    /** The activity is visible: watch for the cable. */
    fun onStart() {
        monitor.start(viewModelScope)
        evaluateTether()
    }

    fun onStop() = monitor.stop()

    /** The system launched or re-delivered us for a USB attach. */
    fun onUsbAttached() = monitor.pollSoon()

    private fun onLink(link: LinkState) {
        val wasPresent = _connect.value.link.present
        _connect.update { it.copy(link = link) }
        if (link.present && !wasPresent) {
            linkSince = SystemClock.elapsedRealtime()
            autoStartTried = false
            viewModelScope.launch {
                delay(DHCP_GRACE_MS + 100)
                evaluateTether()
            }
        }
        evaluateTether()

        val key = link.usable.map { "${it.name}/${it.address?.hostAddress}" }
        if (key != scanKey) {
            scanKey = key
            if (key.isEmpty()) {
                scanJob?.cancel()
                _connect.update { it.copy(scanning = false, candidates = emptyList()) }
            } else if (piSession == null) {
                searchForPi()
            }
        }
    }

    private fun evaluateTether() {
        if (piSession != null) return
        val state = _connect.value
        val grace = state.link.present && SystemClock.elapsedRealtime() - linkSince >= DHCP_GRACE_MS
        val decision = decideTether(
            ability = tethering.ability,
            canWriteSettings = tethering.canWriteSettings(),
            phase = state.tetherPhase,
            linkPresent = state.link.present,
            usable = state.link.usable.isNotEmpty(),
            autoStartTried = autoStartTried,
            graceElapsed = grace,
        )
        _connect.update {
            it.copy(
                tetherPhase = decision.phase,
                graceElapsed = grace,
                tetherFailure = if (decision.phase == TetherPhase.IDLE) null else it.tetherFailure,
            )
        }
        if (decision.startNow) startTethering()
    }

    private fun startTethering() {
        autoStartTried = true
        tethering.start { result ->
            if (result is TetherStartResult.Failed) {
                _connect.update { it.copy(tetherPhase = TetherPhase.GUIDED, tetherFailure = result.detail) }
            }
        }
        // "Started" only means the request was accepted. If no address shows up, guide the user.
        viewModelScope.launch {
            delay(TETHER_START_TIMEOUT_MS)
            _connect.update {
                if (it.tetherPhase == TetherPhase.STARTING && it.link.usable.isEmpty()) {
                    it.copy(tetherPhase = TetherPhase.GUIDED)
                } else {
                    it
                }
            }
        }
    }

    /** "Try again" on the tethering step. */
    fun retryTethering() {
        autoStartTried = false
        _connect.update { it.copy(tetherPhase = TetherPhase.IDLE, tetherFailure = null) }
        evaluateTether()
    }

    fun writeSettingsIntent() = tethering.writeSettingsIntent()

    fun openTetherSettings(context: Context): Boolean = tethering.openTetherSettings(context)

    /** Whether the app itself can switch tethering off again. */
    val canStopTethering: Boolean
        get() = tethering.ability == TetherAbility.PROGRAMMATIC && tethering.canWriteSettings()

    fun stopTethering() {
        autoStartTried = true // Don't switch it straight back on.
        if (!tethering.stop()) tethering.openTetherSettings(getApplication())
    }

    // ---- Finding the Pi ----

    /** Scans the link for SSH servers, retrying while the Pi is still taking its lease. */
    fun searchForPi() {
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            _connect.update { it.copy(scanning = true) }
            val deadline = SystemClock.elapsedRealtime() + SCAN_WINDOW_MS
            var found = emptyList<Candidate>()
            try {
                while (isActive) {
                    val ifaces = monitor.state.value.usable
                    found = withContext(Dispatchers.IO) {
                        ifaces.flatMap { iface ->
                            val local = iface.address ?: return@flatMap emptyList()
                            val factory = if (iface.mode == LinkMode.CLIENT) monitor.socketFactoryFor(local) else null
                            runCatching { scanner.scan(local, iface.prefixLength, socketFactory = factory) }
                                .getOrDefault(emptyList())
                                .map { Candidate(it.address.hostAddress.orEmpty(), it.banner) }
                        }
                    }
                    if (found.isNotEmpty() || SystemClock.elapsedRealtime() >= deadline) break
                    delay(SCAN_INTERVAL_MS)
                }
            } finally {
                _connect.update { it.copy(scanning = false, candidates = found) }
            }
            // One answer: that is the Pi. Several: prefer the one that says Debian, else let the user pick.
            val pick = found.singleOrNull() ?: found.singleOrNull { it.looksLikePi }
            if (pick != null && !hostEdited) fillHost(pick.address)
        }
    }

    fun chooseCandidate(candidate: Candidate) {
        hostEdited = true
        fillHost(candidate.address)
    }

    /** Sets the host, and the user name and saved password that go with it. */
    private fun fillHost(host: String) {
        _connect.update { state ->
            val user = if (userEdited && state.user.isNotBlank()) state.user else hosts.lastUser(host) ?: state.user
            state.copy(host = host, user = user, error = null)
        }
        fillSavedPassword()
    }

    private fun fillSavedPassword() {
        val state = _connect.value
        val port = state.port.toIntOrNull() ?: return
        if (state.host.isBlank() || state.user.isBlank()) return
        val account = PasswordVault.account(state.user.trim(), state.host.trim(), port)
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { vault.load(account) } ?: return@launch
            _connect.update {
                // Only if the form still shows the account the password belongs to.
                if (PasswordVault.account(it.user.trim(), it.host.trim(), it.port.toIntOrNull() ?: -1) == account && it.password.isEmpty()) {
                    it.copy(password = saved, remember = true)
                } else {
                    it
                }
            }
        }
    }

    // ---- Sign-in form ----

    fun setHost(value: String) {
        hostEdited = true
        _connect.update { it.copy(host = value, error = null) }
    }

    /** The host field lost focus: look up what is remembered for it. */
    fun hostEntered() {
        val host = _connect.value.host.trim()
        if (host.isNotEmpty()) fillHost(host)
    }

    fun setPort(value: String) = _connect.update { it.copy(port = value.filter(Char::isDigit).take(5), error = null) }

    fun setUser(value: String) {
        userEdited = true
        _connect.update { it.copy(user = value, error = null) }
    }

    fun userEntered() = fillSavedPassword()

    fun setPassword(value: String) = _connect.update { it.copy(password = value, error = null) }

    fun setRemember(value: Boolean) = _connect.update { it.copy(remember = value) }

    fun signIn() {
        val state = _connect.value
        if (state.signingIn) return
        val host = state.host.trim()
        val user = state.user.trim()
        val error = when {
            !isHostOrAddress(host) -> string(R.string.error_host)
            !isPort(state.port) -> string(R.string.error_port)
            user.isEmpty() -> string(R.string.error_user)
            else -> null
        }
        if (error != null) {
            _connect.update { it.copy(error = error) }
            return
        }
        val target = SshTarget(host, state.port.toInt(), user, state.password)
        signInJob = viewModelScope.launch {
            _connect.update { it.copy(signingIn = true, error = null) }
            try {
                val opened = open(target)
                hosts.rememberSignIn(host, user)
                val account = PasswordVault.account(user, host, target.port)
                withContext(Dispatchers.IO) {
                    if (state.remember) vault.save(account, state.password) else vault.forget(account)
                }
                scanJob?.cancel()
                adopt(opened)
                // The password stays only in the session (for reconnecting), not in the form.
                _connect.update { it.copy(password = "", scanning = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                _connect.update { it.copy(error = describe(e)) }
            } catch (e: RuntimeException) {
                // A fault inside the SSH library should read as a failed sign-in, not crash the app.
                _connect.update { it.copy(error = string(R.string.error_connect, e.toString())) }
            } finally {
                _connect.update { it.copy(signingIn = false) }
            }
        }
    }

    fun cancelSignIn() {
        answerHostKey(false)
        signInJob?.cancel()
    }

    private fun describe(e: IOException): String = when (e) {
        is AuthFailedException -> string(R.string.error_auth)
        is HostKeyRejectedException -> string(R.string.error_host_key_rejected)
        else -> string(R.string.error_connect, e.message ?: e.javaClass.simpleName)
    }

    /** Opens an SSH session. Throws the connector's IOExceptions. */
    private suspend fun open(target: SshTarget): PiSession = withContext(Dispatchers.IO) {
        val hostId = "${target.host}:${target.port}"
        var fingerprint: String? = null
        var asked = false
        val verifier = HostKeyVerifier { key ->
            fingerprint = key.fingerprint
            val known = hosts.knownFingerprint(hostId)
            when (known) {
                // Trust on first use.
                null -> true.also { hosts.saveFingerprint(hostId, key.fingerprint) }
                key.fingerprint -> true
                else -> {
                    asked = true
                    askAboutChangedKey(key, known).also { accepted ->
                        if (accepted) hosts.saveFingerprint(hostId, key.fingerprint)
                    }
                }
            }
        }
        val factory = socketFactoryForHost(target.host)
        val shell = try {
            connector.connect(target, verifier, factory)
        } catch (e: IOException) {
            // The server may have hung up while the user read the changed-key dialog. The
            // answer is stored by now, so one more try goes straight through.
            if (!asked || e is AuthFailedException || e is HostKeyRejectedException) throw e
            connector.connect(target, verifier, factory)
        }
        // connect() blocks and cannot be cancelled; if the user gave up meanwhile, hang up.
        if (!isActive) {
            runCatching { shell.close() }
            throw CancellationException("sign-in cancelled")
        }
        PiSession(target, shell, PiNetDeps.piNetwork(shell), fingerprint)
    }

    /**
     * Blocks the connecting thread (an IO thread, never main) until the user answers the
     * dialog that [hostKeyPrompt] makes the UI show.
     */
    private fun askAboutChangedKey(key: HostKey, known: String): Boolean {
        val answer = CompletableDeferred<Boolean>()
        pendingHostKeyAnswer = answer
        _hostKeyPrompt.value = HostKeyPrompt(key, known)
        return try {
            runBlocking { answer.await() }
        } catch (e: InterruptedException) {
            false
        } finally {
            pendingHostKeyAnswer = null
            _hostKeyPrompt.value = null
        }
    }

    fun answerHostKey(accept: Boolean) {
        pendingHostKeyAnswer?.complete(accept)
    }

    /** Only a literal address on one of the phone's client Ethernet networks needs a bound socket. */
    private fun socketFactoryForHost(host: String): SocketFactory? {
        val value = parseIpv4(host) ?: return null
        val bytes = ByteArray(4) { index -> (value ushr (24 - 8 * index)).toByte() }
        return monitor.socketFactoryFor(InetAddress.getByAddress(bytes))
    }

    private fun adopt(opened: PiSession) {
        piSession = opened
        val target = opened.target
        _session.value = SessionUi(
            title = if (target == null) string(R.string.demo_title) else "${target.username}@${target.host}",
            demo = opened.isDemo,
            hostKeyFingerprint = opened.hostKeyFingerprint,
        )
        refresh()
    }

    /** Explore the screens against an imaginary Pi (debug builds). */
    fun startDemo() = adopt(PiSession(null, FakeShell(), FakePiNetwork(), null))

    fun signOut() {
        answerHostKey(false)
        val old = piSession
        piSession = null
        _session.value = null
        if (old != null) thread(name = "pinet-close") { old.close() }
        // Look at the link afresh.
        scanKey = emptyList()
        onLink(monitor.state.value)
    }

    // ---- Talking to the Pi ----

    private sealed interface Outcome<out T> {
        data class Ok<T>(val value: T) : Outcome<T>
        data class Refused(val message: String) : Outcome<Nothing>
        data object Lost : Outcome<Nothing>
    }

    private suspend fun <T> onPi(block: (PiNetwork) -> T): Outcome<T> {
        val current = piSession ?: return Outcome.Lost
        val outcome = commandLock.withLock {
            withContext(Dispatchers.IO) {
                try {
                    Outcome.Ok(block(current.network))
                } catch (e: PiCommandException) {
                    // A refusal from a dead connection is really a lost connection.
                    if (current.shell.isConnected) Outcome.Refused(e.message ?: e.toString()) else Outcome.Lost
                } catch (e: IOException) {
                    Outcome.Lost
                } catch (e: RuntimeException) {
                    Outcome.Refused(e.toString())
                }
            }
        }
        if (outcome is Outcome.Lost && piSession === current) _session.update { it?.copy(lost = true) }
        return outcome
    }

    /** Re-reads everything the screens show. */
    fun refresh() {
        viewModelScope.launch { load() }
    }

    private suspend fun load() {
        _session.update { it?.copy(loading = true) }
        val outcome = onPi { net ->
            val errors = mutableListOf<String>()
            fun <T> soft(fallback: T, read: () -> T): T = try {
                read()
            } catch (e: PiCommandException) {
                e.message?.let(errors::add)
                fallback
            }
            val info = net.probe()
            val devices = soft(emptyList()) { net.devices() }
            val connections = soft(emptyList()) { net.connections() }
            val wifiDevices = devices.filter { it.type == DeviceType.WIFI }
            val shared = connections.filter { it.ipv4.method == Ipv4Method.SHARED }.mapNotNull { it.device }.distinct()
            val data = PiData(
                info = info,
                devices = devices,
                connections = connections,
                leases = soft(emptyList()) { net.leases() },
                portals = soft(emptyList()) { net.portals() },
                accessPoints = wifiDevices.mapNotNull { device ->
                    soft(null) { net.accessPoint(device.name) }?.let { device.name to it }
                }.toMap(),
                dhcp = (listOf<String?>(null) + shared).mapNotNull { device ->
                    soft(null) { net.dhcpServer(device) }?.let { (device ?: PiData.DHCP_DEFAULTS) to it }
                }.toMap(),
                loadErrors = errors.distinct(),
            )
            // Last seen networks without asking the radios to scan again; a radio that is busy
            // being an access point may refuse, which is not worth a warning.
            val wifi = wifiDevices.associate { device ->
                device.name to try {
                    net.wifiScan(device.name, rescan = false)
                } catch (e: PiCommandException) {
                    emptyList()
                }
            }
            data to wifi
        }
        _session.update { state ->
            when (outcome) {
                is Outcome.Ok -> state?.copy(data = outcome.value.first, wifi = outcome.value.second, loading = false)
                is Outcome.Refused -> state?.copy(loading = false, notice = Notice(outcome.message, isError = true))
                Outcome.Lost -> state?.copy(loading = false)
            }
        }
    }

    /** Asks the Wi-Fi radios to scan again and shows what they find. */
    fun scanWifi() {
        val state = _session.value ?: return
        if (state.wifiScanning) return
        val names = state.data?.wifiDevices?.map { it.name }.orEmpty()
        viewModelScope.launch {
            _session.update { it?.copy(wifiScanning = true) }
            val outcome = onPi { net ->
                var refusal: PiCommandException? = null
                val found = names.associateWith { name ->
                    try {
                        net.wifiScan(name, rescan = true)
                    } catch (e: PiCommandException) {
                        refusal = refusal ?: e
                        emptyList<WifiNetwork>()
                    }
                }
                // Report a refusal only when no radio produced anything.
                refusal?.takeIf { found.values.all(List<WifiNetwork>::isEmpty) }?.let { throw it }
                found
            }
            _session.update { current ->
                when (outcome) {
                    is Outcome.Ok -> current?.copy(wifi = outcome.value, wifiScanning = false)
                    is Outcome.Refused -> current?.copy(wifiScanning = false, notice = Notice(outcome.message, isError = true))
                    Outcome.Lost -> current?.copy(wifiScanning = false)
                }
            }
        }
    }

    /**
     * Makes a change on the Pi: shows [label] as progress, then success or the Pi's error
     * text, then re-reads everything.
     */
    fun act(label: String, block: (PiNetwork) -> Unit) {
        val state = _session.value ?: return
        if (state.busy != null || state.quickRunning) return
        viewModelScope.launch {
            _session.update { it?.copy(busy = label, notice = null) }
            val outcome = onPi(block)
            _session.update {
                it?.copy(
                    busy = null,
                    notice = when (outcome) {
                        is Outcome.Ok -> Notice(string(R.string.done_format, label), isError = false)
                        is Outcome.Refused -> Notice(outcome.message, isError = true)
                        Outcome.Lost -> null
                    },
                )
            }
            if (outcome !is Outcome.Lost) load()
        }
    }

    /** Runs the quick-setup steps in order, stopping at the first that fails. */
    fun runQuickSetup(steps: List<Pair<String, (PiNetwork) -> Unit>>) {
        val state = _session.value ?: return
        if (state.busy != null || state.quickRunning || steps.isEmpty()) return
        viewModelScope.launch {
            _session.update { ui ->
                ui?.copy(quickRunning = true, quick = steps.map { QuickStep(it.first, StepStatus.WAITING) })
            }
            fun mark(index: Int, status: StepStatus, detail: String? = null) = _session.update { ui ->
                ui?.copy(quick = ui.quick.mapIndexed { i, step -> if (i == index) step.copy(status = status, detail = detail) else step })
            }
            var lost = false
            for ((index, step) in steps.withIndex()) {
                mark(index, StepStatus.WORKING)
                when (val outcome = onPi(step.second)) {
                    is Outcome.Ok -> mark(index, StepStatus.DONE)
                    is Outcome.Refused -> {
                        mark(index, StepStatus.ACTION_NEEDED, outcome.message)
                        break
                    }
                    Outcome.Lost -> {
                        mark(index, StepStatus.ACTION_NEEDED, string(R.string.lost_title))
                        lost = true
                        break
                    }
                }
            }
            _session.update { it?.copy(quickRunning = false) }
            if (!lost) load()
        }
    }

    fun clearQuickSetup() = _session.update { it?.copy(quick = emptyList()) }

    fun dismissNotice() = _session.update { it?.copy(notice = null) }

    /** Signs in again with the credentials of this session. */
    fun reconnect() {
        val old = piSession ?: return
        val target = old.target
        if (target == null) { // Demo: nothing to reconnect to.
            _session.update { it?.copy(lost = false) }
            return
        }
        if (_session.value?.reconnecting == true) return
        viewModelScope.launch {
            _session.update { it?.copy(reconnecting = true, notice = null) }
            try {
                val opened = open(target)
                piSession = opened
                thread(name = "pinet-close") { old.close() }
                _session.update {
                    it?.copy(lost = false, reconnecting = false, hostKeyFingerprint = opened.hostKeyFingerprint)
                }
                load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val text = if (e is IOException) describe(e) else string(R.string.error_connect, e.toString())
                _session.update { it?.copy(reconnecting = false, notice = Notice(text, isError = true)) }
            }
        }
    }

    override fun onCleared() {
        answerHostKey(false)
        monitor.stop()
        val old = piSession
        piSession = null
        // close() talks to the network; keep it off the main thread.
        if (old != null) thread(name = "pinet-close") { old.close() }
    }

    private companion object {
        /** How long the phone gets to take an address from a Pi that serves DHCP, before we tether. */
        const val DHCP_GRACE_MS = 5_000L
        const val TETHER_START_TIMEOUT_MS = 10_000L
        const val SCAN_WINDOW_MS = 30_000L
        const val SCAN_INTERVAL_MS = 2_000L
    }
}
