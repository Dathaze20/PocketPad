package com.dathaze.pocketpad.hid

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Registers the phone as a Bluetooth HID gamepad (peripheral role) and
 * pushes input reports to the connected host (your TV).
 *
 * Flow:
 *  1. [start] — obtains the HID_DEVICE profile proxy.
 *  2. registerApp — announces the phone as a gamepad via SDP.
 *  3. The TV pairs/connects (or we call [connectTo] for an already-paired TV).
 *  4. [send] — 7-byte input reports on every state change.
 *
 * All permission-guarded calls are wrapped: on Android 12+ the caller must
 * hold BLUETOOTH_CONNECT before calling [start].
 */
@SuppressLint("MissingPermission")
class HidGamepadManager(private val context: Context, private val listener: Listener) {

    /** Typed connection lifecycle events; the UI maps these to localized text. */
    enum class HidStatus {
        BLUETOOTH_OFF,
        REGISTERING,
        READY,
        CONNECTING,
        UNREGISTERED,
        PERMISSION_MISSING,

        /**
         * Android refused to register PocketPad as a HID device at all, so there is nothing
         * for a host to find. Distinct from [UNREGISTERED], which means a registration we
         * once had was taken away.
         */
        REGISTRATION_FAILED,

        /**
         * The HID profile is registered, but the host turned the controller connection down.
         * Almost always means the two are not paired yet, or the host does not accept
         * Bluetooth controllers.
         */
        CONNECT_REFUSED,

        /** The phone cannot talk to the Bluetooth stack — no profile proxy. */
        PROFILE_UNAVAILABLE
    }

    interface Listener {
        fun onHidStatus(status: HidStatus, deviceName: String?)
        fun onHidConnected(device: BluetoothDevice?)
        fun onHidDisconnected()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var executor: ExecutorService = Executors.newSingleThreadExecutor()
    private var reRegisterAttempts = 0

    /** A shut-down executor cannot accept callbacks, so replace it if needed. */
    private fun liveExecutor(): ExecutorService {
        if (executor.isShutdown) executor = Executors.newSingleThreadExecutor()
        return executor
    }

    private var adapter: BluetoothAdapter? = null
    private var hidDevice: BluetoothHidDevice? = null
    private var connectedDevice: BluetoothDevice? = null
    private var registered = false
    private var pendingConnect: BluetoothDevice? = null
    private var started = false

    /** Pending gamepad frames. See [ReportQueue] for why this is not just "the latest state". */
    private val queue = ReportQueue()

    /** Pending TV-menu keystrokes, kept in order and bounded for the same reasons. */
    private val keyQueue = KeyReportQueue()

    /**
     * PC Keys' multi-key reports. Separate from [keyQueue] on purpose — see [KeyboardReportQueue].
     * Only one of the two is ever fed, because only one keyboard mode is active at a time, and
     * [releaseAllKeys] drains both to neutral whenever that changes.
     */
    private val keyboardQueue = KeyboardReportQueue()

    /** Decides when the stack may be tried again. See [DrainPolicy] for why this is not a flag. */
    private val drainPolicy = DrainPolicy()

    /**
     * One instance, so the pending callback can actually be cancelled.
     *
     * A fresh lambda each time could be posted but never removed, which is half of how the
     * retries used to stack up.
     */
    private val drainRetry = Runnable {
        drainPolicy.onRetryFired()
        drain()
    }

    val isConnected: Boolean get() = connectedDevice != null
    val currentDevice: BluetoothDevice? get() = connectedDevice

    /**
     * What PocketPad advertises itself as. Set it before [start]; afterwards use [setHostType],
     * which re-registers so the change actually reaches the air.
     */
    var hostType: HostType = HostType.DEFAULT
        private set

    /**
     * Change the advertised device type and register again under it.
     *
     * The SDP record is handed to the stack once, at registration, so changing the byte alone
     * would do nothing until the next launch. Re-registering publishes it immediately.
     *
     * Any live connection is dropped first: the host it is connected to already recorded what
     * PocketPad said it was, and leaving a connection open across the change would mean a host
     * believing one thing while the stack advertises another.
     */
    fun setHostType(type: HostType) {
        if (type == hostType) return
        hostType = type
        val proxy = hidDevice ?: return
        try {
            connectedDevice?.let { proxy.disconnect(it) }
            if (registered) {
                proxy.unregisterApp()
                registered = false
            }
        } catch (_: SecurityException) {
            return
        }
        reRegisterAttempts = 0
        registerSdpApp(proxy)
    }

    fun start() {
        // A registration can be dropped while the app is still running — the
        // profile is exclusive, so anything else claiming the HID Device role
        // knocks us out. Recover instead of sitting there unregistered.
        val live = hidDevice
        if (started && live != null && !registered) {
            reRegisterAttempts = 0
            registerSdpApp(live)
            return
        }
        if (started) return
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        adapter = manager.adapter
        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            post { listener.onHidStatus(HidStatus.BLUETOOTH_OFF, null) }
            return
        }
        started = true
        // Returns false when the stack will not hand over the HID_DEVICE proxy, in which case
        // onServiceConnected never fires. Latching `started` on that would leave the app
        // stuck on "registering" with nothing on the way and no retry.
        if (!bt.getProfileProxy(context, serviceListener, BluetoothProfile.HID_DEVICE)) {
            started = false
            post { listener.onHidStatus(HidStatus.PROFILE_UNAVAILABLE, null) }
        }
    }

    fun stop() {
        val proxy = hidDevice
        if (proxy != null) {
            try {
                connectedDevice?.let { proxy.disconnect(it) }
                if (registered) proxy.unregisterApp()
            } catch (_: SecurityException) {
            }
            adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy)
        }
        hidDevice = null
        connectedDevice = null
        registered = false
        started = false
        resetDelivery()
        // The callback executor owns a live thread; let it go with the app.
        executor.shutdown()
    }

    /**
     * Bonded (paired) devices, for the "connect to paired device" picker.
     *
     * Resolves the adapter on demand. It used to read only the field that [start] fills in,
     * so if the Bluetooth permission was granted after launch the picker reported "no paired
     * devices yet" with a phone full of them — which looks exactly like a pairing problem.
     */
    fun bondedDevices(): List<BluetoothDevice> =
        try {
            val bt = adapter ?: systemAdapter()?.also { adapter = it }
            bt?.bondedDevices?.toList() ?: emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }

    private fun systemAdapter(): BluetoothAdapter? = runCatching {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }.getOrNull()

    /**
     * Ask [device] to accept this phone as its controller.
     *
     * The phone has to be the one to open the HID channel. A host that paired with a phone
     * filed it away as a phone — it has no reason to go looking for a controller service on
     * it — so nothing happens until PocketPad connects outwards. That makes this the one call
     * standing between "paired" and "working", which is why its result is no longer thrown
     * away: `connect()` returning false is how the stack says the host refused, and the app
     * used to answer that by showing "connecting…" until the user gave up.
     */
    /**
     * The device with this address, or null when the adapter is unavailable.
     *
     * A scan reports addresses; opening a connection needs the `BluetoothDevice` the adapter
     * vends for one. Throws [IllegalArgumentException] for an address that is not well formed,
     * which the caller treats as "not pairable" rather than crashing.
     */
    fun deviceFor(address: String): BluetoothDevice? =
        (adapter ?: systemAdapter()?.also { adapter = it })?.getRemoteDevice(address)

    fun connectTo(device: BluetoothDevice) {
        val proxy = hidDevice
        if (proxy == null) {
            // No proxy yet: remember the request and get one.
            pendingConnect = device
            start()
            return
        }
        if (!registered) {
            // Registered once, not any more — the profile is exclusive, so something else
            // claimed the HID Device role. Re-register and connect when that lands, rather
            // than queueing the request against a registration nothing will restore.
            pendingConnect = device
            reRegisterAttempts = 0
            registerSdpApp(proxy)
            return
        }
        post { listener.onHidStatus(HidStatus.CONNECTING, safeName(device)) }
        try {
            if (!proxy.connect(device)) {
                post { listener.onHidStatus(HidStatus.CONNECT_REFUSED, safeName(device)) }
            }
        } catch (_: SecurityException) {
            post { listener.onHidStatus(HidStatus.PERMISSION_MISSING, null) }
        }
    }

    fun disconnect() {
        val proxy = hidDevice ?: return
        try {
            connectedDevice?.let { proxy.disconnect(it) }
        } catch (_: SecurityException) {
        }
    }

    /**
     * Queue the current gamepad state for the connected host.
     *
     * The work of deciding what actually goes on the wire belongs to [ReportQueue]: button and
     * hat transitions are kept and delivered in order, while stick and trigger samples fold into
     * whatever is already pending. This method only hands the state over and pokes the drain.
     *
     * It no longer compares against the last *accepted* report, which is what used to let a
     * refused press swallow its own release.
     */
    fun send(state: GamepadState) {
        if (connectedDevice == null) return
        queue.offer(state.toReport())
        // Always queued; only drained when no retry is outstanding. Draining here during a
        // backoff is what used to spend the queue's retry budget at touch-sample rate.
        if (drainPolicy.mayDrainNow()) drain()
    }

    /**
     * Send a keyboard key (or [HidConstants.KEY_NONE] to release) so the pad can drive TV menus.
     *
     * Keys go through their own small queue for the same reason the gamepad reports do: a
     * refused key-down followed by the key-up would otherwise cancel out and leave the host
     * holding a key nobody is pressing. Repeats collapse against what is queued.
     */
    fun sendKey(key: Byte) {
        if (connectedDevice == null) return
        keyQueue.offer(key)
        if (drainPolicy.mayDrainNow()) drain()
    }

    /**
     * Send a full 8-byte keyboard report — PC Keys' equivalent of [sendKey], able to express
     * several keys held at once. Build it with [PcKeyMap.reportFor] or [KeyboardReport.build].
     *
     * Same report id, same descriptor, same collection as [sendKey]. The only difference is that
     * slots 2..6 can be occupied.
     */
    fun sendKeyReport(report: ByteArray) {
        if (connectedDevice == null) return
        keyboardQueue.offer(report)
        if (drainPolicy.mayDrainNow()) drain()
    }

    /**
     * Queue "nothing is held" on both keyboard paths.
     *
     * Called whenever the keyboard mode changes and when a link comes up. Switching away from a
     * mode while a key is down would otherwise leave the host holding it with nothing left that
     * would ever send the release — the mode that owned that key is no longer the one being fed.
     *
     * Both queues are used because the mode being left may be either one, and offering a neutral
     * report to a queue that is already neutral is suppressed as a duplicate, so this is cheap.
     */
    fun releaseAllKeys() {
        if (connectedDevice == null) return
        keyQueue.offer(HidConstants.KEY_NONE)
        keyboardQueue.offer(HidConstants.neutralKeyboardReport())
        if (drainPolicy.mayDrainNow()) drain()
    }

    /**
     * Hand pending frames to the stack, oldest first, until it stops taking them.
     *
     * A refused frame is offered again on a short delay rather than dropped, and the queue caps
     * how long that goes on for. Everything happens on the main thread, so there is never more
     * than one drain in flight and [ReportQueue] needs no locking.
     */
    private fun drain() {
        val proxy = hidDevice
        val device = connectedDevice
        if (proxy == null || device == null) {
            // Nothing to send to. Holding frames for a host that is gone would mean replaying
            // them at whatever connects next.
            resetDelivery()
            return
        }

        // Gamepad frames first: they are the ones with a latency budget.
        while (true) {
            val frame = queue.peek() ?: break
            val accepted = try {
                proxy.sendReport(device, HidConstants.REPORT_ID, frame)
            } catch (_: SecurityException) {
                post { listener.onHidStatus(HidStatus.PERMISSION_MISSING, null) }
                queue.reset()
                return
            }
            if (accepted) {
                queue.onSent()
                continue
            }
            // Backpressure. Come back shortly rather than spinning on a full buffer.
            if (queue.onFailed() == ReportQueue.Outcome.RETRY) {
                scheduleDrain()
                return
            }
        }

        while (true) {
            val key = keyQueue.peek() ?: break
            val accepted = try {
                proxy.sendReport(
                    device, HidConstants.REPORT_ID_KEYBOARD, HidConstants.keyboardReport(key)
                )
            } catch (_: SecurityException) {
                keyQueue.reset()
                return
            }
            if (accepted) {
                keyQueue.onSent()
                continue
            }
            // Bounded, like the gamepad path: a key the stack will never take must not keep
            // a timer running for the rest of the session.
            if (keyQueue.onFailed() == KeyReportQueue.Outcome.RETRY) {
                scheduleDrain()
                return
            }
        }

        // PC Keys' multi-key reports. Same report id and collection as the loop above; only one
        // of the two queues is ever non-empty, because only one keyboard mode feeds at a time.
        while (true) {
            val report = keyboardQueue.peek() ?: break
            val accepted = try {
                proxy.sendReport(device, HidConstants.REPORT_ID_KEYBOARD, report)
            } catch (_: SecurityException) {
                keyboardQueue.reset()
                return
            }
            if (accepted) {
                keyboardQueue.onSent()
                continue
            }
            if (keyboardQueue.onFailed() == KeyboardReportQueue.Outcome.RETRY) {
                scheduleDrain()
                return
            }
        }
    }

    private fun scheduleDrain() {
        if (!drainPolicy.onRetryNeeded()) return
        mainHandler.postDelayed(drainRetry, RETRY_DELAY_MS)
    }

    /** Forget everything pending. Used when the link drops and when the manager shuts down. */
    private fun resetDelivery() {
        queue.reset()
        keyQueue.reset()
        keyboardQueue.reset()
        // Cancel the outstanding callback rather than just clearing the flag — leaving it
        // posted is the other half of how retries used to stack up.
        mainHandler.removeCallbacks(drainRetry)
        drainPolicy.reset()
    }

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hidDevice = proxy as BluetoothHidDevice
            registerSdpApp(proxy)
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hidDevice = null
            registered = false
            connectedDevice = null
            // Not started any more: the proxy is gone. Leaving this true made start() take
            // its "already running" path and return without asking for a new proxy, so the
            // controller stayed dead for the rest of the session.
            started = false
            post { listener.onHidDisconnected() }
        }
    }

    private fun registerSdpApp(proxy: BluetoothHidDevice) {
        post { listener.onHidStatus(HidStatus.REGISTERING, null) }
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "PocketPad Controller",
            "Wireless Controller",
            "PocketPad",
            hostType.subclass,
            HidConstants.REPORT_DESCRIPTOR
        )
        try {
            // registerApp returns false when the stack will not take the registration — most
            // often because something else already holds the exclusive HID Device role. The
            // callback then never fires, so without checking this the app sat on "registering"
            // for good and the user had no way to tell that from a pairing problem.
            if (!proxy.registerApp(sdp, null, outgoingQos(), liveExecutor(), hidCallback)) {
                post { listener.onHidStatus(HidStatus.REGISTRATION_FAILED, null) }
            }
        } catch (_: SecurityException) {
            post { listener.onHidStatus(HidStatus.PERMISSION_MISSING, null) }
        } catch (_: IllegalArgumentException) {
            // Already registered under this SDP record; nothing to do.
        }
    }

    /**
     * The outgoing L2CAP quality-of-service request, or null to take the stack default.
     *
     * This used to always ask for a custom flow spec (best-effort, ~11 ms latency budget).
     * It is the only non-default thing PocketPad asks of the Bluetooth stack, and a flow spec
     * is negotiated during L2CAP channel configuration — a host that will not accept the one
     * being asked for can refuse the channel rather than fall back to something it likes.
     * Embedded TV stacks are forgiving about this; desktop stacks are documented as stricter,
     * and every Android HID-device implementation known to work with a PC passes null here.
     *
     * So the default is now the stack default: ask for nothing unusual. The custom spec was
     * never measured to help — the latency the user actually noticed came from sending reports
     * before triggering haptics and from halving the number of reports, both unaffected here.
     *
     * [REQUEST_CUSTOM_QOS] flips it back in one line if a host turns out to need it.
     */
    private fun outgoingQos(): BluetoothHidDeviceAppQosSettings? =
        if (!REQUEST_CUSTOM_QOS) null else BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
            800, 9, 0, 11250, BluetoothHidDeviceAppQosSettings.MAX
        )

    /** Re-register a dropped gamepad, backing off so it cannot spin. */
    private fun scheduleReRegister() {
        if (reRegisterAttempts >= MAX_REREGISTER_ATTEMPTS) return
        reRegisterAttempts++
        mainHandler.postDelayed({
            val proxy = hidDevice
            if (proxy != null && !registered) registerSdpApp(proxy)
        }, 1000L * reRegisterAttempts)
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, isRegistered: Boolean) {
            registered = isRegistered
            if (isRegistered) {
                reRegisterAttempts = 0
                post { listener.onHidStatus(HidStatus.READY, null) }
                val pending = pendingConnect
                pendingConnect = null
                if (pending != null) {
                    connectTo(pending)
                } else if (pluggedDevice != null) {
                    connectTo(pluggedDevice)
                }
            } else {
                post { listener.onHidStatus(HidStatus.UNREGISTERED, null) }
                scheduleReRegister()
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedDevice = device
                    post { listener.onHidConnected(device) }
                }
                BluetoothProfile.STATE_CONNECTING ->
                    post { listener.onHidStatus(HidStatus.CONNECTING, safeName(device)) }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (connectedDevice == device) connectedDevice = null
                    // Whatever was still queued belonged to a link that no longer exists.
                    // Keeping it would replay a press from the last session at whatever
                    // connects next, including a different host entirely.
                    post { resetDelivery() }
                    post { listener.onHidDisconnected() }
                }
            }
        }

        /**
         * The host polled us. Answer with the collection it actually asked
         * for — replying with gamepad bytes to a keyboard request makes the
         * host parse the hat byte as a keycode and register a phantom key.
         */
        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            val proxy = hidDevice ?: return
            try {
                val outcome = HidReportRequests.getReport(
                    type, id, bufferSize, BluetoothHidDevice.REPORT_TYPE_INPUT
                )
                when (outcome) {
                    is HidRequestOutcome.Reply ->
                        proxy.replyReport(device, type, id, outcome.payload)
                    HidRequestOutcome.UnsupportedType ->
                        proxy.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
                    HidRequestOutcome.UnknownReportId ->
                        proxy.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID)
                    HidRequestOutcome.Acknowledge ->
                        proxy.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
                }
            } catch (_: SecurityException) {
            }
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            val proxy = hidDevice ?: return
            try {
                val outcome = HidReportRequests.setReport(
                    type, id, BluetoothHidDevice.REPORT_TYPE_INPUT
                )
                val response = when (outcome) {
                    HidRequestOutcome.UnsupportedType ->
                        BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ
                    HidRequestOutcome.UnknownReportId ->
                        BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID
                    else -> BluetoothHidDevice.ERROR_RSP_SUCCESS
                }
                proxy.reportError(device, response)
            } catch (_: SecurityException) {
            }
        }
    }

    private fun safeName(device: BluetoothDevice): String =
        try {
            device.name ?: device.address
        } catch (_: SecurityException) {
            device.address
        }

    private fun post(block: () -> Unit) {
        mainHandler.post(block)
    }

    private companion object {
        /**
         * HID device subclass advertised over SDP, when the user has not chosen otherwise.
         *
         * Hosts — TVs especially — filter their "input device" lists by this byte, so it must
         * be one of the values the Bluetooth HID profile defines. COMBO (keyboard+pointer
         * capable) is what off-the-shelf controllers and TV remotes report, and it is what
         * Samsung's Input Device Manager expects to see; a bare gamepad subclass is skipped by
         * some firmware, which is exactly what happened the one time it was tried.
         *
         * It is no longer the only possible value — see [HostType], which lets someone whose
         * Fire TV refuses the combo subclass opt into the gamepad one. This stays the default,
         * so every host known to work is unaffected.
         */
        val DEFAULT_SUBCLASS: Byte = HostType.DEFAULT.subclass
        const val MAX_REREGISTER_ATTEMPTS = 4

        /**
         * How long to wait before offering a refused frame again.
         *
         * Short enough that a recovered buffer is used almost immediately, long enough that a
         * genuinely full one is not hammered. Roughly one HID connection interval.
         */
        const val RETRY_DELAY_MS = 8L


        /**
         * Whether to ask for a custom L2CAP flow spec instead of the stack default.
         *
         * False is the compatible choice; see [outgoingQos]. Set to true only to restore the
         * pre-2.5 behaviour, and only if a host is found that actually needs it.
         */
        const val REQUEST_CUSTOM_QOS = false
    }
}
