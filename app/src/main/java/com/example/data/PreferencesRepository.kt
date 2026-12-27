package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.AiModelSlotType
import com.example.model.HdrModePreference
import com.example.model.OnlineServerConfig
import com.example.model.QualityPreset
import com.example.model.SavedModelSlot
import com.example.model.VideoCodecPreference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.lumaDataStore by preferencesDataStore(name = "luma4k_prefs")

class PreferencesRepository(private val context: Context) {

    private val keySharpen = floatPreferencesKey("sharpen_strength")
    private val keyDenoise = floatPreferencesKey("denoise_strength")
    private val keyCodec = stringPreferencesKey("preferred_codec")
    private val keyQuality = stringPreferencesKey("quality_preset")
    private val keyHdr = stringPreferencesKey("hdr_mode")
    private val keyServerUrl = stringPreferencesKey("online_server_url")
    private val keyApiKey = stringPreferencesKey("online_api_key")

    private fun modelUriKey(type: AiModelSlotType) = stringPreferencesKey("model_uri_${type.name}")
    private fun modelNameKey(type: AiModelSlotType) = stringPreferencesKey("model_name_${type.name}")

    val sharpenFlow: Flow<Float> = context.lumaDataStore.data.map { it[keySharpen] ?: 0.55f }
    val denoiseFlow: Flow<Float> = context.lumaDataStore.data.map { it[keyDenoise] ?: 0.35f }

    val codecFlow: Flow<VideoCodecPreference?> = context.lumaDataStore.data.map { prefs ->
        prefs[keyCodec]?.let { raw -> VideoCodecPreference.entries.firstOrNull { it.name == raw } }
    }

    val qualityFlow: Flow<QualityPreset> = context.lumaDataStore.data.map { prefs ->
        prefs[keyQuality]?.let { raw -> QualityPreset.entries.firstOrNull { it.name == raw } }
            ?: QualityPreset.HIGH
    }

    val hdrFlow: Flow<HdrModePreference> = context.lumaDataStore.data.map { prefs ->
        prefs[keyHdr]?.let { raw -> HdrModePreference.entries.firstOrNull { it.name == raw } }
            ?: HdrModePreference.AUTO
    }

    val onlineConfigFlow: Flow<OnlineServerConfig> = context.lumaDataStore.data.map { prefs ->
        OnlineServerConfig(
            serverUrl = prefs[keyServerUrl].orEmpty(),
            apiKey = prefs[keyApiKey].orEmpty()
        )
    }

    val modelSlotsFlow: Flow<List<SavedModelSlot>> = context.lumaDataStore.data.map { prefs ->
        AiModelSlotType.entries.map { slotType ->
            SavedModelSlot(
                type = slotType,
                fileName = prefs[modelNameKey(slotType)],
                uriString = prefs[modelUriKey(slotType)]
            )
        }
    }

    suspend fun saveSharpen(value: Float) {
        context.lumaDataStore.edit { it[keySharpen] = value.coerceIn(0f, 1f) }
    }

    suspend fun saveDenoise(value: Float) {
        context.lumaDataStore.edit { it[keyDenoise] = value.coerceIn(0f, 1f) }
    }

    suspend fun saveCodec(codec: VideoCodecPreference) {
        context.lumaDataStore.edit { it[keyCodec] = codec.name }
    }

    suspend fun saveQuality(preset: QualityPreset) {
        context.lumaDataStore.edit { it[keyQuality] = preset.name }
    }

    suspend fun saveHdr(hdr: HdrModePreference) {
        context.lumaDataStore.edit { it[keyHdr] = hdr.name }
    }

    suspend fun saveOnlineConfig(config: OnlineServerConfig) {
        context.lumaDataStore.edit {
            it[keyServerUrl] = config.serverUrl.trim()
            it[keyApiKey] = config.apiKey.trim()
        }
    }

    suspend fun saveModelSlot(type: AiModelSlotType, fileName: String, uriString: String) {
        context.lumaDataStore.edit {
            it[modelNameKey(type)] = fileName
            it[modelUriKey(type)] = uriString
        }
    }

    suspend fun clearModelSlot(type: AiModelSlotType) {
        context.lumaDataStore.edit {
            it.remove(modelNameKey(type))
            it.remove(modelUriKey(type))
        }
    }
}
