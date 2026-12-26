package com.aura.live.privileged

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Binder
import android.os.Parcel
import android.os.Process

/**
 * Shared, dependency-free constants between MAX's client bridge and the
 * owner-side service class that Dhizuku loads into its own process.
 */
object MaxOwnerProtocol {
    const val DESCRIPTOR = "com.aura.live.privileged.MaxOwnerService"
    const val TARGET_PACKAGE = "com.aura.live"
    const val OP_STATUS = 100
    const val OP_GRANT = 101
    val ALLOWED_PERMISSIONS: List<String> = listOf(
        "android.permission.POST_NOTIFICATIONS",
        "android.permission.RECORD_AUDIO",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.READ_CONTACTS"
    )
}

/**
 * Runs inside Dhizuku's device-owner process after MAX explicitly binds it.
 *
 * It exposes two tiny operations and nothing else:
 *  - report the active owner admin,
 *  - grant one of MAX's own hard-coded runtime permissions to com.aura.live.
 *
 * It never accepts a package name from the caller, never touches other apps,
 * never changes device policies, lock task mode, users, or ownership.
 */
class MaxOwnerService(context: Context) : Binder() {

    private val safeContext: Context = runCatching { context.applicationContext ?: context }
        .getOrDefault(context)
    private val dpm: DevicePolicyManager? = runCatching {
        safeContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
    }.getOrNull()
    private val allowedUid: Int = runCatching {
        safeContext.packageManager.getPackageUid(MaxOwnerProtocol.TARGET_PACKAGE, 0)
    }.getOrDefault(-1)

    init {
        attachInterface(null, MaxOwnerProtocol.DESCRIPTOR)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        // Dhizuku's UserService sends lifecycle calls at FIRST_CALL_TRANSACTION+1
        // (code 2) and +2 (code 3). Answer them without doing any work.
        if (code == 1 || code == 2 || code == 3) return true

        if (code == MaxOwnerProtocol.OP_STATUS || code == MaxOwnerProtocol.OP_GRANT) {
            data.enforceInterface(MaxOwnerProtocol.DESCRIPTOR)
            if (reply == null) return true
            if (!callerAllowed()) {
                reply.writeNoException()
                reply.writeInt(0)
                reply.writeString("Caller is not MAX")
                return true
            }
            if (code == MaxOwnerProtocol.OP_STATUS) {
                val admin = ownerAdmin()
                reply.writeNoException()
                if (admin == null) {
                    reply.writeInt(0)
                    reply.writeString("No active Device Owner or Profile Owner admin")
                } else {
                    reply.writeInt(1)
                    reply.writeString(
                        (if (admin.second) "Device Owner" else "Profile Owner") +
                            ": ${admin.first.packageName}"
                    )
                }
            } else {
                val slot = data.readInt()
                val permission = MaxOwnerProtocol.ALLOWED_PERMISSIONS.getOrNull(slot)
                if (permission == null) {
                    reply.writeNoException()
                    reply.writeInt(0)
                    reply.writeString("Permission is not in MAX's allowlist")
                } else {
                    grant(permission, reply)
                }
            }
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun callerAllowed(): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid() || (allowedUid > 0 && uid == allowedUid)) return true
        val packages = runCatching {
            safeContext.packageManager.getPackagesForUid(uid)
        }.getOrNull()
        return packages?.contains(MaxOwnerProtocol.TARGET_PACKAGE) == true
    }

    private fun ownerAdmin(): Pair<ComponentName, Boolean>? {
        val manager = dpm ?: return null
        val admins = runCatching { manager.activeAdmins }.getOrNull() ?: return null
        var profile: ComponentName? = null
        for (admin in admins) {
            val pkg = admin.packageName ?: continue
            if (runCatching { manager.isDeviceOwnerApp(pkg) }.getOrDefault(false)) {
                return admin to true
            }
            if (runCatching { manager.isProfileOwnerApp(pkg) }.getOrDefault(false)) {
                profile = admin
            }
        }
        return profile?.let { it to false }
    }

    private fun grant(permission: String, reply: Parcel) {
        val manager = dpm
        if (manager == null) {
            reply.writeNoException()
            reply.writeInt(0)
            reply.writeString("Device policy service is unavailable in the owner process")
            return
        }
        val admin = ownerAdmin()
        if (admin == null) {
            reply.writeNoException()
            reply.writeInt(0)
            reply.writeString("No active Device Owner or Profile Owner admin")
            return
        }
        val result = runCatching {
            manager.setPermissionGrantState(
                admin.first,
                MaxOwnerProtocol.TARGET_PACKAGE,
                permission,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
            )
        }
        reply.writeNoException()
        result.fold(
            onSuccess = { granted ->
                if (granted) {
                    reply.writeInt(1)
                    reply.writeString("Granted $permission to ${MaxOwnerProtocol.TARGET_PACKAGE}")
                } else {
                    reply.writeInt(0)
                    reply.writeString("Android refused to grant $permission")
                }
            },
            onFailure = { error ->
                reply.writeInt(0)
                reply.writeString(error.message ?: "Policy call failed")
            }
        )
    }
}
