package ai.sealgate.stdiod

import android.content.Context

/**
 * Persisted connection settings, so the tunnel can be configured from the
 * screen instead of by editing code. SharedPreferences is enough for a few
 * strings; the credential never leaves the device except as the tunnel's
 * bearer header, and is stored [SecretCipher]-encrypted at rest so a prefs
 * dump or backup cannot lift it.
 *
 * Two auth modes share this store: a pasted API key, or an OAuth `ewc_` client
 * credential from device sign-in. OAuth additionally persists the
 * backend-issued device id (sent as the tunnel's device id) and the client
 * installation id (passed back on re-authentication so the same device row is
 * rotated instead of a new one being created).
 */
object TunnelSettings {

    /**
     * Default gateway: the demo environment. The release backend does not
     * accept `os=android` until the current main ships in a release cut, so
     * pointing the experiment at demo by default saves everyone the first
     * confused half hour. Users can change it in the UI.
     */
    const val DEFAULT_GATEWAY_URL = "wss://demo-dashboard.sealgate.ai/api/v1/stdio-tunnel/ws"

    const val MAIN_GATEWAY_URL = "wss://dashboard.sealgate.ai/api/v1/stdio-tunnel/ws"

    data class Profile(val id: Int, val name: String?, val gatewayUrl: String)

    fun selectedProfileId(context: Context): Int = prefs(context).getInt(KEY_SELECTED, 0)

    fun profiles(context: Context): List<Profile> {
        val prefs = prefs(context)
        return (0 until prefs.getInt(KEY_COUNT, 1)).map { id ->
            Profile(
                id,
                prefs.getString(profileKey(id, KEY_NAME), null),
                prefs.getString(profileKey(id, KEY_GATEWAY_URL), null) ?: DEFAULT_GATEWAY_URL,
            )
        }
    }

    fun addProfile(context: Context, name: String, gatewayUrl: String) {
        val prefs = prefs(context)
        val id = prefs.getInt(KEY_COUNT, 1)
        prefs.edit()
            .putInt(KEY_COUNT, id + 1)
            .putInt(KEY_SELECTED, id)
            .putString(profileKey(id, KEY_NAME), name)
            .putString(profileKey(id, KEY_GATEWAY_URL), gatewayUrl)
            .apply()
    }

    fun selectProfile(context: Context, id: Int) {
        val prefs = prefs(context)
        require(id in 0 until prefs.getInt(KEY_COUNT, 1))
        prefs.edit().putInt(KEY_SELECTED, id).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // Profile zero reads the existing keys so an app update retains its sign-in.
    private fun profileKey(id: Int, key: String): String = if (id == 0) key else "profile_${id}_$key"
    private fun key(context: Context, name: String): String = profileKey(selectedProfileId(context), name)

    fun load(context: Context): TunnelConfig {
        val prefs = prefs(context)
        // A stored credential that no longer decrypts (e.g. restored to another
        // device where the Keystore key does not exist) reads as empty: the user
        // is signed out, which is the right outcome for an off-device credential.
        val authToken = prefs.getString(key(context, KEY_AUTH_TOKEN), null)?.let { SecretCipher.decrypt(it) }
        return TunnelConfig(
            gatewayUrl = prefs.getString(key(context, KEY_GATEWAY_URL), null) ?: DEFAULT_GATEWAY_URL,
            authToken = authToken.orEmpty(),
            deviceId = prefs.getString(key(context, KEY_DEVICE_ID), null)?.ifBlank { null },
        )
    }

    /** The client installation id from the last OAuth sign-in, if any. */
    fun clientInstallationId(context: Context): String? =
        prefs(context)
            .getString(key(context, KEY_CLIENT_INSTALLATION_ID), null)
            ?.ifBlank { null }

    fun save(context: Context, config: TunnelConfig) {
        val previous = load(context)
        prefs(context)
            .edit()
            .putString(key(context, KEY_GATEWAY_URL), config.gatewayUrl)
            .putString(key(context, KEY_AUTH_TOKEN), SecretCipher.encrypt(config.authToken))
            .apply {
                if (previous.authToken != config.authToken || previous.gatewayUrl != config.gatewayUrl) {
                    remove(key(context, KEY_CLIENT_INSTALLATION_ID))
                }
                if (config.deviceId.isNullOrBlank()) {
                    remove(key(context, KEY_DEVICE_ID))
                } else {
                    putString(key(context, KEY_DEVICE_ID), config.deviceId)
                }
            }
            .remove(key(context, LEGACY_KEY_BASH_MODE))
            .apply()
    }

    /**
     * Persist the outcome of an OAuth sign-in: the gateway used, the `ewc_`
     * credential, the backend device id, and the client installation id for
     * later re-authentication.
     */
    fun saveOAuthResult(
        context: Context,
        gatewayUrl: String,
        accessToken: String,
        deviceId: String,
        clientInstallationId: String,
    ) {
        prefs(context)
            .edit()
            .putString(key(context, KEY_GATEWAY_URL), gatewayUrl)
            .putString(key(context, KEY_AUTH_TOKEN), SecretCipher.encrypt(accessToken))
            .putString(key(context, KEY_DEVICE_ID), deviceId)
            .putString(key(context, KEY_CLIENT_INSTALLATION_ID), clientInstallationId)
            .remove(key(context, LEGACY_KEY_BASH_MODE))
            .apply()
    }

    /**
     * Forget the stored credential and OAuth identity (sign out). The gateway
     * URL is kept so the user can sign in again to the same endpoint without
     * retyping it.
     */
    fun clearCredential(context: Context) {
        prefs(context)
            .edit()
            .remove(key(context, KEY_AUTH_TOKEN))
            .remove(key(context, KEY_DEVICE_ID))
            .remove(key(context, KEY_CLIENT_INSTALLATION_ID))
            .apply()
    }

    private const val KEY_SELECTED = "selected_profile"
    private const val KEY_COUNT = "profile_count"
    private const val KEY_NAME = "name"
    private const val PREFS = "tunnel_settings"
    private const val KEY_GATEWAY_URL = "gateway_url"
    private const val KEY_AUTH_TOKEN = "auth_token"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_CLIENT_INSTALLATION_ID = "client_installation_id"
    private const val LEGACY_KEY_BASH_MODE = "bash_mode"
}
