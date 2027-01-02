package org.yaqmc.android.nativeui

import androidx.compose.runtime.Immutable
import org.json.JSONObject
import org.yaqmc.android.R

@Immutable
internal data class AccountUi(
    val state: String = "guest", val nickname: String = "", val avatar: String = "",
    val qr: String = "", val attempt: String = "", val canFavorite: Boolean = false,
    val identity: String = "", val entitlement: JSONObject? = null, val revision: Long = 0,
    val capabilities: JSONObject = JSONObject(), val expiresAt: Long? = null,
    val upstreamCode: Int? = null,
    val errorReason: String = "",
    val providerId: String = "qqmusic", val profileId: String = "default",
) {
    private val entitlementKey: String = entitlement?.toString().orEmpty()
    private val capabilitiesKey: String = capabilities.toString()

    val authenticated: Boolean get() = state == "authenticated"
    val loginPending: Boolean get() = state in setOf("starting-login", "waiting-for-scan", "waiting-for-confirmation")
    val needsLogin: Boolean get() = state in setOf("guest", "session-expired", "reauthentication-required", "expired", "cancelled", "rejected")
    fun canRead(kind: String): Boolean = capabilities.optBoolean(when (kind) {
        "favorites" -> "favoriteRead"; "recent" -> "recentHistoryRead"; else -> "playlistRead"
    })
    fun owns(track: Track): Boolean = track.providerId == providerId && track.profileId == profileId
    fun canFavorite(track: Track): Boolean = authenticated && canFavorite && owns(track) && track.writable
    fun canWrite(track: Track): Boolean = authenticated && capabilities.optBoolean("playlistWrite") && owns(track) && track.writable

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AccountUi) return false
        return state == other.state &&
            nickname == other.nickname &&
            avatar == other.avatar &&
            qr == other.qr &&
            attempt == other.attempt &&
            canFavorite == other.canFavorite &&
            identity == other.identity &&
            entitlementKey == other.entitlementKey &&
            revision == other.revision &&
            capabilitiesKey == other.capabilitiesKey &&
            expiresAt == other.expiresAt &&
            upstreamCode == other.upstreamCode &&
            errorReason == other.errorReason &&
            providerId == other.providerId &&
            profileId == other.profileId
    }

    override fun hashCode(): Int {
        var result = state.hashCode()
        result = 31 * result + nickname.hashCode()
        result = 31 * result + avatar.hashCode()
        result = 31 * result + qr.hashCode()
        result = 31 * result + attempt.hashCode()
        result = 31 * result + canFavorite.hashCode()
        result = 31 * result + identity.hashCode()
        result = 31 * result + entitlementKey.hashCode()
        result = 31 * result + revision.hashCode()
        result = 31 * result + capabilitiesKey.hashCode()
        result = 31 * result + (expiresAt?.hashCode() ?: 0)
        result = 31 * result + (upstreamCode ?: 0)
        result = 31 * result + errorReason.hashCode()
        result = 31 * result + providerId.hashCode()
        result = 31 * result + profileId.hashCode()
        return result
    }

    companion object {
        fun parse(value: JSONObject): AccountUi {
            val profile = value.optJSONObject("profile")
            val capabilities = value.optJSONObject("capabilities") ?: JSONObject()
            val upstreamCode = if (value.isNull("upstreamCode")) null else (value.opt("upstreamCode") as? Number)?.toInt()
            return AccountUi(value.text("state", "guest"), profile?.text("nickname").orEmpty(), profile?.text("avatarUrl").orEmpty(),
                value.text("qrImageDataUri"), value.text("attemptId"), capabilities.optBoolean("favoriteWrite"),
                profile?.text("maskedIdentity").orEmpty(), value.optJSONObject("entitlement"), value.optLong("revision"), capabilities,
                if (value.isNull("expiresAtMs")) null else value.optLong("expiresAtMs"),
                upstreamCode, value.text("errorReason"), value.text("providerId", "qqmusic"), value.text("profileId", "default"))
        }
    }
}

private val TerminalLoginErrorStates = setOf(
    "protocol-error",
    "network-error",
    "rejected",
    "expired",
    "cancelled",
    "secure-store-unavailable",
)

internal fun accountStatusText(account: AccountUi): NativeText =
    accountStatusText(account.state, account.upstreamCode, account.errorReason)

internal fun accountStatusText(
    state: String,
    upstreamCode: Int? = null,
    errorReason: String = "",
): NativeText = when (state) {
    "authenticated" -> NativeText(R.string.native_authenticated)
    "restoring-session" -> NativeText(R.string.native_restoring)
    "starting-login" -> NativeText(R.string.native_starting_login)
    "waiting-for-scan" -> NativeText(R.string.native_waiting_scan)
    "waiting-for-confirmation" -> NativeText(R.string.native_waiting_confirmation)
    "guest" -> NativeText(R.string.native_guest_mode)
    "session-expired", "reauthentication-required" -> NativeText(R.string.native_session_expired)
    "expired" -> NativeText(R.string.native_login_expired)
    "cancelled" -> NativeText(R.string.native_login_cancelled)
    "rejected" -> NativeText(R.string.native_login_rejected)
    "protocol-error" -> protocolErrorText(upstreamCode, errorReason)
    "network-error" -> when (errorReason) {
        "rate-limited" -> NativeText(R.string.native_login_rate_limited)
        "timeout" -> NativeText(R.string.native_login_timeout)
        else -> NativeText(R.string.native_login_network)
    }
    "secure-store-unavailable" -> NativeText(R.string.native_secure_store)
    else -> NativeText(R.string.native_sign_in_again)
}

private fun protocolErrorText(upstreamCode: Int?, errorReason: String): NativeText {
    val byCode = when (upstreamCode) {
        20279 -> R.string.native_login_device_limit
        104604 -> R.string.native_login_rate_limited
        20450 -> R.string.native_login_account_banned
        20277, 20278 -> R.string.native_login_account_restricted
        20272, 20274 -> R.string.native_login_account_binding
        20261 -> R.string.native_login_params_invalid
        20271 -> R.string.native_phone_code_invalid
        1000, 104400, 104401 -> R.string.native_login_auth_expired
        else -> null
    }
    if (byCode != null) return NativeText(byCode)

    val byReason = when (errorReason) {
        "device-limit" -> R.string.native_login_device_limit
        "rate-limited" -> R.string.native_login_rate_limited
        "account-banned" -> R.string.native_login_account_banned
        "account-restricted" -> R.string.native_login_account_restricted
        "account-binding-required" -> R.string.native_login_account_binding
        "login-params-invalid" -> R.string.native_login_params_invalid
        "verification-code-invalid" -> R.string.native_phone_code_invalid
        "authentication-expired" -> R.string.native_login_auth_expired
        "storage-failure" -> R.string.native_secure_store
        "schema-changed" -> R.string.native_login_schema_changed
        "malformed-response" -> R.string.native_login_malformed_response
        else -> null
    }
    if (byReason != null) return NativeText(byReason)

    if (upstreamCode != null && upstreamCode != 0 && upstreamCode != -1) {
        return NativeText(R.string.native_login_upstream_code, upstreamCode)
    }
    return NativeText(R.string.native_login_protocol)
}

@Immutable
internal data class PhoneLoginUi(
    val open: Boolean = false,
    val countryCode: String = "86",
    val phone: String = "",
    val code: String = "",
    val sending: Boolean = false,
    val verifying: Boolean = false,
    val attemptId: String = "",
    val expiresAtMs: Long? = null,
    val resendAtMs: Long? = null,
    val securityUrl: String = "",
    val securityAutoLaunch: Boolean = false,
    val securityAutoLaunchUsed: Boolean = false,
    val notice: NativeText? = null,
    val error: NativeText? = null,
) {
    val busy: Boolean get() = sending || verifying
    val hasAttempt: Boolean get() = attemptId.isNotBlank()
    val normalizedPhone: String get() = phoneDigits(phone, 20)
    val normalizedCountryCode: Int? get() =
        countryCode.toIntOrNull()?.takeIf { it in 1..999 }
    val validPhone: Boolean get() = normalizedPhone.length in 5..20 && normalizedCountryCode != null
    val validCode: Boolean get() = code.length in 4..8
}

/** Phone inputs accept digits only and stay bounded before they reach Core. */
internal fun phoneDigits(value: String, maxLength: Int): String = value.filter { it in '0'..'9' }.take(maxLength)

internal fun phoneLoginErrorText(error: Exception): NativeText {
    val failure = error as? CoreFailure
    val code = failure?.detailCode ?: failure?.code
    return when (code) {
        "verification-code-invalid" -> NativeText(R.string.native_phone_code_invalid)
        "device-limit" -> NativeText(R.string.native_login_device_limit)
        "rate-limited" -> NativeText(R.string.native_phone_rate_limited)
        "account-banned" -> NativeText(R.string.native_login_account_banned)
        "account-restricted" -> NativeText(R.string.native_login_account_restricted)
        "account-binding-required" -> NativeText(R.string.native_login_account_binding)
        "login-params-invalid" -> NativeText(R.string.native_login_params_invalid)
        "storage-failure" -> NativeText(R.string.native_secure_store)
        "schema-changed" -> NativeText(R.string.native_login_schema_changed)
        "malformed-response" -> NativeText(R.string.native_login_malformed_response)
        "invalid-request" -> NativeText(R.string.native_phone_invalid)
        "timeout", "core.timeout" -> NativeText(R.string.native_timeout)
        "offline", "unavailable", "network-error", "core.unavailable" -> NativeText(R.string.native_login_network)
        "authorization-rejected" -> NativeText(R.string.native_login_rejected)
        "cancelled" -> NativeText(R.string.native_login_cancelled)
        "authentication-expired" -> NativeText(R.string.native_session_expired)
        else -> NativeText(R.string.native_login_protocol)
    }
}

internal fun loginCommandErrorText(error: Exception, account: AccountUi? = null): NativeText {
    val failure = error as? CoreFailure
    val code = failure?.detailCode ?: failure?.code
    val direct = when (code) {
        "device-limit" -> NativeText(R.string.native_login_device_limit)
        "rate-limited" -> NativeText(R.string.native_login_rate_limited)
        "account-banned" -> NativeText(R.string.native_login_account_banned)
        "account-restricted" -> NativeText(R.string.native_login_account_restricted)
        "account-binding-required" -> NativeText(R.string.native_login_account_binding)
        "login-params-invalid" -> NativeText(R.string.native_login_params_invalid)
        "storage-failure" -> NativeText(R.string.native_secure_store)
        "schema-changed" -> NativeText(R.string.native_login_schema_changed)
        "malformed-response" -> NativeText(R.string.native_login_malformed_response)
        "timeout", "core.timeout" -> NativeText(R.string.native_login_timeout)
        "offline", "unavailable", "core.unavailable" -> NativeText(R.string.native_login_network)
        "authorization-rejected" -> NativeText(R.string.native_login_rejected)
        "cancelled" -> NativeText(R.string.native_login_cancelled)
        "authentication-expired" -> NativeText(R.string.native_login_auth_expired)
        "native.login.invalid" -> NativeText(R.string.native_login_invalid)
        "native.login.config" -> NativeText(R.string.native_login_config_invalid)
        else -> null
    }
    if (direct != null) return direct
    if (account != null && account.state in TerminalLoginErrorStates) {
        return accountStatusText(account)
    }
    return NativeText(R.string.native_login_protocol)
}

/** A rejected code, a transient network failure and throttling all keep the active attempt usable. */
internal fun phoneAttemptKeepsRetries(error: Exception): Boolean {
    val failure = error as? CoreFailure
    val code = failure?.detailCode ?: failure?.code
    return code in setOf("verification-code-invalid", "rate-limited", "timeout", "core.timeout", "offline")
}

internal fun safePhoneSecurityUrl(value: String): String? {
    val url = value.trim()
    if (url.isEmpty() || url.length > 2_048 || url.any { it.isWhitespace() || it.isISOControl() }) return null
    return runCatching {
        val uri = java.net.URI(url)
        url.takeIf { uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() && uri.userInfo == null }
    }.getOrNull()
}

internal enum class PhoneSecurityNavigationAction {
    AllowMain,
    AllowSubframe,
    Block,
    Verified,
    Rejected,
}

internal fun resolvePhoneSecurityNavigation(
    url: String,
    scheme: String?,
    isForMainFrame: Boolean,
): PhoneSecurityNavigationAction {
    parsePhoneSecurityBridgeStatus(url)?.let { status ->
        return if (status == PhoneSecurityBridgeStatus.Verified) {
            PhoneSecurityNavigationAction.Verified
        } else {
            PhoneSecurityNavigationAction.Rejected
        }
    }
    if (isForMainFrame) {
        return if (safePhoneSecurityUrl(url) != null) {
            PhoneSecurityNavigationAction.AllowMain
        } else {
            PhoneSecurityNavigationAction.Block
        }
    }
    return if (scheme?.lowercase() in setOf("https", "about", "blob", "data")) {
        PhoneSecurityNavigationAction.AllowSubframe
    } else {
        PhoneSecurityNavigationAction.Block
    }
}

internal enum class PhoneSecurityBridgeStatus { Verified, Rejected }

private const val PHONE_SECURITY_BRIDGE_METHOD = "setSecureVerificationStatus"
private val PHONE_SECURITY_BRIDGE_URL = Regex("(?i)(?:^|[\\s\"'`])(qqmusic://[^\\s\"'<>`]+)")

/**
 * Reads the completion event emitted by QQ Music's security verification page.
 * The official Android client handles this through `ui.setSecureVerificationStatus`;
 * status 0 closes the page as verified, while any other terminal status is rejected.
 */
internal fun parsePhoneSecurityBridgeStatus(raw: String): PhoneSecurityBridgeStatus? {
    val message = raw.trim()
    if (message.isEmpty() || message.length > 16_384) return null
    parsePhoneSecurityConsolePayload(message)?.let { return it }
    val url = PHONE_SECURITY_BRIDGE_URL.find(message)?.groupValues?.get(1) ?: return null
    return runCatching { parsePhoneSecurityBridgeUrl(url) }.getOrNull()
}

private fun parsePhoneSecurityBridgeUrl(value: String): PhoneSecurityBridgeStatus? {
    val uri = java.net.URI(value)
    if (!uri.scheme.equals("qqmusic", ignoreCase = true) || !uri.host.equals("qq.com", ignoreCase = true)) return null
    val segments = uri.path?.trim('/')?.split('/') ?: return null
    if (segments.size != 2 || !segments[0].equals("ui", ignoreCase = true) ||
        !segments[1].equals(PHONE_SECURITY_BRIDGE_METHOD, ignoreCase = true)) return null
    val encodedPayload = uri.rawQuery?.split('&')?.firstNotNullOfOrNull { part ->
        part.takeIf { it.startsWith("p=") }?.substringAfter('=')
    } ?: return null
    val decoded = java.net.URLDecoder.decode(encodedPayload, Charsets.UTF_8.name())
    return phoneSecurityJsonStatus(JSONObject(decoded))
}

private fun parsePhoneSecurityConsolePayload(value: String): PhoneSecurityBridgeStatus? {
    if (!value.startsWith('{')) return null
    return runCatching {
        val payload = JSONObject(value)
        val handler = payload.optString("handlerName")
        if (handler != PHONE_SECURITY_BRIDGE_METHOD && handler != "ui.$PHONE_SECURITY_BRIDGE_METHOD") {
            return@runCatching null
        }
        val data = parsePhoneSecurityData(payload.opt("data")) ?: return@runCatching null
        phoneSecurityJsonStatus(data)
    }.getOrNull()
}

private fun parsePhoneSecurityData(value: Any?): JSONObject? = when (value) {
    is JSONObject -> value
    is org.json.JSONArray -> value.optJSONObject(0)
    is String -> runCatching {
        val trimmed = value.trim()
        when {
            trimmed.startsWith('{') -> JSONObject(trimmed)
            trimmed.startsWith('[') -> org.json.JSONArray(trimmed).optJSONObject(0)
            else -> null
        }
    }.getOrNull()
    else -> null
}

private fun phoneSecurityJsonStatus(payload: JSONObject): PhoneSecurityBridgeStatus? {
    if (!payload.has("status")) return null
    val status = payload.opt("status")?.toString()?.toIntOrNull() ?: return null
    return if (status == 0) PhoneSecurityBridgeStatus.Verified else PhoneSecurityBridgeStatus.Rejected
}

@Immutable
internal data class PlaylistPickerState(val track: Track, val playlists: List<CatalogItem> = emptyList(), val cursor: String? = null,
    val loaded: Boolean = false, val loading: Boolean = true, val error: NativeText? = null, val stale: Boolean = false)

internal fun JSONObject.canEdit(capability: String): Boolean = optJSONObject("capabilities")?.optBoolean(capability) == true

internal fun validPlaylistTitle(value: String): Boolean {
    val title = value.trim()
    return title.isNotBlank() && title.codePointCount(0, title.length) <= 80 && title.codePoints().noneMatch {
        Character.getType(it) in setOf(Character.CONTROL.toInt(), Character.FORMAT.toInt())
    }
}

internal fun membershipTier(value: String): Int = when (value) {
    "free" -> R.string.native_tier_free; "green-diamond" -> R.string.native_tier_green
    "super-vip" -> R.string.native_tier_super; else -> R.string.native_unknown
}
internal fun membershipState(value: String): Int = when (value) {
    "active" -> R.string.native_membership_active; "expired" -> R.string.native_membership_expired
    "inactive" -> R.string.native_membership_inactive; else -> R.string.native_unknown
}
internal fun secondaryEntitlement(value: String): Int? = when (value) {
    "luxury-green-diamond" -> R.string.native_secondary_luxury
    "annual-green-diamond" -> R.string.native_secondary_annual
    "annual-luxury-green-diamond" -> R.string.native_secondary_annual_luxury
    "star" -> R.string.native_secondary_star; "annual-star" -> R.string.native_secondary_annual_star
    "eight-platform" -> R.string.native_secondary_eight; "twelve-platform" -> R.string.native_secondary_twelve
    "family" -> R.string.native_secondary_family; "child" -> R.string.native_secondary_child
    "trial" -> R.string.native_secondary_trial; "couple" -> R.string.native_secondary_couple
    "ad-free" -> R.string.native_secondary_ad_free; else -> null
}
