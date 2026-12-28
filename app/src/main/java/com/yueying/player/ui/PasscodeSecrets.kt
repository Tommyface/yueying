package com.yueying.player.ui

/** 成人模式口令哈希与 bilio 凭据加解密（L批自 MainActivity 拆出，行为不变）。 */

/** 口令哈希（P3-2）：随机盐 + 迭代 SHA-256，不再明文存 prefs。 */
internal fun hashPasscode(pass: String, saltHex: String): String {
    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun unhex(h: String) = ByteArray(h.length / 2) {
        h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    var digest = unhex(saltHex) + pass.toByteArray(Charsets.UTF_8)
    repeat(50_000) {
        digest = java.security.MessageDigest.getInstance("SHA-256").digest(digest)
    }
    return hex(digest)
}
internal fun newPasscodeRecord(pass: String): String {
    val salt = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
    val saltHex = salt.joinToString("") { "%02x".format(it) }
    return "v1:$saltHex:${hashPasscode(pass, saltHex)}"
}
internal fun verifyPasscodeRecord(record: String, pass: String): Boolean {
    // 记录损坏（盐非 hex/奇数长度/哈希截断）一律判不通过且不抛错：
    // 旧实现 unhex 直接抛 NumberFormatException，点「进入成人模式」
    // 即崩、且口令清除入口在成人模式内，用户被永久锁死。fail-closed
    // 不放行，但 App 不崩（诊断/清数据仍可达）。
    val parts = record.split(":")
    if (parts.size != 3 || parts[0] != "v1") return false
    val hex = Regex("[0-9a-fA-F]+")
    if (parts[1].length !in 16..128 || parts[1].length % 2 != 0 ||
        !hex.matches(parts[1])) return false
    if (parts[2].length != 64 || !hex.matches(parts[2])) return false
    return runCatching {
        java.security.MessageDigest.isEqual(
            hashPasscode(pass, parts[1]).toByteArray(),
            parts[2].lowercase().toByteArray())
    }.getOrDefault(false)
}

/** bilio 密码 Keystore 加密（P3-2）：AES-GCM 密钥不出 Keystore，
 *  prefs 只存 iv:密文（Base64）；失败返回 null，调用方不得回退明文落盘。 */
internal fun bilioKey(): javax.crypto.SecretKey {
    val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (ks.getEntry("yueying_bilio", null) as? java.security.KeyStore.SecretKeyEntry)
        ?.let { return it.secretKey }
    val gen = javax.crypto.KeyGenerator.getInstance(
        android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    gen.init(android.security.keystore.KeyGenParameterSpec.Builder(
        "yueying_bilio",
        android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
            android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(
            android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256).build())
    return gen.generateKey()
}
internal fun encryptSecret(plain: String): String? = runCatching {
    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, bilioKey())
    val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
    android.util.Base64.encodeToString(cipher.iv, android.util.Base64.NO_WRAP) +
        ":" + android.util.Base64.encodeToString(ct, android.util.Base64.NO_WRAP)
}.getOrNull()
internal fun decryptSecret(record: String): String? = runCatching {
    val (ivB64, ctB64) = record.split(":", limit = 2)
    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(javax.crypto.Cipher.DECRYPT_MODE, bilioKey(),
        javax.crypto.spec.GCMParameterSpec(128,
            android.util.Base64.decode(ivB64, android.util.Base64.NO_WRAP)))
    String(cipher.doFinal(
        android.util.Base64.decode(ctB64, android.util.Base64.NO_WRAP)),
        Charsets.UTF_8)
}.getOrNull()
