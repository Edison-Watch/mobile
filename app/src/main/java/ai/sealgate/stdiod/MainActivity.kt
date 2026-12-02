package ai.sealgate.stdiod

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.content.Intent
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import ai.sealgate.stdiod.databinding.ActivityMainBinding
import ai.sealgate.stdiod.databinding.DialogApiKeyBinding
import ai.sealgate.stdiod.tunnel.DeviceAuthClient
import ai.sealgate.stdiod.tunnel.DeviceIdentityStore
import ai.sealgate.stdiod.tunnel.GatewayUrls
import ai.sealgate.stdiod.tunnel.PendingGrant
import ai.sealgate.stdiod.tunnel.TunnelState
import ai.sealgate.stdiod.tunnel.TunnelStopReason
import ai.sealgate.stdiod.mcp.ComputerAccessibilityService
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Single-screen control surface for the tunnel: a status line and Start/Stop
 * buttons that drive [TunnelService]. Intentionally minimal (no Compose) so the
 * template is a small, familiar starting point.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var tunnelState: TunnelState? = null
    private var diagramGatewayUrl = TunnelSettings.DEFAULT_GATEWAY_URL
    private var signInJob: Job? = null
    private var syncingComputerControlSwitch = false
    private var syncingCameraSwitch = false
    private val computerUsePreferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (
                key == ComputerUseSettings.KEY_ENABLED &&
                BuildConfig.COMPUTER_USE_AVAILABLE &&
                ::binding.isInitialized
            ) {
                renderComputerControl()
            }
        }

    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* best effort */ }

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            renderCameraControl()
            if (granted && TunnelServiceState.state.value != null) {
                TunnelService.refreshForegroundState(this)
            }
        }

    private val requestBluetoothPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { /* best effort */ }

    private val requestLocationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { renderLocationControl() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(0, systemBars.top, 0, systemBars.bottom)
            insets
        }

        maybeRequestNotificationPermission()
        maybeRequestBluetoothPermission()

        renderConnection()
        binding.connectionPicker.setOnClickListener { showConnections() }

        binding.computerControlPanel.visibility =
            if (BuildConfig.COMPUTER_USE_AVAILABLE) View.VISIBLE else View.GONE
        if (BuildConfig.COMPUTER_USE_AVAILABLE) {
            binding.computerControlSwitch.isChecked = ComputerUseSettings.isEnabled(this)
            binding.computerControlSwitch.setOnCheckedChangeListener { _, enabled ->
                if (syncingComputerControlSwitch) return@setOnCheckedChangeListener
                ComputerUseSettings.setEnabled(this, enabled)
                if (!enabled) ComputerAccessibilityService.disable()
                if (TunnelServiceState.state.value != null) TunnelService.refreshForegroundState(this)
                renderComputerControl()
                if (enabled && !ComputerAccessibilityService.isConnected()) {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
            renderComputerControl()
        }

        binding.cameraControlSwitch.isChecked = CameraSettings.isEnabled(this)
        binding.cameraControlSwitch.setOnCheckedChangeListener { _, enabled ->
            if (syncingCameraSwitch) return@setOnCheckedChangeListener
            CameraSettings.setEnabled(this, enabled)
            renderCameraControl()
            if (enabled && !hasCameraPermission()) {
                requestCameraPermission.launch(Manifest.permission.CAMERA)
            } else if (TunnelServiceState.state.value != null) {
                TunnelService.refreshForegroundState(this)
            }
        }
        renderCameraControl()

        binding.locationControlSwitch.isChecked = LocationSettings.isEnabled(this)
        binding.locationControlSwitch.setOnCheckedChangeListener { _, enabled ->
            LocationSettings.setEnabled(this, enabled)
            renderLocationControl()
            if (enabled && !LocationSettings.hasPermission(this)) {
                requestLocationPermission.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
        }
        renderLocationControl()

        binding.swipeRefresh.setColorSchemeResources(R.color.core_cyan)
        binding.swipeRefresh.setProgressBackgroundColorSchemeResource(R.color.baseline_black)
        binding.swipeRefresh.setOnRefreshListener {
            binding.swipeRefresh.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            val config = TunnelSettings.load(this)
            if (tunnelState == null || !config.isValid()) {
                binding.swipeRefresh.isRefreshing = false
                return@setOnRefreshListener
            }

            // A refresh is a controlled reconnect, not a configuration reset:
            // preserve the active endpoint and credentials.
            TunnelService.start(this, config)
            lifecycleScope.launch {
                // The status view owns ongoing progress; the refresh indicator
                // only acknowledges that the reconnect request was accepted.
                delay(REFRESH_INDICATOR_MILLIS)
                binding.swipeRefresh.isRefreshing = false
            }
        }

        binding.settingsButton.setOnClickListener {
            if (binding.settingsPanel.visibility == View.VISIBLE) {
                setSettingsVisible(false)
            } else {
                openSettings()
            }
        }

        binding.advancedSettingsButton.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.advanced_settings)
                .setItems(arrayOf(getString(R.string.api_key_advanced_label))) { _, _ -> showApiKeyDialog() }
                .setNegativeButton(R.string.action_close, null)
                .show()
        }

        binding.logsButton.setOnClickListener {
            startActivity(Intent(this, ExecutionLogActivity::class.java))
        }

        binding.connectionInfoButton.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.connection_info_title)
                .setMessage(
                    getString(R.string.connection_info_message) + "\n\n" +
                        getString(
                            R.string.connection_info_version,
                            BuildConfig.VERSION_NAME,
                            BuildConfig.VERSION_CODE,
                        ),
                )
                .setPositiveButton(R.string.action_close, null)
                .show()
        }

        binding.signInButton.setOnClickListener {
            binding.signInButton.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            startDeviceSignIn()
        }

        binding.signOutButton.setOnClickListener {
            binding.signOutButton.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            confirmSignOut()
        }
        updateSignOutVisibility()

        binding.tunnelButton.setOnClickListener {
            binding.tunnelButton.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            if (tunnelState != null) {
                TunnelService.stop(this)
                return@setOnClickListener
            }
            val config = configFromInputs()
            binding.gatewayUrlLayout.error = null
            if (!config.isValid()) {
                if (!config.gatewayUrl.startsWith("wss://") && !config.gatewayUrl.startsWith("ws://")) {
                    binding.gatewayUrlLayout.error = getString(R.string.error_gateway_url)
                } else if (config.authToken.isBlank()) {
                    Toast.makeText(this, R.string.sign_in_to_connect, Toast.LENGTH_SHORT).show()
                }
                openSettings()
                return@setOnClickListener
            }
            connect(config)
        }

        // The service owns the tunnel, so the status line mirrors its published
        // state rather than guessing from button presses; this also survives
        // the activity being recreated while the tunnel keeps running.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TunnelServiceState.state.collect { state ->
                    tunnelState = state
                    val text = when (state) {
                        TunnelState.Connected -> getString(R.string.tunnel_state_connected)
                        TunnelState.Connecting -> getString(R.string.tunnel_state_connecting)
                        TunnelState.Disconnected -> getString(R.string.tunnel_state_disconnected)
                        is TunnelState.Unauthorized -> getString(stopReasonStatus(state.reason))
                        null -> getString(R.string.status_stopped)
                    }
                    renderState(state, text)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (BuildConfig.COMPUTER_USE_AVAILABLE && ::binding.isInitialized) renderComputerControl()
        if (::binding.isInitialized) renderCameraControl()
        if (::binding.isInitialized) renderLocationControl()
    }

    override fun onStart() {
        super.onStart()
        if (BuildConfig.COMPUTER_USE_AVAILABLE) {
            ComputerUseSettings.preferences(this)
                .registerOnSharedPreferenceChangeListener(computerUsePreferenceListener)
            renderComputerControl()
        }
        // Resume a sign-in that a process kill interrupted mid-approval. Guarded
        // (no-op when a poll is already running or no grant is stored), so the
        // common foreground-return case does nothing.
        if (::binding.isInitialized) maybeResumeSignIn()
    }

    override fun onStop() {
        if (BuildConfig.COMPUTER_USE_AVAILABLE) {
            ComputerUseSettings.preferences(this)
                .unregisterOnSharedPreferenceChangeListener(computerUsePreferenceListener)
        }
        super.onStop()
    }

    private fun renderComputerControl() {
        val enabled = ComputerUseSettings.isEnabled(this)
        if (binding.computerControlSwitch.isChecked != enabled) {
            syncingComputerControlSwitch = true
            try {
                binding.computerControlSwitch.isChecked = enabled
            } finally {
                syncingComputerControlSwitch = false
            }
        }
        binding.computerControlStatus.setText(
            when {
                !enabled -> R.string.computer_control_off
                ComputerAccessibilityService.isConnected() -> R.string.computer_control_ready
                else -> R.string.computer_control_needs_accessibility
            },
        )
    }

    private fun renderCameraControl() {
        val enabled = CameraSettings.isEnabled(this)
        if (binding.cameraControlSwitch.isChecked != enabled) {
            syncingCameraSwitch = true
            try {
                binding.cameraControlSwitch.isChecked = enabled
            } finally {
                syncingCameraSwitch = false
            }
        }
        binding.cameraControlStatus.setText(
            when {
                !enabled -> R.string.camera_control_off
                hasCameraPermission() -> R.string.camera_control_ready
                else -> R.string.camera_control_needs_permission
            },
        )
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun renderLocationControl() {
        binding.locationControlStatus.setText(
            when {
                !LocationSettings.isEnabled(this) -> R.string.location_control_off
                LocationSettings.hasPermission(this) -> R.string.location_control_ready
                else -> R.string.location_control_needs_permission
            },
        )
    }

    private fun renderState(state: TunnelState?, text: String) {
        val stateColor = ContextCompat.getColor(
            this,
            when (state) {
                TunnelState.Connected -> R.color.circuit_green
                TunnelState.Connecting -> R.color.signal_amber
                TunnelState.Disconnected, is TunnelState.Unauthorized -> R.color.infra_red
                null -> R.color.graphene_grey
            },
        )
        binding.statusText.text = text
        binding.statusText.setTextColor(stateColor)
        binding.statusIndicator.backgroundTintList = ColorStateList.valueOf(stateColor)
        binding.tunnelVisual.setState(state)
        binding.swipeRefresh.isEnabled = state != null
        binding.tunnelButton.text = getString(
            if (state == null) R.string.action_connect else R.string.action_stop,
        )
        binding.tunnelButton.setBackgroundColor(
            ContextCompat.getColor(
                this,
                if (state == null) R.color.core_cyan else R.color.infra_red,
            ),
        )
        renderDiagramDestination(state)
        // A terminal auth failure needs the user to act: surface the panel that
        // holds Sign in (and the gateway/API-key fields) so the fix is one tap away.
        if (state is TunnelState.Unauthorized) {
            setSettingsVisible(true)
        }
    }

    private fun stopReasonStatus(reason: TunnelStopReason): Int =
        when (reason) {
            TunnelStopReason.CREDENTIAL_REJECTED -> R.string.tunnel_state_sign_in_required
            TunnelStopReason.PROTOCOL_UNSUPPORTED -> R.string.tunnel_state_update_required
            TunnelStopReason.ORG_NOT_ENABLED -> R.string.tunnel_state_org_not_enabled
        }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // Best effort, like notifications: the bluetooth module also reports a
    // missing "Nearby devices" permission in-band if the user declines here.
    // From Android 12 the control tools need both BLUETOOTH_CONNECT (connect,
    // pair, GATT, SPP) and BLUETOOTH_SCAN (bt_scan); request whichever is not
    // yet granted.
    private fun maybeRequestBluetoothPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val wanted = listOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
        ).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (wanted.isNotEmpty()) requestBluetoothPermissions.launch(wanted.toTypedArray())
    }

    private fun configFromInputs(): TunnelConfig {
        val gatewayUrl = binding.gatewayUrlInput.text?.toString()?.trim().orEmpty()
        val stored = TunnelSettings.load(this)
        return if (gatewayUrl == stored.gatewayUrl) stored else TunnelConfig(gatewayUrl, authToken = "")
    }

    private fun connect(config: TunnelConfig) {
        TunnelSettings.save(this, config)
        renderConnection()
        TunnelService.start(this, config)
    }

    private fun showApiKeyDialog() {
        if (!canChangeConnection()) return
        val gatewayUrl = binding.gatewayUrlInput.text?.toString()?.trim().orEmpty()
        binding.gatewayUrlLayout.error = null
        if (GatewayUrls.apiBaseFromWs(gatewayUrl) == null) {
            binding.gatewayUrlLayout.error = getString(R.string.error_gateway_url)
            binding.gatewayUrlInput.requestFocus()
            return
        }
        val keyBinding = DialogApiKeyBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.api_key_advanced_label)
            .setView(keyBinding.root)
            .setPositiveButton(R.string.action_connect, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!canChangeConnection()) return@setOnClickListener
                val key = keyBinding.apiKeyInput.text?.toString()?.trim().orEmpty()
                val stored = TunnelSettings.load(this)
                val error = when {
                    key.isEmpty() -> R.string.error_api_key
                    key == stored.authToken && gatewayUrl != stored.gatewayUrl -> R.string.error_api_key_gateway
                    key.startsWith("ewc_") -> R.string.error_api_key_device_token
                    else -> null
                }
                if (error != null) {
                    keyBinding.apiKeyLayout.error = getString(error)
                    return@setOnClickListener
                }
                dialog.dismiss()
                connect(TunnelConfig(gatewayUrl, authToken = key))
            }
        }
        dialog.show()
    }

    private fun openSettings() {
        if (binding.settingsPanel.visibility == View.VISIBLE) {
            binding.mainScroll.smoothScrollTo(0, binding.settingsPanel.top)
        } else {
            setSettingsVisible(true)
            binding.settingsPanel.doOnNextLayout {
                if (binding.settingsPanel.visibility == View.VISIBLE) {
                    binding.mainScroll.smoothScrollTo(0, binding.settingsPanel.top)
                }
            }
        }
    }

    private fun setSettingsVisible(visible: Boolean) {
        binding.settingsPanel.visibility = if (visible) View.VISIBLE else View.GONE
        binding.settingsButton.contentDescription = getString(
            if (visible) R.string.action_hide_settings else R.string.action_show_settings,
        )
    }

    private fun renderDiagramDestination(state: TunnelState?) {
        val destination = getString(
            when (Uri.parse(diagramGatewayUrl).host?.lowercase()) {
                Uri.parse(TunnelSettings.DEFAULT_GATEWAY_URL).host -> R.string.tunnel_destination_demo
                Uri.parse(TunnelSettings.MAIN_GATEWAY_URL).host -> R.string.tunnel_destination_release
                else -> R.string.tunnel_destination_custom
            },
        )
        binding.tunnelVisual.setDestination(destination)
        val statusDescription = getString(
            when (state) {
                TunnelState.Connected -> R.string.tunnel_visual_connected
                TunnelState.Connecting -> R.string.tunnel_visual_connecting
                TunnelState.Disconnected -> R.string.tunnel_visual_reconnecting
                is TunnelState.Unauthorized -> R.string.tunnel_visual_sign_in_required
                null -> R.string.tunnel_visual_stopped
            },
        )
        binding.tunnelVisual.contentDescription = getString(
            R.string.tunnel_visual_destination, statusDescription, destination,
        )
    }

    private fun renderConnection() {
        val stored = TunnelSettings.load(this)
        binding.gatewayUrlInput.setText(stored.gatewayUrl)
        binding.gatewayUrlLayout.error = null
        setSettingsVisible(!stored.isValid())
        diagramGatewayUrl = stored.gatewayUrl
        renderDiagramDestination(TunnelServiceState.state.value)
        val selected = TunnelSettings.profiles(this).first { it.id == TunnelSettings.selectedProfileId(this) }
        binding.connectionPicker.text = getString(R.string.connection_picker_label, connectionName(selected))
        updateSignOutVisibility()
    }

    private fun connectionName(profile: TunnelSettings.Profile): String =
        profile.name ?: when (profile.gatewayUrl) {
            TunnelSettings.DEFAULT_GATEWAY_URL -> getString(R.string.connection_demo)
            TunnelSettings.MAIN_GATEWAY_URL -> getString(R.string.connection_main)
            else -> getString(R.string.connection_existing)
        }

    private fun canChangeConnection(): Boolean {
        val message = when {
            signInJob?.isActive == true -> R.string.connection_wait_for_sign_in
            TunnelServiceState.state.value != null -> R.string.connection_disconnect_first
            else -> return true
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        return false
    }

    private fun showConnections() {
        if (!canChangeConnection()) return
        val profiles = TunnelSettings.profiles(this)
        val selectedId = TunnelSettings.selectedProfileId(this)
        val choices = profiles.map { profile ->
            val host = Uri.parse(profile.gatewayUrl).host.orEmpty()
            val name = connectionName(profile)
            if (host.isEmpty()) name else getString(R.string.connection_picker_item, name, host)
        } + getString(R.string.connection_add)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.connection_picker_title)
            .setSingleChoiceItems(choices.toTypedArray(), profiles.indexOfFirst { it.id == selectedId }) { dialog, index ->
                dialog.dismiss()
                if (!canChangeConnection()) return@setSingleChoiceItems
                val profile = profiles.getOrNull(index)
                if (profile == null) {
                    chooseConnectionGateway()
                } else if (profile.id != selectedId) {
                    PendingSignInStore.clear(this)
                    TunnelSettings.selectProfile(this, profile.id)
                    renderConnection()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun chooseConnectionGateway() {
        val names = arrayOf(
            getString(R.string.connection_demo),
            getString(R.string.connection_main),
            getString(R.string.connection_custom),
        )
        val gateways = arrayOf(TunnelSettings.DEFAULT_GATEWAY_URL, TunnelSettings.MAIN_GATEWAY_URL, "")
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.connection_gateway_title)
            .setItems(names) { _, index -> nameNewConnection(gateways[index]) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun nameNewConnection(gateway: String) {
        val input = EditText(this).apply {
            setSingleLine()
            setHint(R.string.connection_name_hint)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.connection_name_title)
            .setView(input)
            .setPositiveButton(R.string.connection_add, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!canChangeConnection()) return@setOnClickListener
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    input.error = getString(R.string.connection_name_required)
                    return@setOnClickListener
                }
                PendingSignInStore.clear(this)
                TunnelSettings.addProfile(this, name, gateway)
                renderConnection()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    /**
     * Start the OAuth device-authorization flow: request a code, persist the
     * grant (so a process death mid-approval can resume), then poll.
     */
    private fun startDeviceSignIn() {
        if (signInJob?.isActive == true) return
        val gatewayUrl = binding.gatewayUrlInput.text?.toString()?.trim().orEmpty()
        binding.gatewayUrlLayout.error = null
        val apiBase = GatewayUrls.apiBaseFromWs(gatewayUrl)
        if (apiBase == null) {
            binding.gatewayUrlLayout.error = getString(R.string.error_gateway_url)
            setSettingsVisible(true)
            return
        }

        val client = DeviceAuthClient(apiBase)
        val label = DeviceIdentityStore.deviceLabel()
        val existingInstallation = if (gatewayUrl == TunnelSettings.load(this).gatewayUrl) {
            TunnelSettings.clientInstallationId(this)
        } else {
            null
        }
        binding.signInButton.isEnabled = false
        Toast.makeText(this, R.string.sign_in_starting, Toast.LENGTH_SHORT).show()

        signInJob = lifecycleScope.launch {
            val grant = try {
                client.requestDeviceCode(label, BuildConfig.VERSION_NAME, existingInstallation)
            } catch (e: DeviceAuthClient.DeviceAuthException) {
                binding.signInButton.isEnabled = true
                showSignInError(e.message)
                return@launch
            }
            PendingSignInStore.save(
                this@MainActivity,
                gatewayUrl,
                grant,
                System.currentTimeMillis() + grant.expiresInSeconds.toLong() * 1000L,
            )
            pollGrantToTunnel(client, gatewayUrl, grant, openBrowser = true)
        }
    }

    /**
     * Resume a sign-in whose poll was killed by process death while the user was
     * approving in the browser. No-op when there is no live grant. The browser is
     * not reopened - the user was already there.
     */
    private fun maybeResumeSignIn() {
        if (signInJob?.isActive == true) return
        val saved = PendingSignInStore.load(this) ?: return
        val apiBase = GatewayUrls.apiBaseFromWs(saved.gatewayUrl)
        if (apiBase == null) {
            PendingSignInStore.clear(this)
            return
        }
        binding.signInButton.isEnabled = false
        signInJob = lifecycleScope.launch {
            pollGrantToTunnel(DeviceAuthClient(apiBase), saved.gatewayUrl, saved.grant, openBrowser = false)
        }
    }

    /**
     * Show the approval dialog, poll to completion, and on success persist the
     * credential and start the tunnel. The persisted grant is cleared on success
     * and on terminal failure here, and on explicit user cancel in the dialog
     * handlers; it is deliberately kept on lifecycle cancellation and process
     * kill so [maybeResumeSignIn] can pick it up on the next launch.
     */
    private suspend fun pollGrantToTunnel(
        client: DeviceAuthClient,
        gatewayUrl: String,
        grant: PendingGrant,
        openBrowser: Boolean,
    ) {
        try {
            val dialog = showSignInDialog(grant)
            if (openBrowser) openUri(grant.verificationUriComplete)
            val result = try {
                client.pollForToken(grant)
            } finally {
                dialog.dismiss()
            }
            TunnelSettings.saveOAuthResult(
                context = this,
                gatewayUrl = gatewayUrl,
                accessToken = result.accessToken,
                deviceId = result.deviceId,
                clientInstallationId = result.clientInstallationId,
            )
            renderConnection()
            Toast.makeText(this, R.string.sign_in_success, Toast.LENGTH_SHORT).show()
            PendingSignInStore.clear(this)
            // Dashboard approval can finish while the browser is in front.
            // Android only lets us start the foreground service from a visible activity.
            lifecycle.withResumed {
                TunnelService.start(this, TunnelConfig(gatewayUrl, result.accessToken, result.deviceId))
            }
        } catch (e: CancellationException) {
            // Lifecycle cancellation (e.g. the activity is destroyed): leave the
            // grant persisted so it can resume. Explicit user cancel clears it in
            // the dialog handlers before cancelling the job.
            throw e
        } catch (e: DeviceAuthClient.DeviceAuthException) {
            PendingSignInStore.clear(this)
            showSignInError(e.message)
        } finally {
            binding.signInButton.isEnabled = true
        }
    }

    private fun showSignInDialog(grant: PendingGrant): AlertDialog {
        val view = layoutInflater.inflate(R.layout.dialog_device_sign_in, null)
        view.findViewById<TextView>(R.id.signInUri).text = grant.verificationUri
        view.findViewById<TextView>(R.id.signInCode).text = grant.userCode
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sign_in_dialog_title)
            .setView(view)
            .setPositiveButton(R.string.action_open_dashboard, null)
            .setNegativeButton(R.string.action_cancel) { _, _ -> cancelSignIn() }
            .setOnCancelListener { cancelSignIn() }
            .create()
        // Keep the dialog open when "Open dashboard" is tapped so the user can
        // return and watch it flip to connected.
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                openUri(grant.verificationUriComplete)
            }
        }
        dialog.show()
        return dialog
    }

    /** User aborted sign-in: drop the persisted grant so it is not resumed, then stop the poll. */
    private fun cancelSignIn() {
        PendingSignInStore.clear(this)
        signInJob?.cancel()
    }

    /** Show the sign-out button only while a credential is stored. */
    private fun updateSignOutVisibility() {
        val hasCredential = TunnelSettings.load(this).authToken.isNotBlank()
        binding.signOutButton.visibility = if (hasCredential) View.VISIBLE else View.GONE
    }

    private fun confirmSignOut() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sign_out_dialog_title)
            .setMessage(R.string.sign_out_dialog_message)
            .setPositiveButton(R.string.action_sign_out) { _, _ -> signOut() }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /**
     * Stop the tunnel, forget the local credential, and best-effort revoke it in
     * the dashboard. Local sign-out always completes; the revoke is attempted only
     * for an OAuth (`ewc_`) credential and its failure only downgrades the toast.
     */
    private fun signOut() {
        val stored = TunnelSettings.load(this)
        val token = stored.authToken
        val apiBase = GatewayUrls.apiBaseFromWs(stored.gatewayUrl)
        // A pasted API key is not ours to revoke through the device endpoint; only
        // an OAuth `ewc_` credential is. (apiBase != null is checked below, both to
        // guard the call and to smart-cast it for the request.)
        val canRevoke = token.startsWith("ewc_")

        // Tear down every trace of the session on this device first, so the UI is
        // honestly signed out even if the revoke call below never returns.
        signInJob?.cancel()
        PendingSignInStore.clear(this)
        TunnelService.stop(this)
        TunnelSettings.clearCredential(this)
        setSettingsVisible(true)
        updateSignOutVisibility()

        if (!canRevoke || apiBase == null) {
            Toast.makeText(this, R.string.sign_out_done, Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, R.string.sign_out_in_progress, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val revoked = DeviceAuthClient(apiBase).revokeCredential(token)
            Toast.makeText(
                this@MainActivity,
                if (revoked) R.string.sign_out_done else R.string.sign_out_revoke_failed,
                if (revoked) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun showSignInError(message: String?) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sign_in_failed_title)
            .setMessage(message ?: getString(R.string.sign_in_failed_title))
            .setPositiveButton(R.string.action_close, null)
            .show()
    }

    private fun openUri(uri: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                this,
                getString(R.string.sign_in_no_browser, uri),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    companion object {
        private const val REFRESH_INDICATOR_MILLIS = 650L
    }
}
