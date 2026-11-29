package com.donseba.kangonav

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process

/** Which firmware rights the launcher has (shown in Settings, used by Cleanup). */
object SystemRights {
    /** The "system" version, installed on firmware with the matching key: runs as the system user. */
    fun isSystemUser() = Process.myUid() == Process.SYSTEM_UID

    /**
     * Signed with the same key as the firmware (either version): only then does Android grant this
     * signature permission, which Cleanup uses to switch other apps off without root.
     */
    fun hasSystemRights(context: Context) =
        context.checkCallingOrSelfPermission("android.permission.CHANGE_COMPONENT_ENABLED_STATE") ==
            PackageManager.PERMISSION_GRANTED
}
