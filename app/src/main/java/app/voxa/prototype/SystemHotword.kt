package app.voxa.prototype

import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

data class SystemHotwordStatus(
    val supported: Boolean,
    val holdsAssistantRole: Boolean,
    val hasHotwordPermission: Boolean,
    val reason: String
)

/**
 * Checks whether Android's system-managed hotword path (user-selected Assistant role +
 * privileged CAPTURE_AUDIO_HOTWORD / VoiceInteractionService enrollment) is available
 * for the custom phrase "Hey Voxa". Voxa never opens an idle microphone stream when
 * system-managed hotword is unavailable.
 */
object SystemHotword {
    private const val PERM_CAPTURE_AUDIO_HOTWORD = "android.permission.CAPTURE_AUDIO_HOTWORD"

    fun status(context: Context): SystemHotwordStatus {
        val holdsRole = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val rm = context.getSystemService(RoleManager::class.java)
                rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)
            }.getOrDefault(false)
        } else {
            false
        }
        val hasHotwordPerm = ContextCompat.checkSelfPermission(context, PERM_CAPTURE_AUDIO_HOTWORD) ==
            PackageManager.PERMISSION_GRANTED
        val supported = holdsRole && hasHotwordPerm
        val reason = when {
            supported -> "System-managed “Hey Voxa” hotword is available."
            !hasHotwordPerm -> "System-managed “Hey Voxa” requires privileged OEM hotword permission (CAPTURE_AUDIO_HOTWORD), which is unavailable on this device. Typed input remains available."
            else -> "Voxa must hold the system Assistant role for system-managed hotword. Typed input remains available."
        }
        return SystemHotwordStatus(supported, holdsRole, hasHotwordPerm, reason)
    }
}
