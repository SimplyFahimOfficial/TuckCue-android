package dev.tuckcue.app.security

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * A lock on the screens. It does not encrypt anything: the database key is not bound to
 * authentication, so reminders and file reading keep working while the app is locked.
 */
class AppLock(private val context: Context, private val now: () -> Long = SystemClock::elapsedRealtime) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var enabled by mutableStateOf(prefs.getBoolean(ENABLED, false))
        private set

    /** How long the app may be in the background before it locks again. */
    var graceMillis by mutableStateOf(prefs.getLong(GRACE, 30_000))
        private set

    private var unlocked by mutableStateOf(false)
    private var leftAt: Long? = null

    /** Also true once the grace period has run out, before any screen has come back to notice. */
    val locked: Boolean get() = enabled && (!unlocked || expired(leftAt, now(), graceMillis))

    /** Lets the app hide what is already on screen when the lock is turned on. */
    var onEnabled: () -> Unit = {}

    fun set(enabled: Boolean, grace: Long = graceMillis) {
        val turnedOn = enabled && !this.enabled
        this.enabled = enabled
        graceMillis = grace
        // Turning it on happens after authenticating, so this session stays open.
        unlocked = true
        prefs.edit().putBoolean(ENABLED, enabled).putLong(GRACE, grace).apply()
        if (turnedOn) onEnabled()
    }

    fun unlock() {
        unlocked = true
        leftAt = null
    }

    /** Call when the last screen goes to the background. */
    fun background() {
        leftAt = now()
    }

    /** Call when a screen comes back. */
    fun foreground() {
        if (expired(leftAt, now(), graceMillis)) unlocked = false
        leftAt = null
    }

    /** True if the phone has a PIN, pattern, password or enrolled biometric to check against. */
    fun deviceSecure(): Boolean = context.getSystemService(KeyguardManager::class.java).isDeviceSecure

    /**
     * Asks for a biometric or the screen-lock credential. Android 9 cannot offer both in one prompt,
     * so there [fallback] receives the system's credential screen to launch.
     */
    fun authenticate(activity: Activity, title: String, fallback: (Intent) -> Unit, onSuccess: () -> Unit) {
        @Suppress("DEPRECATION")
        fun credentialScreen() {
            context.getSystemService(KeyguardManager::class.java).createConfirmDeviceCredentialIntent(title, null)?.let(fallback)
        }
        val builder = BiometricPrompt.Builder(activity).setTitle(title)
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL,
            )
        } else if (Build.VERSION.SDK_INT == 29) {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        } else {
            builder.setNegativeButton("Use screen lock", activity.mainExecutor) { _, _ -> credentialScreen() }
        }
        builder.build().authenticate(
            CancellationSignal(),
            activity.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onSuccess()

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    // Android 9 reports no sensor or no enrolment as an error: go to the screen lock.
                    if (Build.VERSION.SDK_INT == 28 &&
                        errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED &&
                        errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED
                    ) {
                        credentialScreen()
                    }
                }
            },
        )
    }

    companion object {
        private const val PREFS = "lock"
        private const val ENABLED = "enabled"
        private const val GRACE = "grace"

        fun expired(leftAt: Long?, now: Long, grace: Long) = leftAt != null && now - leftAt >= grace

        fun isEnabled(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)
    }
}
