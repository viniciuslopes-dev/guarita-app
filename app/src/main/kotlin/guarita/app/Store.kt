package guarita.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class Saved(
    val id: String = UUID.randomUUID().toString(), val name: String = "", val serial: String = "", val host: String = "",
    val user: String = "admin", val password: String = "", val flipped: Boolean = false, val alerts: Boolean = false,
)

/** Cameras salvas so neste celular, cifradas com uma chave que nao sai do aparelho. */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("guarita", Context.MODE_PRIVATE)
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("cameras", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("cameras", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    fun load(): List<Saved> = runCatching {
        val raw = Base64.decode(prefs.getString("cameras", null) ?: return emptyList(), Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12)) }
        val a = JSONArray(String(c.doFinal(raw, 12, raw.size - 12)))
        (0 until a.length()).map { a.getJSONObject(it).run { Saved(getString("id"), getString("name"), getString("serial"), getString("host"), getString("user"), getString("password"), getBoolean("flipped"), getBoolean("alerts")) } }
    }.getOrDefault(emptyList())
    fun save(all: List<Saved>) {
        val a = JSONArray(); all.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("serial", it.serial).put("host", it.host).put("user", it.user).put("password", it.password).put("flipped", it.flipped).put("alerts", it.alerts)) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        prefs.edit().putString("cameras", Base64.encodeToString(c.iv + c.doFinal(a.toString().toByteArray()), Base64.NO_WRAP)).apply()
    }
}
