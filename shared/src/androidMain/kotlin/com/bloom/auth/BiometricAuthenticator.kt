package com.bloom.auth

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

private const val BIOMETRIC_KEY_ALIAS = "bloom_biometric_key"

private sealed interface BiometricCipherResult {
    data class Ready(val cipher: Cipher) : BiometricCipherResult
    data object Invalidated : BiometricCipherResult
    data object Unavailable : BiometricCipherResult
}

private fun findFragmentActivity(context: android.content.Context): FragmentActivity? {
    var currentContext = context
    var activity: FragmentActivity? = null
    while (currentContext is android.content.ContextWrapper) {
        if (currentContext is FragmentActivity) {
            activity = currentContext
            break
        }
        currentContext = currentContext.baseContext
    }
    if (activity == null && context is FragmentActivity) {
        activity = context
    }
    return activity
}

private fun generateBiometricKey(alias: String) {
    val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    val builder = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setUserAuthenticationRequired(true)
        .setInvalidatedByBiometricEnrollment(true)

    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
        builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
    } else {
        @Suppress("DEPRECATION")
        builder.setUserAuthenticationValidityDurationSeconds(-1)
    }

    keyGen.init(builder.build())
    keyGen.generateKey()
}

private fun createBiometricCryptoObject(): BiometricCipherResult {
    return try {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(BIOMETRIC_KEY_ALIAS)) {
            generateBiometricKey(BIOMETRIC_KEY_ALIAS)
        }
        val secretKey = keyStore.getKey(BIOMETRIC_KEY_ALIAS, null) as? SecretKey
            ?: return BiometricCipherResult.Unavailable
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, secretKey)
        }
        BiometricCipherResult.Ready(cipher)
    } catch (_: KeyPermanentlyInvalidatedException) {
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(BIOMETRIC_KEY_ALIAS)
        }
        runCatching { generateBiometricKey(BIOMETRIC_KEY_ALIAS) }
        BiometricCipherResult.Invalidated
    } catch (_: Exception) {
        BiometricCipherResult.Unavailable
    }
}

private fun buildPromptCallback(onSuccess: () -> Unit, onError: (String) -> Unit): BiometricPrompt.AuthenticationCallback {
    return object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            super.onAuthenticationError(errorCode, errString)
            onError(errString.toString())
        }

        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            super.onAuthenticationSucceeded(result)
            val verifiedCipher = result.cryptoObject?.cipher
            if (verifiedCipher == null) {
                onError("CryptoObject verification failed")
                return
            }
            try {
                verifiedCipher.doFinal("bloom_biometric_verify".encodeToByteArray())
                onSuccess()
            } catch (_: Exception) {
                onError("Biometric cryptographic verification failed. Please use PIN.")
            }
        }
    }
}

private fun buildPromptInfo(title: String, subtitle: String): BiometricPrompt.PromptInfo {
    return BiometricPrompt.PromptInfo.Builder()
        .setTitle(title)
        .setSubtitle(subtitle)
        .setNegativeButtonText("Use PIN")
        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        .build()
}

@Composable
actual fun BiometricPromptEffect(
    trigger: Int,
    title: String,
    subtitle: String,
    onSuccess: () -> Unit,
    onError: (String) -> Unit
) {
    val context = LocalContext.current

    LaunchedEffect(trigger) {
        if (trigger > 0) {
            val activity = findFragmentActivity(context)
            if (activity == null) {
                onError("Activity is not a FragmentActivity")
                return@LaunchedEffect
            }

            when (val result = createBiometricCryptoObject()) {
                is BiometricCipherResult.Invalidated -> {
                    onError("Biometric enrollment changed. Please unlock with your PIN.")
                }
                is BiometricCipherResult.Unavailable -> {
                    onError("Biometric cryptography unavailable. Please use PIN.")
                }
                is BiometricCipherResult.Ready -> {
                    val executor = ContextCompat.getMainExecutor(context)
                    val biometricPrompt = BiometricPrompt(
                        activity,
                        executor,
                        buildPromptCallback(onSuccess, onError)
                    )
                    val promptInfo = buildPromptInfo(title, subtitle)
                    biometricPrompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(result.cipher))
                }
            }
        }
    }
}
