package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.AiModelSlotType
import com.example.model.SavedModelSlot
import com.example.model.VideoCodecPreference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.lumaDataStore by preferencesDataStore(name = "luma4k_prefs")

/**
 * Lightweight local-only preferences store for quality sliders and Phase 2 AI model slots.
 */
class PreferencesRepository(private val context: Context) {

    private val keySharpen = floatPreferencesKey("sharpen_strength")
    private val keyDenoise = floatPreferencesKey("denoise_strength")
    private val keyCodec = stringPreferencesKey("preferred_codec")

    private fun modelUriKey(type: AiModelSlotType) = stringPreferencesKey("model_uri_${type.name}")
    private fun modelNameKey(type: AiModelSlotType) = stringPreferencesKey("model_name_${type.name}")

    val sharpenFlow: Flow<Float> = context.lumaDataStore.data.map { prefs ->
        prefs[keySharpen] ?: 0.35f
    }

    val denoiseFlow: Flow<Float> = context.lumaDataStore.data.map { prefs ->
        prefs[keyDenoise] ?: 0.25f
    }

    val codecFlow: Flow<VideoCodecPreference?> = context.lumaDataStore.data.map { prefs ->
        prefs[keyCodec]?.let { raw ->
            VideoCodecPreference.entries.firstOrNull { it.name == raw }
        }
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
