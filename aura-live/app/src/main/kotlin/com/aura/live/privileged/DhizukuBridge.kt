package com.aura.live.privileged

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.RemoteException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Independent raw-Binder client for Dhizuku's documented API protocol.
 *
 * No Dhizuku source or AIDL file is included in MAX. The wire layout is
 * implemented directly from the public interface facts of the MIT-licensed
 * Dhizuku-API project. The bridge is deliberately narrow:
 *  - detect the active Device Owner / Profile Owner,
 *  - fetch Dhizuku's server binder through its provider,
 *  - read server version and API permission state,
 *  - request Dhizuku's API permission in Dhizuku's own UI,
 *  - bind MAX's tiny owner service and ask it to grant MAX's own runtime
 *    permissions.
 *
 * MAX never asks Dhizuku to run shell commands, change other apps, lock the
 * device, wipe data, or alter ownership.
 */
object DhizukuBridge {

    private const val OFFICIAL_PACKAGE = "com.rosan.dhizuku"
    private const val IDHIZUKU_DESCRIPTOR = "com.rosan.dhizuku.aidl.IDhizuku"
    private const val CLIENT_DESCRIPTOR = "com.rosan.dhizuku.aidl.IDhizukuClient"
    private const val CONNECTION_DESCRIPTOR =
        "com.rosan.dhizuku.aidl.IDhizukuUserServiceConnection"
    private const val LISTENER_DESCRIPTOR =
        "com.rosan.dhizuku.aidl.IDhizukuRequestPermissionListener"
    private const val CLIENT_VERSION_CODE = 15

    private val TX_GET_VERSION_CODE = IBinder.FIRST_CALL_TRANSACTION + 0
    private val TX_GET_VERSION_NAME = IBinder.FIRST_CALL_TRANSACTION + 1
    private val TX_IS_PERMISSION_GRANTED = IBinder.FIRST_CALL_TRANSACTION + 2
    private val TX_BIND_USER_SERVICE = IBinder.FIRST_CALL_TRANSACTION + 12
    private val TX_UNBIND_USER_SERVICE_BY_CONNECTION = IBinder.FIRST_CALL_TRANSACTION + 14
    private val TX_CONNECTION_CONNECTED = IBinder.FIRST_CALL_TRANSACTION + 0
    private val TX_CONNECTION_DIED = IBinder.FIRST_CALL_TRANSACTION + 1
    private val TX_CONNECTION_FAILED = IBinder.FIRST_CALL_TRANSACTION + 2
    private val TX_LISTENER_RESULT = IBinder.FIRST_CALL_TRANSACTION + 0

    data class OwnerInfo(
        val packageName: String,
        val admin: ComponentName,
        val isDeviceOwner: Boolean,
        val isProfileOwner: Boolean
    )

    data class Status(
        val owner: OwnerInfo?,
        val dhizukuInstalled: Boolean,
        val connected: Boolean,
        val permissionGranted: Boolean,
        val serverVersionCode: Int?,
        val serverVersionName: String?,
        val error: String?
    )

    val permissionTokens: List<Pair<String, String>> = listOf(
        "notifications" to "android.permission.POST_NOTIFICATIONS",
        "microphone" to "android.permission.RECORD_AUDIO",
        "fine_location" to "android.permission.ACCESS_FINE_LOCATION",
        "coarse_location" to "android.permission.ACCESS_COARSE_LOCATION",
        "contacts" to "android.permission.READ_CONTACTS"
    )

    fun permissionFromToken(token: String): String? =
        permissionTokens.firstOrNull { it.first == token.trim().lowercase(Locale.US) }?.second

    fun tokenForPermission(permission: String): String =
        permissionTokens.firstOrNull { it.second == permission }?.first ?: permission

    fun findOwner(context: Context): OwnerInfo? {
        val dpm = context.applicationContext
            .getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return null
        val admins = runCatching { dpm.activeAdmins }.getOrNull() ?: return null
        var profile: OwnerInfo? = null
        for (admin in admins) {
            val pkg = admin.packageName ?: continue
            val device = runCatching { dpm.isDeviceOwnerApp(pkg) }.getOrDefault(false)
            val profileOwner = runCatching { dpm.isProfileOwnerApp(pkg) }.getOrDefault(false)
            if (device) {
                return OwnerInfo(pkg, admin, isDeviceOwner = true, isProfileOwner = profileOwner)
            }
            if (profileOwner && profile == null) {
                profile = OwnerInfo(pkg, admin, isDeviceOwner = false, isProfileOwner = true)
            }
        }
        return profile
    }

    fun isDhizukuInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(OFFICIAL_PACKAGE, 0)
        true
    }.getOrDefault(false)

    private fun providerAuthority(packageName: String): String =
        if (packageName == OFFICIAL_PACKAGE) "$OFFICIAL_PACKAGE.server.provider"
        else "$packageName.dhizuku_server.provider"

    private fun requestAction(packageName: String): String =
        if (packageName == OFFICIAL_PACKAGE) "$OFFICIAL_PACKAGE.action.request.permission"
        else "$packageName.action.REQUEST_DHIZUKU_PERMISSION"

    // ------------------------------------------------------------- raw binders

    private val clientBinder: IBinder = object : Binder() {
        init {
            attachInterface(null, CLIENT_DESCRIPTOR)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == IBinder.FIRST_CALL_TRANSACTION + 0) {
                data.enforceInterface(CLIENT_DESCRIPTOR)
                if (reply != null) {
                    reply.writeNoException()
                    reply.writeInt(CLIENT_VERSION_CODE)
                }
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val lock = Any()
    private val bindLock = Any()
    private var serverBinder: IBinder? = null
    private var serverOwnerPackage: String? = null
    private var userServiceBinder: IBinder? = null
    private var bindWaiter: BindWaiter? = null
    private var pendingPermissionListener: IBinder? = null

    private class BindWaiter {
        val latch = CountDownLatch(1)
        var failure: String? = null
    }

    private val connectionBinder: IBinder = object : Binder() {
        init {
            attachInterface(null, CONNECTION_DESCRIPTOR)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                TX_CONNECTION_CONNECTED -> {
                    data.enforceInterface(CONNECTION_DESCRIPTOR)
                    if (data.readInt() != 0) Bundle.CREATOR.createFromParcel(data)
                    val service = data.readStrongBinder()
                    synchronized(lock) {
                        if (service != null && service.isBinderAlive) {
                            userServiceBinder = service
                        }
                        val waiter = bindWaiter
                        if (waiter != null) {
                            bindWaiter = null
                            if (service == null || !service.isBinderAlive) {
                                waiter.failure = "Dhizuku returned an empty owner service"
                            }
                            waiter.latch.countDown()
                        }
                    }
                    return true
                }
                TX_CONNECTION_DIED -> {
                    data.enforceInterface(CONNECTION_DESCRIPTOR)
                    if (data.readInt() != 0) Bundle.CREATOR.createFromParcel(data)
                    synchronized(lock) {
                        userServiceBinder = null
                        val waiter = bindWaiter
                        if (waiter != null) {
                            bindWaiter = null
                            waiter.failure = "Dhizuku owner service died"
                            waiter.latch.countDown()
                        }
                    }
                    return true
                }
                TX_CONNECTION_FAILED -> {
                    data.enforceInterface(CONNECTION_DESCRIPTOR)
                    if (data.readInt() != 0) Bundle.CREATOR.createFromParcel(data)
                    val reason = data.readInt()
                    val message = when (reason) {
                        1 -> "Dhizuku timed out starting MAX owner service"
                        2 -> "Dhizuku could not start MAX owner service"
                        3 -> "Dhizuku owner service died"
                        4 -> "Dhizuku server died"
                        5 -> "Dhizuku rejected the request; check MAX's API permission"
                        else -> "Dhizuku owner service failed ($reason)"
                    }
                    synchronized(lock) {
                        userServiceBinder = null
                        val waiter = bindWaiter
                        if (waiter != null) {
                            bindWaiter = null
                            waiter.failure = message
                            waiter.latch.countDown()
                        }
                    }
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private fun connectServerLocked(context: Context, force: Boolean): IBinder? {
        val owner = findOwner(context)
        if (owner != null) {
            val cached = serverBinder
            if (!force && cached != null && cached.isBinderAlive &&
                serverOwnerPackage == owner.packageName
            ) {
                return cached
            }
        } else {
            synchronized(lock) {
                serverBinder = null
                serverOwnerPackage = null
                userServiceBinder = null
            }
            return null
        }

        synchronized(lock) {
            if (serverOwnerPackage != null && serverOwnerPackage != owner.packageName) {
                serverBinder = null
                userServiceBinder = null
            }
            if (force) {
                serverBinder = null
                userServiceBinder = null
            }
        }

        val authority = providerAuthority(owner.packageName)
        val extras = Bundle().apply { putBinder("client", clientBinder) }
        val result = runCatching {
            context.contentResolver.call(
                Uri.parse("content://$authority"),
                "client",
                null,
                extras
            )
        }.getOrNull()
        val binder = result?.getBinder("dhizuku_binder") ?: return null
        runCatching {
            binder.linkToDeath({
                synchronized(lock) {
                    if (serverBinder === binder) {
                        serverBinder = null
                        serverOwnerPackage = null
                        userServiceBinder = null
                    }
                }
            }, 0)
        }
        synchronized(lock) {
            serverBinder = binder
            serverOwnerPackage = owner.packageName
        }
        return binder
    }

    fun connectServer(context: Context, force: Boolean = false): IBinder? {
        val owner = findOwner(context) ?: return null
        val cached = synchronized(lock) {
            val current = serverBinder
            if (!force && current != null && current.isBinderAlive &&
                serverOwnerPackage == owner.packageName
            ) current else null
        }
        if (cached != null) return cached
        return synchronized(lock) { connectServerLocked(context, force) }
    }

    private fun callInt(
        binder: IBinder,
        descriptor: String,
        code: Int,
        write: ((Parcel) -> Unit)? = null
    ): Int {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor)
            write?.invoke(data)
            if (!binder.transact(code, data, reply, 0)) {
                throw RemoteException("Binder transaction $code was not handled")
            }
            reply.readException()
            return reply.readInt()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun callString(
        binder: IBinder,
        descriptor: String,
        code: Int,
        write: ((Parcel) -> Unit)? = null
    ): String? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor)
            write?.invoke(data)
            if (!binder.transact(code, data, reply, 0)) {
                throw RemoteException("Binder transaction $code was not handled")
            }
            reply.readException()
            return reply.readString()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun callVoid(
        binder: IBinder,
        descriptor: String,
        code: Int,
        write: ((Parcel) -> Unit)? = null
    ) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor)
            write?.invoke(data)
            if (!binder.transact(code, data, reply, 0)) {
                throw RemoteException("Binder transaction $code was not handled")
            }
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun versionCodeOn(binder: IBinder): Int =
        callInt(binder, IDHIZUKU_DESCRIPTOR, TX_GET_VERSION_CODE)

    private fun versionNameOn(binder: IBinder): String? =
        callString(binder, IDHIZUKU_DESCRIPTOR, TX_GET_VERSION_NAME)

    private fun permissionGrantedOn(binder: IBinder): Boolean =
        callInt(binder, IDHIZUKU_DESCRIPTOR, TX_IS_PERMISSION_GRANTED) != 0

    fun isPermissionGranted(context: Context): Boolean {
        val binder = connectServer(context) ?: return false
        return runCatching { permissionGrantedOn(binder) }.getOrDefault(false)
    }

    fun status(context: Context): Status {
        val owner = findOwner(context)
        val installed = isDhizukuInstalled(context)
        if (owner == null) {
            return Status(
                owner = null,
                dhizukuInstalled = installed,
                connected = false,
                permissionGranted = false,
                serverVersionCode = null,
                serverVersionName = null,
                error = "No active Device Owner or Profile Owner admin was found."
            )
        }
        val binder = connectServer(context)
        if (binder == null) {
            return Status(
                owner = owner,
                dhizukuInstalled = installed,
                connected = false,
                permissionGranted = false,
                serverVersionCode = null,
                serverVersionName = null,
                error = "Dhizuku's server provider did not return a binder. " +
                    "Dhizuku must be installed and activated as the Device Owner or Profile Owner, " +
                    "or the owner app is not Dhizuku."
            )
        }
        val versionCode = runCatching { versionCodeOn(binder) }.getOrNull()
        val versionName = runCatching { versionNameOn(binder) }.getOrNull()
        val granted = runCatching { permissionGrantedOn(binder) }.getOrDefault(false)
        val error = if (versionCode == null) {
            "Dhizuku's server binder did not answer the version query."
        } else null
        return Status(
            owner = owner,
            dhizukuInstalled = installed,
            connected = true,
            permissionGranted = granted,
            serverVersionCode = versionCode,
            serverVersionName = versionName,
            error = error
        )
    }

    fun statusText(context: Context): String {
        val status = status(context)
        val owner = status.owner
        val ownerLine = when {
            owner == null -> "none"
            owner.isDeviceOwner -> "${owner.packageName} (Device Owner)"
            owner.isProfileOwner -> "${owner.packageName} (Profile Owner)"
            else -> owner.packageName
        }
        val localPermissions = permissionTokens.joinToString(", ") { (_, permission) ->
            val label = tokenForPermission(permission)
            "$label ${if (context.checkSelfPermission(permission) ==
                PackageManager.PERMISSION_GRANTED
            ) "granted" else "not granted"}"
        }
        return buildString {
            append("Device Owner / Profile Owner: ").append(ownerLine).append('\n')
            append("Dhizuku installed: ").append(if (status.dhizukuInstalled) "yes" else "no")
            append('\n')
            append("Dhizuku server reachable: ").append(if (status.connected) "yes" else "no")
            append('\n')
            append("MAX Dhizuku API permission: ")
            append(if (status.permissionGranted) "granted" else "not granted")
            append('\n')
            append("Dhizuku server API: ")
            if (status.connected && status.serverVersionCode != null) {
                append(status.serverVersionName ?: "unknown name")
                append(" (code ").append(status.serverVersionCode).append(')')
            } else {
                append("unavailable")
            }
            append('\n')
            append("MAX own runtime permissions: ").append(localPermissions)
            if (!status.error.isNullOrBlank()) {
                append('\n').append("Detail: ").append(status.error)
            }
        }
    }

    // ------------------------------------------------------- owner service

    private fun serviceBundle(): Bundle = Bundle().apply {
        putParcelable(
            "component",
            ComponentName(MaxOwnerProtocol.TARGET_PACKAGE, MaxOwnerService::class.java.name)
        )
    }

    fun connectUserService(
        context: Context,
        timeoutMs: Long = 12_000L,
        force: Boolean = false
    ): Pair<IBinder?, String> = synchronized(bindLock) block@ {
        val owner = findOwner(context)
            ?: return@block null to "No active Device Owner or Profile Owner admin was found."
        val binder = connectServer(context, force)
            ?: return@block null to "Dhizuku's server provider is not reachable."
        val granted = runCatching { permissionGrantedOn(binder) }.getOrDefault(false)
        if (!granted) {
            return@block null to
                "MAX is not approved in Dhizuku yet. Open the Dhizuku permission prompt first."
        }
        val cachedService = synchronized(lock) {
            if (force) userServiceBinder = null
            val cached = userServiceBinder
            if (cached != null && cached.isBinderAlive) {
                cached
            } else {
                userServiceBinder = null
                null
            }
        }
        if (cachedService != null) {
            return@block cachedService to "Connected to Dhizuku owner service"
        }
        val waiter = BindWaiter()
        synchronized(lock) { bindWaiter = waiter }
        try {
            callVoid(binder, IDHIZUKU_DESCRIPTOR, TX_BIND_USER_SERVICE) { data ->
                data.writeStrongBinder(connectionBinder)
                data.writeInt(1)
                serviceBundle().writeToParcel(data, 0)
            }
        } catch (error: Exception) {
            synchronized(lock) { if (bindWaiter === waiter) bindWaiter = null }
            return@block null to
                "Dhizuku refused to bind MAX's owner service: ${error.message ?: "rejected"}"
        }
        val finished = waiter.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        val connected = synchronized(lock) {
            if (bindWaiter === waiter) bindWaiter = null
            val service = userServiceBinder
            if (service != null && service.isBinderAlive) service else null
        }
        if (connected != null) {
            return@block connected to "Connected to Dhizuku owner service"
        }
        val reason = waiter.failure ?: if (!finished) {
            "Timed out waiting for Dhizuku's owner service"
        } else {
            "Dhizuku did not return MAX's owner service"
        }
        null to reason
    }

    private fun ownerOp(service: IBinder, code: Int, slot: Int? = null): Pair<Boolean, String> {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(MaxOwnerProtocol.DESCRIPTOR)
            if (slot != null) data.writeInt(slot)
            if (!service.transact(code, data, reply, 0)) {
                false to "Dhizuku owner service did not answer"
            } else {
                reply.readException()
                val ok = reply.readInt() == 1
                ok to reply.readString().orEmpty()
            }
        } catch (error: Exception) {
            false to (error.message ?: "Dhizuku owner service call failed")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun grantPermission(context: Context, token: String): Pair<String, Boolean> {
        val permission = permissionFromToken(token)
            ?: return "Allowed permission names are: notifications, microphone, fine_location, " +
                "coarse_location, contacts." to false
        val slot = MaxOwnerProtocol.ALLOWED_PERMISSIONS.indexOf(permission)
        if (slot < 0) return "That permission is not in MAX's allowlist." to false
        if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            return "$permission is already granted to MAX." to true
        }
        val (service, connectMessage) = connectUserService(context)
        if (service == null) {
            return "Could not grant $permission: $connectMessage" to false
        }
        val (ok, message) = ownerOp(service, MaxOwnerProtocol.OP_GRANT, slot)
        if (ok) {
            val visible = context.checkSelfPermission(permission) ==
                PackageManager.PERMISSION_GRANTED
            return buildString {
                append("$permission granted to MAX through Dhizuku.")
                if (!visible) append(" Android may take a moment to show the new state.")
                if (message.isNotBlank()) append(" ").append(message).append('.')
            } to true
        }
        synchronized(lock) {
            if (userServiceBinder === service) userServiceBinder = null
        }
        return "Could not grant $permission: ${message.ifBlank { "Dhizuku owner service refused" }}" to
            false
    }

    /** Shared entry point for background-safe device_owner voice actions. */
    fun performAction(
        context: Context,
        action: String,
        permission: String
    ): Pair<String, Boolean> = when (action.trim().lowercase(Locale.US)) {
        "connect" -> {
            val (service, message) = connectUserService(context)
            message to (service != null)
        }
        "grant_permission" -> grantPermission(context, permission)
        "request_permission" ->
            "MAX must be visible to show Dhizuku's permission prompt. Open MAX and try again." to
                false
        else -> "Unknown device_owner action. Use request_permission, connect, or " +
            "grant_permission." to false
    }

    /**
     * Opens Dhizuku's own permission prompt. Dhizuku shows the app name and
     * asks the user to allow API access; MAX never grants itself that access.
     */
    fun requestPermission(activity: Activity, onResult: (Boolean) -> Unit): Pair<String, Boolean> {
        val owner = findOwner(activity)
        if (owner == null) {
            onResult(false)
            return "No active Device Owner or Profile Owner admin was found. Activate Dhizuku first." to
                false
        }
        val main = Handler(Looper.getMainLooper())
        val finished = AtomicBoolean(false)
        lateinit var finish: (Boolean) -> Unit
        val listener = object : Binder() {
            init {
                attachInterface(null, LISTENER_DESCRIPTOR)
            }

            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == TX_LISTENER_RESULT) {
                    data.enforceInterface(LISTENER_DESCRIPTOR)
                    finish(data.readInt() == PackageManager.PERMISSION_GRANTED)
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        finish = { granted ->
            if (finished.compareAndSet(false, true)) {
                synchronized(lock) {
                    if (pendingPermissionListener === listener) {
                        pendingPermissionListener = null
                    }
                }
                main.post { onResult(granted) }
            }
        }
        synchronized(lock) { pendingPermissionListener = listener }
        val timeout = Runnable { finish(false) }
        main.postDelayed(timeout, 15_000L)

        val bundle = Bundle().apply {
            putInt("uid", Process.myUid())
            putBinder("request_permission_binder", listener)
        }
        val intent = Intent(requestAction(owner.packageName))
            .setPackage(owner.packageName)
            .putExtras(bundle)
            .putExtra("bundle", bundle)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            activity.startActivity(intent)
            "Opened Dhizuku's permission prompt. Approve MAX in the Dhizuku dialog, then check status." to
                true
        } catch (error: ActivityNotFoundException) {
            main.removeCallbacks(timeout)
            finish(false)
            "Dhizuku's permission prompt activity was not found." to false
        } catch (error: Exception) {
            main.removeCallbacks(timeout)
            finish(false)
            "Could not open Dhizuku's permission prompt: ${error.message ?: "start failed"}" to false
        }
    }
}
