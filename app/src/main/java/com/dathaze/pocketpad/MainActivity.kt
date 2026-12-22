package com.dathaze.pocketpad

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.view.ContextThemeWrapper
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.dathaze.pocketpad.hid.ExternalInputTracker
import com.dathaze.pocketpad.hid.BluetoothReadiness
import com.dathaze.pocketpad.hid.GamepadState
import com.dathaze.pocketpad.hid.HidConstants
import com.dathaze.pocketpad.hid.DeviceScanner
import com.dathaze.pocketpad.hid.HidGamepadManager
import com.dathaze.pocketpad.hid.HostType
import com.dathaze.pocketpad.hid.ScanList
import com.dathaze.pocketpad.hid.ScannedDevice
import com.dathaze.pocketpad.hid.KeyboardMode
import com.dathaze.pocketpad.hid.PcKeyMap
import com.dathaze.pocketpad.ui.ControlScale
import com.dathaze.pocketpad.ui.BackgroundImage
import com.dathaze.pocketpad.ui.ControllerView
import com.dathaze.pocketpad.ui.Haptics
import com.dathaze.pocketpad.ui.SettingsSheet
import com.dathaze.pocketpad.update.AppUpdater
import com.dathaze.pocketpad.update.UpdateFlow
import com.dathaze.pocketpad.update.UpdateNoticeController
import com.dathaze.pocketpad.usb.Ds3UsbDriver
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(),
    ControllerView.Listener,
    HidGamepadManager.Listener,
    Ds3UsbDriver.Listener {

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var controllerView: ControllerView
    private lateinit var statusView: TextView
    private lateinit var editBar: android.widget.LinearLayout
    private lateinit var sizeLabel: android.widget.TextView
    private lateinit var sizeSlider: android.widget.SeekBar
    private lateinit var sizeReset: android.widget.Button
    private lateinit var sizeSection: android.widget.LinearLayout

    /** The control the size slider is pointed at, or null when nothing is selected. */
    private var selectedControlName: String? = null

    /**
     * True while the slider is being set from code rather than dragged.
     *
     * SeekBar fires onProgressChanged either way, and without this, moving the slider to match
     * a newly selected control would be read as the user resizing it.
     */
    private var settingSliderFromCode = false
    private lateinit var hidManager: HidGamepadManager
    private lateinit var ds3Driver: Ds3UsbDriver

    /**
     * The in-app updater, built the first time the user picks "Check for updates". An install
     * that never opens that menu never constructs it and never makes a request.
     */
    private var updateFlow: UpdateFlow? = null

    /**
     * The quiet once-a-day update check and its strip. Created lazily so nothing happens
     * unless [onCreate] schedules it.
     */
    private val updateNotice by lazy {
        UpdateNoticeController(this, AppUpdater(this)) { openUpdateFlow() }
    }

    /**
     * When on, the pad ALSO sends keyboard keys so it can drive TV menus.
     * Off by default: while a game is running those keys are duplicate input,
     * and Escape in particular is read as "quit" by cloud gaming clients.
     */
    private var keyboardMode = KeyboardMode.OFF

    /**
     * What PocketPad tells a host it is. Restored before the HID app registers, so the very
     * first SDP record carries the right byte rather than the default followed by a swap.
     */
    private var hostType = HostType.DEFAULT

    /**
     * The scan behind "Pair with a TV or PC", alive only while its dialog is.
     *
     * Held here rather than inside the dialog so that leaving the activity mid-scan still
     * stops the radio and releases the receiver.
     */
    private var deviceScanner: DeviceScanner? = null

    /** True while the original TV menu keys are the active mapping. */

    /**
     * Physical controller input, kept per device so one disconnecting drops
     * only its own contribution.
     */
    private val externalInputs = ExternalInputTracker()

    /** Every physical source folded together; merged with touch in [sendMerged]. */
    private val externalState = GamepadState()
    private val mergedState = GamepadState()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        controllerView = findViewById(R.id.controller)
        statusView = findViewById(R.id.status)
        editBar = findViewById(R.id.editBar)
        sizeLabel = findViewById(R.id.sizeLabel)
        sizeSlider = findViewById(R.id.sizeSlider)
        sizeReset = findViewById(R.id.sizeReset)
        sizeSection = findViewById(R.id.sizeSection)
        setUpEditPanelDrag()
        controllerView.listener = this

        sizeSlider.max = ControlScale.SLIDER_STEPS
        controllerView.onSelectionChanged = { name, scale, centreY ->
            showSelection(name, scale, centreY)
        }
        sizeSlider.setOnSeekBarChangeListener(
            object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    bar: android.widget.SeekBar,
                    progress: Int,
                    fromUser: Boolean,
                ) {
                    if (settingSliderFromCode || !fromUser) return
                    val scale = ControlScale.fromSlider(progress)
                    controllerView.setSelectedControlScale(scale)
                    sizeLabel.text = sizeLabelFor(selectedControlName, scale)
                }

                override fun onStartTrackingTouch(bar: android.widget.SeekBar) = Unit
                override fun onStopTrackingTouch(bar: android.widget.SeekBar) = Unit
            }
        )
        sizeReset.setOnClickListener {
            val name = selectedControlName ?: return@setOnClickListener
            controllerView.resetSelectedControlSize()
            Toast.makeText(
                this,
                getString(R.string.edit_size_was_reset, name),
                Toast.LENGTH_SHORT
            ).show()
        }

        findViewById<android.widget.Button>(R.id.editSave).setOnClickListener {
            if (controllerView.isPanningBackground) {
                saveBackgroundPan()
            } else {
                val overlaps = controllerView.overlappingControlCount()
                controllerView.saveEditedLayout()
                finishLayoutEdit()
                // Overlapping controls are still reachable — the nearest one wins — but one of
                // each pair is harder to hit than it looks, and silently saving a layout with a
                // button hidden under a stick is how a control ends up feeling broken.
                Toast.makeText(
                    this,
                    if (overlaps > 0) {
                        resources.getQuantityString(R.plurals.edit_saved_overlap, overlaps, overlaps)
                    } else {
                        getString(R.string.edit_saved)
                    },
                    if (overlaps > 0) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                ).show()
            }
        }
        findViewById<android.widget.Button>(R.id.editReset).setOnClickListener {
            if (controllerView.isPanningBackground) {
                controllerView.centerBackground()
            } else {
                controllerView.resetLayoutToDefault()
                Toast.makeText(this, R.string.edit_defaults_restored, Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<android.widget.Button>(R.id.editCancel).setOnClickListener {
            if (controllerView.isPanningBackground) {
                val prefs = getPreferences(MODE_PRIVATE)
                controllerView.setBackgroundPan(
                    prefs.getFloat(PREF_BG_X, 0.5f),
                    prefs.getFloat(PREF_BG_Y, 0.5f)
                )
                controllerView.finishBackgroundPan()
            } else {
                controllerView.cancelLayoutEdit()
            }
            finishLayoutEdit()
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersiveMode()

        // Build the Bluetooth manager before restoring preferences: applying a
        // saved skin fires onTouchStateChanged, which sends through hidManager.
        hidManager = HidGamepadManager(this, this)
        ds3Driver = Ds3UsbDriver(this, this)

        restoreControllerPrefs()
        loadBackgroundImage()

        if (hasBluetoothPermissions()) {
            startHid()
        } else {
            requestBluetoothPermissions()
        }

        (getSystemService(INPUT_SERVICE) as? InputManager)
            ?.registerInputDeviceListener(inputDeviceListener, null)

        handleUsbIntent(intent)
        ds3Driver.findAttachedDs3()?.let { ds3Driver.openOrRequestPermission(it) }

        // Quietly asks GitHub a few seconds from now whether anything newer is published, at
        // most once a day, and says nothing unless there is. Never downloads on its own.
        updateNotice.scheduleAutomaticCheck()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // If Bluetooth was off at launch, retry once the user comes back.
        if (::hidManager.isInitialized && hasBluetoothPermissions()) hidManager.start()
        // A controller may have been unplugged while we were away.
        pruneDetachedControllers()
        // Coming back from Android's "install unknown apps" screen: put the update that was
        // waiting on that permission back in front of the user. Null unless they opened the
        // updater, so this costs nothing for everyone else.
        updateFlow?.onActivityResumed()
        // A version dismissed earlier stays dismissed; this only re-evaluates, it does not
        // re-show what was already waved away.
        updateNotice.refresh()
    }

    /**
     * A physical controller can vanish mid-press — unplugged, switched off, or
     * out of range. Its buttons and sticks would otherwise stay transmitted as
     * held, so drop that device's input and resend what is actually left.
     */
    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            // The id is live again (possibly reused by different hardware),
            // so stop ignoring input from it.
            externalInputs.markAttached(deviceId)
        }
        override fun onInputDeviceChanged(deviceId: Int) = Unit
        override fun onInputDeviceRemoved(deviceId: Int) {
            if (externalInputs.remove(deviceId)) refreshExternalState()
        }
    }

    /** Catch disconnects that happened while the listener was not running. */
    private fun pruneDetachedControllers() {
        val attached = InputDevice.getDeviceIds().toHashSet()
        val stale = externalInputs.sourceIds().filter {
            it != ExternalInputTracker.SOURCE_DS3 && it !in attached
        }
        if (stale.isEmpty()) return
        stale.forEach { externalInputs.remove(it) }
        refreshExternalState()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Guarded so a failure during onCreate can't turn into a second crash.
        (getSystemService(INPUT_SERVICE) as? InputManager)
            ?.unregisterInputDeviceListener(inputDeviceListener)
        updateNotice.dispose()
        // Leaving mid-scan must still stop the radio and unregister the receiver.
        deviceScanner?.stop()
        deviceScanner = null
        if (::ds3Driver.isInitialized) ds3Driver.release()
        if (::hidManager.isInitialized) hidManager.stop()
        // Guarded for the same reason as the two above: setContentView or findViewById failing
        // would leave this unset, and an unguarded read here would throw on the way out and
        // bury the exception that actually caused the problem.
        if (::controllerView.isInitialized) controllerView.setBackgroundImage(null, 0.5f, 0.5f)
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, controllerView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        // Keep the status pill clear of the camera cutout.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(statusView) { view, insets ->
            val top = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            ).top
            view.translationY = top.toFloat()
            insets
        }
    }

    // ------------------------------------------------------------ permissions

    /**
     * What the two runtime Bluetooth permissions currently allow.
     *
     * Read fresh each time: the user can change either one in system settings while the app
     * is in the background.
     */
    private fun bluetoothReadiness(): BluetoothReadiness = BluetoothReadiness.of(
        sdkInt = Build.VERSION.SDK_INT,
        hasConnect = granted(Manifest.permission.BLUETOOTH_CONNECT),
        hasAdvertise = granted(Manifest.permission.BLUETOOTH_ADVERTISE),
        hasScan = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            granted(Manifest.permission.BLUETOOTH_SCAN)
    )

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    /** Enough to register as a controller and send input. */
    private fun hasBluetoothPermissions(): Boolean = bluetoothReadiness().canRunHid

    private fun requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        ActivityCompat.requestPermissions(
            this,
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                // Asked for alongside the other two: Android presents all three as one
                // "Nearby devices" prompt, so this adds no extra interruption.
                Manifest.permission.BLUETOOTH_SCAN
            ),
            REQUEST_BLUETOOTH
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_BLUETOOTH) {
            val readiness = bluetoothReadiness()
            when {
                readiness.isBlocked -> statusView.text = getString(R.string.bt_permission_needed)
                // The controller works, but no new host can find the phone. Worth saying out
                // loud: the old code reported plain READY here and the user was left to work
                // out for themselves why pairing never succeeded.
                readiness.isPartiallyBlocked -> {
                    startHid()
                    Toast.makeText(this, R.string.bt_advertise_needed, Toast.LENGTH_LONG).show()
                }
                else -> startHid()
            }
        }
    }

    private fun startHid() {
        // Before start(), so the first registration already carries the chosen subclass.
        hidManager.setHostType(hostType)
        hidManager.start()
        reconnectLastDevice()
    }

    /**
     * Choose what PocketPad advertises itself as.
     *
     * Only the SDP subclass byte changes; the descriptor, the report IDs and the SDP name are
     * the same either way, so a host that pairs sees the same controller. The byte is what
     * some hosts filter their pairing lists on — which is the entire reason this exists.
     */
    private fun showHostTypePicker() {
        val types = HostType.entries
        val labels = arrayOf(
            getString(R.string.host_type_tv_pc),
            getString(R.string.host_type_fire_tv),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.action_host_type)
            .setSingleChoiceItems(labels, types.indexOf(hostType)) { dialog, which ->
                dialog.dismiss()
                setHostType(types[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun setHostType(type: HostType) {
        if (type == hostType) return
        hostType = type
        getPreferences(MODE_PRIVATE).edit()
            .putString(HostType.PREF, type.storedValue)
            .apply()
        // Re-registers immediately, so the new byte is on the air without a restart.
        hidManager.setHostType(type)
        // A host records what a device said it was the first time and does not look again, so
        // an existing pairing has to be removed on the host before this can take effect.
        AlertDialog.Builder(this)
            .setTitle(R.string.action_host_type)
            .setMessage(
                if (type == HostType.FIRE_TV) R.string.host_type_fire_tv_note
                else R.string.host_type_tv_pc_note
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun reconnectLastDevice() {
        val address = getPreferences(MODE_PRIVATE).getString(PREF_LAST_DEVICE, null) ?: return
        if (!BluetoothAdapter.checkBluetoothAddress(address)) return
        val device = hidManager.bondedDevices().firstOrNull { it.address == address } ?: return
        hidManager.connectTo(device)
    }

    // -------------------------------------------------------------- settings

    private fun restoreControllerPrefs() {
        val prefs = getPreferences(MODE_PRIVATE)
        controllerView.skin = when (prefs.getString(PREF_SKIN, "PS")) {
            "XBOX" -> ControllerView.Skin.XBOX
            "SNES" -> ControllerView.Skin.SNES
            "NES" -> ControllerView.Skin.NES
            "GAMEBOY" -> ControllerView.Skin.GAMEBOY
            "TOUCH" -> ControllerView.Skin.TOUCH
            else -> ControllerView.Skin.PS
        }
        controllerView.haptics.level = when (prefs.getString(PREF_HAPTICS, "STRONG")) {
            "OFF" -> Haptics.Level.OFF
            "LIGHT" -> Haptics.Level.LIGHT
            else -> Haptics.Level.STRONG
        }
        // PREF_TV_NAV is still read so an upgrade keeps whatever the user last chose; see
        // KeyboardMode.fromPrefs. Nothing can land on PC Keys without having picked it.
        keyboardMode = KeyboardMode.fromPrefs(
            prefs.getString(KeyboardMode.PREF, null),
            prefs.getBoolean(PREF_TV_NAV, false),
        )
        hostType = HostType.fromPrefs(prefs.getString(HostType.PREF, null))
    }

    /**
     * Opens the settings sheet.
     *
     * Every action the old list dialog offered is still here and still does the same thing;
     * what changed is that the sheet shows the live connection, the current controller style
     * and vibration level, and TV menu keys as a switch. See [SettingsSheet].
     */
    @SuppressLint("MissingPermission")
    override fun onOpenSettings() {
        settingsSheet.show(settingsHost)
    }

    /**
     * Rebuild the settings sheet when the phone is turned.
     *
     * The manifest declares `configChanges` for orientation and screen size, so that rotating
     * mid-game does not tear down and recreate the activity — which is right for the controller,
     * but it also means nothing recreates an open dialog. Without this the settings sheet keeps
     * whatever layout it was inflated with: the portrait single-column list stretched across a
     * landscape window, far too tall for the screen it is now on. See
     * [SettingsSheet.onConfigurationChanged].
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        settingsSheet.onConfigurationChanged()
        // The editor panel has to be placed again for the same reason the sheet has to be
        // rebuilt: nothing is recreated on rotation, so its side, width and margins are all
        // still the ones chosen for the orientation it was last shown in. Posted because the
        // new screen size is not known until this pass has been laid out.
        if (editBar.visibility == android.view.View.VISIBLE) {
            editBar.post {
                moveEditPanelAwayFrom(controllerView.selectedControlCentreY(), resetDrag = true)
            }
        }
    }

    private val settingsSheet by lazy { SettingsSheet(this) }

    private val settingsHost = object : SettingsSheet.Host {
        /**
         * Only ever the device the HID profile reports as connected right now.
         *
         * Deliberately not derived from the bonded-device list: a remembered pairing is not a
         * connection, and showing "Connected" for one would make the sheet lie about the single
         * thing it is most useful for.
         */
        override fun connectedDeviceName(): String? {
            if (!::hidManager.isInitialized || !hidManager.isConnected) return null
            val device = hidManager.currentDevice ?: return null
            return try {
                device.name ?: device.address
            } catch (_: SecurityException) {
                getString(R.string.sheet_status_disconnected)
            }
        }

        override fun controllerStyleLabel(): String = when (controllerView.skin) {
            ControllerView.Skin.PS -> getString(R.string.sheet_style_ps)
            ControllerView.Skin.XBOX -> getString(R.string.sheet_style_xbox)
            ControllerView.Skin.SNES -> getString(R.string.sheet_style_snes)
            ControllerView.Skin.NES -> getString(R.string.sheet_style_nes)
            ControllerView.Skin.GAMEBOY -> getString(R.string.sheet_style_gameboy)
            ControllerView.Skin.TOUCH -> getString(R.string.sheet_style_touch)
        }

        override fun vibrationLabel(): String = getString(
            when (controllerView.haptics.level) {
                Haptics.Level.OFF -> R.string.sheet_vibration_off
                Haptics.Level.LIGHT -> R.string.sheet_vibration_light
                Haptics.Level.STRONG -> R.string.sheet_vibration_strong
            }
        )

        override fun hostTypeLabel(): String = getString(
            when (hostType) {
                HostType.TV_PC -> R.string.sheet_host_tv_pc
                HostType.FIRE_TV -> R.string.sheet_host_fire_tv
            }
        )

        override fun keyboardModeLabel(): String = getString(
            when (keyboardMode) {
                KeyboardMode.OFF -> R.string.sheet_keys_off
                KeyboardMode.TV -> R.string.sheet_keys_tv
                KeyboardMode.PC -> R.string.sheet_keys_pc
            }
        )

        override fun pendingUpdateLabel(): String? = updateNotice.pendingUpdateLabel()

        override fun onConnectToPaired() = showPairedDevicePicker()
        override fun onMakeDiscoverable() = makeDiscoverable()
        override fun onPairWithHost() = showPairWithHost()
        override fun onChooseHostType() = showHostTypePicker()
        override fun onDisconnect() = hidManager.disconnect()
        override fun onChooseStyle() = showSkinPicker()
        override fun onMoveButtons() = startLayoutEdit()
        override fun onChooseVibration() = showHapticsPicker()
        override fun onChooseKeyboardMode() = showKeyboardModePicker()
        override fun onBackgroundPicture() = showBackgroundMenu()
        override fun onCheckForUpdates() = checkForUpdates()
        override fun onBluetoothSettings() {
            startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
        }
        override fun onHelp() = showHelp()
    }

    /**
     * Opens the in-app updater.
     *
     * Only ever reached from this menu. Nothing checks for updates on its own — a check that
     * fired on launch or in the background could interrupt a game or a Bluetooth session, so
     * the one that runs is the one the user asked for. The HID link is left untouched; the
     * dialog sits over the controller and the pad keeps working underneath it.
     */
    /**
     * The manual menu action. Always does a fresh check — the once-a-day window belongs to the
     * automatic notice and must never make the button refuse to look.
     */
    private fun checkForUpdates() = openUpdateFlow()

    private fun openUpdateFlow() {
        val flow = updateFlow ?: UpdateFlow(this).also { updateFlow = it }
        flow.start()
    }

    /**
     * Show which control the slider will resize, and how big it currently is.
     *
     * A null name means nothing is selected, so the row says what to do instead and the slider
     * is disabled — a slider that moves but changes nothing is worse than one that will not
     * move at all.
     */
    private fun showSelection(
        name: String?,
        scale: Float,
        centreY: Float = ControllerView.NO_SELECTION,
    ) {
        selectedControlName = name
        moveEditPanelAwayFrom(centreY)
        sizeLabel.text = sizeLabelFor(name, scale)
        settingSliderFromCode = true
        sizeSlider.progress = ControlScale.toSlider(scale)
        settingSliderFromCode = false
        sizeSlider.isEnabled = name != null
        sizeReset.isEnabled = name != null
    }

    private fun sizeLabelFor(name: String?, scale: Float): CharSequence =
        if (name == null) {
            getString(R.string.edit_size_prompt)
        } else {
            getString(R.string.edit_size_value, name, ControlScale.percent(scale))
        }

    /**
     * Put the panel on the side of the screen the selected control is not on.
     *
     * Selecting a control to resize it and then not being able to see it is the obvious failure
     * here, and the panel is large enough that it will cover something wherever it sits. So it
     * takes the far side: a control in the top half sends the panel to the bottom, and the other
     * way round. With nothing selected it goes to the side the layouts leave emptiest, which
     * differs by orientation — see `bools.xml`.
     *
     * A manual drag is forgotten at this point, since the panel is being placed deliberately.
     */
    private fun moveEditPanelAwayFrom(centreY: Float, resetDrag: Boolean = false) {
        val params = editBar.layoutParams as? android.widget.FrameLayout.LayoutParams ?: return
        val height = controllerView.height
        val atBottom = when {
            centreY < 0f || height <= 0 -> resources.getBoolean(R.bool.edit_panel_at_bottom)
            else -> centreY < height / 2f
        }
        val gravity =
            (if (atBottom) android.view.Gravity.BOTTOM else android.view.Gravity.TOP) or
                android.view.Gravity.CENTER_HORIZONTAL

        // Size and margins are re-read here, every time, rather than left to the values the
        // layout was inflated with. The activity declares configChanges for orientation, so it
        // is never recreated and the layout is never inflated again: a margin resolved from
        // res/values on a portrait launch stays at that value in landscape for the life of the
        // process. That is what made the panel span the whole width on its side.
        // Taken from the configuration rather than from the parent view's measured width. The
        // parent is re-laid-out asynchronously after a rotation, so reading it here could still
        // return the portrait width — which is what made the panel come up a quarter of the
        // screen wide in landscape: 55% of 1080 instead of 55% of 2340. The configuration is
        // updated before onConfigurationChanged runs, so it is right on the first try.
        val density = resources.displayMetrics.density
        val screenWidth = (resources.configuration.screenWidthDp * density).toInt()
        val percent = resources.getInteger(R.integer.edit_panel_width_percent)
        val marginV = resources.getDimensionPixelSize(R.dimen.edit_panel_margin_v)
        val fullWidth = percent >= 100 || screenWidth <= 0
        val marginH =
            if (fullWidth) resources.getDimensionPixelSize(R.dimen.edit_panel_margin_h) else 0

        val sideChanged = params.gravity != gravity
        params.gravity = gravity
        params.width =
            if (fullWidth) {
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            } else {
                // Never narrower than its own contents need: SAVE, DEFAULT and CANCEL have to
                // be readable in full, and a percentage of a small screen would not guarantee
                // that. Never wider than the screen either.
                val wanted = screenWidth * percent / 100
                val floor = resources.getDimensionPixelSize(R.dimen.edit_panel_min_width)
                wanted.coerceIn(floor.coerceAtMost(screenWidth), screenWidth)
            }
        params.setMargins(marginH, marginV, marginH, marginV)
        params.marginStart = marginH
        params.marginEnd = marginH
        editBar.layoutParams = params

        // A deliberate drag survives everything but an actual change of side — otherwise every
        // RESET SIZE would snap the panel back from wherever the user had put it.
        if (resetDrag || sideChanged) {
            editBar.translationX = 0f
            editBar.translationY = 0f
        }
    }

    /**
     * Let the panel be dragged out of the way by its handle.
     *
     * Moving it to the far side covers the common case, but not every one: in landscape the top
     * strip holds VIEW, MENU and the gear, and a control cannot be selected while the panel is
     * over it, so there has to be a way to shift the panel without selecting anything first.
     *
     * Only the handle drags, so the slider and the buttons keep their own touches.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setUpEditPanelDrag() {
        val handle = findViewById<android.widget.TextView>(R.id.editDragHandle)
        var downX = 0f
        var downY = 0f
        var startX = 0f
        var startY = 0f
        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = editBar.translationX
                    startY = editBar.translationY
                    true
                }

                android.view.MotionEvent.ACTION_MOVE -> {
                    val parentWidth = (editBar.parent as android.view.View).width
                    val parentHeight = (editBar.parent as android.view.View).height
                    // Clamped so the panel can be moved aside but never off the screen, which
                    // would take SAVE and CANCEL with it.
                    val maxX = ((parentWidth - editBar.width) / 2f).coerceAtLeast(0f)
                    val slackY = (parentHeight - editBar.height).coerceAtLeast(0).toFloat()
                    // Which way it can travel depends on the edge it is anchored to: a panel
                    // held to the bottom can only move up, and one held to the top only down.
                    val anchoredBottom =
                        (editBar.layoutParams as android.widget.FrameLayout.LayoutParams)
                            .gravity and android.view.Gravity.BOTTOM == android.view.Gravity.BOTTOM
                    val lowY = if (anchoredBottom) -slackY else 0f
                    val highY = if (anchoredBottom) 0f else slackY
                    editBar.translationX = (startX + event.rawX - downX).coerceIn(-maxX, maxX)
                    editBar.translationY = (startY + event.rawY - downY).coerceIn(lowY, highY)
                    true
                }

                else -> true
            }
        }
    }

    private fun startLayoutEdit() {
        controllerView.enterLayoutEditMode()
        showSelection(null, ControlScale.DEFAULT)
        sizeSection.visibility = android.view.View.VISIBLE
        editBar.visibility = android.view.View.VISIBLE
        statusView.visibility = android.view.View.GONE
        Toast.makeText(this, R.string.edit_hint, Toast.LENGTH_LONG).show()
    }

    private fun finishLayoutEdit() {
        editBar.visibility = android.view.View.GONE
        statusView.visibility = android.view.View.VISIBLE
    }

    // ---------------------------------------------------- background picture

    private fun backgroundFile() = java.io.File(filesDir, "controller_bg.jpg")

    private val photoPicker = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        importBackgroundImage(uri)
    }

    /**
     * Copy the chosen picture into the app's own storage, then decode it — both off the main
     * thread.
     *
     * Neither step belongs on the main thread. The picker can hand back a photo that lives in
     * the cloud, and opening its stream is what downloads it, so the copy is a network transfer
     * of unknown length; decoding a full-resolution photo twice is not quick either. Doing that
     * where the UI runs is how a slow connection turns into "PocketPad isn't responding".
     *
     * The copy goes through a scratch file. Writing straight into the saved picture emptied it
     * first, so anything that failed partway destroyed the background the user already had —
     * see [BackgroundImage.replaceOnlyIfWritten].
     */
    private fun importBackgroundImage(uri: Uri) {
        Toast.makeText(this, R.string.bg_loading, Toast.LENGTH_SHORT).show()
        onBackgroundThread {
            val copied = BackgroundImage.replaceOnlyIfWritten(backgroundFile()) { output ->
                val input = contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("the picture could not be opened")
                input.use { it.copyTo(output) }
            }
            val bitmap = if (copied) decodeBackgroundImage() else null
            mainHandler.post {
                if (!acceptBackground(bitmap)) return@post
                getPreferences(MODE_PRIVATE).edit()
                    .putFloat(PREF_BG_X, 0.5f)
                    .putFloat(PREF_BG_Y, 0.5f)
                    .apply()
                controllerView.setBackgroundImage(bitmap, 0.5f, 0.5f)
                startBackgroundPan()
            }
        }
    }

    /** Decode and show the saved picture, if there is one. Returns immediately. */
    private fun loadBackgroundImage() {
        if (!backgroundFile().exists()) return
        onBackgroundThread {
            val bitmap = decodeBackgroundImage()
            mainHandler.post {
                if (!acceptBackground(bitmap)) return@post
                val prefs = getPreferences(MODE_PRIVATE)
                controllerView.setBackgroundImage(
                    bitmap,
                    prefs.getFloat(PREF_BG_X, 0.5f),
                    prefs.getFloat(PREF_BG_Y, 0.5f)
                )
            }
        }
    }

    /**
     * Main-thread gate for a decode that has just come back.
     *
     * A decode outlives the activity that asked for it, so by the time it lands the window may
     * be gone — handing the bitmap to a dead view would hold several megabytes alive with
     * nothing to draw it. Reports the failure to the user only while there is still someone
     * there to read it.
     */
    private fun acceptBackground(bitmap: Bitmap?): Boolean {
        if (isDestroyed || isFinishing) {
            bitmap?.recycle()
            return false
        }
        if (bitmap == null) {
            Toast.makeText(this, R.string.bg_load_failed, Toast.LENGTH_LONG).show()
            return false
        }
        return true
    }

    /** Decode the saved picture at roughly screen resolution (avoids OOM). Blocks. */
    private fun decodeBackgroundImage(): Bitmap? {
        val file = backgroundFile()
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val targetLongSide = resources.displayMetrics.let { maxOf(it.widthPixels, it.heightPixels) }
        val sample = BackgroundImage.sampleSizeFor(bounds.outWidth, bounds.outHeight, targetLongSide)
        return BitmapFactory.decodeFile(
            file.path,
            BitmapFactory.Options().apply { inSampleSize = sample }
        )
    }

    /** Same shape the updater and the USB reader already use: a plain daemon thread. */
    private fun onBackgroundThread(work: () -> Unit) {
        Thread(work, "pocketpad-background-image").apply { isDaemon = true }.start()
    }

    private fun startBackgroundPan() {
        controllerView.enterBackgroundPanMode()
        // The same bar is reused to frame a picture, where there is no control to resize.
        sizeSection.visibility = android.view.View.GONE
        moveEditPanelAwayFrom(ControllerView.NO_SELECTION)
        editBar.visibility = android.view.View.VISIBLE
        statusView.visibility = android.view.View.GONE
        Toast.makeText(this, R.string.bg_hint, Toast.LENGTH_LONG).show()
    }

    private fun saveBackgroundPan() {
        val (panX, panY) = controllerView.finishBackgroundPan()
        getPreferences(MODE_PRIVATE).edit()
            .putFloat(PREF_BG_X, panX)
            .putFloat(PREF_BG_Y, panY)
            .apply()
        finishLayoutEdit()
        Toast.makeText(this, R.string.bg_saved, Toast.LENGTH_SHORT).show()
    }

    private fun removeBackground() {
        backgroundFile().delete()
        controllerView.setBackgroundImage(null, 0.5f, 0.5f)
        Toast.makeText(this, R.string.bg_removed, Toast.LENGTH_SHORT).show()
    }

    private fun showBackgroundMenu() {
        val hasImage = controllerView.hasBackgroundImage
        val items = if (hasImage) {
            arrayOf(
                getString(R.string.bg_choose),
                getString(R.string.bg_adjust),
                getString(R.string.bg_remove)
            )
        } else {
            arrayOf(getString(R.string.bg_choose))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.action_background)
            .setItems(items) { _, which ->
                when {
                    which == 0 -> photoPicker.launch(
                        PickVisualMediaRequest(
                            ActivityResultContracts.PickVisualMedia.ImageOnly
                        )
                    )
                    which == 1 && hasImage -> startBackgroundPan()
                    which == 2 && hasImage -> removeBackground()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Pick which keyboard mapping rides alongside the gamepad reports.
     *
     * Three choices rather than the old on/off switch, because PC Keys is a third mapping and
     * not a variation of TV Keys — see [KeyboardMode]. The order matches the enum so the
     * selected index maps straight onto it.
     */
    private fun showKeyboardModePicker() {
        val modes = KeyboardMode.entries.toTypedArray()
        val labels = arrayOf(
            getString(R.string.keys_mode_off),
            getString(R.string.keys_mode_tv),
            getString(R.string.keys_mode_pc),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.sheet_keyboard_mode)
            .setSingleChoiceItems(labels, modes.indexOf(keyboardMode)) { dialog, which ->
                dialog.dismiss()
                setKeyboardMode(modes[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun setKeyboardMode(mode: KeyboardMode) {
        if (mode == keyboardMode) return
        keyboardMode = mode
        getPreferences(MODE_PRIVATE).edit()
            .putString(KeyboardMode.PREF, mode.storedValue)
            // Kept in step so a downgrade to a build that only knows the boolean still behaves.
            .putBoolean(PREF_TV_NAV, mode == KeyboardMode.TV)
            .apply()
        // Whatever the old mode was holding must be let go here: once the mode has changed,
        // nothing left will ever send the release for it.
        hidManager.releaseAllKeys()
        Toast.makeText(
            this,
            when (mode) {
                KeyboardMode.OFF -> R.string.tv_nav_disabled
                KeyboardMode.TV -> R.string.tv_nav_enabled
                KeyboardMode.PC -> R.string.pc_keys_enabled
            },
            Toast.LENGTH_LONG
        ).show()
    }

    private fun showSkinPicker() {
        val skins = arrayOf(
            getString(R.string.skin_ps),
            getString(R.string.skin_xbox),
            getString(R.string.skin_snes),
            getString(R.string.skin_nes),
            getString(R.string.skin_gameboy),
            getString(R.string.skin_touch)
        )
        val current = when (controllerView.skin) {
            ControllerView.Skin.PS -> 0
            ControllerView.Skin.XBOX -> 1
            ControllerView.Skin.SNES -> 2
            ControllerView.Skin.NES -> 3
            ControllerView.Skin.GAMEBOY -> 4
            ControllerView.Skin.TOUCH -> 5
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.action_skin)
            .setSingleChoiceItems(skins, current) { dialog, which ->
                val (skin, key) = when (which) {
                    1 -> ControllerView.Skin.XBOX to "XBOX"
                    2 -> ControllerView.Skin.SNES to "SNES"
                    3 -> ControllerView.Skin.NES to "NES"
                    4 -> ControllerView.Skin.GAMEBOY to "GAMEBOY"
                    5 -> ControllerView.Skin.TOUCH to "TOUCH"
                    else -> ControllerView.Skin.PS to "PS"
                }
                controllerView.skin = skin
                getPreferences(MODE_PRIVATE).edit().putString(PREF_SKIN, key).apply()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showHapticsPicker() {
        val levels = arrayOf(
            getString(R.string.haptics_strong),
            getString(R.string.haptics_light),
            getString(R.string.haptics_off)
        )
        val current = when (controllerView.haptics.level) {
            Haptics.Level.STRONG -> 0
            Haptics.Level.LIGHT -> 1
            Haptics.Level.OFF -> 2
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.action_haptics)
            .setSingleChoiceItems(levels, current) { dialog, which ->
                val (level, key) = when (which) {
                    1 -> Haptics.Level.LIGHT to "LIGHT"
                    2 -> Haptics.Level.OFF to "OFF"
                    else -> Haptics.Level.STRONG to "STRONG"
                }
                controllerView.haptics.level = level
                getPreferences(MODE_PRIVATE).edit().putString(PREF_HAPTICS, key).apply()
                controllerView.haptics.press()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun showPairedDevicePicker() {
        val devices = hidManager.bondedDevices()
        if (devices.isEmpty()) {
            Toast.makeText(this, R.string.no_paired_devices, Toast.LENGTH_LONG).show()
            return
        }
        val names = devices.map { device ->
            try {
                device.name ?: device.address
            } catch (_: SecurityException) {
                device.address
            }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.action_connect_paired)
            .setItems(names) { _, which -> connectAndRemember(devices[which]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun connectAndRemember(device: BluetoothDevice) {
        getPreferences(MODE_PRIVATE).edit()
            .putString(PREF_LAST_DEVICE, device.address)
            .apply()
        hidManager.connectTo(device)
    }

    override fun onHomeLongPress() {
        if (!hidManager.isConnected) makeDiscoverable()
    }

    // ------------------------------------------------- phone-initiated pairing

    /**
     * Scan for a host and pair with it, with the phone doing the finding.
     *
     * The counterpart to [makeDiscoverable], and the only route that works on a Fire TV: its
     * controller search filters by Class of Device, which says "phone" and which no app can
     * change. See [DeviceScanner] for the whole reasoning.
     */
    private fun showPairWithHost() {
        val readiness = bluetoothReadiness()
        if (!readiness.canRunHid) {
            Toast.makeText(this, R.string.bt_permission_needed, Toast.LENGTH_LONG).show()
            requestBluetoothPermissions()
            return
        }
        if (!readiness.canScan) {
            // Either the permission was declined, or this is Android 11 or older, where
            // scanning would cost a location permission the app refuses to ask for. Android's
            // own Bluetooth screen pairs the host just as well.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Toast.makeText(this, R.string.bt_scan_needed, Toast.LENGTH_LONG).show()
                requestBluetoothPermissions()
            } else {
                Toast.makeText(this, R.string.pair_use_system_settings, Toast.LENGTH_LONG).show()
                startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
            }
            return
        }
        openScanDialog()
    }

    private fun openScanDialog() {
        val shown = mutableListOf<ScannedDevice>()
        val labels = mutableListOf<String>()
        val pairedSuffix = getString(R.string.pair_already_paired)
        // Themed so the rows are light-on-dark like the rest of the app; a plain activity
        // context would give the list the default text colours.
        val adapter = ArrayAdapter(
            ContextThemeWrapper(this, R.style.Theme_PocketPad_Dialog),
            android.R.layout.simple_list_item_1,
            labels,
        )

        // No setMessage here: a message and a list adapter compete for the dialog's content
        // slot, and the list wins, so the hint would simply never be drawn. It goes out as a
        // toast below instead.
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.pair_scan_title)
            .setAdapter(adapter) { _, which -> shown.getOrNull(which)?.let { beginBond(it) } }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { deviceScanner?.stop() }
            .create()

        val scanner = DeviceScanner(this, object : DeviceScanner.Listener {
            override fun onDevicesChanged(devices: List<ScannedDevice>) {
                shown.clear(); shown += devices
                labels.clear(); labels += devices.map { ScanList.label(it, pairedSuffix) }
                adapter.notifyDataSetChanged()
            }

            override fun onScanFinished() {
                dialog.setTitle(
                    if (shown.isEmpty()) getString(R.string.pair_scan_none)
                    else getString(R.string.pair_scan_done)
                )
            }

            override fun onBonded(device: BluetoothDevice) {
                dialog.dismiss()
                // Bonded is not connected. The outward HID connection is the step that makes
                // the host enumerate a controller, and nothing else performs it.
                connectAndRemember(device)
            }

            override fun onBondFailed(device: BluetoothDevice) {
                Toast.makeText(
                    this@MainActivity, R.string.pair_failed, Toast.LENGTH_LONG
                ).show()
            }
        })
        deviceScanner = scanner
        dialog.show()
        Toast.makeText(this, R.string.pair_scan_hint, Toast.LENGTH_LONG).show()

        if (!scanner.start()) {
            dialog.setTitle(getString(R.string.pair_scan_failed))
        }
    }

    private fun beginBond(found: ScannedDevice) {
        val device = try {
            hidManager.deviceFor(found.address)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (device == null) {
            Toast.makeText(this, R.string.pair_failed, Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(
            this,
            getString(R.string.pair_pairing_with, found.name ?: found.address),
            Toast.LENGTH_LONG,
        ).show()
        if (deviceScanner?.bondTo(device) != true) {
            Toast.makeText(this, R.string.pair_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun makeDiscoverable() {
        // Discoverability needs BLUETOOTH_ADVERTISE, which is a separate grant from the
        // BLUETOOTH_CONNECT that the controller itself runs on. Ask for it here instead of
        // launching an intent the system will refuse.
        if (!bluetoothReadiness().canBecomeDiscoverable) {
            Toast.makeText(this, R.string.bt_advertise_needed, Toast.LENGTH_LONG).show()
            requestBluetoothPermissions()
            return
        }
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
        try {
            // Only light the pairing halo once the system confirms the phone
            // really is discoverable — otherwise it lies when the user
            // dismisses the system prompt.
            discoverableLauncher.launch(intent)
        } catch (e: SecurityException) {
            Toast.makeText(this, R.string.bt_permission_needed, Toast.LENGTH_LONG).show()
        }
    }

    /** A granted request returns the discoverable duration; 0 = declined. */
    private val discoverableLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode > 0) {
            controllerView.linkState = ControllerView.LinkState.DISCOVERABLE
            statusView.text = getString(R.string.status_discoverable)
            Toast.makeText(this, R.string.discoverable_hint, Toast.LENGTH_LONG).show()
        } else {
            controllerView.linkState = ControllerView.LinkState.IDLE
            Toast.makeText(this, R.string.discoverable_declined, Toast.LENGTH_LONG).show()
        }
    }

    private fun showHelp() {
        AlertDialog.Builder(this)
            .setTitle(R.string.action_help)
            // The PC/tablet steps are appended rather than folded into help_text: the
            // phone-has-to-connect-outwards step is the one people miss, and it reads better
            // as its own block than buried in the TV instructions.
            .setMessage(
                getString(R.string.help_text) + "\n\n" +
                    getString(R.string.help_firetv) + "\n\n" +
                    getString(R.string.help_windows) + "\n\n" +
                    getString(R.string.help_touch)
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // ------------------------------------------------------------- touch → TV

    override fun onTouchStateChanged() {
        sendMerged()
    }

    private fun sendMerged() {
        // The view can emit state before onCreate finishes wiring things up.
        if (!::hidManager.isInitialized) return
        GamepadState.merge(controllerView.touchState, externalState, mergedState)
        hidManager.send(mergedState)
        when (keyboardMode) {
            KeyboardMode.OFF -> Unit
            KeyboardMode.TV -> hidManager.sendKey(navKeyFor(mergedState))
            KeyboardMode.PC -> hidManager.sendKeyReport(PcKeyMap.reportFor(mergedState))
        }
    }

    /**
     * Keyboard equivalent of the current state, so the pad can drive TV menus
     * when the user asks for it: d-pad → arrow keys, ✕/A → Enter, ○/B → Back.
     * This is deliberately opt-in — see [KeyboardMode.TV]. Unchanged by PC Keys: the mapping,
     * the single-key report and the queue behind it are all exactly as they were.
     */
    private fun navKeyFor(state: GamepadState): Byte = when {
        state.isPressed(HidConstants.BTN_CROSS) -> HidConstants.KEY_ENTER
        state.isPressed(HidConstants.BTN_CIRCLE) -> HidConstants.KEY_ESCAPE
        state.hat == 0 -> HidConstants.KEY_UP
        state.hat == 2 -> HidConstants.KEY_RIGHT
        state.hat == 4 -> HidConstants.KEY_DOWN
        state.hat == 6 -> HidConstants.KEY_LEFT
        else -> HidConstants.KEY_NONE
    }

    // ------------------------------------------------ physical controller input

    private fun isGamepadEvent(event: KeyEvent): Boolean {
        val source = event.source
        return source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
            source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK ||
            KeyEvent.isGamepadButton(event.keyCode)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isGamepadEvent(event) &&
            handleGamepadKey(event.deviceId, keyCode, pressed = true)
        ) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isGamepadEvent(event) &&
            handleGamepadKey(event.deviceId, keyCode, pressed = false)
        ) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun handleGamepadKey(deviceId: Int, keyCode: Int, pressed: Boolean): Boolean {
        val buttonIndex = when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> HidConstants.BTN_CROSS
            KeyEvent.KEYCODE_BUTTON_B -> HidConstants.BTN_CIRCLE
            KeyEvent.KEYCODE_BUTTON_X -> HidConstants.BTN_SQUARE
            KeyEvent.KEYCODE_BUTTON_Y -> HidConstants.BTN_TRIANGLE
            KeyEvent.KEYCODE_BUTTON_L1 -> HidConstants.BTN_L1
            KeyEvent.KEYCODE_BUTTON_R1 -> HidConstants.BTN_R1
            KeyEvent.KEYCODE_BUTTON_L2 -> HidConstants.BTN_L2
            KeyEvent.KEYCODE_BUTTON_R2 -> HidConstants.BTN_R2
            KeyEvent.KEYCODE_BUTTON_THUMBL -> HidConstants.BTN_L3
            KeyEvent.KEYCODE_BUTTON_THUMBR -> HidConstants.BTN_R3
            KeyEvent.KEYCODE_BUTTON_SELECT -> HidConstants.BTN_SHARE
            KeyEvent.KEYCODE_BUTTON_START -> HidConstants.BTN_OPTIONS
            KeyEvent.KEYCODE_BUTTON_MODE -> HidConstants.BTN_PS
            else -> -1
        }
        if (buttonIndex >= 0) {
            // A disconnected controller's late events must not revive it.
            val source = externalInputs.sourceIfAttached(deviceId) ?: return false
            source.state.setButton(buttonIndex, pressed)
            // Controllers that report triggers as plain keys still need the
            // axis moved, or throttle input never reaches the host.
            when (buttonIndex) {
                HidConstants.BTN_L2 -> source.state.lt = if (pressed) 255 else 0
                HidConstants.BTN_R2 -> source.state.rt = if (pressed) 255 else 0
            }
            refreshExternalState()
            return true
        }
        val isDpad = keyCode == KeyEvent.KEYCODE_DPAD_UP ||
            keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        // Check before touching the tracker, so an unrelated key cannot create
        // an empty source that then looks like an attached controller.
        if (!isDpad) return false
        val source = externalInputs.sourceIfAttached(deviceId) ?: return false
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> source.keyUp = pressed
            KeyEvent.KEYCODE_DPAD_DOWN -> source.keyDown = pressed
            KeyEvent.KEYCODE_DPAD_LEFT -> source.keyLeft = pressed
            KeyEvent.KEYCODE_DPAD_RIGHT -> source.keyRight = pressed
        }
        source.applyDpad()
        refreshExternalState()
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val isJoystick =
            event.source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK
        if (isJoystick && event.action == MotionEvent.ACTION_MOVE) {
            val source = externalInputs.sourceIfAttached(event.deviceId)
                ?: return super.onGenericMotionEvent(event)
            source.state.lx = axisToByte(event.getAxisValue(MotionEvent.AXIS_X))
            source.state.ly = axisToByte(event.getAxisValue(MotionEvent.AXIS_Y))
            source.state.rx = axisToByte(event.getAxisValue(MotionEvent.AXIS_Z))
            source.state.ry = axisToByte(event.getAxisValue(MotionEvent.AXIS_RZ))

            // Recomputed every event, including when the hat returns to centre
            // — otherwise the last direction stays latched. Key-reported
            // directions are tracked separately and are not disturbed.
            val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            source.axisLeft = hatX < -0.5f
            source.axisRight = hatX > 0.5f
            source.axisUp = hatY < -0.5f
            source.axisDown = hatY > 0.5f
            source.applyDpad()

            val lt = maxOf(
                event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                event.getAxisValue(MotionEvent.AXIS_BRAKE)
            )
            val rt = maxOf(
                event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                event.getAxisValue(MotionEvent.AXIS_GAS)
            )
            // Forward the real analog value, not just a pressed/not-pressed
            // bit — a throttle read as on/off is unusable in driving games.
            source.state.lt = triggerToByte(lt)
            source.state.rt = triggerToByte(rt)
            source.state.setButton(HidConstants.BTN_L2, lt > 0.12f)
            source.state.setButton(HidConstants.BTN_R2, rt > 0.12f)

            refreshExternalState()
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    /** Refold every attached controller and transmit the result. */
    private fun refreshExternalState() {
        externalInputs.combineInto(externalState)
        sendMerged()
    }

    private fun axisToByte(value: Float): Int =
        ((value.coerceIn(-1f, 1f) + 1f) / 2f * 255f).roundToInt().coerceIn(0, 255)

    /** Triggers report 0..1, unlike sticks which are -1..1. */
    private fun triggerToByte(value: Float): Int =
        (value.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)

    // ------------------------------------------------------------- USB (DS3)

    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val device: UsbDevice? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            else
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        device?.let { ds3Driver.openOrRequestPermission(it) }
    }

    override fun onDs3State(state: GamepadState) {
        // Driver reports are posted to the main thread, so one sent just before
        // the pad was unplugged can still land after the disconnect. Dropping it
        // here is what stops that late report re-creating the DS3 mid-press.
        val source = externalInputs.sourceIfAttached(ExternalInputTracker.SOURCE_DS3) ?: return
        source.state.copyFrom(state)
        refreshExternalState()
    }

    override fun onDs3Status(connected: Boolean, message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        if (connected) {
            // Accept its input again after a previous disconnect.
            externalInputs.markAttached(ExternalInputTracker.SOURCE_DS3)
        } else {
            externalInputs.remove(ExternalInputTracker.SOURCE_DS3)
            refreshExternalState()
        }
    }

    // ------------------------------------------------------------ HID events

    override fun onHidStatus(status: HidGamepadManager.HidStatus, deviceName: String?) {
        statusView.text = when (status) {
            HidGamepadManager.HidStatus.BLUETOOTH_OFF -> getString(R.string.status_bt_off)
            HidGamepadManager.HidStatus.REGISTERING -> getString(R.string.status_registering)
            HidGamepadManager.HidStatus.READY -> getString(R.string.status_registered)
            HidGamepadManager.HidStatus.CONNECTING ->
                getString(R.string.status_connecting, deviceName ?: "…")
            HidGamepadManager.HidStatus.UNREGISTERED -> getString(R.string.status_unregistered)
            HidGamepadManager.HidStatus.PERMISSION_MISSING ->
                getString(R.string.bt_permission_needed)
            HidGamepadManager.HidStatus.REGISTRATION_FAILED ->
                getString(R.string.status_registration_failed)
            HidGamepadManager.HidStatus.CONNECT_REFUSED ->
                getString(R.string.status_connect_refused, deviceName ?: "that device")
            HidGamepadManager.HidStatus.PROFILE_UNAVAILABLE ->
                getString(R.string.status_profile_unavailable)
        }
        statusView.setTextColor(STATUS_DIM)
    }

    @SuppressLint("MissingPermission")
    override fun onHidConnected(device: BluetoothDevice?) {
        val name = try {
            device?.name ?: device?.address ?: "TV"
        } catch (_: SecurityException) {
            device?.address ?: "TV"
        }
        statusView.text = getString(R.string.status_connected, name)
        statusView.setTextColor(STATUS_CONNECTED)
        controllerView.linkState = ControllerView.LinkState.CONNECTED
        // A fresh link starts with nothing held, whichever mapping is active.
        hidManager.releaseAllKeys()
        device?.let {
            getPreferences(MODE_PRIVATE).edit()
                .putString(PREF_LAST_DEVICE, it.address)
                .apply()
        }
    }

    override fun onHidDisconnected() {
        statusView.text = getString(R.string.status_disconnected)
        statusView.setTextColor(STATUS_DIM)
        controllerView.linkState = ControllerView.LinkState.IDLE
    }

    private companion object {
        const val REQUEST_BLUETOOTH = 101
        const val PREF_TV_NAV = "tv_navigation"
        const val PREF_BG_X = "background_pan_x"
        const val PREF_BG_Y = "background_pan_y"
        const val PREF_LAST_DEVICE = "last_device_address"
        const val PREF_SKIN = "controller_skin"
        const val PREF_HAPTICS = "haptics_level"
        const val STATUS_CONNECTED = 0xFF35C98A.toInt()
        const val STATUS_DIM = 0xFF8A8FA8.toInt()
    }
}
