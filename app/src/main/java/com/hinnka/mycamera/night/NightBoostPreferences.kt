package com.hinnka.mycamera.night

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Persistence for the "Night Boost" settings toggle. Kept in its own DataStore so it
 * does not touch shared UserPreferences schemas owned elsewhere.
 */
private val Context.nightBoostDataStore: DataStore<Preferences> by preferencesDataStore(name = "night_boost")

class NightBoostPreferences(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val enabledKey = booleanPreferencesKey("night_boost_enabled")

    val enabledFlow: Flow<Boolean> = context.nightBoostDataStore.data
        .map { prefs -> prefs[enabledKey] ?: false }

    fun setEnabled(enabled: Boolean) {
        scope.launch {
            context.nightBoostDataStore.edit { prefs ->
                prefs[enabledKey] = enabled
            }
        }
    }
}
