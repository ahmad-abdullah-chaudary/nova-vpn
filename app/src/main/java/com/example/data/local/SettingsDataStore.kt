package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.data.model.AppearanceMode
import com.example.data.model.ProtocolPreference
import com.example.data.model.UserSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.novaSettingsStore: DataStore<Preferences> by preferencesDataStore(name = "nova_vpn_settings")

class SettingsDataStore(private val context: Context) {
    private object Keys {
        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val AUTO_CONNECT = booleanPreferencesKey("auto_connect")
        val KILL_SWITCH = booleanPreferencesKey("kill_switch")
        val PROTOCOL_PREFERENCE = stringPreferencesKey("protocol_preference")
        val APPEARANCE_MODE = stringPreferencesKey("appearance_mode")
        val NOTIFICATIONS_ENABLED = booleanPreferencesKey("notifications_enabled")
        val AUTO_LOCATION = booleanPreferencesKey("auto_location")
        val SELECTED_SERVER_ID = stringPreferencesKey("selected_server_id")
        val SELECTED_COUNTRY_CODE = stringPreferencesKey("selected_country_code")
        val ADS_REMOVED = booleanPreferencesKey("ads_removed")
        val BOOST_EXPIRES_AT_MS = longPreferencesKey("boost_expires_at_ms")
        val EXCLUDED_PACKAGES = stringSetPreferencesKey("excluded_packages")
        // Persistent VPN connection state
        val LAST_CONNECTED_SERVER_ID = stringPreferencesKey("last_connected_server_id")
        val LAST_CONNECTED_COUNTRY_CODE = stringPreferencesKey("last_connected_country_code")
        val LAST_CONNECTED_EXIT_IP = stringPreferencesKey("last_connected_exit_ip")
        val LAST_CONNECTED_SINCE_MS = longPreferencesKey("last_connected_since_ms")
        val WAS_CONNECTED_BEFORE_CLOSE = booleanPreferencesKey("was_connected_before_close")
    }

    val settingsFlow: Flow<UserSettings> = context.novaSettingsStore.data.map { prefs ->
        val proto = prefs[Keys.PROTOCOL_PREFERENCE]?.let {
            runCatching { ProtocolPreference.valueOf(it) }.getOrNull()
        } ?: ProtocolPreference.AUTO
        val appearance = prefs[Keys.APPEARANCE_MODE]?.let {
            runCatching { AppearanceMode.valueOf(it) }.getOrNull()
        } ?: AppearanceMode.DARK

        UserSettings(
            onboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false,
            autoConnect = prefs[Keys.AUTO_CONNECT] ?: false,
            killSwitch = prefs[Keys.KILL_SWITCH] ?: false,
            protocolPreference = proto,
            appearanceMode = appearance,
            notificationsEnabled = prefs[Keys.NOTIFICATIONS_ENABLED] ?: true,
            autoLocation = prefs[Keys.AUTO_LOCATION] ?: true,
            selectedServerId = prefs[Keys.SELECTED_SERVER_ID],
            selectedCountryCode = prefs[Keys.SELECTED_COUNTRY_CODE],
            adsRemoved = prefs[Keys.ADS_REMOVED] ?: false,
            boostExpiresAtMs = prefs[Keys.BOOST_EXPIRES_AT_MS] ?: 0L,
            excludedPackages = prefs[Keys.EXCLUDED_PACKAGES] ?: emptySet()
        )
    }

    suspend fun getSettingsOnce(): UserSettings = settingsFlow.first()

    suspend fun setOnboardingCompleted(completed: Boolean) {
        context.novaSettingsStore.edit { it[Keys.ONBOARDING_COMPLETED] = completed }
    }

    suspend fun setAutoConnect(enabled: Boolean) {
        context.novaSettingsStore.edit { it[Keys.AUTO_CONNECT] = enabled }
    }

    suspend fun setKillSwitch(enabled: Boolean) {
        context.novaSettingsStore.edit { it[Keys.KILL_SWITCH] = enabled }
    }

    suspend fun setProtocolPreference(preference: ProtocolPreference) {
        context.novaSettingsStore.edit { it[Keys.PROTOCOL_PREFERENCE] = preference.name }
    }

    suspend fun setAppearanceMode(mode: AppearanceMode) {
        context.novaSettingsStore.edit { it[Keys.APPEARANCE_MODE] = mode.name }
    }

    suspend fun setNotificationsEnabled(enabled: Boolean) {
        context.novaSettingsStore.edit { it[Keys.NOTIFICATIONS_ENABLED] = enabled }
    }

    suspend fun setSelectedServer(serverId: String?, autoLocation: Boolean) {
        context.novaSettingsStore.edit {
            it[Keys.AUTO_LOCATION] = autoLocation
            if (serverId == null) {
                it.remove(Keys.SELECTED_SERVER_ID)
            } else {
                it[Keys.SELECTED_SERVER_ID] = serverId
                // Choosing a specific relay supersedes any previously selected country.
                it.remove(Keys.SELECTED_COUNTRY_CODE)
            }
            if (autoLocation) {
                it.remove(Keys.SELECTED_COUNTRY_CODE)
            }
        }
    }

    suspend fun setSelectedCountry(countryCode: String?) {
        context.novaSettingsStore.edit {
            if (countryCode.isNullOrBlank()) {
                it[Keys.AUTO_LOCATION] = true
                it.remove(Keys.SELECTED_COUNTRY_CODE)
                it.remove(Keys.SELECTED_SERVER_ID)
            } else {
                it[Keys.AUTO_LOCATION] = false
                it[Keys.SELECTED_COUNTRY_CODE] = countryCode.trim().uppercase()
                it.remove(Keys.SELECTED_SERVER_ID)
            }
        }
    }

    suspend fun setBoostExpiresAt(epochMs: Long) {
        context.novaSettingsStore.edit { it[Keys.BOOST_EXPIRES_AT_MS] = epochMs }
    }

    suspend fun toggleExcludedPackage(packageName: String) {
        context.novaSettingsStore.edit { prefs ->
            val current = prefs[Keys.EXCLUDED_PACKAGES]?.toMutableSet() ?: mutableSetOf()
            if (!current.add(packageName)) {
                current.remove(packageName)
            }
            prefs[Keys.EXCLUDED_PACKAGES] = current
        }
    }

    // --- Persistent VPN connection state ---

    suspend fun saveConnectedState(
        serverId: String?,
        countryCode: String?,
        exitIp: String?,
        connectedSinceMs: Long
    ) {
        context.novaSettingsStore.edit {
            it[Keys.WAS_CONNECTED_BEFORE_CLOSE] = true
            it[Keys.LAST_CONNECTED_SERVER_ID] = serverId.orEmpty()
            it[Keys.LAST_CONNECTED_COUNTRY_CODE] = countryCode.orEmpty()
            it[Keys.LAST_CONNECTED_EXIT_IP] = exitIp.orEmpty()
            it[Keys.LAST_CONNECTED_SINCE_MS] = connectedSinceMs
        }
    }

    suspend fun clearConnectedState() {
        context.novaSettingsStore.edit {
            it[Keys.WAS_CONNECTED_BEFORE_CLOSE] = false
            it.remove(Keys.LAST_CONNECTED_SERVER_ID)
            it.remove(Keys.LAST_CONNECTED_COUNTRY_CODE)
            it.remove(Keys.LAST_CONNECTED_EXIT_IP)
            it.remove(Keys.LAST_CONNECTED_SINCE_MS)
        }
    }

    suspend fun getConnectedStateOnce(): ConnectedState? {
        val prefs = context.novaSettingsStore.data.first()
        val wasConnected = prefs[Keys.WAS_CONNECTED_BEFORE_CLOSE] ?: false
        if (!wasConnected) return null
        return ConnectedState(
            serverId = prefs[Keys.LAST_CONNECTED_SERVER_ID],
            countryCode = prefs[Keys.LAST_CONNECTED_COUNTRY_CODE],
            exitIp = prefs[Keys.LAST_CONNECTED_EXIT_IP],
            connectedSinceMs = prefs[Keys.LAST_CONNECTED_SINCE_MS] ?: 0L
        )
    }

    data class ConnectedState(
        val serverId: String?,
        val countryCode: String?,
        val exitIp: String?,
        val connectedSinceMs: Long
    )
}
