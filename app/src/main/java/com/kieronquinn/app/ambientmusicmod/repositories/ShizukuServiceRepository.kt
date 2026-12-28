package com.kieronquinn.app.ambientmusicmod.repositories

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import com.kieronquinn.app.ambientmusicmod.BuildConfig
import com.kieronquinn.app.ambientmusicmod.IShellProxy
import com.kieronquinn.app.ambientmusicmod.repositories.ShizukuServiceRepository.ShizukuServiceResponse
import com.kieronquinn.app.ambientmusicmod.repositories.ShizukuServiceRepository.ShizukuServiceResponse.FailureReason
import com.kieronquinn.app.ambientmusicmod.service.ShizukuService
import com.kieronquinn.app.ambientmusicmod.utils.extensions.suspendCancellableCoroutineWithTimeout
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

interface ShizukuServiceRepository {

    sealed class ShizukuServiceResponse<T> {
        data class Success<T>(val result: T): ShizukuServiceResponse<T>()
        data class Failed<T>(val reason: FailureReason): ShizukuServiceResponse<T>()

        enum class FailureReason {
            /**
             *  Shizuku is not bound, likely the user has not started it since rebooting
             */
            NO_BINDER,

            /**
             *  Permission to access Shizuku has not been granted
             */
            PERMISSION_DENIED,

            /**
             *  The service is not immediately available (only used in [runWithServiceIfAvailable])
             */
            NOT_AVAILABLE
        }

        /**
         *  Unwraps a result into either its value or null if it failed
         */
        fun unwrap(): T? {
            return (this as? Success)?.result
        }
    }

    val isReady: Flow<Boolean>
    suspend fun assertReady(): Boolean
    suspend fun <T> runWithService(block: (IShellProxy) -> T): ShizukuServiceResponse<T>
    fun <T> runWithServiceIfAvailable(block: (IShellProxy) -> T): ShizukuServiceResponse<T>
    fun disconnect()

}

class ShizukuServiceRepositoryImpl(
    private val settingsRepository: SettingsRepository,
    context: Context
): ShizukuServiceRepository {

    companion object {
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001
        private const val SHIZUKU_TIMEOUT = 2500L
        private const val SHIZUKU_PERMISSION_TIMEOUT = 15_000L
        private const val SHIZUKU_BIND_TIMEOUT = 5_000L
    }

    private enum class PermissionOutcome {
        GRANTED,
        DENIED,
        NOT_ATTACHED
    }

    private val shizukuComponent by lazy {
        ComponentName(context, ShizukuService::class.java)
    }

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(shizukuComponent).apply {
            daemon(false)
            debuggable(BuildConfig.DEBUG)
            version(BuildConfig.VERSION_CODE)
            processNameSuffix("shizuku")
        }
    }

    @Volatile private var serviceConnection: ServiceConnection? = null
    @Volatile private var service: IShellProxy? = null
    private val onCreateCalledForConnection = AtomicBoolean(false)
    private val serviceLock = Mutex()
    private val runLock = Mutex()
    private val scope = MainScope()

    private val onConnectionChange = MutableStateFlow(System.currentTimeMillis())

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        service = null
        serviceConnection = null
        onCreateCalledForConnection.set(false)
        onConnectionChange.value = System.currentTimeMillis()
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        onConnectionChange.value = System.currentTimeMillis()
    }

    init {
        try {
            Shizuku.addBinderDeadListener(binderDeadListener)
        } catch (_: Throwable) {
        }
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        } catch (_: Throwable) {
        }
    }

    override val isReady: Flow<Boolean> = onConnectionChange.map {
        assertReadyInternal(allowPermissionPrompt = false)
    }.distinctUntilChanged().onEach { ready ->
        if (ready && onCreateCalledForConnection.compareAndSet(false, true)) {
            callServiceOnCreate()
        }
    }.shareIn(scope, SharingStarted.Lazily, replay = 1)

    override suspend fun assertReady(): Boolean {
        return assertReadyInternal(allowPermissionPrompt = true)
    }

    private suspend fun assertReadyInternal(allowPermissionPrompt: Boolean): Boolean {
        val result = runWithServiceInternal(allowPermissionPrompt = allowPermissionPrompt) {
            it.ping()
        }
        return result is ShizukuServiceResponse.Success
    }

    override suspend fun <T> runWithService(
        block: (IShellProxy) -> T
    ): ShizukuServiceResponse<T> = runWithServiceInternal(allowPermissionPrompt = true, block = block)

    private suspend fun <T> runWithServiceInternal(
        allowPermissionPrompt: Boolean,
        block: (IShellProxy) -> T
    ): ShizukuServiceResponse<T> = runLock.withLock {
        service?.let {
            if (!it.safePing()) {
                //Service has disconnected or died
                service = null
                serviceConnection = null
                onCreateCalledForConnection.set(false)
                return@let
            }
            return@withLock invokeSafe(it, block)
        }
        if (awaitShizuku() != true) {
            return@withLock ShizukuServiceResponse.Failed(FailureReason.NO_BINDER)
        }
        when (checkOrRequestPermission(allowPermissionPrompt)) {
            PermissionOutcome.GRANTED -> {}
            PermissionOutcome.DENIED -> {
                return@withLock ShizukuServiceResponse.Failed(FailureReason.PERMISSION_DENIED)
            }
            PermissionOutcome.NOT_ATTACHED -> {
                return@withLock ShizukuServiceResponse.Failed(FailureReason.NO_BINDER)
            }
        }
        val bound = getService() ?: return@withLock ShizukuServiceResponse.Failed(FailureReason.NO_BINDER)
        return@withLock invokeSafe(bound, block)
    }

    private fun <T> invokeSafe(
        proxy: IShellProxy,
        block: (IShellProxy) -> T
    ): ShizukuServiceResponse<T> {
        return try {
            ShizukuServiceResponse.Success(block(proxy))
        } catch (_: RemoteException) {
            service = null
            serviceConnection = null
            onCreateCalledForConnection.set(false)
            ShizukuServiceResponse.Failed(FailureReason.NO_BINDER)
        } catch (_: IllegalStateException) {
            service = null
            serviceConnection = null
            onCreateCalledForConnection.set(false)
            ShizukuServiceResponse.Failed(FailureReason.NO_BINDER)
        }
    }

    override fun <T> runWithServiceIfAvailable(
        block: (IShellProxy) -> T
    ): ShizukuServiceResponse<T> {
        val current = service ?: return ShizukuServiceResponse.Failed(FailureReason.NOT_AVAILABLE)
        if (!current.safePing()) {
            service = null
            serviceConnection = null
            onCreateCalledForConnection.set(false)
            return ShizukuServiceResponse.Failed(FailureReason.NOT_AVAILABLE)
        }
        return invokeSafe(current, block)
    }

    override fun disconnect() {
        val connection = serviceConnection
        serviceConnection = null
        service = null
        onCreateCalledForConnection.set(false)
        connection?.let {
            try {
                if (safePingBinder()) {
                    Shizuku.unbindUserService(userServiceArgs, it, true)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun safePingBinder(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun awaitShizuku() = suspendCancellableCoroutineWithTimeout<Boolean>(SHIZUKU_TIMEOUT) { cont ->
        val hasResumed = AtomicBoolean(false)
        if (safePingBinder()) {
            if (hasResumed.compareAndSet(false, true)) {
                cont.resume(true) //Already connected
            }
            return@suspendCancellableCoroutineWithTimeout
        }
        val listener = object : Shizuku.OnBinderReceivedListener {
            override fun onBinderReceived() {
                try {
                    Shizuku.removeBinderReceivedListener(this)
                } catch (_: Throwable) {
                }
                if (hasResumed.compareAndSet(false, true)) {
                    cont.resume(true)
                }
            }
        }
        try {
            Shizuku.addBinderReceivedListener(listener)
        } catch (_: Throwable) {
            if (hasResumed.compareAndSet(false, true)) {
                cont.resume(false)
            }
            return@suspendCancellableCoroutineWithTimeout
        }
        cont.invokeOnCancellation {
            try {
                Shizuku.removeBinderReceivedListener(listener)
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun checkOrRequestPermission(allowPrompt: Boolean): PermissionOutcome {
        val permission = try {
            Shizuku.checkSelfPermission()
        } catch (_: IllegalStateException) {
            return PermissionOutcome.NOT_ATTACHED
        } catch (_: Throwable) {
            return PermissionOutcome.NOT_ATTACHED
        }
        if (permission == PackageManager.PERMISSION_GRANTED) {
            return PermissionOutcome.GRANTED
        }
        if (!allowPrompt) {
            return PermissionOutcome.DENIED
        }
        val granted = suspendCancellableCoroutineWithTimeout<Boolean>(SHIZUKU_PERMISSION_TIMEOUT) { cont ->
            val hasResumed = AtomicBoolean(false)
            val listener = object : Shizuku.OnRequestPermissionResultListener {
                override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                    if (requestCode != SHIZUKU_PERMISSION_REQUEST_CODE) return
                    try {
                        Shizuku.removeRequestPermissionResultListener(this)
                    } catch (_: Throwable) {
                    }
                    if (hasResumed.compareAndSet(false, true)) {
                        cont.resume(grantResult == PackageManager.PERMISSION_GRANTED)
                    }
                }
            }
            try {
                Shizuku.addRequestPermissionResultListener(listener)
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            } catch (_: Throwable) {
                try {
                    Shizuku.removeRequestPermissionResultListener(listener)
                } catch (_: Throwable) {
                }
                if (hasResumed.compareAndSet(false, true)) {
                    cont.resume(false)
                }
                return@suspendCancellableCoroutineWithTimeout
            }
            cont.invokeOnCancellation {
                try {
                    Shizuku.removeRequestPermissionResultListener(listener)
                } catch (_: Throwable) {
                }
            }
        }
        return if (granted == true) PermissionOutcome.GRANTED else PermissionOutcome.DENIED
    }

    private suspend fun getService(): IShellProxy? = serviceLock.withLock {
        suspendCancellableCoroutineWithTimeout<IShellProxy?>(SHIZUKU_BIND_TIMEOUT) { cont ->
            val hasResumed = AtomicBoolean(false)
            val connection = object : ServiceConnection {
                override fun onServiceConnected(component: ComponentName, binder: IBinder) {
                    serviceConnection = this
                    val proxy = IShellProxy.Stub.asInterface(binder)
                    service = proxy
                    scope.launch {
                        onConnectionChange.emit(System.currentTimeMillis())
                    }
                    if (hasResumed.compareAndSet(false, true)) {
                        cont.resume(proxy)
                    }
                }

                override fun onServiceDisconnected(component: ComponentName) {
                    serviceConnection = null
                    service = null
                    onCreateCalledForConnection.set(false)
                    scope.launch {
                        onConnectionChange.emit(System.currentTimeMillis())
                    }
                }

                override fun onBindingDied(component: ComponentName) {
                    onServiceDisconnected(component)
                }

                override fun onNullBinding(component: ComponentName) {
                    serviceConnection = null
                    service = null
                    onCreateCalledForConnection.set(false)
                    if (hasResumed.compareAndSet(false, true)) {
                        cont.resume(null)
                    }
                }
            }
            try {
                Shizuku.bindUserService(userServiceArgs, connection)
            } catch (_: Throwable) {
                if (hasResumed.compareAndSet(false, true)) {
                    cont.resume(null)
                }
            }
        }
    }

    private fun IShellProxy.safePing(): Boolean {
        return try {
            ping()
        } catch (_: RemoteException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    private suspend fun callServiceOnCreate() {
        //Notifications + Accessibility only became an issue on 13+
        val shouldSetPermissions = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val config = if (shouldSetPermissions) {
            ShizukuService.createConfigBundle(
                !settingsRepository.hasSetNotificationPermission.get(),
                !settingsRepository.hasSetAccessibilityPermission.get()
            )
        } else Bundle.EMPTY
        val result = runWithService {
            it.onCreate(config)
        }
        if (result is ShizukuServiceResponse.Success && shouldSetPermissions) {
            settingsRepository.hasSetAccessibilityPermission.set(true)
            settingsRepository.hasSetNotificationPermission.set(true)
        }
    }

}