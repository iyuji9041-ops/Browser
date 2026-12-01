package com.zaswix.browser.util

import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

enum class BiometricAuthDenyReason {
    NOT_ENROLLED,
    NO_HARDWARE,
    USER_CANCELED,
    ERROR,
}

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
        onDenied: (BiometricAuthDenyReason) -> Unit,
    ) {
        if (activity == null) {
            onDenied(BiometricAuthDenyReason.ERROR)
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

        when (biometricManager.canAuthenticate(authenticators)) {
            BiometricManager.BIOMETRIC_SUCCESS -> Unit
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> {
                // Deny autofill when no screen lock or biometric is enrolled and report the specific reason.
                onDenied(BiometricAuthDenyReason.NOT_ENROLLED)
                return
            }
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE,
            BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED,
            BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED -> {
                onDenied(BiometricAuthDenyReason.NO_HARDWARE)
                return
            }
            else -> {
                onDenied(BiometricAuthDenyReason.ERROR)
                return
            }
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
                    val reason = when (errorCode) {
                        BiometricPrompt.ERROR_USER_CANCELED,
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                        BiometricPrompt.ERROR_CANCELED -> BiometricAuthDenyReason.USER_CANCELED
                        BiometricPrompt.ERROR_NO_BIOMETRICS,
                        BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL -> BiometricAuthDenyReason.NOT_ENROLLED
                        BiometricPrompt.ERROR_HW_NOT_PRESENT,
                        BiometricPrompt.ERROR_HW_UNAVAILABLE -> BiometricAuthDenyReason.NO_HARDWARE
                        else -> BiometricAuthDenyReason.ERROR
                    }
                    onDenied(reason)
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
            onDenied(BiometricAuthDenyReason.ERROR)
        }
    }
}
