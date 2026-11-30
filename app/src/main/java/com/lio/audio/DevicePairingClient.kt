package com.audio.lio

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Accountless pairing for the owner's two Android devices.
 *
 * The 256-bit pairing secret is encrypted with an Android Keystore AES-GCM key.
 * Only its SHA-256-derived pair id is used as the public lookup identifier.
 */
internal data class PairedDevice(
    val deviceId: String,
    val label: String,
    val updatedAt: Long,
)

internal object DevicePairingClient {
    private const val PREFS = "lio_audio_pairing"
    private const val SECRET_CIPHER_TEXT = "pair_secret_ciphertext"
    private const val DEVICE_ID_KEY = "device_id"
    private const val KEY_ALIAS = "com.audio.lio.device_pairing.v1"
    private const val PAIRING_CODE_LENGTH = 96
    private const val SECRET_HEX_LENGTH = 64
    private const val DEVICE_ID_LENGTH = 32
    private const val JSON_MEDIA_TYPE = "application/json; charset=utf-8"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    fun currentPairingCode(context: Context): String? {
        val secret = loadSecret(context) ?: return null
        return derivePairId(secret) + secret
    }

    fun createPairingCode(context: Context): String {
        val secretBytes = ByteArray(32)
        SecureRandom().nextBytes(secretBytes)
        val secret = secretBytes.toHex()
        saveSecret(context, secret)
        return derivePairId(secret) + secret
    }

    fun importPairingCode(context: Context, input: String): Boolean {
        val code = input.trim().lowercase().filterNot { it.isWhitespace() || it == '-' }
        if (code.length != PAIRING_CODE_LENGTH || !code.all { it in '0'..'9' || it in 'a'..'f' }) {
            return false
        }
        val pairId = code.take(32)
        val secret = code.drop(32)
        if (secret.length != SECRET_HEX_LENGTH || derivePairId(secret) != pairId) return false
        return runCatching {
            saveSecret(context, secret)
            true
        }.getOrDefault(false)
    }

    fun registerDevice(context: Context, fcmToken: String, onComplete: ((String) -> Unit)? = null) {
        val secret = loadSecret(context) ?: return
        if (fcmToken.length !in 20..4096) {
            onComplete?.invoke("Token thông báo không hợp lệ.")
            return
        }

        val deviceId = getDeviceId(context)
        val label = "Android-" + deviceId.takeLast(4)
        val body = JSONObject()
            .put("deviceId", deviceId)
            .put("fcmToken", fcmToken)
            .put("label", label)

        val request = Request.Builder()
            .url(SignalingConfig.BASE_URL + "/v1/pairings/" + derivePairId(secret) + "/devices")
            .header("Authorization", "Bearer " + secret)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                onComplete?.invoke("Chưa đăng ký được thiết bị: lỗi mạng.")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val payload = it.body?.string().orEmpty()
                    if (it.isSuccessful) {
                        val count = runCatching { JSONObject(payload).optInt("deviceCount", 0) }.getOrDefault(0)
                        onComplete?.invoke("Đã ghép đôi thiết bị. Đang đăng ký " + count + "/2 thiết bị.")
                    } else {
                        val error = runCatching { JSONObject(payload).optString("error") }.getOrDefault("")
                        onComplete?.invoke(
                            when (error) {
                                "device_limit_reached" -> "Mã ghép đôi đã đủ 2 thiết bị."
                                "device_revoked" -> "Thiết bị này đã bị thu hồi; hãy nhập mã ghép đôi mới."
                                "pairing_revoked" -> "Mã ghép đôi đã bị thu hồi; hãy nhập mã mới."
                                "unauthorized" -> "Mã ghép đôi không hợp lệ hoặc đã bị thay đổi."
                                else -> "Chưa đăng ký được thiết bị (" +
                                    (if (error.isBlank()) "lỗi máy chủ" else error) + ")."
                            }
                        )
                    }
                }
            }
        })
    }

    fun currentDeviceId(context: Context): String = getDeviceId(context)

    fun clearLocalPairing(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(SECRET_CIPHER_TEXT)
            .apply()
    }

    fun listDevices(
        context: Context,
        onComplete: (List<PairedDevice>?, String?) -> Unit,
    ) {
        val secret = loadSecret(context)
        if (secret == null) {
            onComplete(null, "Chưa có mã ghép đôi trên điện thoại này.")
            return
        }
        val request = Request.Builder()
            .url(SignalingConfig.BASE_URL + "/v1/pairings/" + derivePairId(secret) + "/devices")
            .header("Authorization", "Bearer " + secret)
            .get()
            .build()
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                onComplete(null, "Không tải được danh sách thiết bị do lỗi mạng.")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val payload = it.body?.string().orEmpty()
                    if (!it.isSuccessful) {
                        val error = runCatching { JSONObject(payload).optString("error") }.getOrDefault("")
                        onComplete(null, when (error) {
                            "pairing_revoked" -> "Mã ghép đôi này đã bị thu hồi."
                            "unauthorized" -> "Mã ghép đôi chưa được đăng ký trên máy chủ."
                            else -> "Không tải được danh sách thiết bị (" +
                                (if (error.isBlank()) "lỗi máy chủ" else error) + ")."
                        })
                        return
                    }
                    val devices = runCatching {
                        val array = JSONObject(payload).optJSONArray("devices") ?: org.json.JSONArray()
                        (0 until array.length()).mapNotNull { index ->
                            val item = array.optJSONObject(index) ?: return@mapNotNull null
                            val id = item.optString("deviceId")
                            if (!id.matches(Regex("^[a-f0-9]{32}$"))) return@mapNotNull null
                            PairedDevice(
                                deviceId = id,
                                label = item.optString("label", "Android"),
                                updatedAt = item.optLong("updatedAt", 0L),
                            )
                        }
                    }.getOrElse {
                        onComplete(null, "Dữ liệu danh sách thiết bị không hợp lệ.")
                        return
                    }
                    onComplete(devices, null)
                }
            }
        })
    }

    fun removeDevice(
        context: Context,
        deviceId: String,
        onComplete: (Boolean, String) -> Unit,
    ) {
        val secret = loadSecret(context)
        if (secret == null) {
            onComplete(false, "Chưa có mã ghép đôi trên điện thoại này.")
            return
        }
        if (!deviceId.matches(Regex("^[a-f0-9]{32}$"))) {
            onComplete(false, "Mã thiết bị không hợp lệ.")
            return
        }
        val body = JSONObject().put("deviceId", deviceId)
        val request = Request.Builder()
            .url(SignalingConfig.BASE_URL + "/v1/pairings/" + derivePairId(secret) + "/devices")
            .header("Authorization", "Bearer " + secret)
            .delete(body.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
            .build()
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                onComplete(false, "Không thu hồi được thiết bị do lỗi mạng.")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val payload = it.body?.string().orEmpty()
                    if (it.isSuccessful) {
                        val count = runCatching { JSONObject(payload).optInt("deviceCount", 0) }.getOrDefault(0)
                        onComplete(true, "Đã thu hồi thiết bị. Còn " + count + "/2 thiết bị.")
                    } else {
                        val error = runCatching { JSONObject(payload).optString("error") }.getOrDefault("")
                        onComplete(false, when (error) {
                            "device_not_found" -> "Thiết bị không còn trong danh sách."
                            "pairing_revoked" -> "Mã ghép đôi đã bị thu hồi."
                            else -> "Không thu hồi được thiết bị (" +
                                (if (error.isBlank()) "lỗi máy chủ" else error) + ")."
                        })
                    }
                }
            }
        })
    }

    fun rotatePairingCode(
        context: Context,
        fcmToken: String,
        onComplete: (String?, String) -> Unit,
    ) {
        if (fcmToken.length !in 20..4096) {
            onComplete(null, "Chưa lấy được token FCM hợp lệ; chưa thay đổi mã ghép đôi.")
            return
        }

        fun createAndRegisterNewCode() {
            val newCode = try {
                createPairingCode(context)
            } catch (_: Exception) {
                onComplete(null, "Không tạo được mã ghép đôi mới trên thiết bị.")
                return
            }
            registerDevice(context, fcmToken) { status ->
                onComplete(newCode, status)
            }
        }

        val oldSecret = loadSecret(context)
        if (oldSecret == null) {
            createAndRegisterNewCode()
            return
        }

        val request = Request.Builder()
            .url(SignalingConfig.BASE_URL + "/v1/pairings/" + derivePairId(oldSecret))
            .header("Authorization", "Bearer " + oldSecret)
            .delete()
            .build()
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                onComplete(null, "Không thể thu hồi mã cũ do lỗi mạng; mã hiện tại vẫn được giữ.")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) {
                        val payload = it.body?.string().orEmpty()
                        val error = runCatching { JSONObject(payload).optString("error") }.getOrDefault("")
                        onComplete(null, "Không thể thu hồi mã cũ (" +
                            (if (error.isBlank()) "lỗi máy chủ" else error) +
                            "); mã hiện tại vẫn được giữ.")
                        return
                    }
                    createAndRegisterNewCode()
                }
            }
        })
    }

    /**
     * Called on AudioCallService's worker executor after a room has been created.
     * A null result means this device has not been paired; callers can still share
     * the temporary room code manually.
     */
    fun sendInviteBlocking(context: Context, roomCode: String): String? {
        val secret = loadSecret(context) ?: return null
        if (!roomCode.matches(Regex(SignalingConfig.ROOM_CODE_PATTERN))) {
            return "Không gửi được lời mời: mã phòng không hợp lệ."
        }

        val body = JSONObject()
            .put("deviceId", getDeviceId(context))
            .put("roomCode", roomCode)
        val request = Request.Builder()
            .url(SignalingConfig.BASE_URL + "/v1/pairings/" + derivePairId(secret) + "/invite")
            .header("Authorization", "Bearer " + secret)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                val payload = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    "Đã gửi lời mời đến điện thoại còn lại."
                } else {
                    val error = runCatching { JSONObject(payload).optString("error") }.getOrDefault("")
                    "Chưa gửi được lời mời (" +
                        (if (error.isBlank()) "lỗi máy chủ" else error) +
                        "). Bạn vẫn có thể chia sẻ mã phòng thủ công."
                }
            }
        } catch (_: Exception) {
            "Chưa gửi được lời mời do lỗi mạng. Bạn vẫn có thể chia sẻ mã phòng thủ công."
        }
    }

    private fun getDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(DEVICE_ID_KEY, null)
        if (!existing.isNullOrBlank() && existing.length == DEVICE_ID_LENGTH) return existing

        val created = UUID.randomUUID().toString().replace("-", "")
        prefs.edit().putString(DEVICE_ID_KEY, created).apply()
        return created
    }

    private fun derivePairId(secret: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(secret.toByteArray(StandardCharsets.US_ASCII))
        return digest.toHex().take(32)
    }

    private fun saveSecret(context: Context, secret: String) {
        require(secret.length == SECRET_HEX_LENGTH && secret.all { it in '0'..'9' || it in 'a'..'f' })
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKeystoreKey())
        val ciphertext = cipher.doFinal(secret.toByteArray(StandardCharsets.US_ASCII))
        val payload = cipher.iv + ciphertext
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(SECRET_CIPHER_TEXT, Base64.encodeToString(payload, Base64.NO_WRAP))
            .apply()
    }

    private fun loadSecret(context: Context): String? {
        val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(SECRET_CIPHER_TEXT, null) ?: return null
        return runCatching {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            require(payload.size > 12)
            val iv = payload.copyOfRange(0, 12)
            val ciphertext = payload.copyOfRange(12, payload.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKeystoreKey(), GCMParameterSpec(128, iv))
            val value = String(cipher.doFinal(ciphertext), StandardCharsets.US_ASCII)
            require(value.length == SECRET_HEX_LENGTH && value.all { it in '0'..'9' || it in 'a'..'f' })
            value
        }.getOrNull()
    }

    private fun getOrCreateKeystoreKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private fun ByteArray.toHex(): String =
        joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
}
