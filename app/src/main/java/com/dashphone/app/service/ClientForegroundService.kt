package com.dashphone.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.dashphone.app.CapturePreviewActivity
import com.dashphone.app.MainActivity
import com.dashphone.app.R
import com.dashphone.app.bluetooth.BluetoothConnectionState
import com.dashphone.app.bluetooth.ProtocolSession
import com.dashphone.app.bluetooth.SecureRfcommServer
import com.dashphone.app.camera.CameraXController
import com.dashphone.app.client.ClientCommandProcessor
import com.dashphone.app.client.DeviceStatusProvider
import com.dashphone.app.data.AppPreferences
import com.dashphone.app.protocol.Acknowledgement
import com.dashphone.app.protocol.ClientCapabilities
import com.dashphone.app.protocol.ClientState
import com.dashphone.app.protocol.ClientStatus
import com.dashphone.app.protocol.CommandEnvelope
import com.dashphone.app.protocol.CommandType
import com.dashphone.app.protocol.ErrorCode
import com.dashphone.app.protocol.MessageTypes
import com.dashphone.app.protocol.ProtocolEnvelope
import com.dashphone.app.protocol.ProtocolError
import com.dashphone.app.protocol.ProtocolJson
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

class ClientForegroundService : LifecycleService() {
    private lateinit var preferences: AppPreferences
    private lateinit var cameraController: CameraXController
    private lateinit var commandProcessor: ClientCommandProcessor
    private var session: ProtocolSession? = null
    private var runtimeJob: Job? = null
    private var armed = false
    private var microphoneArmed = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        preferences = AppPreferences(this)
        cameraController = CameraXController(this, this)
        commandProcessor = ClientCommandProcessor(cameraController, DeviceStatusProvider(this))
        startForegroundForCurrentState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action ?: ACTION_STANDBY) {
            ACTION_STANDBY -> ensureRuntime()
            ACTION_ARM -> lifecycleScope.launch { arm() }
            ACTION_DISARM -> lifecycleScope.launch { disarm() }
            ACTION_STOP_RECORDING -> lifecycleScope.launch { stopRecordingLocally() }
            ACTION_STOP_SERVICE -> lifecycleScope.launch {
                disarm()
                preferences.setStandbyEnabled(false)
                stopSelf()
            }
        }
        return Service.START_STICKY
    }

    override fun onDestroy() {
        runtimeJob?.cancel()
        lifecycleScope.launch { session?.stop() }
        cameraController.release()
        if (::commandProcessor.isInitialized) {
            ClientServiceBridge.updateStatus(
                commandProcessor.currentStatus().copy(
                    state = ClientState.STANDBY,
                    connected = false,
                    armed = false,
                    recordingElapsedMs = 0,
                ),
            )
        }
        ClientServiceBridge.updateConnection(BluetoothConnectionState.Stopped)
        super.onDestroy()
    }

    private fun ensureRuntime() {
        if (runtimeJob?.isActive == true) return
        runtimeJob = lifecycleScope.launch {
            val settings = preferences.settings.first()
            val trustedAddress = settings.trustedDeviceAddress
            if (settings.role != ROLE_CLIENT || trustedAddress.isNullOrBlank()) {
                ClientServiceBridge.updateStatus(ClientStatus(state = ClientState.UNPAIRED))
                stopSelf()
                return@launch
            }

            commandProcessor.setPaired(true)
            preferences.setStandbyEnabled(true)
            ClientServiceBridge.updateStatus(commandProcessor.currentStatus())

            val bluetooth = getSystemService(BluetoothManager::class.java).adapter
            if (bluetooth == null) {
                ClientServiceBridge.updateConnection(BluetoothConnectionState.BluetoothDisabled)
                return@launch
            }
            val endpoint = SecureRfcommServer(
                adapter = bluetooth,
                trustedMasterAddress = trustedAddress,
                externalScope = lifecycleScope,
            )
            val activeSession = ProtocolSession(endpoint, lifecycleScope)
            session = activeSession
            activeSession.start()

            launch {
                endpoint.state.collect { state ->
                    ClientServiceBridge.updateConnection(state)
                    val connected = state is BluetoothConnectionState.Connected
                    commandProcessor.setConnected(connected)
                    val status = commandProcessor.currentStatus()
                    ClientServiceBridge.updateStatus(status)
                    updateNotification(status)
                    if (connected) runCatching { sendStatus(activeSession, status) }
                }
            }
            launch {
                activeSession.messages.collect { envelope -> handleMessage(activeSession, envelope) }
            }
            launch {
                cameraController.state.collect { cameraState ->
                    if (commandProcessor.currentStatus().state == ClientState.RECORDING &&
                        !cameraState.recording
                    ) {
                        // A requested stop finalizes CameraX before the command processor advances
                        // its state. Give that in-flight command its turn before treating this as an
                        // unexpected camera stop; otherwise a duplicate STOP produces a false error.
                        delay(200)
                        if (commandProcessor.currentStatus().state != ClientState.RECORDING) {
                            return@collect
                        }
                        val execution = commandProcessor.execute(
                            CommandEnvelope(
                                UUID.randomUUID().toString(),
                                CommandType.STOP_RECORDING,
                            ),
                        )
                        ClientServiceBridge.updateStatus(execution.status)
                        updateNotification(execution.status)
                        runCatching { sendStatus(activeSession, execution.status) }
                    } else if (cameraState.lastSavedUri != null) {
                        val status = commandProcessor.currentStatus()
                        ClientServiceBridge.updateStatus(status)
                        runCatching { sendStatus(activeSession, status) }
                    }
                }
            }
            launch {
                while (isActive) {
                    delay(15_000)
                    runCatching { activeSession.sendHeartbeat() }
                    val status = commandProcessor.currentStatus()
                    ClientServiceBridge.updateStatus(status)
                    updateNotification(status)
                    runCatching { sendStatus(activeSession, status) }
                }
            }
        }
    }

    private suspend fun arm() {
        ensureRuntime()
        if (commandProcessor.currentStatus().state == ClientState.UNPAIRED) {
            val current = preferences.settings.first()
            if (current.role == ROLE_CLIENT && !current.trustedDeviceAddress.isNullOrBlank()) {
                commandProcessor.setPaired(true)
            }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            val status = commandProcessor.currentStatus().copy(
                lastError = ProtocolError(
                    ErrorCode.PERMISSION_DENIED,
                    "Camera permission is required to arm the client",
                ),
            )
            ClientServiceBridge.updateStatus(status)
            updateNotification(status)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            val status = commandProcessor.currentStatus().copy(
                lastError = ProtocolError(
                    ErrorCode.PERMISSION_DENIED,
                    "Allow Show capture preview before arming the client",
                ),
            )
            ClientServiceBridge.updateStatus(status)
            updateNotification(status)
            return
        }

        armed = true
        microphoneArmed = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        startForegroundForCurrentState()
        commandProcessor.arm()
        val currentSettings = preferences.settings.first()
        val capabilities = runCatching {
            commandProcessor.execute(
                CommandEnvelope(UUID.randomUUID().toString(), CommandType.GET_CAPABILITIES),
            ).capabilities?.withPermissionSupport()
        }.getOrNull()
        if (capabilities != null) {
            if (currentSettings.lens in capabilities.lenses) {
                commandProcessor.execute(
                    CommandEnvelope(
                        UUID.randomUUID().toString(),
                        CommandType.SET_LENS,
                        lens = currentSettings.lens,
                    ),
                )
            }
            if (capabilities.qualitiesByLens[currentSettings.lens].orEmpty().contains(currentSettings.quality)) {
                commandProcessor.execute(
                    CommandEnvelope(
                        UUID.randomUUID().toString(),
                        CommandType.SET_QUALITY,
                        quality = currentSettings.quality,
                    ),
                )
            }
            commandProcessor.execute(
                CommandEnvelope(
                    UUID.randomUUID().toString(),
                    CommandType.SET_AUDIO,
                    audioEnabled = currentSettings.audioEnabled && capabilities.audioSupported,
                ),
            )
            val selected = commandProcessor.currentStatus()
            commandProcessor.execute(
                CommandEnvelope(
                    UUID.randomUUID().toString(),
                    CommandType.SET_HDR,
                    hdrEnabled = currentSettings.hdrEnabled &&
                        selected.quality in capabilities.hdrQualitiesByLens[selected.lens].orEmpty(),
                ),
            )
            commandProcessor.execute(
                CommandEnvelope(
                    UUID.randomUUID().toString(),
                    CommandType.SET_STABILIZATION,
                    stabilizationEnabled = currentSettings.stabilizationEnabled,
                ),
            )
        }
        val status = commandProcessor.currentStatus()
        ClientServiceBridge.updateStatus(status)
        ClientServiceBridge.updateCapabilities(capabilities)
        updateNotification(status)
        session?.let { runCatching { sendStatus(it, status) } }
    }

    private suspend fun disarm() {
        armed = false
        microphoneArmed = false
        val status = commandProcessor.disarm()
        ClientServiceBridge.updateStatus(status)
        startForegroundForCurrentState()
        updateNotification(status)
        session?.let { runCatching { sendStatus(it, status) } }
    }

    private suspend fun stopRecordingLocally() {
        if (commandProcessor.currentStatus().state != ClientState.RECORDING) return
        val execution = commandProcessor.execute(
            CommandEnvelope(UUID.randomUUID().toString(), CommandType.STOP_RECORDING),
        )
        ClientServiceBridge.updateStatus(execution.status)
        updateNotification(execution.status)
        session?.let { runCatching { sendStatus(it, execution.status) } }
    }

    private suspend fun handleMessage(activeSession: ProtocolSession, envelope: ProtocolEnvelope) {
        if (envelope.type != MessageTypes.COMMAND) return
        val command = runCatching {
            ProtocolJson.decodeFromJsonElement<CommandEnvelope>(envelope.payload)
        }.getOrElse {
            activeSession.respondOnce(
                envelope,
                response(
                    envelope,
                    MessageTypes.ACK,
                    Acknowledgement(
                        accepted = false,
                        state = commandProcessor.currentStatus().state,
                        error = ProtocolError(ErrorCode.INVALID_COMMAND, "Malformed command"),
                    ),
                ),
            )
            return
        }

        if (command.type == CommandType.SET_AUDIO && command.audioEnabled == true && !microphoneArmed) {
            activeSession.respondOnce(
                envelope,
                response(
                    envelope,
                    MessageTypes.ACK,
                    Acknowledgement(
                        accepted = false,
                        state = commandProcessor.currentStatus().state,
                        error = ProtocolError(
                            ErrorCode.PERMISSION_DENIED,
                            "Grant microphone permission, then disarm and re-arm the client",
                        ),
                    ),
                ),
            )
            return
        }

        val execution = commandProcessor.execute(command)
        // Local truth and capture disclosure must not depend on a Bluetooth ACK write succeeding.
        ClientServiceBridge.updateStatus(execution.status)
        execution.capabilities?.withPermissionSupport()?.let(ClientServiceBridge::updateCapabilities)
        updateNotification(execution.status)
        if (execution.acknowledgement.accepted) {
            when (command.type) {
                CommandType.START_RECORDING -> showCameraPreview(recording = true)
                CommandType.TAKE_PHOTO -> showCameraPreview(
                    recording = execution.status.state == ClientState.RECORDING,
                )
                else -> Unit
            }
        }
        if (execution.acknowledgement.accepted) {
            when (command.type) {
                CommandType.SET_AUDIO -> command.audioEnabled?.let { preferences.setAudioEnabled(it) }
                CommandType.SET_LENS -> command.lens?.let { preferences.setLens(it) }
                CommandType.SET_QUALITY -> command.quality?.let { preferences.setQuality(it) }
                CommandType.SET_HDR -> command.hdrEnabled?.let { preferences.setHdrEnabled(it) }
                CommandType.SET_STABILIZATION -> command.stabilizationEnabled?.let {
                    preferences.setStabilizationEnabled(it)
                }
                else -> Unit
            }
        }
        val reply = when (command.type) {
            CommandType.GET_CAPABILITIES -> response(
                envelope,
                MessageTypes.CAPABILITIES,
                execution.capabilities?.withPermissionSupport() ?: ClientCapabilities(),
            )
            CommandType.GET_STATUS -> response(envelope, MessageTypes.STATUS, execution.status)
            else -> response(envelope, MessageTypes.ACK, execution.acknowledgement)
        }
        activeSession.respondOnce(envelope, reply)
        sendStatus(activeSession, execution.status)
    }

    private fun showCameraPreview(recording: Boolean) {
        runCatching {
            startActivity(
                CapturePreviewActivity.intent(this, recording).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                ),
            )
        }
    }

    private suspend fun sendStatus(activeSession: ProtocolSession, status: ClientStatus) {
        activeSession.send(
            ProtocolEnvelope(
                id = ProtocolSession.newMessageId(),
                type = MessageTypes.STATUS,
                payload = ProtocolJson.encodeToJsonElement(status).jsonObject,
            ),
        )
    }

    private inline fun <reified T> response(
        request: ProtocolEnvelope,
        type: String,
        payload: T,
    ) = ProtocolEnvelope(
        id = ProtocolSession.newMessageId(),
        type = type,
        correlationId = request.id,
        payload = ProtocolJson.encodeToJsonElement(payload).jsonObject,
    )

    private fun startForegroundForCurrentState() {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (armed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (microphoneArmed) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(ClientServiceBridge.status.value),
            types,
        )
    }

    private fun updateNotification(status: ClientStatus) {
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            buildNotification(status),
        )
    }

    private fun buildNotification(status: ClientStatus): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val disarmIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ClientForegroundService::class.java).setAction(ACTION_DISARM),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopRecordingIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ClientForegroundService::class.java).setAction(ACTION_STOP_RECORDING),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = when (status.state) {
            ClientState.RECORDING -> "Dashphone is recording"
            ClientState.CAMERA_ACTIVE -> "Dashphone camera is active"
            ClientState.ARMED_IDLE -> "Dashphone client is armed"
            else -> "Dashphone is waiting for the master"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dashphone)
            .setContentTitle(title)
            .setContentText("Bluetooth remote camera service")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .apply {
                if (status.state == ClientState.RECORDING) {
                    addAction(0, "Stop recording", stopRecordingIntent)
                }
                if (status.armed) addAction(0, "Disarm", disarmIntent)
            }
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Dashphone client",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows when the client is waiting, armed, or recording"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun ClientCapabilities.withPermissionSupport() = copy(
        audioSupported = microphoneArmed,
    )

    companion object {
        const val ACTION_STANDBY = "com.dashphone.app.action.STANDBY"
        const val ACTION_ARM = "com.dashphone.app.action.ARM"
        const val ACTION_DISARM = "com.dashphone.app.action.DISARM"
        const val ACTION_STOP_RECORDING = "com.dashphone.app.action.STOP_RECORDING"
        const val ACTION_STOP_SERVICE = "com.dashphone.app.action.STOP_SERVICE"
        private const val CHANNEL_ID = "dashphone_client"
        private const val NOTIFICATION_ID = 42
        private const val ROLE_CLIENT = "CLIENT"

        fun start(context: Context, action: String = ACTION_STANDBY) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ClientForegroundService::class.java).setAction(action),
            )
        }
    }
}
