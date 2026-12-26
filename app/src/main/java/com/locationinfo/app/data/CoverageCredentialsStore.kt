package com.locationinfo.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.locationinfo.app.core.network.CoverageCredentials
import com.locationinfo.app.core.util.quietly
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Local, encrypted service credentials. This is deliberately separate from AppStore: AppStore
 * publishes AppConfig to every hooked process, which must never receive API keys or tokens.
 */
object CoverageCredentialsStore {
  private const val PREFS = "coverage_credentials"
  private const val FIELD = "sealed"
  private const val KEY_ALIAS = "locationinfo.coverage.credentials.v1"
  private const val AAD = "locationinfo:coverage:v1"

  private val _credentials = MutableStateFlow(CoverageCredentials())
  val credentials: StateFlow<CoverageCredentials> = _credentials.asStateFlow()
  private var appContext: Context? = null

  fun init(context: Context) {
    val app = context.applicationContext ?: return
    appContext = app
    _credentials.value = load(app)
  }

  /** Returns false when the local encryption provider cannot persist the change. */
  @Synchronized
  fun save(value: CoverageCredentials): Boolean {
    val normalized =
        value.copy(
            wigleName = value.wigleName.trim(),
            wigleToken = value.wigleToken.trim(),
            openCellIdKey = value.openCellIdKey.trim(),
        )
    val context = appContext ?: return false
    val bytes = encrypt(normalized) ?: return false
    val stored =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(FIELD, Base64.encodeToString(bytes, Base64.NO_WRAP))
            .commit()
    if (!stored) return false
    _credentials.value = normalized
    return true
  }

  private fun load(context: Context): CoverageCredentials {
    val encoded =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(FIELD, null)
            ?: return CoverageCredentials()
    val result =
        runCatching {
              val bytes = Base64.decode(encoded, Base64.NO_WRAP)
              if (bytes.size < 12 + 16 + 3 || bytes[0] != 1.toByte()) return CoverageCredentials()
              val cipher = Cipher.getInstance("AES/GCM/NoPadding")
              cipher.init(
                  Cipher.DECRYPT_MODE,
                  key(false) ?: return CoverageCredentials(),
                  GCMParameterSpec(128, bytes, 1, 12),
              )
              cipher.updateAAD(AAD.toByteArray())
              val text = cipher.doFinal(bytes, 13, bytes.size - 13).toString(Charsets.UTF_8)
              parseCredentials(text)
            }
            .getOrNull()
    if (result == null) AppLog.add("Coverage", "服务凭据无法解密，请在凭据页重新填写")
    return result ?: CoverageCredentials()
  }

  private fun encrypt(value: CoverageCredentials): ByteArray? =
      runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(true) ?: error("keystore unavailable"))
            cipher.updateAAD(AAD.toByteArray())
            val encrypted = cipher.doFinal(value.encode().toByteArray(Charsets.UTF_8))
            byteArrayOf(1) + cipher.iv + encrypted
          }
          .getOrNull()

  private fun key(create: Boolean): SecretKey? {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let {
      return it
    }
    if (!create) return null
    val generator =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
          init(
              KeyGenParameterSpec.Builder(
                      KEY_ALIAS,
                      KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                  )
                  .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                  .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                  .setKeySize(256)
                  .build(),
          )
        }
    return generator.generateKey()
  }

  /**
   * Backups are disabled on the application. Wiping the Keystore key also clears stale ciphertext.
   */
  @Synchronized
  fun clear(): Boolean {
    val context = appContext ?: return false
    val cleared =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(FIELD).commit()
    if (!cleared) return false
    _credentials.value = CoverageCredentials()
    quietly { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS) }
    return true
  }
}

/**
 * A small envelope rather than JSON to avoid exposing a user name in SharedPreferences as
 * plaintext.
 */
internal fun CoverageCredentials.encode(): String =
    "${wigleName.length}:${wigleToken.length}:${openCellIdKey.length}:$consent:$wigleName$wigleToken$openCellIdKey"

internal fun parseCredentials(raw: String): CoverageCredentials {
  val parts = raw.split(':', limit = 5)
  if (parts.size != 5 || parts[3] !in setOf("true", "false")) error("invalid envelope")
  val (a, b, c) = parts.take(3).map { it.toInt() }
  val data = parts[4]
  if (a < 0 || b < 0 || c < 0 || a + b + c != data.length) error("invalid envelope")
  val offset = a + b
  return CoverageCredentials(
      wigleName = data.substring(0, a),
      wigleToken = data.substring(a, offset),
      openCellIdKey = data.substring(offset),
      consent = parts[3].toBoolean(),
  )
}
