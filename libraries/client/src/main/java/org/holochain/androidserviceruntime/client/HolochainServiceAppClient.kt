package org.holochain.androidserviceruntime.client

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import kotlinx.coroutines.delay

class HolochainServiceAppClient(
    private val context: Context,
    private val serviceComponentName: ComponentName,
    private val onConnected: (() -> Unit)? = null,
    private val onDisconnected: (() -> Unit)? = null,
) {
    private var mService: IHolochainServiceApp? = null
    private val logTag = "HolochainServiceAppClient"

    // The app id this client is bound for, while bound
    private var boundAppId: String? = null

    // IPC Connection to HolochainService using AIDL
    private val mConnection =
        object : ServiceConnection {
            override fun onServiceConnected(
                className: ComponentName,
                service: IBinder,
            ) {
                mService = IHolochainServiceApp.Stub.asInterface(service)
                Log.d(logTag, "IHolochainServiceApp connected")
                onConnected?.invoke()
            }

            override fun onServiceDisconnected(className: ComponentName) {
                mService = null
                Log.d(logTag, "IHolochainServiceApp disconnected")
                onDisconnected?.invoke()
            }

            // The binding never reconnects, for example after the service app was updated
            override fun onBindingDied(name: ComponentName) {
                Log.d(logTag, "IHolochainServiceApp binding died")
                rebind()
            }
        }

    /**
     * Connects to the Holochain service using the App API for a specific app.
     *
     * Creates the service if it is not running. The service then starts the conductor itself if
     * its autostart is enabled.
     *
     * Binds only once: Android keeps the binding and reconnects it by itself when the service
     * restarts, and every further bind would add another binding.
     *
     * @param installedAppId The ID of the app to connect to
     */
    @Synchronized
    fun connect(installedAppId: String) {
        Log.d(logTag, "connect")
        if (this.boundAppId == installedAppId) return
        this.unbind()

        // Giving the intent a unique action ensures the HolochainService `onBind()` callback is
        // triggered.
        val packageName: String = this.context.packageName
        val intent = Intent("$packageName:$installedAppId")

        intent.putExtra("api", "app")
        intent.putExtra("installedAppId", installedAppId)
        intent.setComponent(this.serviceComponentName)
        if (this.context.bindService(intent, this.mConnection, Context.BIND_AUTO_CREATE or Context.BIND_ABOVE_CLIENT)) {
            this.boundAppId = installedAppId
        }
    }

    // Releases the binding, if any
    @Synchronized
    private fun unbind() {
        if (this.boundAppId == null) return
        this.boundAppId = null
        this.mService = null
        try {
            this.context.unbindService(this.mConnection)
        } catch (e: IllegalArgumentException) {
            Log.w(logTag, "Failed to unbind", e)
        }
    }

    // Replaces a binding that will never reconnect with a new one
    @Synchronized
    private fun rebind() {
        val installedAppId = this.boundAppId ?: return
        this.unbind()
        this.connect(installedAppId)
    }

    /**
     * Complete process to setup a Holochain app.
     *
     * This method will:
     * 1. Check if the app is installed
     * 2. If not installed, install it
     * 3. Optionally enable it
     * 4. Ensure there is an app websocket available for it
     *
     * If an app is already installed, it will not be enabled automatically. It is only enabled after
     * a successful install. The reasoning is that if an app is disabled after initial installation,
     *
     * @param installAppPayload The payload containing app installation data
     * @param enableAfterInstall Whether to enable the app after installation
     * @return AppAuthFfi object containing authentication and connection information
     * @throws HolochainServiceNotConnectedException if not connected to the service
     */
    suspend fun setupApp(
        installAppPayload: InstallAppPayloadFfi,
        enableAfterInstall: Boolean,
    ): AppAuthFfi {
        Log.d(logTag, "setupApp")
        if (this.mService == null) {
            throw HolochainServiceNotConnectedException()
        }

        var callbackDeferred = SetupAppCallbackDeferred()
        this.mService!!.setupApp(
            callbackDeferred,
            InstallAppPayloadFfiParcel(installAppPayload),
            enableAfterInstall,
        )

        return callbackDeferred.await()
    }

    /**
     * Connects to service, waits for connection to be ready, and sets up an app.
     *
     * Convenience method that combines connect(), waitForConnectReady(), and setupApp() into a single call.
     *
     * @param installAppPayload The payload containing app installation data
     * @param enableAfterInstall Whether to enable the app after installation
     * @return AppAuthFfi object containing authentication and connection information
     * @throws HolochainServiceNotConnectedException if not connected to the service, or its conductor is not running
     */
    suspend fun connectSetupApp(
        installAppPayload: InstallAppPayloadFfi,
        enableAfterInstall: Boolean,
    ): AppAuthFfi {
        this.connect(installAppPayload.installedAppId!!)

        if (!this.waitForConnectReady()) {
            throw HolochainServiceNotConnectedException()
        }

        if (!this.waitForServiceReady()) {
            throw HolochainServiceNotConnectedException()
        }
        return this.setupApp(installAppPayload, enableAfterInstall)
    }

    /**
     * Enables an installed Holochain app.
     *
     * @param installedAppId The ID of the app to enable
     * @return AppInfoFfi object with information about the enabled app
     * @throws HolochainServiceNotConnectedException if not connected to the service
     */
    suspend fun enableApp(installedAppId: String): AppInfoFfi {
        Log.d(logTag, "enableApp")
        if (this.mService == null) {
            throw HolochainServiceNotConnectedException()
        }

        var callbackDeferred = EnableAppCallbackDeferred()
        this.mService!!.enableApp(callbackDeferred)

        return callbackDeferred.await()
    }

    /**
     * Signs a zome call with the agent's private key.
     *
     * This is required for making authenticated calls to Holochain zome functions.
     *
     * @param args The unsigned zome call to sign
     * @return The signed zome call ready to be executed
     * @throws HolochainServiceNotConnectedException if not connected to the service
     */
    suspend fun signZomeCall(args: ZomeCallParamsFfi): ZomeCallParamsSignedFfi {
        Log.d(logTag, "signZomeCall")
        if (this.mService == null) {
            throw HolochainServiceNotConnectedException()
        }

        var callbackDeferred = SignZomeCallCallbackDeferred()
        this.mService!!.signZomeCall(callbackDeferred, ZomeCallParamsFfiParcel(args))

        return callbackDeferred.await()
    }

    /**
     * Imports a private key seed into the Lair keystore.
     *
     * @param seed 32-byte private key seed
     * @return AgentPubKey (raw bytes) of the imported key
     * @throws HolochainServiceNotConnectedException if not connected to the service
     */
    suspend fun importKeySeed(seed: ByteArray): ByteArray {
        Log.d(logTag, "importKeySeed")
        if (this.mService == null) {
            throw HolochainServiceNotConnectedException()
        }

        val callbackDeferred = ImportKeySeedCallbackDeferred()
        this.mService!!.importKeySeed(callbackDeferred, seed)

        return callbackDeferred.await()
    }

    /**
     * Checks if the Holochain runtime is ready to receive calls.
     *
     * @return true if connected and runtime is ready, false otherwise, including when the service just died
     */
    fun isReady(): Boolean =
        try {
            this.mService?.isReady() ?: false
        } catch (e: RemoteException) {
            false
        }

    /**
     * Polls until connected to the service, or the timeout has elapsed.
     *
     * Creating the service when it is not running takes longer than connecting to a running one.
     *
     * @param timeoutMs Maximum time to wait for connection in milliseconds (default: 5000ms)
     * @param intervalMs Time between connection checks in milliseconds (default: 50ms)
     */
    private suspend fun waitForConnectReady(
        timeoutMs: Long = 5000L,
        intervalMs: Long = 50L,
    ): Boolean {
        var elapsedMs = 0L
        while (elapsedMs <= timeoutMs) {
            Log.d(logTag, "waitForConnectReady " + elapsedMs)
            if (this.mService != null) return true

            delay(intervalMs)
            elapsedMs += intervalMs
        }
        return false
    }

    /**
     * Polls until the Holochain service runtime is ready, or the timeout has elapsed.
     *
     * This is necessary because the service may be connected (onBind returned) but the
     * Holochain conductor may not have finished starting yet.
     *
     * @param timeoutMs Maximum time to wait for service to be ready in milliseconds (default: 30000ms)
     * @param intervalMs Time between readiness checks in milliseconds (default: 100ms)
     * @return true if service became ready within timeout, false otherwise
     */
    suspend fun waitForServiceReady(
        timeoutMs: Long = 30000L,
        intervalMs: Long = 100L,
    ): Boolean {
        var elapsedMs = 0L
        while (elapsedMs <= timeoutMs) {
            Log.d(logTag, "waitForServiceReady " + elapsedMs)
            if (this.isReady()) return true

            delay(intervalMs)
            elapsedMs += intervalMs
        }
        return false
    }
}
