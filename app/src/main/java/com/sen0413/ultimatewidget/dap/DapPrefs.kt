package com.sen0413.ultimatewidget.dap

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Everything the DAP feature remembers: the paired device, Wi-Fi, chosen playlists, manual fixes. */
object DapPrefs {
    data class PairedDevice(val name: String, val address: String, val token: String)

    private const val PREFS = "dap"
    private const val KEY_DEVICE = "device"
    private const val KEY_PHONE_TOKEN = "phone_token"
    private const val KEY_SELECTED = "selected"
    private const val KEY_SSID = "ssid"
    private const val KEY_PASS = "pass"
    private const val KEY_NORMALIZE = "normalize"
    private const val KEY_WIFI_ONLY = "wifi_only"
    private const val KEY_OVERRIDES = "overrides"
    private const val KEY_LABELS = "labels"
    private const val KEY_NICO = "src_niconico"
    private const val KEY_SC = "src_soundcloud"
    private const val KEY_PAGES = "pages"
    private const val KEY_SURE = "sure"
    private const val KEY_RESOLVED = "resolved"
    private const val KEY_ALIAS = "dap_wifi_key"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------------------------------------------------------------- device

    fun device(context: Context): PairedDevice? {
        val raw = prefs(context).getString(KEY_DEVICE, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            PairedDevice(o.getString("name"), o.getString("address"), o.getString("token"))
        }.getOrNull()
    }

    fun setDevice(context: Context, device: PairedDevice?) {
        val edit = prefs(context).edit()
        if (device == null) {
            edit.remove(KEY_DEVICE)
        } else {
            edit.putString(
                KEY_DEVICE,
                JSONObject().put("name", device.name).put("address", device.address).put("token", device.token).toString(),
            )
        }
        edit.apply()
    }

    /**
     * One token per app install, reused for every pairing attempt. If the player accepted a token but
     * the answer never reached the phone, the next attempt presents the same token and still works.
     */
    fun phoneToken(context: Context): String {
        val p = prefs(context)
        p.getString(KEY_PHONE_TOKEN, null)?.takeIf { it.length == 32 }?.let { return it }
        val fresh = DapProtocol.newToken()
        p.edit().putString(KEY_PHONE_TOKEN, fresh).apply()
        return fresh
    }

    // ---------------------------------------------------------------- playlists

    fun selected(context: Context): Set<Long> =
        prefs(context).getStringSet(KEY_SELECTED, emptySet()).orEmpty().mapNotNull { it.toLongOrNull() }.toSet()

    fun setSelected(context: Context, ids: Set<Long>) {
        prefs(context).edit().putStringSet(KEY_SELECTED, ids.map { it.toString() }.toSet()).apply()
    }

    // ---------------------------------------------------------------- wifi

    fun wifiSsid(context: Context): String = prefs(context).getString(KEY_SSID, "").orEmpty()

    fun wifiPass(context: Context): String = decrypt(prefs(context).getString(KEY_PASS, "").orEmpty())

    fun setWifi(context: Context, ssid: String, pass: String) {
        prefs(context).edit().putString(KEY_SSID, ssid).putString(KEY_PASS, encrypt(pass)).apply()
    }

    /** Even out the loudness of every downloaded song (on by default). */
    fun normalize(context: Context): Boolean = prefs(context).getBoolean(KEY_NORMALIZE, true)

    fun setNormalize(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_NORMALIZE, on).apply()
    }

    /** Optional second sources when YouTube has no safe match (both off by default). */
    fun niconico(context: Context): Boolean = prefs(context).getBoolean(KEY_NICO, false)

    fun setNiconico(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_NICO, on).apply()

    fun soundcloud(context: Context): Boolean = prefs(context).getBoolean(KEY_SC, false)

    fun setSoundcloud(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_SC, on).apply()

    /** Page link of a chosen result from a source whose id alone cannot be opened well. */
    fun page(context: Context, id: String): String? = map(context, KEY_PAGES)[id]

    fun setPage(context: Context, id: String, url: String?) = edit(context, KEY_PAGES, id, url)

    fun wifiOnly(context: Context): Boolean = prefs(context).getBoolean(KEY_WIFI_ONLY, false)

    fun setWifiOnly(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_WIFI_ONLY, on).apply()
    }

    // ---------------------------------------------------------------- song fixes

    /** A YouTube video id the user chose by hand for the song [key]; always wins over matching. */
    fun override(context: Context, key: String): String? = map(context, KEY_OVERRIDES)[key]

    fun setOverride(context: Context, key: String, videoId: String?) = edit(context, KEY_OVERRIDES, key, videoId)

    /** The video id found earlier for [key], so a song is searched once. */
    fun resolved(context: Context, key: String): String? = map(context, KEY_RESOLVED)[key]

    fun setResolved(context: Context, key: String, videoId: String?) = edit(context, KEY_RESOLVED, key, videoId)

    /** "Title · Channel · m:ss" of a YouTube video we chose, so the list can show what will be downloaded. */
    fun label(context: Context, videoId: String): String? = map(context, KEY_LABELS)[videoId]

    fun setLabel(context: Context, videoId: String, label: String?) = edit(context, KEY_LABELS, videoId, label)

    /** Whether the automatic match of a song was a sure one, remembered with the match. */
    fun sure(context: Context, key: String): Boolean = map(context, KEY_SURE)[key] == "1"

    fun setSure(context: Context, key: String, sure: Boolean) = edit(context, KEY_SURE, key, if (sure) "1" else null)

    /** Forgets every match, hand-picked choice and note about songs (keeps device, Wi-Fi and options). */
    fun clearSongChoices(context: Context) {
        prefs(context).edit()
            .remove(KEY_OVERRIDES).remove(KEY_RESOLVED).remove(KEY_LABELS)
            .remove(KEY_SURE).remove(KEY_PAGES)
            .apply()
    }

    private fun map(context: Context, name: String): Map<String, String> {
        val raw = prefs(context).getString(name, null) ?: return emptyMap()
        return runCatching {
            val o = JSONObject(raw)
            o.keys().asSequence().associateWith { o.getString(it) }
        }.getOrDefault(emptyMap())
    }

    private fun edit(context: Context, name: String, key: String, value: String?) {
        val current = map(context, name).toMutableMap()
        if (value == null) current.remove(key) else current[key] = value
        val o = JSONObject()
        current.forEach { (k, v) -> o.put(k, v) }
        prefs(context).edit().putString(name, o.toString()).apply()
    }

    // ---------------------------------------------------------------- secrets (Android Keystore, AES-GCM)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val data = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(cipher.iv + data, Base64.NO_WRAP)
        }.getOrDefault("")
    }

    private fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        return runCatching {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
            String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
        }.getOrDefault("")
    }
}
