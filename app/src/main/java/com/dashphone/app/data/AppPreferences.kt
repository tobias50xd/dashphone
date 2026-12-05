package com.dashphone.app.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.dashphone.app.protocol.LensOption
import com.dashphone.app.protocol.RecordingQuality
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dashphoneDataStore by preferencesDataStore(name = "dashphone_settings")

data class StoredSettings(
    val role: String? = null,
    val trustedDeviceAddress: String? = null,
    val trustedDeviceName: String? = null,
    val audioEnabled: Boolean = true,
    val lens: LensOption = LensOption.X1,
    val quality: RecordingQuality = RecordingQuality.FHD,
    val hdrEnabled: Boolean = false,
    val stabilizationEnabled: Boolean = false,
    val standbyEnabled: Boolean = false,
)

class AppPreferences(context: Context) {
    private val store = context.applicationContext.dashphoneDataStore

    val settings: Flow<StoredSettings> = store.data.map(::toSettings)

    suspend fun setRole(role: String?) = update(Keys.ROLE, role)

    suspend fun trustDevice(address: String, name: String?) {
        store.edit {
            it[Keys.TRUSTED_ADDRESS] = address
            if (name == null) it.remove(Keys.TRUSTED_NAME) else it[Keys.TRUSTED_NAME] = name
        }
    }

    suspend fun clearTrustedDevice() {
        store.edit {
            it.remove(Keys.TRUSTED_ADDRESS)
            it.remove(Keys.TRUSTED_NAME)
        }
    }

    suspend fun setAudioEnabled(enabled: Boolean) = store.edit { it[Keys.AUDIO] = enabled }
    suspend fun setLens(lens: LensOption) = store.edit { it[Keys.LENS] = lens.name }
    suspend fun setQuality(quality: RecordingQuality) = store.edit { it[Keys.QUALITY] = quality.name }
    suspend fun setHdrEnabled(enabled: Boolean) = store.edit { it[Keys.HDR] = enabled }
    suspend fun setStabilizationEnabled(enabled: Boolean) =
        store.edit { it[Keys.STABILIZATION] = enabled }
    suspend fun setStandbyEnabled(enabled: Boolean) = store.edit { it[Keys.STANDBY] = enabled }

    private suspend fun update(key: Preferences.Key<String>, value: String?) {
        store.edit { if (value == null) it.remove(key) else it[key] = value }
    }

    private fun toSettings(preferences: Preferences) = StoredSettings(
        role = preferences[Keys.ROLE],
        trustedDeviceAddress = preferences[Keys.TRUSTED_ADDRESS],
        trustedDeviceName = preferences[Keys.TRUSTED_NAME],
        audioEnabled = preferences[Keys.AUDIO] ?: true,
        lens = preferences[Keys.LENS].enumOrDefault(LensOption.X1),
        quality = preferences[Keys.QUALITY].enumOrDefault(RecordingQuality.FHD),
        hdrEnabled = preferences[Keys.HDR] ?: false,
        stabilizationEnabled = preferences[Keys.STABILIZATION] ?: false,
        standbyEnabled = preferences[Keys.STANDBY] ?: false,
    )

    private object Keys {
        val ROLE = stringPreferencesKey("role")
        val TRUSTED_ADDRESS = stringPreferencesKey("trusted_device_address")
        val TRUSTED_NAME = stringPreferencesKey("trusted_device_name")
        val AUDIO = booleanPreferencesKey("audio_enabled")
        val LENS = stringPreferencesKey("lens")
        val QUALITY = stringPreferencesKey("quality")
        val HDR = booleanPreferencesKey("hdr_enabled")
        val STABILIZATION = booleanPreferencesKey("stabilization_enabled")
        val STANDBY = booleanPreferencesKey("standby_enabled")
    }
}

private inline fun <reified T : Enum<T>> String?.enumOrDefault(default: T): T =
    this?.let { value -> enumValues<T>().firstOrNull { it.name == value } } ?: default
