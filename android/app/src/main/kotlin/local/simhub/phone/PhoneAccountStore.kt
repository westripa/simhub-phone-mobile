package local.simhub.phone

import android.content.Context
import local.simhub.phone.mobile.DeviceAccess
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class StoredSipAccount(
    val accountKey: String,
    val username: String,
    val authUsername: String,
    val phoneNumber: String = "",
    val domain: String,
    val realm: String,
    val registrarUri: String,
    val transport: String,
    val srtp: String,
    val ha1: String,
    val password: String,
    val registrationExpiresSec: Int,
    val label: String,
    val group: String,
    val enabled: Boolean,
    val isDefault: Boolean,
    val allowSelfSignedTls: Boolean,
    val nullAudio: Boolean,
    val multiplex: Boolean = false,
    val syncKey: String = "",
    val syncOrigin: String = "",
    val syncToken: String = "",
) {
    val displayNumber: String
        get() = phoneNumber.ifBlank { username }

    val phoneIdentity: String
        get() = PhoneAccountStore.canonicalPhoneIdentity(phoneNumber, username)

    val hasCredential: Boolean
        get() = ha1.isNotBlank() || password.isNotBlank()

    fun sipTransportKey(): String = if (multiplex) {
        "mux|$username|$authUsername|$domain|$realm|$registrarUri|$transport|$srtp|$allowSelfSignedTls"
    } else {
        accountKey
    }

    fun configSignature(): String = listOf(
        username,
        authUsername,
        domain,
        realm,
        registrarUri,
        transport,
        srtp,
        ha1,
        password,
        registrationExpiresSec.toString(),
        allowSelfSignedTls.toString(),
        multiplex.toString(),
    ).joinToString("|")

    fun toFlutterMap(registrationState: String, reason: String?): Map<String, Any?> = mapOf(
        "account_key" to accountKey,
        "username" to username,
        "auth_username" to authUsername,
        "phone_number" to phoneNumber,
        "domain" to domain,
        "realm" to realm,
        "registrar_uri" to registrarUri,
        "transport" to transport,
        "srtp" to srtp,
        "label" to label,
        "group" to group,
        "enabled" to enabled,
        "is_default" to isDefault,
        "has_credential" to hasCredential,
        "multiplex" to multiplex,
        "registration" to registrationState,
        "access" to DeviceAccess.access(this),
        "reason" to reason,
    )
}

internal class SipCapacityExceededException(
    val projected: Int,
    val limit: Int,
) : IllegalStateException(
        "无法绑定：本次操作需要同时维持 $projected 条底层 SIP 通道，超过手机端上限（$limit 条），已拒绝本次绑定且未保存任何号码。请改用设备复用模式（device）或先移除部分旧账号。",
    )

/**
 * Persists SIP account metadata in private SharedPreferences while sealing HA1
 * and password secrets with an AndroidKeyStore AES-256-GCM key.
 */
internal object PhoneAccountStore {
    // Bundled libpjsua2.so is compiled with PJSUA_MAX_ACC=8; baresip uses a dynamic UA list.
    const val MAX_LIVE_SIP_TRANSPORTS = 8
    const val MAX_BARESIP_LIVE_TRANSPORTS = 128

    fun maxLiveSipTransports(): Int =
        if (local.simhub.phone.sip.SipCoreFactory.activeEngine() == local.simhub.phone.sip.SipCoreFactory.ENGINE_BARESIP) {
            MAX_BARESIP_LIVE_TRANSPORTS
        } else {
            MAX_LIVE_SIP_TRANSPORTS
        }
    private const val TAG = "PhoneAccountStore"
    private const val PREFS_NAME = "simhub_phone_accounts"
    private const val KEY_ACCOUNTS = "accounts_v1"
    private const val KEY_SECRETS_V2 = "account_secrets_v2"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "simhub_phone_cred_aes_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    private val lock = Any()
    @Volatile private var cachedSecretKey: SecretKey? = null

    fun loadAll(context: Context): List<StoredSipAccount> = synchronized(lock) {
        loadLocked(context)
    }

    private const val DEFAULT_GROUP = "默认分组"
    private val phoneSeparatorRegex = Regex("""[\s\-()]+""")
    private val phoneDigitsRegex = Regex("""^\+?(\d{7,15})$""")

    internal fun canonicalPhoneIdentity(phoneNumber: String, username: String = ""): String {
        val raw = phoneNumber.trim().ifEmpty { username.trim() }
        if (raw.isEmpty()) return ""
        val compact = raw.replace(phoneSeparatorRegex, "")
        return phoneDigitsRegex.matchEntire(compact)?.groupValues?.get(1).orEmpty()
    }

    fun upsert(context: Context, rawList: List<Map<*, *>>): List<StoredSipAccount> =
        synchronized(lock) {
            val slots = loadLocked(context).mapTo(mutableListOf<StoredSipAccount?>()) { it }
            val indexByKey = HashMap<String, Int>(slots.size + rawList.size)
            val indicesByPhone = HashMap<String, MutableList<Int>>(slots.size + rawList.size)
            for (i in slots.indices) {
                val acc = slots[i] ?: continue
                indexByKey[acc.accountKey] = i
                val phoneId = acc.phoneIdentity
                if (phoneId.isNotEmpty()) {
                    indicesByPhone.getOrPut(phoneId) { mutableListOf() }.add(i)
                }
            }
            var activeCount = slots.size

            for (raw in rawList) {
                val parsed = parseIncomingAccount(raw) ?: continue
                val phoneId = parsed.phoneIdentity
                val matched = mutableListOf<Int>()
                val exactIdx = indexByKey[parsed.accountKey]
                if (exactIdx != null && slots[exactIdx] != null) {
                    matched.add(exactIdx)
                }
                if (phoneId.isNotEmpty()) {
                    val phoneMatches = indicesByPhone[phoneId]
                    if (phoneMatches != null) {
                        for (idx in phoneMatches) {
                            if (slots[idx] != null && !matched.contains(idx)) {
                                matched.add(idx)
                            }
                        }
                    }
                }

                if (matched.isNotEmpty()) {
                    val primaryIdx = matched.first()
                    val existing = slots[primaryIdx]!!
                    var wasDefault = false
                    var fallbackLabel = ""
                    var fallbackGroup = DEFAULT_GROUP
                    for (idx in matched) {
                        val item = slots[idx]!!
                        if (item.isDefault) {
                            wasDefault = true
                        }
                        if (fallbackLabel.isEmpty() && item.label.isNotBlank()) {
                            fallbackLabel = item.label.trim()
                        }
                        val itemGroup = item.group.trim().ifEmpty { DEFAULT_GROUP }
                        if (fallbackGroup == DEFAULT_GROUP && itemGroup != DEFAULT_GROUP) {
                            fallbackGroup = itemGroup
                        }
                        indexByKey.remove(item.accountKey)
                        if (idx != primaryIdx) {
                            slots[idx] = null
                            activeCount--
                        }
                    }
                    val keepExistingSecret =
                        !parsed.hasCredential &&
                            existing.accountKey == parsed.accountKey &&
                            existing.hasCredential
                    val incomingGroup = parsed.group.trim().ifEmpty { DEFAULT_GROUP }
                    val resolvedGroup =
                        if (incomingGroup == DEFAULT_GROUP && fallbackGroup != DEFAULT_GROUP) {
                            fallbackGroup
                        } else {
                            incomingGroup
                        }
                    val merged = parsed.copy(
                        ha1 = if (keepExistingSecret) existing.ha1 else parsed.ha1,
                        password = if (keepExistingSecret) existing.password else parsed.password,
                        syncKey = if (keepExistingSecret) existing.syncKey else parsed.syncKey,
                        syncOrigin = if (keepExistingSecret) existing.syncOrigin else parsed.syncOrigin,
                        syncToken = if (keepExistingSecret) existing.syncToken else parsed.syncToken,
                        phoneNumber = parsed.phoneNumber.ifBlank { existing.phoneNumber },
                        label = parsed.label.ifBlank { fallbackLabel },
                        group = resolvedGroup,
                        isDefault = wasDefault,
                    )
                    slots[primaryIdx] = merged
                    indexByKey[merged.accountKey] = primaryIdx
                    val mergedPhoneId = merged.phoneIdentity
                    if (mergedPhoneId.isNotEmpty()) {
                        indicesByPhone[mergedPhoneId] = mutableListOf(primaryIdx)
                    }
                } else {
                    val added = parsed.copy(isDefault = activeCount == 0)
                    val newIdx = slots.size
                    slots.add(added)
                    activeCount++
                    indexByKey[added.accountKey] = newIdx
                    if (phoneId.isNotEmpty()) {
                        indicesByPhone.getOrPut(phoneId) { mutableListOf() }.add(newIdx)
                    }
                }
            }

            val normalized = normalizeDefaults(slots.filterNotNull())
            val projected = countLiveTransports(normalized)
            val limit = maxLiveSipTransports()
            if (projected > limit) {
                throw SipCapacityExceededException(projected, limit)
            }
            saveLocked(context, normalized)
            normalized
        }

    fun updateMeta(
        context: Context,
        accountKey: String,
        label: String?,
        group: String?,
    ): List<StoredSipAccount> = synchronized(lock) {
        val updated = loadLocked(context).map { item ->
            if (item.accountKey != accountKey) {
                item
            } else {
                item.copy(
                    label = label?.trim() ?: item.label,
                    group = group?.trim()?.ifEmpty { "默认分组" } ?: item.group,
                )
            }
        }
        saveLocked(context, updated)
        updated
    }

    fun setEnabled(
        context: Context,
        accountKey: String,
        enabled: Boolean,
    ): List<StoredSipAccount> = synchronized(lock) {
        val updated = loadLocked(context).map { item ->
            if (item.accountKey == accountKey) item.copy(enabled = enabled) else item
        }
        if (enabled) {
            val projected = countLiveTransports(updated)
            val limit = maxLiveSipTransports()
            if (projected > limit) {
                throw SipCapacityExceededException(projected, limit)
            }
        }
        saveLocked(context, updated)
        updated
    }

    private fun countLiveTransports(list: List<StoredSipAccount>): Int {
        val keys = HashSet<String>()
        for (acc in list) {
            if (acc.enabled && acc.hasCredential) {
                keys.add(acc.sipTransportKey())
            }
        }
        return keys.size
    }

    fun selectDefault(context: Context, accountKey: String): List<StoredSipAccount> =
        synchronized(lock) {
            val current = loadLocked(context)
            if (current.none { it.accountKey == accountKey }) return@synchronized current
            val updated = current.map { it.copy(isDefault = it.accountKey == accountKey) }
            saveLocked(context, updated)
            updated
        }

    fun remove(context: Context, accountKey: String): List<StoredSipAccount> =
        removeMany(context, listOf(accountKey))

    fun removeMany(
        context: Context,
        accountKeys: Collection<String>,
    ): List<StoredSipAccount> =
        synchronized(lock) {
            if (accountKeys.isEmpty()) return@synchronized loadLocked(context)
            val keySet = accountKeys.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            if (keySet.isEmpty()) return@synchronized loadLocked(context)
            val current = loadLocked(context).filterNot { keySet.contains(it.accountKey) }
            val normalized = normalizeDefaults(current)
            saveLocked(context, normalized)
            normalized
        }

    private fun parseIncomingAccount(raw: Map<*, *>): StoredSipAccount? {
        val username = raw["username"]?.toString()?.trim().orEmpty()
        val domain = raw["domain"]?.toString()?.trim().orEmpty()
        val registrar = raw["registrar_uri"]?.toString()?.trim().orEmpty()
        if (username.isBlank() || domain.isBlank() || registrar.isBlank()) return null

        val phoneNumber = raw["phone_number"]?.toString()?.trim().orEmpty()
        val multiplex = raw["multiplex"] == true
        val key = raw["account_key"]?.toString()?.trim()?.ifBlank { null }
            ?: if (multiplex && phoneNumber.isNotBlank()) "$username@$domain#$phoneNumber" else "$username@$domain"
        val transport = raw["transport"]?.toString()?.trim()?.lowercase()
            ?.takeIf { it == "tls" || it == "tcp" || it == "udp" } ?: "tls"
        val srtp = raw["srtp"]?.toString()?.trim()?.lowercase()
            ?.takeIf { it == "mandatory" || it == "optional" || it == "disabled" }
            ?: "mandatory"
        val expires = (raw["registration_expires_sec"] as? Number)?.toInt()
            ?.takeIf { it > 0 } ?: 300

        return StoredSipAccount(
            accountKey = key,
            username = username,
            authUsername = raw["auth_username"]?.toString()?.trim().orEmpty(),
            phoneNumber = phoneNumber,
            domain = domain,
            realm = raw["realm"]?.toString()?.trim().orEmpty(),
            registrarUri = registrar,
            transport = transport,
            srtp = srtp,
            ha1 = raw["ha1"]?.toString()?.trim()?.lowercase().orEmpty(),
            password = raw["password"]?.toString().orEmpty(),
            registrationExpiresSec = expires,
            label = raw["label"]?.toString()?.trim().orEmpty(),
            group = raw["group"]?.toString()?.trim()?.ifBlank { "默认分组" } ?: "默认分组",
            enabled = raw["enabled"] != false,
            isDefault = raw["is_default"] == true,
            allowSelfSignedTls = raw["allow_self_signed_tls"] == true,
            nullAudio = raw["null_audio"] == true,
            multiplex = multiplex,
            syncKey = raw["sync_key"]?.toString().orEmpty(),
            syncOrigin = raw["sync_origin"]?.toString().orEmpty(),
            syncToken = raw["sync_token"]?.toString().orEmpty(),
        )
    }

    private fun normalizeDefaults(list: List<StoredSipAccount>): List<StoredSipAccount> {
        if (list.isEmpty()) return emptyList()
        val defaultIdx = list.indexOfFirst { it.isDefault }.let { if (it >= 0) it else 0 }
        return list.mapIndexed { index, acc -> acc.copy(isDefault = index == defaultIdx) }
    }

    private fun loadLocked(context: Context): List<StoredSipAccount> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ACCOUNTS, null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val secretsLookup = loadSecretsMap(prefs.getString(KEY_SECRETS_V2, null).orEmpty())
        val out = mutableListOf<StoredSipAccount>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val username = obj.optString("username", "").trim()
            val domain = obj.optString("domain", "").trim()
            val registrar = obj.optString("registrar_uri", "").trim()
            if (username.isEmpty() || domain.isEmpty() || registrar.isEmpty()) continue
            val secretRef = obj.optString("secret_ref", "")
            val (ha1, password, sync) = if (secretRef.isNotEmpty() && secretsLookup.containsKey(secretRef)) {
                secretsLookup.getValue(secretRef)
            } else {
                decryptSecret(obj.optString("secret", "")).let { Triple(it.first, it.second, "") }
            }
            out.add(
                StoredSipAccount(
                    accountKey = obj.optString("account_key", "$username@$domain"),
                    username = username,
                    authUsername = obj.optString("auth_username", ""),
                    phoneNumber = obj.optString("phone_number", "").trim(),
                    domain = domain,
                    realm = obj.optString("realm", ""),
                    registrarUri = registrar,
                    transport = obj.optString("transport", "tls"),
                    srtp = obj.optString("srtp", "mandatory"),
                    ha1 = ha1,
                    password = password,
                    registrationExpiresSec = obj.optInt("registration_expires_sec", 300),
                    label = obj.optString("label", ""),
                    group = obj.optString("group", "默认分组").ifBlank { "默认分组" },
                    enabled = obj.optBoolean("enabled", true),
                    isDefault = obj.optBoolean("is_default", false),
                    allowSelfSignedTls = obj.optBoolean("allow_self_signed_tls", false),
                    nullAudio = obj.optBoolean("null_audio", false),
                    multiplex = obj.optBoolean("multiplex", false),
                    syncKey = obj.optString("sync_key"),
                    syncOrigin = sync.substringBefore('\u0000', ""),
                    syncToken = sync.substringAfter('\u0000', ""),
                ),
            )
        }
        return normalizeDefaults(out)
    }

    private fun saveLocked(context: Context, list: List<StoredSipAccount>) {
        val array = JSONArray()
        val refByCred = LinkedHashMap<String, String>()
        val secretsObj = JSONObject()
        for (acc in list) {
            val secretRef = if (acc.ha1.isEmpty() && acc.password.isEmpty()) {
                ""
            } else {
                val sync = "${acc.syncOrigin}\u0000${acc.syncToken}"
                val credKey = "${acc.ha1}\u0000${acc.password}\u0000$sync"
                refByCred.getOrPut(credKey) {
                    val ref = "s${refByCred.size}"
                    secretsObj.put(
                        ref,
                        JSONObject().apply {
                            put("ha1", acc.ha1)
                            put("password", acc.password)
                            if (acc.syncToken.isNotEmpty()) put("sync", sync)
                        },
                    )
                    ref
                }
            }
            val obj = JSONObject().apply {
                put("account_key", acc.accountKey)
                put("username", acc.username)
                put("auth_username", acc.authUsername)
                put("phone_number", acc.phoneNumber)
                put("domain", acc.domain)
                put("realm", acc.realm)
                put("registrar_uri", acc.registrarUri)
                put("transport", acc.transport)
                put("srtp", acc.srtp)
                put("registration_expires_sec", acc.registrationExpiresSec)
                put("label", acc.label)
                put("group", acc.group)
                put("enabled", acc.enabled)
                put("is_default", acc.isDefault)
                put("allow_self_signed_tls", acc.allowSelfSignedTls)
                put("null_audio", acc.nullAudio)
                put("multiplex", acc.multiplex)
                if (acc.syncKey.isNotEmpty()) put("sync_key", acc.syncKey)
                if (secretRef.isNotEmpty()) {
                    put("secret_ref", secretRef)
                }
            }
            array.put(obj)
        }
        val encryptedSecrets = if (secretsObj.length() > 0) encryptText(secretsObj.toString()) else ""
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACCOUNTS, array.toString())
            .putString(KEY_SECRETS_V2, encryptedSecrets)
            .apply()
    }

    private fun loadSecretsMap(encoded: String): Map<String, Triple<String, String, String>> {
        if (encoded.isBlank()) return emptyMap()
        val plain = decryptText(encoded)
        if (plain.isEmpty()) return emptyMap()
        return runCatching {
            val obj = JSONObject(plain)
            val map = HashMap<String, Triple<String, String, String>>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val ref = keys.next()
                val item = obj.optJSONObject(ref) ?: continue
                map[ref] = Triple(item.optString("ha1"), item.optString("password"), item.optString("sync"))
            }
            map
        }.onFailure { err ->
            Log.e(TAG, "loadSecretsMap failed", err)
        }.getOrDefault(emptyMap())
    }

    private fun encryptText(plain: String): String {
        if (plain.isEmpty()) return ""
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val dataB64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)
            "$ivB64:$dataB64"
        }.onFailure { err ->
            Log.e(TAG, "encryptText failed", err)
        }.getOrDefault("")
    }

    private fun decryptText(encoded: String): String {
        if (encoded.isBlank()) return ""
        val parts = encoded.split(":", limit = 2)
        if (parts.size != 2) return ""
        return runCatching {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val data = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        }.onFailure { err ->
            Log.e(TAG, "decryptText failed", err)
        }.getOrDefault("")
    }

    private fun decryptSecret(encoded: String): Pair<String, String> {
        val plain = decryptText(encoded)
        if (plain.isEmpty()) return "" to ""
        return runCatching {
            val obj = JSONObject(plain)
            obj.optString("ha1", "") to obj.optString("password", "")
        }.onFailure { err ->
            Log.e(TAG, "decryptSecret failed", err)
        }.getOrDefault("" to "")
    }

    private fun getOrCreateSecretKey(): SecretKey {
        cachedSecretKey?.let { return it }
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) {
            cachedSecretKey = existing
            return existing
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey().also { cachedSecretKey = it }
    }
}
