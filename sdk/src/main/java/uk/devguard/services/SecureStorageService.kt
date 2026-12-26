package uk.devguard.services

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import uk.devguard.core.DevGuardConstants

internal interface KeyValueStore {
    fun write(key: String, value: String)
    fun read(key: String): String?
    fun delete(key: String)
}

internal class SecureStorageService(context: Context) : KeyValueStore {
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "devguard_secure_prefs",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    override fun write(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun read(key: String): String? = prefs.getString(key, null)

    override fun delete(key: String) {
        prefs.edit().remove(key).apply()
    }

    fun deleteAllDeviceUserKeys() {
        prefs.edit()
            .remove(DevGuardConstants.USERNAME_KEY)
            .remove(DevGuardConstants.EMAIL_KEY)
            .remove(DevGuardConstants.PHONE_KEY)
            .remove(DevGuardConstants.CUSTOM_DATA_KEY)
            .apply()
    }
}
