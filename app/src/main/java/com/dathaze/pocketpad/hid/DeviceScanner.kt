package com.dathaze.pocketpad.hid

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper

/**
 * Finds nearby Bluetooth devices and pairs with one, **with the phone as the initiator**.
 *
 * ### Why this exists
 *
 * A host normally finds the phone: the user taps "Make phone discoverable" and pairs from the
 * TV. That works on a Samsung TV and on Windows, and it does not work on a Fire TV.
 *
 * Fire TV's **Add New Game Controller** screen lists only devices whose Bluetooth **Class of
 * Device** says "peripheral". A phone's class says "phone", so the Fire TV filters PocketPad
 * out before anything else about it is ever examined. Nothing in the app can change that:
 * Class of Device is assigned by the system from the kind of hardware it is running on, and
 * Android exposes **no public API to set it** — there is no setter on `BluetoothAdapter` and
 * none anywhere else an app can reach.
 *
 * Class of Device travels in the inquiry response, which also means the Fire TV reaches its
 * verdict without ever reading the HID report descriptor or the SDP record. Those only become
 * visible after a connection exists. So neither the descriptor's shape nor the SDP subclass can
 * be the reason the phone is missing from that list, and changing either would not help.
 *
 * Turning it round is the only way through. When the phone scans and bonds, the phone applies
 * no class filter, and once bonded [HidGamepadManager.connectTo] opens the HID channel
 * outwards — at which point the Fire TV finally sees a HID device and reads the descriptor.
 *
 * ### Scanning needs a permission, and only from Android 12
 *
 * From Android 12 (API 31) discovery needs `BLUETOOTH_SCAN`, which PocketPad declares with
 * `neverForLocation` so it never has to ask for location. **Below** API 31 classic discovery
 * requires `ACCESS_FINE_LOCATION` instead, which is a far heavier thing to ask of someone who
 * only wants to pair a controller, so the app does not request it and this screen is not
 * offered there — [BluetoothReadiness.canScan] is false and the caller sends the user to
 * Android's own Bluetooth settings, which can pair the TV just as well.
 */
class DeviceScanner(
    private val context: Context,
    private val listener: Listener,
) {

    interface Listener {
        /** The list changed: a device appeared, or one of them gained a name. */
        fun onDevicesChanged(devices: List<ScannedDevice>)

        /** The radio finished its inquiry. Not an error; the list is simply final. */
        fun onScanFinished()

        /** Pairing succeeded. The caller should now open the HID connection outwards. */
        fun onBonded(device: BluetoothDevice)

        /** Pairing failed or was refused, either by the user or by the host. */
        fun onBondFailed(device: BluetoothDevice)
    }

    private var adapter: BluetoothAdapter? = null
    private var registered = false
    private var found = emptyList<ScannedDevice>()

    /** The device [bondTo] is waiting on, so an unrelated bond event is not mistaken for ours. */
    private var pendingBond: BluetoothDevice? = null

    private val handler = Handler(Looper.getMainLooper())

    /**
     * Ends the "Searching…" state even if the radio never says it finished.
     *
     * A classic inquiry runs about twelve seconds and always ends with a broadcast — but if
     * that broadcast is never delivered, the dialog sits on "Searching…" for ever, and that
     * looks exactly like "scanning works and nothing is nearby". The two need telling apart:
     * one is a bug in this app, the other is a fact about the room.
     */
    private val finishWatchdog = Runnable { listener.onScanFinished() }

    val devices: List<ScannedDevice> get() = ScanList.ordered(found)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothDevice.ACTION_FOUND, BluetoothDevice.ACTION_NAME_CHANGED ->
                    onSighting(intent)
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    handler.removeCallbacks(finishWatchdog)
                    listener.onScanFinished()
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> onBondStateChanged(intent)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun onSighting(intent: Intent) {
        val device = deviceOf(intent) ?: return
        val sighted = try {
            ScannedDevice(
                address = device.address,
                name = device.name,
                bonded = device.bondState == BluetoothDevice.BOND_BONDED,
            )
        } catch (_: SecurityException) {
            return
        }
        val merged = ScanList.merge(found, sighted)
        if (merged === found) return
        found = merged
        listener.onDevicesChanged(devices)
    }

    private fun onBondStateChanged(intent: Intent) {
        val device = deviceOf(intent) ?: return
        val waitingFor = pendingBond ?: return
        if (device.address != waitingFor.address) return
        when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
            BluetoothDevice.BOND_BONDED -> {
                pendingBond = null
                listener.onBonded(device)
            }
            // BOND_NONE after we asked for a bond means it was refused or it failed. Reaching
            // BOND_NONE is not itself a failure — it is also the state on the way in — so the
            // previous state has to say we had got as far as BONDING.
            BluetoothDevice.BOND_NONE -> {
                val previous = intent.getIntExtra(
                    BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR
                )
                if (previous == BluetoothDevice.BOND_BONDING) {
                    pendingBond = null
                    listener.onBondFailed(device)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceOf(intent: Intent): BluetoothDevice? =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    /**
     * Begin an inquiry, clearing anything a previous one found.
     *
     * Returns false when the radio would not start — Bluetooth off, permission missing, or the
     * stack simply refusing — so the caller can say so rather than showing an empty list that
     * never fills.
     */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        val live = adapter ?: systemAdapter()?.also { adapter = it } ?: return false
        if (!live.isEnabled) return false
        found = emptyList()
        listener.onDevicesChanged(devices)
        register()
        return try {
            // A scan already running would make startDiscovery return false, and the results
            // of the old one would be mixed into the new list.
            if (live.isDiscovering) live.cancelDiscovery()
            val started = live.startDiscovery()
            if (started) {
                handler.removeCallbacks(finishWatchdog)
                handler.postDelayed(finishWatchdog, WATCHDOG_MS)
            }
            started
        } catch (_: SecurityException) {
            false
        }
    }

    /**
     * Pair with [device], then report back through [Listener.onBonded].
     *
     * Discovery is cancelled first, and not as a tidy-up: an inquiry monopolises the radio, and
     * bonding while one is running is slow and frequently fails outright. This is the single
     * most common reason a scan-then-pair flow is unreliable.
     */
    @SuppressLint("MissingPermission")
    fun bondTo(device: BluetoothDevice): Boolean {
        try {
            adapter?.takeIf { it.isDiscovering }?.cancelDiscovery()
            if (device.bondState == BluetoothDevice.BOND_BONDED) {
                // Already paired — nothing to do but connect.
                listener.onBonded(device)
                return true
            }
            register()
            pendingBond = device
            if (device.createBond()) return true
            pendingBond = null
            return false
        } catch (_: SecurityException) {
            pendingBond = null
            return false
        }
    }

    /** Stop the radio and let go of the receiver. Safe to call more than once. */
    @SuppressLint("MissingPermission")
    fun stop() {
        try {
            adapter?.takeIf { it.isDiscovering }?.cancelDiscovery()
        } catch (_: SecurityException) {
            // Nothing to do; the scan stops on its own shortly.
        }
        handler.removeCallbacks(finishWatchdog)
        unregister()
        pendingBond = null
    }

    private companion object {
        /** Comfortably past a classic inquiry's ~12 seconds, so a real finish wins the race. */
        const val WATCHDOG_MS = 20_000L
    }

    private fun register() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        // Registered with no export flag, deliberately.
        //
        // From API 34 a runtime receiver must say whether it is exported — but only when its
        // filter contains something other than protected system broadcasts. Every action above
        // is one (only the system can send them), so this registration is exempt and does not
        // throw.
        //
        // Passing RECEIVER_NOT_EXPORTED here looks like the safe choice and is not: the flag
        // describes broadcasts from *other apps*, and these arrive from the system, which is
        // another app. AndroidX hit exactly this and now avoids the flag on protected
        // broadcasts for that reason. Flagging it risks a receiver that registers cleanly,
        // reports no error, and silently never fires — which looks identical to "there are no
        // devices nearby".
        @Suppress("UnspecifiedRegisterReceiverFlag")
        context.registerReceiver(receiver, filter)
        registered = true
    }

    private fun unregister() {
        if (!registered) return
        try {
            context.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
            // Already gone.
        }
        registered = false
    }

    private fun systemAdapter(): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
}
