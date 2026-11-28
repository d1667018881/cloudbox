package com.cloudbox.app.core.data.local.crypto

import android.util.Base64
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份码加解密：用户密码 → PBKDF2 派生密钥 → AES-GCM。
 *
 * ⚠️ 与蓝云原版的**有意偏离**（安全）：原版用硬编码固定密钥
 * `"LanyunByStardew6"`（func.lua:887/1890），意味着任何人拿到备份码都能解开，
 * 等于没加密。这里改为用户密码派生 + 每条随机 salt。
 *
 * ## 两种格式（共存，写入永远用 V2）
 *
 * **V2（当前默认，`CBOX2:` + JSON 信封）**
 * ```
 * {version, algorithm, kdf:{algorithm, iterations, salt}, nonce, mac, ciphertext}
 * ```
 * - KDF：PBKDF2WithHmacSHA256，**600000 次**迭代（V60 起，对齐同类实现的推荐值）
 * - 加密：AES/GCM/NoPadding，128-bit tag；JCE 输出 `ciphertext||tag`，信封里拆成两个字段
 * - **KDF 参数写进信封**：以后调整迭代次数，旧备份仍可解（V1 的致命缺陷就在这）
 * - 迭代数读取时限制在 [MIN_ITERATIONS, MAX_ITERATIONS]：防止恶意备份用极端参数
 *   把设备卡死（KDF 是 CPU 密集的，2e6 次约几秒，超过就没法当"用户可接受"）
 *
 * **V1（历史格式，只读）**：`CBOX1:` + base64(salt[16] | iv[12] | ciphertext+tag)，
 * 迭代 100000。参数不写入，所以**永远不能再改** V1 的常量，否则老备份码解不开。
 *
 * **密码不落盘**：只用于本次加解密；忘记密码则备份码不可恢复（与原版语义一致）。
 * 解密失败统一抛同一句提示，不区分"密码错"和"数据损坏"，避免为离线爆破提供区分信息。
 */
object BackupCrypto {

    private const val PREFIX_V1 = "CBOX1:"
    private const val PREFIX_V2 = "CBOX2:"

    // ---- V2 信封参数 ----
    private const val V2_VERSION = 1
    private const val V2_ALGORITHM = "AES-256-GCM"
    private const val V2_KDF = "PBKDF2WithHmacSHA256"
    private const val V2_ITERATIONS = 600_000
    private const val MIN_ITERATIONS = 1_000
    private const val MAX_ITERATIONS = 2_000_000

    // ---- V1 历史参数（只读，勿改）----
    private const val V1_ITERATIONS = 100_000

    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16
    private const val TAG_BITS = TAG_BYTES * 8

    /** 解密失败的统一提示：不区分"密码错"与"数据损坏" */
    private const val BAD_TOKEN = "密码错误，或备份码已损坏"

    /** 是否为加密备份码（用于恢复时判断要不要问密码） */
    fun isEncryptedToken(text: String): Boolean = text.trim().startsWith("CBOX")

    fun encrypt(plain: String, password: String): String {
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            deriveKey(password, salt, V2_ITERATIONS),
            GCMParameterSpec(TAG_BITS, iv)
        )
        val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val ctLen = sealed.size - TAG_BYTES
        val envelope = JSONObject()
            .put("version", V2_VERSION)
            .put("algorithm", V2_ALGORITHM)
            .put(
                "kdf", JSONObject()
                    .put("algorithm", V2_KDF)
                    .put("iterations", V2_ITERATIONS)
                    .put("salt", encode(salt))
            )
            .put("nonce", encode(iv))
            .put("mac", encode(sealed.copyOfRange(ctLen, sealed.size)))
            .put("ciphertext", encode(sealed.copyOfRange(0, ctLen)))
        return PREFIX_V2 + envelope.toString()
    }

    /** @throws IllegalArgumentException 密码错误 / 数据被篡改 / 格式不识别 */
    fun decrypt(token: String, password: String): String {
        val t = token.trim()
        return when {
            t.startsWith(PREFIX_V2) -> decryptV2(t.removePrefix(PREFIX_V2), password)
            t.startsWith(PREFIX_V1) -> decryptV1(t.removePrefix(PREFIX_V1), password)
            // 未来格式（CBOX3…）落在这里：给一句能指导用户的话，而不是"损坏"
            t.startsWith("CBOX") ->
                throw IllegalArgumentException("备份码来自更新的版本，请升级 App 后再恢复")
            else -> throw IllegalArgumentException(BAD_TOKEN)
        }
    }

    // ==================== V2 ====================

    private fun decryptV2(body: String, password: String): String {
        try {
            val envelope = JSONObject(body)
            require(envelope.optInt("version", -1) == V2_VERSION) { BAD_TOKEN }
            require(envelope.optString("algorithm") == V2_ALGORITHM) { BAD_TOKEN }
            val kdf = envelope.optJSONObject("kdf") ?: throw IllegalArgumentException(BAD_TOKEN)
            require(kdf.optString("algorithm") == V2_KDF) { BAD_TOKEN }
            val iterations = kdf.optInt("iterations", -1)
            require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { BAD_TOKEN }
            val salt = decode(kdf.optString("salt"), SALT_BYTES)
            val iv = decode(envelope.optString("nonce"), IV_BYTES)
            val mac = decode(envelope.optString("mac"), TAG_BYTES)
            val ct = decode(envelope.optString("ciphertext"), null)
            require(ct.isNotEmpty()) { BAD_TOKEN }

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                deriveKey(password, salt, iterations),
                GCMParameterSpec(TAG_BITS, iv)
            )
            // JCE 要求密文与 tag 拼接后一次 doFinal
            return String(cipher.doFinal(ct + mac), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            // require 抛出的也是 IllegalArgumentException（可能带英文细节），统一换成人话
            throw IllegalArgumentException(BAD_TOKEN)
        } catch (e: Exception) {
            throw IllegalArgumentException(BAD_TOKEN)
        }
    }

    // ==================== V1（历史格式，勿删）====================

    private fun decryptV1(body: String, password: String): String {
        val packed = Base64.decode(body, Base64.NO_WRAP)
        require(packed.size > SALT_BYTES + IV_BYTES) { BAD_TOKEN }
        val salt = packed.copyOfRange(0, SALT_BYTES)
        val iv = packed.copyOfRange(SALT_BYTES, SALT_BYTES + IV_BYTES)
        val ct = packed.copyOfRange(SALT_BYTES + IV_BYTES, packed.size)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                deriveKey(password, salt, V1_ITERATIONS),
                GCMParameterSpec(TAG_BITS, iv)
            )
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            throw IllegalArgumentException(BAD_TOKEN)
        }
    }

    // ==================== 公共 ====================

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }

    private fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun decode(text: String, expectedLength: Int?): ByteArray {
        require(text.isNotEmpty()) { BAD_TOKEN }
        val bytes = try {
            Base64.decode(text, Base64.NO_WRAP)
        } catch (e: Exception) {
            throw IllegalArgumentException(BAD_TOKEN)
        }
        if (expectedLength != null) require(bytes.size == expectedLength) { BAD_TOKEN }
        return bytes
    }
}
