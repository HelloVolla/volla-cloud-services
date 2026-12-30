package org.holochain.androidserviceruntime.service

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.holochain.androidserviceruntime.client.AdminBinderUnauthorizedException
import org.holochain.androidserviceruntime.client.AdminBinderUnauthorizedExceptionParcel
import org.holochain.androidserviceruntime.client.AppAuthFfiParcel
import org.holochain.androidserviceruntime.client.AppBinderUnauthorizedException
import org.holochain.androidserviceruntime.client.AppBinderUnauthorizedExceptionParcel
import org.holochain.androidserviceruntime.client.AppInfoFfiParcel
import org.holochain.androidserviceruntime.client.HolochainServiceIntentActions
import org.holochain.androidserviceruntime.client.IHolochainServiceAdmin
import org.holochain.androidserviceruntime.client.IHolochainServiceApp
import org.holochain.androidserviceruntime.client.IHolochainServiceCallback
import org.holochain.androidserviceruntime.client.InstallAppPayloadFfiParcel
import org.holochain.androidserviceruntime.client.RuntimeConfigFfi
import org.holochain.androidserviceruntime.client.RuntimeNetworkConfigFfi
import org.holochain.androidserviceruntime.client.RuntimeNetworkConfigFfiParcel
import org.holochain.androidserviceruntime.client.ZomeCallParamsFfiParcel
import org.holochain.androidserviceruntime.client.ZomeCallParamsSignedFfiParcel
import java.security.InvalidParameterException
import java.util.concurrent.atomic.AtomicBoolean

class HolochainService : Service() {
    // / The uniffi-generated holochain runtime bindings
    private val logTag = "HolochainService"
    private var autostartConfigManager: AutostartConfigManagerFfi? = null

    // Set once this service instance has entered the foreground
    @Volatile private var enteredForeground = false

    // Set while a start request sent for a bound app is pending, so it is only sent once
    private val autostartRequested = AtomicBoolean(false)
    private val supervisorJob = SupervisorJob()
    private val serviceScope = CoroutineScope(supervisorJob)
    private val adminBinder by lazy { AdminBinder() }
    private val appBinders = mutableMapOf<String, AppBinder>()
    private var appAuthorizationRequests = AppAuthorizationRequestMap(NOTIFICATION_ID_FOREGROUND_SERVICE_RUNNING + 1)

    companion object {
        // Reserved notification id for service running notification
        const val NOTIFICATION_ID_FOREGROUND_SERVICE_RUNNING = 1

        // Notification Channel Id for service running notification
        const val NOTIFICATION_CHANNEL_ID_FOREGROUND_SERVICE = "org.holochain.androidserviceruntime.service.FOREGROUND_SERVICE"

        // Notification Channel Id for app authorization notifications
        const val NOTIFICATION_CHANNEL_ID_APP_AUTHORIZATION = "org.holochain.androidserviceruntime.service.APP_AUTHORIZATION"

        // Sent by the service to itself, to start from the autostart config when an app binds
        private const val ACTION_AUTOSTART = "org.holochain.androidserviceruntime.service.ACTION_AUTOSTART"

        // The conductor belongs to the process, not to one service instance: Android can destroy
        // the service and create a new instance in the same process, which must not start a
        // second conductor on the same data
        @Volatile private var runtime: RuntimeFfi? = null

        // Set while the conductor is starting, so concurrent start requests cannot start a second one
        private val conductorStarting = AtomicBoolean(false)

        // Held while the conductor starts or stops, so a stop waits for a start in progress
        // and a start waits for a stop in progress
        private val conductorLock = Mutex()
    }

    /**
     * Called by the system when the service is first created or when an intent is delivered to the service.
     *
     * Handles several actions:
     * - ACTION_START: Enables autostart and starts the Holochain service
     * - ACTION_BOOT_COMPLETED: Starts the service if autostart is enabled
     * - ACTION_AUTOSTART: Starts the service if autostart is enabled, when an app binds
     * - no intent: Android restarted the service after killing it; starts it if autostart is enabled
     * - ACTION_APPROVE_APP_AUTHORIZATION: Authorizes an app to access Holochain
     * - ACTION_DENY_APP_AUTHORIZATION: Dismisses an authorization request
     *
     * @param intent The Intent supplied to startService(Intent)
     * @param flags Additional data about this start request
     * @param startId A unique integer representing this specific request to start
     * @return How to continue running the service (STICKY, so Android restarts it after killing it)
     */
    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        Log.d(logTag, "onStartCommand")

        when (intent?.action) {
            HolochainServiceIntentActions.ACTION_START -> {
                Log.d(
                    logTag,
                    "onStartCommand ACTION_START",
                )

                // Get config from intent
                val config = intent.extras?.getParcelable<RuntimeNetworkConfigFfiParcel>("config")
                if (config != null) {
                    // Enable conductor to autostart on system boot
                    getAutostartConfigManager().enable(config.inner)

                    // Start service
                    startForeground(config.inner)
                }
            }
            HolochainServiceIntentActions.ACTION_BOOT_COMPLETED, ACTION_AUTOSTART -> {
                Log.d(logTag, "onStartCommand ${intent.action}")
                autostartRequested.set(false)

                // Sent with startForegroundService, so the service must enter the foreground even if
                // autostart was disabled in the meantime, or Android kills the app
                val config = getAutostartConfigManager().getEnabledConfig()
                if (config != null) {
                    startForeground(config)
                } else if (enterForeground()) {
                    super.stopForeground(true)
                    stopSelf()
                }
            }
            null -> {
                Log.d(logTag, "onStartCommand without intent: restarted by Android")

                val config = getAutostartConfigManager().getEnabledConfig()
                if (config != null) {
                    startForeground(config)
                } else {
                    stopSelf()
                }
            }
            HolochainServiceIntentActions.ACTION_APPROVE_APP_AUTHORIZATION -> {
                Log.d(logTag, "onStartCommand ACTION_APPROVE_APP_AUTHORIZATION")

                val requestId = intent.getStringExtra("requestId")
                if (requestId != null) {
                    val request = appAuthorizationRequests.pop(requestId)
                    if (request != null) {
                        NotificationManagerCompat.from(this).cancel(NOTIFICATION_CHANNEL_ID_APP_AUTHORIZATION, request.notificationId)
                        runtime!!.authorizeAppClient(request.request.clientPackageName, request.request.installedAppId)
                    }
                }
            }
            HolochainServiceIntentActions.ACTION_DENY_APP_AUTHORIZATION -> {
                Log.d(logTag, "onStartCommand ACTION_DENY_APP_AUTHORIZATION, ignoring")

                val requestId = intent.getStringExtra("requestId")
                if (requestId != null) {
                    val request = appAuthorizationRequests.pop(requestId)
                    if (request != null) {
                        NotificationManagerCompat.from(this).cancel(NOTIFICATION_CHANNEL_ID_APP_AUTHORIZATION, request.notificationId)
                    }
                }
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        enteredForeground = false

        // Destroyed while the conductor runs or starts, for example when stopped from outside:
        // the conductor keeps running in the process, so start the service again to bring it
        // back into the foreground
        if (runtime != null || conductorStarting.get()) {
            startIfAutostartEnabled()
        }
    }

    /**
     * Called when a client binds to the service with bindService().
     *
     * Returns either an AdminBinder or AppBinder based on the "api" extra in the intent.
     * For AppBinder, also requires an "installedAppId" extra.
     *
     * @param intent The Intent passed to bindService()
     * @return An IBinder through which clients can call on to the service
     * @throws InvalidParameterException if required parameters are missing or invalid
     */
    override fun onBind(intent: Intent): IBinder? {
        var api = intent.getStringExtra("api")
        Log.d(logTag, "onBind: api=$api action=${intent.action}")
        startIfAutostartEnabled()

        when (api) {
            "admin" -> {
                return adminBinder
            }
            "app" -> {
                var installedAppId =
                    intent.getStringExtra("installedAppId")
                        ?: throw InvalidParameterException(
                            "When binding with api=app, installedAppId must be provided",
                        )

                return this.getOrCreateAppBinder(installedAppId)
            }
            else -> {
                throw InvalidParameterException("Intent extra 'api' must be 'admin' or 'app'")
            }
        }
    }

    /**
     * Stops the foreground service and shuts down the Holochain conductor.
     *
     * Returns at once: stopping the conductor takes a while, and the caller may be the UI thread.
     */
    fun stopForeground() {
        Log.d(logTag, "stopForeground")

        serviceScope.launch(Dispatchers.IO) {
            // Shutdown conductor
            conductorLock.withLock {
                val stopping = runtime
                runtime = null
                try {
                    stopping?.stop()
                } catch (e: Exception) {
                    Log.e(logTag, "Failed to stop Holochain", e)
                }
            }

            // Started again while stopping: keep running
            val config = getAutostartConfigManager().getEnabledConfig()
            if (config != null) {
                startForeground(config)
                return@launch
            }

            // Stop service
            super.stopForeground(true)
            stopSelf()
        }
    }

    /**
     * Starts the service in the foreground and launches the Holochain conductor.
     *
     * Creates a persistent notification indicating that the Holochain service is running,
     * and starts the Holochain conductor with a default configuration.
     * Does not start a second conductor if one is running or starting.
     */
    private fun startForeground(config: RuntimeNetworkConfigFfi) {
        if (!enterForeground()) {
            stopSelf()
            return
        }

        if (runtime != null || !conductorStarting.compareAndSet(false, true)) {
            Log.d(logTag, "Conductor already running or starting")
            return
        }

        // Passphrase is currently *hard-coded*
        // See https://github.com/holochain/android-service-runtime/issues/11
        val passphrase = byteArrayOf(0x48, 101, 108, 108, 111)

        // Start holochain conductor
        serviceScope.launch(Dispatchers.IO) {
            try {
                conductorLock.withLock {
                    runtime =
                        RuntimeFfi.start(
                            passphrase,
                            RuntimeConfigFfi(getFilesDir().toString(), config),
                        )
                }
                Log.d(logTag, "Holochain started successfully")
            } catch (e: Exception) {
                Log.e(logTag, "Failed to start Holochain", e)
                super.stopForeground(true)
                stopSelf()
            } finally {
                conductorStarting.set(false)
            }
        }
    }

    /**
     * Shows the "service is running" notification and moves the service into the foreground.
     *
     * Android 12+ refuses this when the app is in the background and not exempt,
     * for example from battery optimization.
     *
     * @return false if Android refused
     */
    private fun enterForeground(): Boolean {
        val notification =
            NotificationCompat
                .Builder(this, NOTIFICATION_CHANNEL_ID_FOREGROUND_SERVICE)
                .setContentTitle("Cloud Service")
                .setContentText("Volla Cloud Service is running")
                .setSmallIcon(R.drawable.holochain_logo)
                .setOngoing(true)
                .build()

        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                this.startForeground(NOTIFICATION_ID_FOREGROUND_SERVICE_RUNNING, notification)
            } else {
                this.startForeground(NOTIFICATION_ID_FOREGROUND_SERVICE_RUNNING, notification, FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
            enteredForeground = true
            true
        } catch (e: Exception) {
            Log.w(logTag, "Android refused to move the service into the foreground", e)
            false
        }
    }

    /**
     * Starts the service as a foreground service when an app binds or checks readiness while no
     * conductor is running, so it keeps running after the app unbinds. Also when the conductor
     * runs or starts without a service instance in the foreground, for example after the service
     * was stopped from outside.
     *
     * Only when autostart is enabled: a user who switched the service off stays off.
     */
    private fun startIfAutostartEnabled() {
        if ((runtime != null || conductorStarting.get()) && enteredForeground) return
        if (getAutostartConfigManager().getEnabledConfig() == null) return
        if (!autostartRequested.compareAndSet(false, true)) return

        val intent = Intent(this, HolochainService::class.java).setAction(ACTION_AUTOSTART)
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (e: Exception) {
            // Android 12+ refuses this when the app is in the background and not exempt,
            // for example from battery optimization
            Log.w(logTag, "Android refused to start the service for a bound app", e)
            autostartRequested.set(false)
        }
    }

    /**
     * Gets or creates an AppBinder for a specific Holochain app.
     *
     * Maintains a map of app IDs to binders to avoid creating duplicate binders.
     *
     * @param installedAppId The ID of the Holochain app to bind to
     * @return An AppBinder for the specified app
     */
    private fun getOrCreateAppBinder(installedAppId: String): AppBinder {
        if (!this.appBinders.containsKey(installedAppId)) {
            this.appBinders[installedAppId] = AppBinder(installedAppId)
        }
        return this.appBinders[installedAppId]!!
    }

    /**
     * Gets the AutostartConfigManager, initializing it if necessary.
     *
     * The AutostartConfigManager handles persistence of autostart settings and
     * determines whether the service should start automatically on device boot.
     *
     * @return The AutostartConfigManagerFfi instance
     */
    private fun getAutostartConfigManager(): AutostartConfigManagerFfi {
        if (this.autostartConfigManager == null) {
            this.autostartConfigManager = AutostartConfigManagerFfi(getFilesDir().toString())
        }

        return this.autostartConfigManager as AutostartConfigManagerFfi
    }

    /**
     * Checks if the POST_NOTIFICATIONS permission has been granted.
     *
     * On Android 13 (API 33) and above, the app must request this permission at runtime.
     * On earlier Android versions, this permission was granted automatically.
     *
     * @return true if the permission is granted or not required, false otherwise
     */
    private fun checkNotificationPermission(): Boolean {
        Log.d(logTag, "checkNotificationPermission")

        // On Android 13 (API 33) and above, your app must request `POST_NOTIFICATIONS` permission at runtime.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return true
        }

        return ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Shows a notification asking the user to authorize an app's access to a Holochain app.
     *
     * Creates a notification with approve and deny actions, and stores the request in the
     * authorization request map for later retrieval.
     *
     * @param clientPackageName The package name of the Android app requesting access
     * @param installedAppId The ID of the Holochain app being accessed
     * @return The UUID of the stored authorization request
     */
    private fun showAppAuthorizationNotification(
        clientPackageName: String,
        installedAppId: String,
    ): String {
        Log.d(
            logTag,
            "showAppAuthorizationNotification clientPackageName=$clientPackageName installedAppId=$installedAppId",
        )

        // Store app authorization request
        val putResponse = appAuthorizationRequests.put(AppAuthorizationRequest(clientPackageName, installedAppId))

        // Create action intents, including id of app authorization request
        // so we can retrieve it later
        val approveIntent =
            Intent(this, HolochainService::class.java).apply {
                action = HolochainServiceIntentActions.ACTION_APPROVE_APP_AUTHORIZATION
                putExtra("requestId", putResponse.uuid)
            }
        val approvePendingIntent =
            PendingIntent.getService(
                this,
                2,
                approveIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val denyIntent =
            Intent(this, HolochainService::class.java).apply {
                action = HolochainServiceIntentActions.ACTION_DENY_APP_AUTHORIZATION
                putExtra("requestId", putResponse.uuid)
            }
        val denyPendingIntent =
            PendingIntent.getService(
                this,
                3,
                denyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        // Build the notification
        val notification =
            NotificationCompat
                .Builder(this, NOTIFICATION_CHANNEL_ID_APP_AUTHORIZATION)
                .setContentTitle("Authorize App Connection")
                .setStyle(
                    NotificationCompat
                        .BigTextStyle()
                        .bigText(
                            "The app \"$clientPackageName\" wants to connect to the Holochain app: \"$installedAppId\".\n\nDo you want to allow this connection?",
                        ),
                ).setSmallIcon(R.drawable.holochain_logo)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                // Apps retry while waiting for approval, which shows the same notification again
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .addAction(R.drawable.ic_baseline_check, "Approve", approvePendingIntent)
                .addAction(R.drawable.ic_outline_cancel, "Deny", denyPendingIntent)
                .build()

        // Show the notification
        if (checkNotificationPermission()) {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_CHANNEL_ID_APP_AUTHORIZATION, putResponse.notificationId, notification)
        } else {
            Log.w(logTag, "Cannot show authorization notification: POST_NOTIFICATIONS permission not granted")
        }

        return putResponse.uuid
    }

    private inner class AdminBinder : IHolochainServiceAdmin.Stub() {
        private val logTag = "IHolochainServiceAdmin"

        // Stop the conductor
        //
        // Because this stops the service,
        // we cannot call back over IPC.
        //
        // So instead it is a no-op if not authorized
        override fun stop() {
            Log.d(logTag, "stop")

            if (!this.isAuthorized()) {
                return
            }

            // Disable conductor autostart on system boot
            this@HolochainService.getAutostartConfigManager().disable()

            // Stop conductor and service
            this@HolochainService.stopForeground()
        }

        // Is the conductor started and ready to receive calls
        // Allowed to be called without authorization
        override fun isReady(): Boolean {
            Log.d(logTag, "isReady")

            return runtime != null
        }

        // / Setup an app
        override fun setupApp(
            callback: IHolochainServiceCallback,
            payload: InstallAppPayloadFfiParcel,
            enableAfterInstall: Boolean,
        ) {
            Log.d(logTag, "setupApp")
            if (!this.isAuthorized()) {
                callbackUnauthorized(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    callback.setupApp(AppAuthFfiParcel(runtime!!.setupApp(payload.inner, enableAfterInstall)))
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // / Install an app
        override fun installApp(
            callback: IHolochainServiceCallback,
            request: InstallAppPayloadFfiParcel,
        ) {
            Log.d(logTag, "installApp")
            if (!this.isAuthorized()) {
                callbackUnauthorized(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    callback.installApp(AppInfoFfiParcel(runtime!!.installApp(request.inner)))
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // / Uninstall an app
        override fun uninstallApp(
            callback: IHolochainServiceCallback,
            installedAppId: String,
        ) {
            Log.d(logTag, "uninstallApp")
            if (!this.isAuthorized()) {
                callbackUnauthorized(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    runtime!!.uninstallApp(installedAppId)
                    callback.uninstallApp()
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // / Enable an installed app
        override fun enableApp(
            callback: IHolochainServiceCallback,
            installedAppId: String,
        ) {
            Log.d(logTag, "enableApp")
            if (!this.isAuthorized()) {
                callbackUnauthorized(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    callback.enableApp(AppInfoFfiParcel(runtime!!.enableApp(installedAppId)))
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // / Disable an installed app
        override fun disableApp(
            callback: IHolochainServiceCallback,
            installedAppId: String,
        ) {
            Log.d(logTag, "disableApp")
            if (!this.isAuthorized()) {
                callbackUnauthorized(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    runtime!!.disableApp(installedAppId)
                    callback.disableApp()
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // / List installed apps
        override fun listApps(callback: IHolochainServiceCallback) {
            Log.d(logTag, "listApps")
            if (!this.isAuthorized()) {
                callbackUnauthorized(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    callback.listApps(runtime!!.listApps().map { AppInfoFfiParcel(it) })
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // / Is app installed
        override fun isAppInstalled(
            callback: IHolochainServiceCallback,
            installedAppId: String,
        ) {
            Log.d(logTag, "isAppInstalled")
            if (!this.isAuthorized()) {
                callbackUnauthorized(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    callback.isAppInstalled(runtime!!.isAppInstalled(installedAppId))
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // / Get or create an app websocket with an authenticated token
        override fun ensureAppWebsocket(
            callback: IHolochainServiceCallback,
            installedAppId: String,
        ) {
            Log.d(logTag, "ensureAppWebsocket")
            if (!this.isAuthorized()) {
                callbackUnauthorized(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    callback.ensureAppWebsocket(AppAuthFfiParcel(runtime?.ensureAppWebsocket(installedAppId)!!))
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // / Sign a zome call
        override fun signZomeCall(
            callback: IHolochainServiceCallback,
            req: ZomeCallParamsFfiParcel,
        ) {
            Log.d(logTag, "signZomeCall")
            if (!this.isAuthorized()) {
                callbackUnauthorized(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    callback.signZomeCall(ZomeCallParamsSignedFfiParcel(runtime!!.signZomeCall(req.inner)))
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        override fun importKeySeed(
            callback: IHolochainServiceCallback,
            seed: ByteArray,
        ) {
            Log.d(logTag, "importKeySeed")
            if (!this.isAuthorized()) {
                callbackUnauthorized(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    val agentPubKey = runtime!!.importKeySeed(seed)
                    callback.importKeySeed(agentPubKey)
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // One AdminBinder serves every app that binds, so the caller is checked on every call
        // instead of remembering the first one: only this app itself may use the admin API
        private fun isAuthorized(): Boolean = Binder.getCallingUid() == Process.myUid()

        private fun callbackUnauthorized(callback: IHolochainServiceCallback) {
            Log.d(logTag, "AdminBinder expectAuthorized")

            if (!isAuthorized()) {
                callback.adminBinderUnauthorizedException(
                    AdminBinderUnauthorizedExceptionParcel(
                        AdminBinderUnauthorizedException(
                            "Package is not authorized to access the AdminBinder",
                        ),
                    ),
                )
            }
        }
    }

    private inner class AppBinder(
        private val installedAppId: String,
    ) : IHolochainServiceApp.Stub() {
        private val logTag = "IHolochainServiceApp installedAppId=$installedAppId"

        // Is the conductor started and ready to receive calls
        // No authorization needed
        override fun isReady(): Boolean {
            Log.d(logTag, "isReady")
            if (runtime == null) {
                // The app is waiting for the conductor, which may have been stopped since it bound
                startIfAutostartEnabled()
            }
            return runtime != null
        }

        // / Setup an app
        override fun setupApp(
            callback: IHolochainServiceCallback,
            payload: InstallAppPayloadFfiParcel,
            enableAfterInstall: Boolean,
        ) {
            Log.d(logTag, "setupApp")
            if (!this.isAuthorized()) {
                requestUserAuthorization(callback)
                return
            }

            if (payload.inner.installedAppId != installedAppId) {
                throw AppBinderUnauthorizedException(
                    "Only the installedAppId specified in the AppBinder can be installed: expected $installedAppId but received ${payload.inner.installedAppId}",
                )
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    callback.setupApp(AppAuthFfiParcel(runtime!!.setupApp(payload.inner, enableAfterInstall)))
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // / Enable an installed app
        override fun enableApp(callback: IHolochainServiceCallback) {
            Log.d(logTag, "enableApp")
            if (!this.isAuthorized()) {
                requestUserAuthorization(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    callback.enableApp(AppInfoFfiParcel(runtime!!.enableApp(installedAppId)))
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // / Get or create an app websocket with an authenticated token
        override fun ensureAppWebsocket(callback: IHolochainServiceCallback) {
            Log.d(logTag, "ensureAppWebsocket")
            if (!this.isAuthorized()) {
                requestUserAuthorization(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    callback.ensureAppWebsocket(AppAuthFfiParcel(runtime?.ensureAppWebsocket(installedAppId)!!))
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // / Sign a zome call
        override fun signZomeCall(
            callback: IHolochainServiceCallback,
            req: ZomeCallParamsFfiParcel,
        ) {
            Log.d(logTag, "signZomeCall")
            if (!this.isAuthorized()) {
                requestUserAuthorization(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    callback.signZomeCall(ZomeCallParamsSignedFfiParcel(runtime!!.signZomeCall(req.inner)))
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        override fun importKeySeed(
            callback: IHolochainServiceCallback,
            seed: ByteArray,
        ) {
            Log.d(logTag, "importKeySeed")
            if (!this.isAuthorized()) {
                requestUserAuthorization(callback)
                return
            }

            serviceScope.launch(Dispatchers.IO) {
                try {
                    val agentPubKey = runtime!!.importKeySeed(seed)
                    callback.importKeySeed(agentPubKey)
                } catch (e: Exception) {
                    callback.onFailure(e.toString())
                }
            }
        }

        // One AppBinder serves every app that binds with this app id, so the calling package is
        // looked up on every call instead of remembering the first one.
        // We cannot call Binder.getCallingUid() within the onBind callback.
        private fun callingPackageName(): String {
            val clientUid = Binder.getCallingUid()
            return packageManager.getNameForUid(clientUid)
                ?: throw AppBinderUnauthorizedException(
                    "Unable to get name of package binding to AppBinder uid=$clientUid",
                )
        }

        private fun isAuthorized(): Boolean = runtime?.isAppClientAuthorized(callingPackageName(), installedAppId) ?: false

        private fun requestUserAuthorization(callback: IHolochainServiceCallback) {
            // Without a running conductor the approval cannot be checked: report that instead of
            // asking the user to approve an app that may already be approved
            val conductor = runtime
            if (conductor == null) {
                callback.onFailure("Holochain is not running")
                return
            }

            val clientPackageName = callingPackageName()
            if (conductor.isAppClientAuthorized(clientPackageName, installedAppId)) {
                return
            }

            // Show notification asking user to authorize this app client
            HolochainService@ showAppAuthorizationNotification(clientPackageName, this.installedAppId)

            callback.appBinderUnauthorizedException(
                AppBinderUnauthorizedExceptionParcel(
                    AppBinderUnauthorizedException(
                        "Package is not authorized to access the AppBinder",
                    ),
                ),
            )
        }
    }
}
