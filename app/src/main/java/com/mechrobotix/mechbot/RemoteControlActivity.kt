package com.mechrobotix.mechbot

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import java.io.File
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.osmdroid.config.Configuration as OsmConfiguration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial

class RemoteControlActivity : AppCompatActivity(), WifiDirectController.Callbacks {
    private enum class Role { NONE, CONTROLLER, ROBOT }
    private enum class ChipState { IDLE, BUSY, OK, ERROR }

    private lateinit var wifi: WifiDirectController
    private lateinit var socketLink: P2pSocketLink
    private var videoReceiver: RemoteFrameReceiver? = null
    private var frameSender: VideoFrameSender? = null
    private var cameraStreamer: RemoteCameraStreamer? = null
    private var motorController: UsbKeyboardLedMotorController? = null
    private lateinit var voiceCommandHelper: VoiceCommandHelper
    private lateinit var bciManager: BciBluetoothManager
    private var locationHelper: LocationHelper? = null

    private lateinit var mapView: MapView
    private var robotMarker: Marker? = null

    private lateinit var txtStatus: TextView
    private lateinit var txtWifiState: TextView
    private lateinit var txtUsbState: TextView
    private lateinit var txtVideoState: TextView
    private lateinit var txtDetectionState: TextView
    private lateinit var txtPeerCount: TextView
    private lateinit var txtRobotHint: TextView
    private lateinit var txtDetectionSummary: TextView
    private lateinit var controllerPanel: LinearLayout
    private lateinit var robotPanel: LinearLayout
    private lateinit var spinnerPeers: Spinner
    private lateinit var btnConnectPeer: Button
    private lateinit var btnDisconnectPeer: MaterialButton
    private lateinit var btnControllerMode: MaterialButton
    private lateinit var btnRobotMode: MaterialButton
    private lateinit var btnRobotTests: MaterialButton
    private lateinit var btnRemoteVoice: MaterialButton
    private lateinit var btnBciConnectRemote: MaterialButton
    private lateinit var robotTestControls: LinearLayout

    // Pestañas del panel controlador
    private enum class ControllerTab { DRIVE, CONNECTION, MAP }
    private var controllerTab = ControllerTab.CONNECTION
    private lateinit var sectionDrive: View
    private lateinit var sectionConnection: View
    private lateinit var sectionMap: View
    private lateinit var tabDrive: MaterialButton
    private lateinit var tabConnection: MaterialButton
    private lateinit var tabMap: MaterialButton
    private lateinit var robotEyes: RobotEyesView
    private lateinit var robotEyesFull: RobotEyesView
    private lateinit var fullEyesOverlay: View
    private lateinit var imgRemoteCamera: ImageView
    private lateinit var detectionOverlay: DetectionOverlayView
    private lateinit var switchRemoteDetection: SwitchMaterial

    private lateinit var txtFpsMeter: TextView
    private lateinit var txtLatencyMeter: TextView
    private lateinit var radarView: RadarView

    private var frameCounter = 0
    private var lastFpsTimestamp = 0L
    private var lastPingSentTimestamp = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var role = Role.NONE
    private var isEyesFullscreen = false
    private var isRobotTestMode = false
    private var lastRobotCommand = MovementCommand.STOP

    // Freno local del robot: usa las detecciones de SU cámara, sin depender de la red
    private val robotSpatialEngine = SpatialNavigationEngine(CameraProfiles.FRONT_CAMERA)
    private var lastRobotSpatialResult: SpatialAnalysisResult? = null
    private var lastRobotSpatialAtMs = 0L
    private var lastRobotDetectionAtMs = 0L
    private var forwardStartedAtMs = 0L
    private var robotSafetyActive = false
    private var robotUsingBackwardLens = false
    private var latestConnectionInfo: WifiP2pInfo? = null
    private var peers: List<WifiP2pDevice> = emptyList()
    private var lastNotice: String? = null
    private var remoteBitmap: Bitmap? = null
    private var remoteDetectionEnabled = false
    private var updatingDetectionSwitches = false
    private var pendingVideoStart = false
    private var videoRunning = false
    private var bciEnabled = false
    private var lastHeartbeatAt = 0L
    private var lastVibrationTime = 0L
    private val spatialEngine = SpatialNavigationEngine(CameraProfiles.FRONT_CAMERA)

    // Asistente de evasión semi-autónomo en modo Controlador
    private lateinit var assistedNavigator: AssistedNavigator
    private val assistTickRunnable = object : Runnable {
        override fun run() {
            if (role == Role.CONTROLLER && assistedNavigator.state != AssistState.IDLE) {
                assistedNavigator.tick()
                mainHandler.postDelayed(this, 100L)
            }
        }
    }

    // Último movimiento enviado por el controlador (botones, voz o BCI)
    private var lastSentCommand = MovementCommand.STOP

    // Avisos hablados de objetos cercanos (mantén pulsado el botón de voz para activar/desactivar)
    private var announceObjects = true
    private var lastAnnouncedKey = ""
    private var lastAnnouncedAtMs = 0L
    private val announceMaxDistanceM = 2.5f
    private var lastSpatialResult: SpatialAnalysisResult? = null
    private var lastSpatialAtMs = 0L

    // Movimiento por voz: dura poco y se detiene solo
    private val voiceMoveDurationMs = 2000L
    private val voiceStopRunnable = Runnable {
        when (role) {
            Role.CONTROLLER -> sendRemoteMessage(RemoteMessage.Movement(MovementCommand.STOP))
            Role.ROBOT -> emergencyRobotStop("Movimiento por voz finalizado")
            Role.NONE -> Unit
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val denied = result.filterValues { granted -> !granted }.keys
        if (denied.isEmpty()) {
            setStatus("Permisos listos.")
            wifi.discoverPeers()
            if (pendingVideoStart && role == Role.ROBOT) startRobotVideoIfReady()
            if (role == Role.ROBOT) startRobotLocationIfAllowed()
        } else {
            pendingVideoStart = false
            setStatus("Faltan permisos: ${denied.joinToString()}")
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            activateVoiceListening()
        } else {
            setStatus("Permiso de micrófono denegado para comandos de voz.")
        }
    }

    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.all { it }) {
            showBciDevicePicker()
        } else {
            setStatus("Permisos de Bluetooth denegados.")
        }
    }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (role == Role.CONTROLLER && socketLink.isConnected()) {
                lastPingSentTimestamp = SystemClock.elapsedRealtime()
                socketLink.sendLine(RemoteMessage.Ping.toWire())
                mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (role == Role.ROBOT && socketLink.isConnected()) {
                val expired = SystemClock.elapsedRealtime() - lastHeartbeatAt > HEARTBEAT_TIMEOUT_MS
                if (expired && lastRobotCommand != MovementCommand.STOP) {
                    emergencyRobotStop("STOP por pérdida de comunicación.")
                }
                mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
    }

    // Si el robot avanza y la cámara deja de entregar lecturas, se detiene
    private val forwardSafetyRunnable = object : Runnable {
        override fun run() {
            if (role != Role.ROBOT || lastRobotCommand != MovementCommand.FORWARD || !robotSafetyActive) return
            val now = SystemClock.elapsedRealtime()
            val lastFeed = maxOf(lastRobotDetectionAtMs, forwardStartedAtMs)
            if (now - lastFeed > ROBOT_DETECTION_STALE_MS) {
                emergencyRobotStop("Robot detenido: la cámara dejó de entregar lecturas.")
                notifyControllerBrake("cámara sin lecturas")
                return
            }
            mainHandler.postDelayed(this, ROBOT_SAFETY_CHECK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // OpenStreetMap (osmdroid): no necesita API key. Debe configurarse antes de inflar el layout.
        OsmConfiguration.getInstance().apply {
            load(applicationContext, applicationContext.getSharedPreferences("osmdroid", MODE_PRIVATE))
            userAgentValue = packageName
            osmdroidBasePath = File(cacheDir, "osmdroid")
            osmdroidTileCache = File(cacheDir, "osmdroid/tiles")
        }
        setContentView(R.layout.activity_remote_control)
        applySystemBarInsets()
        bindViews()
        wifi = WifiDirectController(this, this)
        socketLink = P2pSocketLink(
            onStatus = ::setStatus,
            onMessage = ::onSocketMessage,
            onConnectionChanged = ::onSocketConnectionChanged,
            authToken = LINK_AUTH_TOKEN
        )

        setupMap()

        voiceCommandHelper = VoiceCommandHelper(
            context = this,
            onCommandDetected = { command -> executeVoiceCommand(command) },
            onErrorOrStatus = { msg -> setStatus(msg) }
        )

        voiceCommandHelper.ensureAudibleVolume()

        assistedNavigator = AssistedNavigator(
            clock = { SystemClock.elapsedRealtime() },
            onMove = { cmd ->
                if (role == Role.CONTROLLER && socketLink.isConnected()) {
                    socketLink.sendLine(RemoteMessage.Movement(cmd).toWire())
                    lastSentCommand = cmd
                }
            },
            onHalt = { reason ->
                runOnUiThread {
                    stopAssistant()
                    if (role == Role.CONTROLLER && socketLink.isConnected()) {
                        socketLink.sendLine(RemoteMessage.Movement(MovementCommand.STOP).toWire())
                    }
                    lastSentCommand = MovementCommand.STOP
                    setStatus("Asistente detenido: $reason")
                    voiceCommandHelper.speakAlert(reason)
                }
            },
            onStateChanged = { state, message ->
                runOnUiThread {
                    if (message.isNotEmpty() && state != AssistState.CRUISING && state != AssistState.BLOCKED) {
                        setStatus("Asistente: $message")
                        voiceCommandHelper.speakIfIdle(message)
                    }
                }
            }
        )

        bciManager = BciBluetoothManager(
            context = this,
            onBrainCommandDetected = { command, confidence ->
                if (role == Role.CONTROLLER) {
                    if (socketLink.isConnected()) {
                        sendRemoteMessage(RemoteMessage.Movement(command))
                        setStatus("Comando BCI enviado: ${command.displayName}$confidence")
                    } else {
                        setStatus("BCI (${command.displayName}): Sin conexión Wi-Fi Direct.")
                    }
                } else if (role == Role.ROBOT) {
                    handleRobotMovement(command)
                }
            },
            onStatusMessage = { msg -> setStatus(msg) }
        )

        bindUi()
        resetIndicators()
        updatePeerSelector()
        setDetectionState(false, false)
        savedInstanceState?.getString(KEY_ROLE)?.let {
            runCatching { Role.valueOf(it) }.getOrNull()
        }?.takeIf { it != Role.NONE }?.let(::selectRole)
    }

    private fun stopAssistant() {
        assistedNavigator.cancel()
        mainHandler.removeCallbacks(assistTickRunnable)
    }

    private fun setupMap() {
        mapView = findViewById(R.id.mapView)
        mapView.setTileSource(TileSourceFactory.MAPNIK)
        mapView.setMultiTouchControls(true)
        mapView.controller.setZoom(3.0)
        // Dentro del ScrollView: el mapa debe recibir los gestos de arrastre
        mapView.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                    view.parent.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    view.parent.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
    }

    private fun updateRobotLocationOnMap(latitude: Double, longitude: Double, speedMps: Float) {
        val position = GeoPoint(latitude, longitude)
        runOnUiThread {
            val marker = robotMarker ?: Marker(mapView).apply {
                title = "MechBot Silla/Robot"
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                mapView.overlays.add(this)
                mapView.controller.setZoom(17.0) // primera ubicación: acercar
            }.also { robotMarker = it }

            marker.position = position
            marker.snippet = String.format("Velocidad: %.1f m/s", speedMps)
            mapView.controller.animateTo(position)
            mapView.invalidate()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_ROLE, role.name)
        outState.putBoolean(KEY_EYES_FULLSCREEN, isEyesFullscreen)
        outState.putBoolean(KEY_ROBOT_TEST_MODE, isRobotTestMode)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        wifi.register()
    }

    override fun onResume() {
        super.onResume()
        spatialEngine.reset()
        updateVoiceButton()
        mapView.onResume()
        if (role == Role.ROBOT) {
            motorController?.prepare()
            if (socketLink.isConnected()) {
                startWatchdog()
                startRobotLocationIfAllowed()
            }
        } else if (role == Role.CONTROLLER && socketLink.isConnected()) {
            startHeartbeat()
        }
    }

    override fun onPause() {
        stopAssistant()
        stopHeartbeatAndWatchdog()
        locationHelper?.stopLocationUpdates()
        voiceCommandHelper.stopListening()
        updateVoiceButton()
        mainHandler.removeCallbacks(voiceStopRunnable)
        mapView.onPause()
        bciManager.disconnect()
        if (role == Role.CONTROLLER) sendRemoteMessage(RemoteMessage.Movement(MovementCommand.STOP))
        if (role == Role.ROBOT) emergencyRobotStop()
        super.onPause()
    }

    override fun onStop() {
        wifi.unregister()
        voiceCommandHelper.stopListening()
        updateVoiceButton()
        bciManager.disconnect()
        locationHelper?.stopLocationUpdates()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (role == Role.ROBOT) motorController?.handleIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && role == Role.ROBOT) emergencyRobotStop()
        if (hasFocus && isEyesFullscreen) hideSystemBars()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isEyesFullscreen) {
            hideSystemBars()
            robotEyesFull.react(lastRobotCommand)
        }
    }

    override fun onDestroy() {
        stopAssistant()
        stopHeartbeatAndWatchdog()
        emergencyRobotStop()
        voiceCommandHelper.destroy()
        bciManager.disconnect()
        locationHelper?.stopLocationUpdates()
        socketLink.close()
        releaseControllerResources()
        releaseRobotResources()
        clearRemoteVideoFrame()
        mapView.onDetach()
        super.onDestroy()
    }

    private fun bindViews() {
        txtStatus = findViewById(R.id.txtStatus)
        txtWifiState = findViewById(R.id.txtWifiState)
        txtUsbState = findViewById(R.id.txtUsbState)
        txtVideoState = findViewById(R.id.txtVideoState)
        txtDetectionState = findViewById(R.id.txtDetectionState)
        txtPeerCount = findViewById(R.id.txtPeerCount)
        txtRobotHint = findViewById(R.id.txtRobotHint)
        txtDetectionSummary = findViewById(R.id.txtDetectionSummary)
        controllerPanel = findViewById(R.id.controllerPanel)
        robotPanel = findViewById(R.id.robotPanel)
        spinnerPeers = findViewById(R.id.spinnerPeers)
        btnConnectPeer = findViewById(R.id.btnConnectPeer)
        btnDisconnectPeer = findViewById(R.id.btnDisconnectPeer)
        btnControllerMode = findViewById(R.id.btnControllerMode)
        btnRobotMode = findViewById(R.id.btnRobotMode)
        btnRobotTests = findViewById(R.id.btnRobotTests)
        btnRemoteVoice = findViewById(R.id.btnRemoteVoice)
        btnBciConnectRemote = findViewById(R.id.btnBciConnectRemote)
        robotTestControls = findViewById(R.id.robotTestControls)
        sectionDrive = findViewById(R.id.sectionDrive)
        sectionConnection = findViewById(R.id.sectionConnection)
        sectionMap = findViewById(R.id.sectionMap)
        tabDrive = findViewById(R.id.tabDrive)
        tabConnection = findViewById(R.id.tabConnection)
        tabMap = findViewById(R.id.tabMap)
        robotEyes = findViewById(R.id.robotEyes)
        robotEyesFull = findViewById(R.id.robotEyesFull)
        fullEyesOverlay = findViewById(R.id.fullEyesOverlay)
        imgRemoteCamera = findViewById(R.id.imgRemoteCamera)
        detectionOverlay = findViewById(R.id.detectionOverlay)
        switchRemoteDetection = findViewById(R.id.switchRemoteDetection)

        txtFpsMeter = findViewById(R.id.txtFpsMeter)
        txtLatencyMeter = findViewById(R.id.txtLatencyMeter)
        radarView = findViewById(R.id.radarView)
    }

    private fun bindUi() {
        findViewById<MaterialButton>(R.id.btnBack).setOnClickListener { returnToMain() }
        tabDrive.setOnClickListener { selectControllerTab(ControllerTab.DRIVE) }
        tabConnection.setOnClickListener { selectControllerTab(ControllerTab.CONNECTION) }
        tabMap.setOnClickListener { selectControllerTab(ControllerTab.MAP) }
        btnControllerMode.setOnClickListener { selectRole(Role.CONTROLLER) }
        btnRobotMode.setOnClickListener { selectRole(Role.ROBOT) }
        findViewById<Button>(R.id.btnDiscover).setOnClickListener { ensurePermissionsAndDiscover(false) }
        btnConnectPeer.setOnClickListener { connectSelectedPeer() }
        btnDisconnectPeer.setOnClickListener { disconnectPeer() }
        findViewById<Button>(R.id.btnFullEyes).setOnClickListener { enterEyesFullscreen() }
        findViewById<Button>(R.id.btnExitFullEyes).setOnClickListener { exitEyesFullscreen() }
        btnRobotTests.setOnClickListener { setRobotTestMode(!isRobotTestMode) }
        switchRemoteDetection.setOnCheckedChangeListener { _, enabled ->
            if (!updatingDetectionSwitches && role == Role.CONTROLLER) requestRemoteDetection(enabled)
        }
        btnRemoteVoice.setOnClickListener {
            if (voiceCommandHelper.isContinuousMode) {
                voiceCommandHelper.setContinuous(false)
                updateVoiceButton()
            } else {
                ensureAudioPermissionAndListen()
            }
        }
        btnRemoteVoice.setOnLongClickListener {
            announceObjects = !announceObjects
            val msg = if (announceObjects) "Avisos de objetos activados" else "Avisos de objetos desactivados"
            setStatus(msg)
            voiceCommandHelper.speakFeedback(msg)
            true
        }
        btnBciConnectRemote.setOnClickListener { ensureBluetoothPermissionAndPickDevice() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isEyesFullscreen) {
                    exitEyesFullscreen()
                } else {
                    returnToMain()
                }
            }
        })

        bindMovementButton(R.id.btnForward, MovementCommand.FORWARD)
        bindMovementButton(R.id.btnBackward, MovementCommand.BACKWARD)
        bindMovementButton(R.id.btnLeft, MovementCommand.LEFT)
        bindMovementButton(R.id.btnRight, MovementCommand.RIGHT)
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            sendRemoteMessage(RemoteMessage.Movement(MovementCommand.STOP))
        }

        bindRobotTestMovementButton(R.id.btnTestForward, MovementCommand.FORWARD)
        bindRobotTestMovementButton(R.id.btnTestBackward, MovementCommand.BACKWARD)
        bindRobotTestMovementButton(R.id.btnTestLeft, MovementCommand.LEFT)
        bindRobotTestMovementButton(R.id.btnTestRight, MovementCommand.RIGHT)
        findViewById<Button>(R.id.btnTestStop).setOnClickListener {
            runRobotTestCommand(MovementCommand.STOP)
        }
        findViewById<Button>(R.id.btnStartVideo).setOnClickListener { startControllerVideo() }
        findViewById<Button>(R.id.btnStopVideo).setOnClickListener { stopControllerVideo() }
    }

    private fun ensureAudioPermissionAndListen() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            activateVoiceListening()
        } else {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun activateVoiceListening() {
        voiceCommandHelper.setContinuous(true)
        updateVoiceButton()
    }

    private fun updateVoiceButton() {
        val on = voiceCommandHelper.isContinuousMode
        btnRemoteVoice.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (on) R.color.accent else R.color.accent_dark)
        )
        btnRemoteVoice.setTextColor(
            ContextCompat.getColor(this, if (on) R.color.bg_dark else R.color.text_primary)
        )
    }

    private fun executeVoiceCommand(command: MovementCommand) {
        mainHandler.removeCallbacks(voiceStopRunnable)

        // STOP por voz siempre se obedece
        if (command == MovementCommand.STOP) {
            when (role) {
                Role.CONTROLLER -> sendRemoteMessage(RemoteMessage.Movement(MovementCommand.STOP))
                Role.ROBOT -> emergencyRobotStop("STOP por voz")
                Role.NONE -> Unit
            }
            return
        }

        when (role) {
            Role.CONTROLLER -> {
                val obstacleAhead = lastSpatialResult?.action == NavigationAction.FRENAR &&
                        SystemClock.elapsedRealtime() - lastSpatialAtMs < 1000L
                if (command == MovementCommand.FORWARD && obstacleAhead) {
                    sendRemoteMessage(RemoteMessage.Movement(MovementCommand.STOP))
                    setStatus("Voz bloqueada: obstáculo cercano al frente.")
                    return
                }
                if (socketLink.isConnected()) {
                    sendRemoteMessage(RemoteMessage.Movement(command))
                    setStatus("Voz enviada: ${command.displayName}")
                    mainHandler.postDelayed(voiceStopRunnable, voiceMoveDurationMs)
                } else {
                    setStatus("Voz reconocida (Sin conexión): ${command.displayName}")
                }
            }
            Role.ROBOT -> {
                handleRobotMovement(command)
                mainHandler.postDelayed(voiceStopRunnable, voiceMoveDurationMs)
            }
            Role.NONE -> Unit
        }
    }

    private fun ensureBluetoothPermissionAndPickDevice() {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        val missing = permissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            showBciDevicePicker()
        } else {
            bluetoothPermissionLauncher.launch(missing.toTypedArray())
        }
    }

    @SuppressLint("MissingPermission")
    private fun showBciDevicePicker() {
        val pairedDevices = bciManager.getPairedDevices()
        if (pairedDevices.isEmpty()) {
            setStatus("No hay dispositivos Bluetooth emparejados. Vincula la ESP32 en Ajustes.")
            return
        }

        val deviceNames = pairedDevices.map { it.name ?: it.address }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Seleccionar Casco EEG (ESP32)")
            .setItems(deviceNames) { _, which ->
                val selectedDevice = pairedDevices[which]
                bciEnabled = true
                bciManager.connectToDevice(selectedDevice)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun returnToMain() {
        if (isFinishing || isDestroyed) return
        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
        finish()
    }

    private fun bindMovementButton(id: Int, command: MovementCommand) {
        findViewById<Button>(id).setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mainHandler.removeCallbacks(voiceStopRunnable)
                    sendRemoteMessage(RemoteMessage.Movement(command))
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> sendRemoteMessage(RemoteMessage.Movement(MovementCommand.STOP))
            }
            true
        }
    }

    private fun bindRobotTestMovementButton(id: Int, command: MovementCommand) {
        findViewById<Button>(id).setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> runRobotTestCommand(command)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> runRobotTestCommand(MovementCommand.STOP)
            }
            true
        }
    }

    private fun selectRole(newRole: Role) {
        if (role == newRole) return
        val previousRole = role

        stopAssistant()
        if (previousRole == Role.ROBOT) emergencyRobotStop()
        releaseRoleResources(previousRole)
        spatialEngine.reset()

        role = newRole
        controllerPanel.visibility = if (newRole == Role.CONTROLLER) View.VISIBLE else View.GONE
        robotPanel.visibility = if (newRole == Role.ROBOT) View.VISIBLE else View.GONE
        if (newRole == Role.CONTROLLER) {
            selectControllerTab(if (socketLink.isConnected()) ControllerTab.DRIVE else ControllerTab.CONNECTION)
        }
        updateRoleButtons()
        setDetectionState(false, false)

        if (newRole == Role.ROBOT) {
            ensureRobotResources()
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            txtRobotHint.text = if (socketLink.isConnected()) "Conectado al controlador" else "Esperando controlador"
            motorController?.prepare()
            motorController?.send(MovementCommand.STOP)
            setStatus("Modo robot activo.")

            if (!socketLink.isConnected()) {
                ensurePermissionsAndDiscover(true)
            } else {
                startRobotLocationIfAllowed()
            }
        } else {
            exitEyesFullscreen()
            locationHelper?.stopLocationUpdates()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setStatus("Modo controlador activo.")
            if (!socketLink.isConnected()) {
                ensurePermissionsAndDiscover(false)
            }
        }
    }

    private fun startRobotLocationIfAllowed() {
        if (role != Role.ROBOT) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            if (locationHelper == null) {
                locationHelper = LocationHelper(this) { lat, lng, speed ->
                    if (socketLink.isConnected()) {
                        socketLink.sendLine("LOC:$lat,$lng,$speed")
                    }
                }
            }
            locationHelper?.startLocationUpdates()
        } else {
            ensurePermissionsAndDiscover(true)
        }
    }

    private fun ensureControllerResources(): RemoteFrameReceiver {
        return videoReceiver ?: RemoteFrameReceiver(::setStatus, ::showRemoteFrame).also {
            videoReceiver = it
        }
    }

    private fun ensureRobotResources() {
        if (motorController == null) motorController = UsbKeyboardLedMotorController(this, ::setStatus)
    }

    private fun ensureRobotVideoResources(): Pair<VideoFrameSender, RemoteCameraStreamer> {
        val sender = frameSender ?: VideoFrameSender(::setStatus).also { frameSender = it }
        val streamer = cameraStreamer ?: RemoteCameraStreamer(this, this, ::setStatus).also {
            it.onDetections = ::onRobotDetections
            cameraStreamer = it
        }
        return sender to streamer
    }

    private fun releaseRoleResources(releasedRole: Role) {
        when (releasedRole) {
            Role.CONTROLLER -> releaseControllerResources()
            Role.ROBOT -> releaseRobotResources()
            Role.NONE -> Unit
        }
    }

    private fun releaseControllerResources() {
        videoReceiver?.stop()
        videoReceiver = null
        clearRemoteVideoFrame()
    }

    private fun releaseRobotResources() {
        releaseRobotVideoResources()
        motorController?.close()
        motorController = null
        locationHelper?.stopLocationUpdates()
    }

    private fun releaseRobotVideoResources() {
        robotSafetyActive = false
        cameraStreamer?.close()
        cameraStreamer = null
        frameSender?.stop()
        frameSender = null
    }

    private fun connectSelectedPeer() {
        val device = peers.getOrNull(spinnerPeers.selectedItemPosition)
        if (device == null) {
            setStatus("Busca un dispositivo primero.")
            return
        }
        wifi.connectTo(device)
    }

    private fun disconnectPeer() {
        if (latestConnectionInfo == null) {
            setStatus("No hay ningún teléfono conectado.")
            return
        }
        sendRemoteMessage(RemoteMessage.Movement(MovementCommand.STOP))
        sendRemoteMessage(RemoteMessage.VideoOff)
        btnDisconnectPeer.isEnabled = false
        txtWifiState.setChip("Wi‑Fi", ChipState.BUSY)
        mainHandler.postDelayed({ wifi.removeGroup() }, DISCONNECT_STOP_GRACE_MS)
    }

    private fun startControllerVideo() {
        val info = latestConnectionInfo
        if (role != Role.CONTROLLER || info == null || !socketLink.isConnected()) {
            setStatus("Conecta primero con el robot.")
            return
        }
        ensureControllerResources().start(info)
        videoRunning = true
        txtVideoState.setChip("Video", ChipState.BUSY)
        sendRemoteMessage(RemoteMessage.VideoOn)
    }

    private fun stopControllerVideo() {
        if (role == Role.CONTROLLER) sendRemoteMessage(RemoteMessage.VideoOff)
        videoRunning = false
        releaseControllerResources()
        txtVideoState.setChip("Video", ChipState.IDLE)
        setStatus("Video detenido.")
    }

    private fun startRobotVideoIfReady() {
        val info = latestConnectionInfo ?: run {
            pendingVideoStart = false
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingVideoStart = true
            ensurePermissionsAndDiscover(true)
            return
        }
        pendingVideoStart = false
        val (sender, streamer) = ensureRobotVideoResources()

        sender.start(info, socketLink)
        streamer.setDetectionEnabled(remoteDetectionEnabled)
        streamer.setSafetyDetectionEnabled(true)
        robotSafetyActive = true
        streamer.start(sender)
        videoRunning = true
        txtRobotHint.text = "Transmitiendo video"
        txtVideoState.setChip("Video", ChipState.BUSY)
    }

    private fun stopRobotVideo() {
        pendingVideoStart = false
        videoRunning = false
        if (lastRobotCommand == MovementCommand.FORWARD) {
            emergencyRobotStop("Video detenido: robot detenido por seguridad.")
        }
        releaseRobotVideoResources()
        txtRobotHint.text = "Video detenido"
        txtVideoState.setChip("Video", ChipState.IDLE)
    }

    private fun requestRemoteDetection(enabled: Boolean) {
        if (!socketLink.isConnected()) {
            setDetectionState(false, false)
            setStatus("Conecta con el robot antes de cambiar la detección.")
            return
        }
        txtDetectionState.setChip("Detección", ChipState.BUSY)
        sendRemoteMessage(if (enabled) RemoteMessage.DetectionOn else RemoteMessage.DetectionOff)
    }

    private fun setDetectionState(enabled: Boolean, notifyController: Boolean) {
        remoteDetectionEnabled = enabled
        if (role == Role.ROBOT) cameraStreamer?.setDetectionEnabled(enabled)
        updatingDetectionSwitches = true
        switchRemoteDetection.isChecked = enabled
        updatingDetectionSwitches = false
        txtDetectionState.setChip(
            if (enabled) "Detección on" else "Detección off",
            if (enabled) ChipState.OK else ChipState.IDLE
        )
        if (!enabled) {
            stopAssistant()
            detectionOverlay.clear()
            txtDetectionSummary.text = "Detección desactivada"
            spatialEngine.reset()
        } else {
            txtDetectionSummary.text = "Buscando objetos"
        }
        if (notifyController && socketLink.isConnected()) {
            sendRemoteMessage(RemoteMessage.DetectionState(enabled))
        }
    }

    private fun onSocketMessage(message: String) {
        if (message.startsWith("LOC:")) {
            if (role == Role.CONTROLLER) {
                val parts = message.removePrefix("LOC:").split(",")
                if (parts.size >= 2) {
                    val lat = parts[0].toDoubleOrNull()
                    val lng = parts[1].toDoubleOrNull()
                    val speed = parts.getOrNull(2)?.toFloatOrNull() ?: 0f
                    if (lat != null && lng != null) {
                        updateRobotLocationOnMap(lat, lng, speed)
                        runOnUiThread {
                            setStatus(String.format("GPS Robot: %.5f, %.5f (%.1f m/s)", lat, lng, speed))
                        }
                    }
                }
            }
            return
        }

        if (message.startsWith("BRAKE:")) {
            if (role == Role.CONTROLLER) {
                val reason = message.removePrefix("BRAKE:")
                runOnUiThread {
                    stopAssistant()
                    lastSentCommand = MovementCommand.STOP
                    mainHandler.removeCallbacks(voiceStopRunnable)
                    setStatus("Robot detenido por seguridad: $reason")
                    voiceCommandHelper.speakAlert("Robot detenido por obstáculo")
                }
            }
            return
        }

        val remoteMessage = RemoteMessage.fromWire(message) ?: return
        when (role) {
            Role.ROBOT -> handleRobotMessage(remoteMessage)
            Role.CONTROLLER -> {
                when (remoteMessage) {
                    is RemoteMessage.DetectionState -> setDetectionState(remoteMessage.enabled, false)
                    RemoteMessage.Ping -> {
                        val rtt = SystemClock.elapsedRealtime() - lastPingSentTimestamp
                        runOnUiThread {
                            txtLatencyMeter.text = "Ping: ${rtt} ms"
                        }
                    }
                    else -> Unit
                }
            }
            Role.NONE -> Unit
        }
    }

    private fun handleRobotMessage(message: RemoteMessage) {
        lastHeartbeatAt = SystemClock.elapsedRealtime()
        when (message) {
            is RemoteMessage.Movement -> handleRobotMovement(message.command)
            RemoteMessage.VideoOn -> {
                pendingVideoStart = true
                startRobotVideoIfReady()
            }
            RemoteMessage.VideoOff -> stopRobotVideo()
            RemoteMessage.DetectionOn -> setDetectionState(true, true)
            RemoteMessage.DetectionOff -> setDetectionState(false, true)
            is RemoteMessage.DetectionState -> Unit
            RemoteMessage.Ping -> sendRemoteMessage(RemoteMessage.Ping)
        }
    }

    // Llamado desde el hilo de detección de la cámara del robot
    private fun onRobotDetections(detections: List<DetectionResult>) {
        runOnUiThread {
            if (role != Role.ROBOT) return@runOnUiThread
            val now = SystemClock.elapsedRealtime()
            val result = robotSpatialEngine.analyze(detections)
            lastRobotDetectionAtMs = now
            lastRobotSpatialResult = result
            lastRobotSpatialAtMs = now
            if (lastRobotCommand == MovementCommand.FORWARD && result.action == NavigationAction.FRENAR) {
                val distance = result.distanceMeters?.let { String.format("a %.1f m", it) } ?: "cercano"
                emergencyRobotStop("Robot detenido por obstáculo $distance")
                notifyControllerBrake("obstáculo $distance")
            }
        }
    }

    private fun robotObstacleAhead(): Boolean {
        val result = lastRobotSpatialResult ?: return false
        return robotSafetyActive &&
                result.action == NavigationAction.FRENAR &&
                SystemClock.elapsedRealtime() - lastRobotSpatialAtMs < ROBOT_OBSTACLE_VALID_MS
    }

    private fun notifyControllerBrake(reason: String) {
        if (socketLink.isConnected()) socketLink.sendLine("BRAKE:$reason")
    }

    private fun handleRobotMovement(command: MovementCommand) {
        // Al cambiar de lente, las lecturas anteriores describen otra dirección y ya no sirven
        val backwardLens = command == MovementCommand.BACKWARD
        if (backwardLens != robotUsingBackwardLens) {
            robotUsingBackwardLens = backwardLens
            robotSpatialEngine.geometry = if (backwardLens) CameraProfiles.REAR_CAMERA else CameraProfiles.FRONT_CAMERA
            robotSpatialEngine.reset()
            lastRobotSpatialResult = null
            lastRobotDetectionAtMs = 0L
        }

        if (command == MovementCommand.FORWARD && robotObstacleAhead()) {
            emergencyRobotStop("Avance bloqueado: obstáculo cercano al frente del robot.")
            notifyControllerBrake("avance bloqueado")
            return
        }

        lastRobotCommand = command
        if (command == MovementCommand.FORWARD) {
            forwardStartedAtMs = SystemClock.elapsedRealtime()
            mainHandler.removeCallbacks(forwardSafetyRunnable)
            mainHandler.postDelayed(forwardSafetyRunnable, ROBOT_SAFETY_CHECK_MS)
        }
        robotEyes.react(command)
        robotEyesFull.react(command)
        txtRobotHint.text = command.displayName

        cameraStreamer?.setCameraLens(command == MovementCommand.BACKWARD)

        val controller = motorController ?: return
        if (controller.isReady()) {
            controller.send(command)
        }
        setStatus("Comando: ${command.displayName}")
    }

    private fun emergencyRobotStop(message: String? = null) {
        mainHandler.removeCallbacks(forwardSafetyRunnable)
        lastRobotCommand = MovementCommand.STOP
        motorController?.takeIf { it.isReady() }?.send(MovementCommand.STOP)
        if (::robotEyes.isInitialized) robotEyes.react(MovementCommand.STOP)
        if (::robotEyesFull.isInitialized) robotEyesFull.react(MovementCommand.STOP)
        if (::txtRobotHint.isInitialized && role == Role.ROBOT) txtRobotHint.text = "Detenido"
        if (message != null) setStatus(message)
    }

    private fun setRobotTestMode(enabled: Boolean) {
        isRobotTestMode = enabled && role == Role.ROBOT
        robotTestControls.visibility = if (isRobotTestMode) View.VISIBLE else View.GONE
        btnRobotTests.text = if (isRobotTestMode) "Ocultar controles de prueba" else "Pruebas sin conexión"
        if (!isRobotTestMode) emergencyRobotStop()
    }

    private fun runRobotTestCommand(command: MovementCommand) {
        if (role == Role.ROBOT && isRobotTestMode) handleRobotMovement(command)
    }

    private fun enterEyesFullscreen() {
        if (role != Role.ROBOT) return
        isEyesFullscreen = true
        fullEyesOverlay.visibility = View.VISIBLE
        robotEyesFull.react(lastRobotCommand)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        hideSystemBars()
    }

    private fun exitEyesFullscreen() {
        isEyesFullscreen = false
        fullEyesOverlay.visibility = View.GONE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        showSystemBars()
    }

    // La pantalla se dibuja bajo la barra de estado: se suma su alto al relleno del contenido
    private fun applySystemBarInsets() {
        val content = findViewById<View>(R.id.mainScroll) ?: return
        val left = content.paddingLeft
        val top = content.paddingTop
        val right = content.paddingRight
        val bottom = content.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(left + bars.left, top + bars.top, right + bars.right, bottom + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(content)
    }

    private fun announceNearbyObjects(result: SpatialAnalysisResult) {
        // Peligro mientras el robot se mueve: aviso urgente que interrumpe cualquier otra frase
        val isMoving = lastSentCommand != MovementCommand.STOP
        if (result.action == NavigationAction.FRENAR && isMoving) {
            voiceCommandHelper.speakAlert("Obstáculo muy cerca")
            return
        }

        val distance = result.distanceMeters ?: return
        if (distance > announceMaxDistanceM) return

        val now = SystemClock.elapsedRealtime()
        val minInterval = if (voiceCommandHelper.isContinuousMode) 6000L else 3000L
        val sinceLast = now - lastAnnouncedAtMs
        if (sinceLast < minInterval) return

        // Solo repite lo mismo cada 10 s; si cambia el lado o la distancia, avisa antes
        val key = "${result.primaryZone}|${(distance / 0.5f).toInt()}"
        if (key == lastAnnouncedKey && sinceLast < 10000L) return

        val text = "${result.label ?: "Objeto"} ${zonePhrase(result.primaryZone)}, ${distancePhrase(distance)}"
        if (voiceCommandHelper.speakIfIdle(text)) {
            lastAnnouncedKey = key
            lastAnnouncedAtMs = now
        }
    }

    private fun zonePhrase(zone: String): String = when (zone) {
        "Izquierda" -> "a la izquierda"
        "Derecha" -> "a la derecha"
        else -> "al centro"
    }

    private fun distancePhrase(meters: Float): String {
        if (meters < 0.95f) return "a ${Math.round(meters * 10f) * 10} centímetros"
        val half = Math.round(meters * 2f) / 2f
        return if (half % 1f == 0f) {
            val whole = half.toInt()
            "a $whole ${if (whole == 1) "metro" else "metros"}"
        } else {
            "a ${"%.1f".format(half)} metros"
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun showSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, true)
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    private fun ensurePermissionsAndDiscover(includeCamera: Boolean) {
        val required = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (includeCamera) add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= 33) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }
        val missing = required.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            wifi.discoverPeers()
            if (pendingVideoStart && role == Role.ROBOT) startRobotVideoIfReady()
            if (role == Role.ROBOT) startRobotLocationIfAllowed()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun sendRemoteMessage(message: RemoteMessage): Boolean {
        if (role == Role.NONE || !socketLink.sendLine(message.toWire())) {
            if (message !is RemoteMessage.Ping) setStatus("Aún no hay socket de comandos.")
            return false
        }
        if (message is RemoteMessage.Movement) {
            lastSentCommand = message.command
            if (role == Role.CONTROLLER) {
                if (message.command == MovementCommand.FORWARD && remoteDetectionEnabled) {
                    if (assistedNavigator.state == AssistState.IDLE) {
                        assistedNavigator.start()
                        mainHandler.removeCallbacks(assistTickRunnable)
                        mainHandler.postDelayed(assistTickRunnable, 100L)
                    }
                } else {
                    stopAssistant()
                }
            }
        }
        return true
    }

    private fun onSocketConnectionChanged(connected: Boolean) {
        if (connected) {
            txtWifiState.setChip("Wi‑Fi listo", ChipState.OK)
            if (role == Role.CONTROLLER) {
                runOnUiThread { selectControllerTab(ControllerTab.DRIVE) }
                setDetectionState(false, false)
                sendRemoteMessage(RemoteMessage.DetectionOff)
                startHeartbeat()
            } else if (role == Role.ROBOT) {
                lastHeartbeatAt = SystemClock.elapsedRealtime()
                setDetectionState(false, true)
                startWatchdog()
                startRobotLocationIfAllowed()
            }
        } else {
            stopAssistant()
            stopHeartbeatAndWatchdog()
            locationHelper?.stopLocationUpdates()
            if (role == Role.ROBOT) emergencyRobotStop("Socket de comandos desconectado.")
            if (role == Role.CONTROLLER) runOnUiThread { selectControllerTab(ControllerTab.CONNECTION) }
            txtWifiState.setChip("Wi‑Fi", ChipState.IDLE)
        }
    }

    private fun startHeartbeat() {
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.post(heartbeatRunnable)
    }

    private fun startWatchdog() {
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.post(watchdogRunnable)
    }

    private fun stopHeartbeatAndWatchdog() {
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.removeCallbacks(watchdogRunnable)
    }

    private fun showRemoteFrame(frame: RemoteVideoFrame) {
        frameCounter++
        val now = SystemClock.elapsedRealtime()
        if (now - lastFpsTimestamp >= 1000L) {
            val fps = frameCounter
            frameCounter = 0
            lastFpsTimestamp = now
            runOnUiThread {
                txtFpsMeter.text = "FPS: $fps"
            }
        }

        val previous = remoteBitmap
        remoteBitmap = frame.bitmap

        // Rotación y espejo acelerados por GPU en lugar de recrear Bitmaps por CPU
        imgRemoteCamera.rotation = frame.rotationDegrees.toFloat()
        imgRemoteCamera.scaleX = if (frame.mirrored) -1f else 1f
        imgRemoteCamera.setImageBitmap(frame.bitmap)

        // Ajustar dimensiones lógicas del overlay si el frame viene rotado 90° o 270°
        val isRotated = frame.rotationDegrees % 180 != 0
        val logicalWidth = if (isRotated) frame.bitmap.height else frame.bitmap.width
        val logicalHeight = if (isRotated) frame.bitmap.width else frame.bitmap.height

        if (frame.detectionEnabled) {
            detectionOverlay.setFrame(frame.detections, logicalWidth, logicalHeight)
            // El robot usa la cámara trasera solo al retroceder; en cualquier otro comando, la frontal
            val frameGeometry = if (lastSentCommand == MovementCommand.BACKWARD) {
                CameraProfiles.REAR_CAMERA
            } else {
                CameraProfiles.FRONT_CAMERA
            }
            if (spatialEngine.geometry != frameGeometry) {
                spatialEngine.geometry = frameGeometry
                spatialEngine.reset()
            }
            spatialEngine.isPortrait = logicalHeight > logicalWidth
            val spatialResult = spatialEngine.analyze(frame.detections)
            lastSpatialResult = spatialResult
            lastSpatialAtMs = now
            radarView.updateSpatialData(spatialResult)

            if (role == Role.CONTROLLER) {
                assistedNavigator.update(spatialResult)
            }

            if (announceObjects) runOnUiThread { announceNearbyObjects(spatialResult) }

            if (spatialResult.distanceMeters != null) {
                val distStr = String.format("%.2fm", spatialResult.distanceMeters)
                val speedStr = spatialResult.closingSpeedMps?.let { spd ->
                    if (spd > 0.1f) String.format(" · Acercándose a %.1fm/s", spd) else ""
                } ?: ""
                txtDetectionSummary.text = "${spatialResult.label ?: "Objeto"} · $distStr$speedStr · Sector: ${spatialResult.primaryZone}"
            } else if (frame.detections.isEmpty()) {
                txtDetectionSummary.text = "Sin objetos detectados"
            } else {
                txtDetectionSummary.text = "Objeto fuera de rango confiable"
            }

            if (spatialResult.action == NavigationAction.FRENAR) {
                if (now - lastVibrationTime >= 800L) {
                    lastVibrationTime = now
                    triggerObstacleVibration()
                }

                if (role == Role.CONTROLLER && socketLink.isConnected()) {
                    if (lastSentCommand == MovementCommand.FORWARD && assistedNavigator.state == AssistState.IDLE) {
                        sendRemoteMessage(RemoteMessage.Movement(MovementCommand.STOP))
                        setStatus("Objeto cercano al frente. Gire o retroceda.")
                    }
                }
            }
        } else {
            stopAssistant()
            detectionOverlay.clear()
            lastSpatialResult = null
            txtDetectionSummary.text = "Detección desactivada"
            radarView.updateSpatialData(SpatialAnalysisResult(NavigationAction.AVANZAR, "Libre", 0f, false))
        }

        if (previous !== frame.bitmap && previous?.isRecycled == false) previous.recycle()
    }

    override fun onStatus(message: String) = setStatus(message)

    override fun onPeersChanged(peers: List<WifiP2pDevice>) {
        this.peers = peers
        updatePeerSelector()
        val count = peers.size
        txtPeerCount.text = if (count == 1) "1 dispositivo encontrado" else "$count dispositivos encontrados"
        if (role == Role.CONTROLLER) setStatus(if (count == 0) "Sin dispositivos encontrados." else "Selecciona un dispositivo.")
    }

    override fun onConnectionReady(info: WifiP2pInfo) {
        if (!info.groupFormed) return
        latestConnectionInfo = info
        btnDisconnectPeer.isEnabled = true
        val owner = if (info.isGroupOwner) "GO local" else "GO ${info.groupOwnerAddress.hostAddress}"
        setStatus("Wi‑Fi Direct conectado · $owner")
        txtWifiState.setChip("Wi‑Fi", ChipState.BUSY)
        socketLink.start(info)
        showNotice("Conexión lista")
    }

    override fun onDisconnected() {
        stopAssistant()
        latestConnectionInfo = null
        stopNetworkServices()
        btnDisconnectPeer.isEnabled = false
        emergencyRobotStop()
        txtWifiState.setChip("Wi‑Fi", ChipState.IDLE)
        txtVideoState.setChip("Video", ChipState.IDLE)
        setDetectionState(false, false)
        setStatus("Wi‑Fi Direct desconectado.")
        showNotice("Desconectado")
    }

    private fun stopNetworkServices() {
        stopHeartbeatAndWatchdog()
        socketLink.stop()
        releaseControllerResources()
        releaseRobotVideoResources()
        videoRunning = false
        locationHelper?.stopLocationUpdates()
    }

    private fun clearRemoteVideoFrame() {
        imgRemoteCamera.rotation = 0f
        imgRemoteCamera.scaleX = 1f
        imgRemoteCamera.setImageDrawable(null)
        detectionOverlay.clear()
        remoteBitmap?.takeIf { !it.isRecycled }?.recycle()
        remoteBitmap = null
        txtDetectionSummary.text = if (remoteDetectionEnabled) "Buscando objetos" else "Detección desactivada"
    }

    private fun updatePeerSelector() {
        val names = if (peers.isEmpty()) {
            listOf("Sin dispositivos")
        } else {
            peers.map { device -> device.deviceName?.ifBlank { "Dispositivo sin nombre" } ?: "Dispositivo sin nombre" }
        }
        spinnerPeers.adapter = ArrayAdapter(this, R.layout.item_spinner_peer, names).apply {
            setDropDownViewResource(R.layout.item_spinner_peer_dropdown)
        }
        btnConnectPeer.isEnabled = peers.isNotEmpty()
        btnDisconnectPeer.isEnabled = latestConnectionInfo != null
        txtPeerCount.text = if (peers.isEmpty()) "Sin dispositivos" else "${peers.size} disponibles"
    }

    private fun resetIndicators() {
        txtWifiState.setChip("Wi‑Fi", ChipState.IDLE)
        txtUsbState.setChip("USB", ChipState.IDLE)
        txtVideoState.setChip("Video", ChipState.IDLE)
        txtDetectionState.setChip("Detección off", ChipState.IDLE)
    }

    private fun selectControllerTab(tab: ControllerTab) {
        // Salir de "Conducir" detiene el robot: los botones de movimiento dejan de estar a la vista
        if (controllerTab == ControllerTab.DRIVE && tab != ControllerTab.DRIVE && role == Role.CONTROLLER) {
            stopAssistant()
            sendRemoteMessage(RemoteMessage.Movement(MovementCommand.STOP))
        }
        controllerTab = tab
        sectionDrive.visibility = if (tab == ControllerTab.DRIVE) View.VISIBLE else View.GONE
        sectionConnection.visibility = if (tab == ControllerTab.CONNECTION) View.VISIBLE else View.GONE
        sectionMap.visibility = if (tab == ControllerTab.MAP) View.VISIBLE else View.GONE
        styleTab(tabDrive, tab == ControllerTab.DRIVE)
        styleTab(tabConnection, tab == ControllerTab.CONNECTION)
        styleTab(tabMap, tab == ControllerTab.MAP)
        if (tab == ControllerTab.MAP) mapView.invalidate()
    }

    private fun styleTab(button: MaterialButton, selected: Boolean) {
        button.backgroundTintList = ColorStateList.valueOf(color(if (selected) R.color.accent else R.color.accent_dark))
        button.setTextColor(color(if (selected) R.color.bg_dark else R.color.text_primary))
    }

    private fun updateRoleButtons() {
        btnControllerMode.backgroundTintList = ColorStateList.valueOf(color(if (role == Role.CONTROLLER) R.color.accent else R.color.accent_dark))
        btnRobotMode.backgroundTintList = ColorStateList.valueOf(color(if (role == Role.ROBOT) R.color.accent else R.color.accent_dark))
        btnControllerMode.setTextColor(color(if (role == Role.CONTROLLER) R.color.bg_dark else R.color.text_primary))
        btnRobotMode.setTextColor(color(if (role == Role.ROBOT) R.color.bg_dark else R.color.text_primary))
    }

    private fun TextView.setChip(text: String, state: ChipState) {
        this.text = text
        setTextColor(color(if (state == ChipState.IDLE) R.color.text_secondary else R.color.bg_dark))
        setBackgroundResource(
            when (state) {
                ChipState.IDLE -> R.drawable.bg_chip_idle
                ChipState.BUSY -> R.drawable.bg_chip_busy
                ChipState.OK -> R.drawable.bg_chip_ok
                ChipState.ERROR -> R.drawable.bg_chip_error
            }
        )
    }

    private fun setStatus(message: String) {
        runOnUiThread {
            txtStatus.text = message
            updateIndicatorsFromStatus(message)
        }
    }

    private fun updateIndicatorsFromStatus(message: String) {
        val lower = message.lowercase()
        when {
            "teclado usb listo" in lower -> txtUsbState.setChip("USB listo", ChipState.OK)
            "solicitando permiso usb" in lower -> txtUsbState.setChip("USB permiso", ChipState.BUSY)
            "teclado usb desconectado" in lower || "no hay usb enumerado" in lower -> txtUsbState.setChip("USB", ChipState.IDLE)
            "permiso usb denegado" in lower || "reporte hid" in lower || "no expone teclado hid" in lower -> txtUsbState.setChip("USB error", ChipState.ERROR)
        }
        when {
            "wi‑fi direct conectado" in lower || "socket de comandos conectado" in lower || "socket de comandos autenticado" in lower -> txtWifiState.setChip("Wi‑Fi listo", ChipState.OK)
            "conectando" in lower || "buscando" in lower || "búsqueda" in lower || "esperando socket" in lower || "autenticando enlace" in lower -> txtWifiState.setChip("Wi‑Fi", ChipState.BUSY)
            "wi‑fi direct desconectado" in lower || "wi‑fi direct disponible" in lower -> txtWifiState.setChip("Wi‑Fi", ChipState.IDLE)
            "wi‑fi direct desactivado" in lower || "falló conexión" in lower || "error en socket" in lower || "conexión rechazada" in lower -> txtWifiState.setChip("Wi‑Fi error", ChipState.ERROR)
        }
        when {
            "video: recibiendo" in lower || "video: enlace listo" in lower || "cámara frontal remota activa" in lower || "cámara trasera remota activa" in lower -> txtVideoState.setChip("Video listo", ChipState.OK)
            "video: esperando" in lower || "video: conectando" in lower -> txtVideoState.setChip("Video", ChipState.BUSY)
            "video detenido" in lower -> txtVideoState.setChip("Video", ChipState.IDLE)
            "video: error" in lower || "no se pudo iniciar cámara remota" in lower -> txtVideoState.setChip("Video error", ChipState.ERROR)
        }
        when {
            "detección remota habilitada" in lower -> txtDetectionState.setChip("Detección on", ChipState.OK)
            "detección remota deshabilitada" in lower -> txtDetectionState.setChip("Detección off", ChipState.IDLE)
            "detección remota:" in lower -> txtDetectionState.setChip("Detección error", ChipState.ERROR)
        }
    }

    private fun showNotice(message: String) {
        if (lastNotice == message) return
        lastNotice = message
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun color(resourceId: Int): Int = ContextCompat.getColor(this, resourceId)

    private fun triggerObstacleVibration() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            val vibrator = vibratorManager.defaultVibrator
            vibrator.vibrate(VibrationEffect.createOneShot(200L, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (vibrator.hasVibrator()) {
                @Suppress("DEPRECATION")
                vibrator.vibrate(200L)
            }
        }
    }

    private companion object {
        private const val LINK_AUTH_TOKEN = "MECHBOT_SEC_2026_#99A1"
        private const val KEY_ROLE = "role"
        private const val KEY_EYES_FULLSCREEN = "eyesFullscreen"
        private const val KEY_ROBOT_TEST_MODE = "robotTestMode"
        private const val DISCONNECT_STOP_GRACE_MS = 180L
        private const val HEARTBEAT_INTERVAL_MS = 650L
        private const val HEARTBEAT_TIMEOUT_MS = 1808L
        private const val WATCHDOG_INTERVAL_MS = 300L
        private const val ROBOT_SAFETY_CHECK_MS = 250L
        private const val ROBOT_DETECTION_STALE_MS = 2000L
        private const val ROBOT_OBSTACLE_VALID_MS = 1000L
    }
}