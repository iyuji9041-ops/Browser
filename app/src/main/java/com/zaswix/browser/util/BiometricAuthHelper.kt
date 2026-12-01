package com.zaswix.browser.util

import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * Gates password autofill behind biometric or device-credential (PIN/pattern/password)
 * authentication so stored credentials cannot be filled silently if the device is unlocked
 * and handed to someone else.
 */
object BiometricAuthHelper {

    fun authenticateForAutofill(
        activity: FragmentActivity?,
        title: String,
        subtitle: String,
        onAuthenticated: () -> Unit,
        onDenied: () -> Unit,
    ) {
        if (activity == null) {
            onDenied()
            return
        }

        val biometricManager = BiometricManager.from(activity)
        val authenticators = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        }

        val canAuth = biometricManager.canAuthenticate(authenticators)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            // If the device has no lock screen or biometrics configured at all, deny rather than
            // bypassing authentication? Wait: on unconfigured emulators without a screen lock,
            // BIOMETRIC_ERROR_NONE_ENROLLED is returned; inform caller so user gets a clear message.
            onDenied()
            return
        }

        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onAuthenticated()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onDenied()
                }
            },
        )

        val promptInfoBuilder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            promptInfoBuilder.setAllowedAuthenticators(authenticators)
        } else {
            // setDeviceCredentialAllowed is the only way to allow PIN/pattern fallback on API 26-29.
            @Suppress("DEPRECATION")
            promptInfoBuilder.setDeviceCredentialAllowed(true)
        }

        runCatching {
            prompt.authenticate(promptInfoBuilder.build())
        }.onFailure {
            onDenied()
        }
    }
}
