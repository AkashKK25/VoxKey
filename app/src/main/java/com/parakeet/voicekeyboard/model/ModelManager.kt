package com.parakeet.voicekeyboard.model

import android.content.Context
import java.io.File

/**
 * Small Android-side wrapper: which model is selected, user switches, and the last download
 * error per model. The real work (download, unpack, verify) lives in [ModelInstaller].
 */
class ModelManager(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val store = ModelStore(context.applicationContext.filesDir)

    fun getSelectedModel(): ParakeetModelSpec =
        ParakeetModelSpec.fromId(prefs.getString(KEY_SELECTED_MODEL, ParakeetModelSpec.PARAKEET_CTC_110M.id))

    fun setSelectedModel(spec: ParakeetModelSpec) {
        prefs.edit().putString(KEY_SELECTED_MODEL, spec.id).apply()
    }

    fun getModelDir(spec: ParakeetModelSpec): File = store.modelDir(spec)

    fun isModelInstalled(spec: ParakeetModelSpec = getSelectedModel()): Boolean = store.isInstalled(spec)

    /** Removes the installed model and any partial download of it. */
    fun deleteModel(spec: ParakeetModelSpec) {
        store.deleteAll(spec)
        setLastError(spec, null)
    }

    // ---- switches -----------------------------------------------------------------------------

    var wifiOnly: Boolean
        get() = prefs.getBoolean(KEY_WIFI_ONLY, false)
        set(value) {
            prefs.edit().putBoolean(KEY_WIFI_ONLY, value).apply()
        }

    var hapticsEnabled: Boolean
        get() = prefs.getBoolean(KEY_HAPTICS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_HAPTICS, value).apply()
        }

    // ---- last download error --------------------------------------------------------------------

    fun getLastError(spec: ParakeetModelSpec): String? = prefs.getString(KEY_ERROR_PREFIX + spec.id, null)

    fun setLastError(spec: ParakeetModelSpec, message: String?) {
        prefs.edit().apply {
            if (message == null) remove(KEY_ERROR_PREFIX + spec.id) else putString(KEY_ERROR_PREFIX + spec.id, message)
        }.apply()
    }

    companion object {
        // Same preferences file as earlier versions, so the saved model choice carries over.
        private const val PREFS_NAME = "parakeet_prefs"
        private const val KEY_SELECTED_MODEL = "selected_model_id"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_HAPTICS = "haptics_enabled"
        private const val KEY_ERROR_PREFIX = "dl_error_"
    }
}
