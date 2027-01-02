package org.yaqmc.android.nativeui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.yaqmc.android.R

class NativeAccountModelsTest {
    @Test fun phoneInputStaysDigitsAndValidates() {
        assertEquals("13800138000", phoneDigits("138-0013-8000", 20))
        assertEquals("123", phoneDigits("12a34", 3))

        val state = PhoneLoginUi(open = true, phone = "13800138000", code = "123456")
        assertTrue(state.validPhone)
        assertTrue(state.validCode)
        assertEquals(86, state.normalizedCountryCode)
        assertFalse(PhoneLoginUi(countryCode = "").validPhone)
        assertFalse(PhoneLoginUi(phone = "1234").validPhone)
        assertFalse(PhoneLoginUi(code = "123").validCode)
    }

    @Test fun commandErrorDetailPreservesProviderCode() {
        try {
            decodeEnvelope("""{"ok":false,"error":{"code":"core.command_error","message":"verification failed","retryable":false,"details":{"code":"verification-code-invalid","message":"bad code","retryable":false}}}""")
            org.junit.Assert.fail("expected failure")
        } catch (error: CoreFailure) {
            assertEquals("core.command_error", error.code)
            assertEquals("verification-code-invalid", error.detailCode)
        }
    }

    @Test fun phoneErrorsMapToActionableMessages() {
        val invalid = CoreFailure("core.command_error", "", detailCode = "verification-code-invalid")
        assertEquals(R.string.native_phone_code_invalid, phoneLoginErrorText(invalid).resource)
        assertTrue(phoneAttemptKeepsRetries(invalid))

        val deviceLimit = CoreFailure("core.command_error", "", detailCode = "device-limit")
        assertEquals(R.string.native_login_device_limit, phoneLoginErrorText(deviceLimit).resource)
        assertFalse(phoneAttemptKeepsRetries(deviceLimit))

        val throttled = CoreFailure("core.command_error", "", detailCode = "rate-limited")
        assertEquals(R.string.native_phone_rate_limited, phoneLoginErrorText(throttled).resource)
        assertTrue(phoneAttemptKeepsRetries(throttled))

        assertEquals(R.string.native_phone_invalid,
            phoneLoginErrorText(CoreFailure("core.command_error", "", detailCode = "invalid-request")).resource)
        assertEquals(R.string.native_login_account_banned,
            phoneLoginErrorText(CoreFailure("core.command_error", "", detailCode = "account-banned")).resource)
        assertEquals(R.string.native_login_account_restricted,
            phoneLoginErrorText(CoreFailure("core.command_error", "", detailCode = "account-restricted")).resource)
        assertEquals(R.string.native_login_account_binding,
            phoneLoginErrorText(CoreFailure("core.command_error", "", detailCode = "account-binding-required")).resource)
        assertEquals(R.string.native_login_params_invalid,
            phoneLoginErrorText(CoreFailure("core.command_error", "", detailCode = "login-params-invalid")).resource)
        assertEquals(R.string.native_secure_store,
            phoneLoginErrorText(CoreFailure("core.command_error", "", detailCode = "storage-failure")).resource)
        assertEquals(R.string.native_login_schema_changed,
            phoneLoginErrorText(CoreFailure("core.command_error", "", detailCode = "schema-changed")).resource)
        assertEquals(R.string.native_login_malformed_response,
            phoneLoginErrorText(CoreFailure("core.command_error", "", detailCode = "malformed-response")).resource)
        assertEquals(R.string.native_login_protocol, phoneLoginErrorText(IllegalStateException("unexpected")).resource)
    }

    @Test fun accountStatusTextSurfacesSpecificUpstreamCodesAndReasons() {
        assertEquals(R.string.native_login_device_limit, accountStatusText("protocol-error", 20279).resource)
        assertEquals(R.string.native_login_rate_limited, accountStatusText("protocol-error", 104604).resource)
        assertEquals(R.string.native_login_account_banned, accountStatusText("protocol-error", 20450).resource)
        assertEquals(R.string.native_login_account_restricted, accountStatusText("protocol-error", 20277).resource)
        assertEquals(R.string.native_login_account_restricted, accountStatusText("protocol-error", 20278).resource)
        assertEquals(R.string.native_login_account_binding, accountStatusText("protocol-error", 20272).resource)
        assertEquals(R.string.native_login_account_binding, accountStatusText("protocol-error", 20274).resource)
        assertEquals(R.string.native_login_params_invalid, accountStatusText("protocol-error", 20261).resource)
        assertEquals(R.string.native_phone_code_invalid, accountStatusText("protocol-error", 20271).resource)
        assertEquals(R.string.native_login_auth_expired, accountStatusText("protocol-error", 1000).resource)
        assertEquals(R.string.native_login_auth_expired, accountStatusText("protocol-error", 104400).resource)
        assertEquals(R.string.native_login_auth_expired, accountStatusText("protocol-error", 104401).resource)

        assertEquals(R.string.native_login_device_limit, accountStatusText("protocol-error", null, "device-limit").resource)
        assertEquals(R.string.native_login_rate_limited, accountStatusText("protocol-error", null, "rate-limited").resource)
        assertEquals(R.string.native_login_account_banned, accountStatusText("protocol-error", null, "account-banned").resource)
        assertEquals(R.string.native_login_account_restricted, accountStatusText("protocol-error", null, "account-restricted").resource)
        assertEquals(R.string.native_login_account_binding, accountStatusText("protocol-error", null, "account-binding-required").resource)
        assertEquals(R.string.native_login_params_invalid, accountStatusText("protocol-error", null, "login-params-invalid").resource)
        assertEquals(R.string.native_phone_code_invalid, accountStatusText("protocol-error", null, "verification-code-invalid").resource)
        assertEquals(R.string.native_login_auth_expired, accountStatusText("protocol-error", null, "authentication-expired").resource)
        assertEquals(R.string.native_secure_store, accountStatusText("protocol-error", null, "storage-failure").resource)
        assertEquals(R.string.native_login_schema_changed, accountStatusText("protocol-error", null, "schema-changed").resource)
        assertEquals(R.string.native_login_malformed_response, accountStatusText("protocol-error", null, "malformed-response").resource)

        val unknownCode = accountStatusText("protocol-error", 20999, "provider-failure")
        assertEquals(R.string.native_login_upstream_code, unknownCode.resource)
        assertEquals(listOf(20999), unknownCode.arguments)

        assertEquals(R.string.native_login_protocol, accountStatusText("protocol-error", -1).resource)
        assertEquals(R.string.native_login_protocol, accountStatusText("protocol-error", 0).resource)
        assertEquals(R.string.native_login_protocol, accountStatusText("protocol-error", null, "").resource)

        assertEquals(R.string.native_login_rate_limited, accountStatusText("network-error", errorReason = "rate-limited").resource)
        assertEquals(R.string.native_login_timeout, accountStatusText("network-error", errorReason = "timeout").resource)
        assertEquals(R.string.native_login_network, accountStatusText("network-error", errorReason = "offline").resource)
        assertEquals(R.string.native_login_network, accountStatusText("network-error").resource)
    }

    @Test fun loginCommandErrorTextMapsDirectCodesAndFallsBackToAccountSnapshot() {
        assertEquals(R.string.native_login_device_limit,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "device-limit")).resource)
        assertEquals(R.string.native_login_rate_limited,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "rate-limited")).resource)
        assertEquals(R.string.native_login_account_banned,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "account-banned")).resource)
        assertEquals(R.string.native_login_account_restricted,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "account-restricted")).resource)
        assertEquals(R.string.native_login_account_binding,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "account-binding-required")).resource)
        assertEquals(R.string.native_login_params_invalid,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "login-params-invalid")).resource)
        assertEquals(R.string.native_secure_store,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "storage-failure")).resource)
        assertEquals(R.string.native_login_schema_changed,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "schema-changed")).resource)
        assertEquals(R.string.native_login_malformed_response,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "malformed-response")).resource)
        assertEquals(R.string.native_login_timeout,
            loginCommandErrorText(CoreFailure("core.timeout", "")).resource)
        assertEquals(R.string.native_login_network,
            loginCommandErrorText(CoreFailure("core.unavailable", "")).resource)
        assertEquals(R.string.native_login_rejected,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "authorization-rejected")).resource)
        assertEquals(R.string.native_login_cancelled,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "cancelled")).resource)
        assertEquals(R.string.native_login_auth_expired,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "authentication-expired")).resource)
        assertEquals(R.string.native_login_invalid,
            loginCommandErrorText(CoreFailure("native.login.invalid", "")).resource)
        assertEquals(R.string.native_login_config_invalid,
            loginCommandErrorText(CoreFailure("native.login.config", "")).resource)

        val snapshot = AccountUi(state = "protocol-error", upstreamCode = 20999, errorReason = "provider-failure")
        val fallback = loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "provider-failure"), snapshot)
        assertEquals(R.string.native_login_upstream_code, fallback.resource)
        assertEquals(listOf(20999), fallback.arguments)

        assertEquals(
            R.string.native_login_protocol,
            loginCommandErrorText(CoreFailure("core.command_error", "", detailCode = "provider-failure"), AccountUi(state = "guest")).resource,
        )
    }

    @Test fun phoneSecurityUrlOnlyAllowsBoundedHttpsTargets() {
        assertEquals("https://y.qq.com/security?x=1", safePhoneSecurityUrl(" https://y.qq.com/security?x=1 "))
        assertNull(safePhoneSecurityUrl("http://y.qq.com/security"))
        assertNull(safePhoneSecurityUrl("https://user@y.qq.com/security"))
        assertNull(safePhoneSecurityUrl("https://y.qq.com/security path"))
        assertNull(safePhoneSecurityUrl("https://y.qq.com/security\u0000path"))
        assertNull(safePhoneSecurityUrl("https://y.qq.com/security\u007fpath"))
        assertNull(safePhoneSecurityUrl(""))
    }

    @Test fun phoneSecurityNavigationRoutesFramesAndBridgeUrls() {
        assertEquals(
            PhoneSecurityNavigationAction.AllowMain,
            resolvePhoneSecurityNavigation("https://y.qq.com/security?step=1", "https", isForMainFrame = true),
        )
        assertEquals(
            PhoneSecurityNavigationAction.Block,
            resolvePhoneSecurityNavigation("http://y.qq.com/security", "http", isForMainFrame = true),
        )
        assertEquals(
            PhoneSecurityNavigationAction.Block,
            resolvePhoneSecurityNavigation("about:blank", "about", isForMainFrame = true),
        )
        assertEquals(
            PhoneSecurityNavigationAction.AllowSubframe,
            resolvePhoneSecurityNavigation("https://captcha.example.test/frame", "https", isForMainFrame = false),
        )
        assertEquals(
            PhoneSecurityNavigationAction.AllowSubframe,
            resolvePhoneSecurityNavigation("about:blank", "about", isForMainFrame = false),
        )
        assertEquals(
            PhoneSecurityNavigationAction.AllowSubframe,
            resolvePhoneSecurityNavigation("blob:https://y.qq.com/id", "blob", isForMainFrame = false),
        )
        assertEquals(
            PhoneSecurityNavigationAction.AllowSubframe,
            resolvePhoneSecurityNavigation("data:text/html,ok", "data", isForMainFrame = false),
        )
        assertEquals(
            PhoneSecurityNavigationAction.Block,
            resolvePhoneSecurityNavigation("http://captcha.example.test/frame", "http", isForMainFrame = false),
        )
        assertEquals(
            PhoneSecurityNavigationAction.Block,
            resolvePhoneSecurityNavigation("javascript:alert(1)", "javascript", isForMainFrame = false),
        )
        assertEquals(
            PhoneSecurityNavigationAction.Verified,
            resolvePhoneSecurityNavigation(
                "qqmusic://qq.com/ui/setSecureVerificationStatus?p=%7B%22status%22%3A0%7D#1",
                "qqmusic",
                isForMainFrame = false,
            ),
        )
        assertEquals(
            PhoneSecurityNavigationAction.Rejected,
            resolvePhoneSecurityNavigation(
                "qqmusic://qq.com/ui/setSecureVerificationStatus?p=%7B%22status%22%3A1%7D#2",
                "qqmusic",
                isForMainFrame = true,
            ),
        )
    }

    @Test fun phoneSecurityBridgeRecognizesOfficialUrlAndConsoleEvents() {
        assertEquals(
            PhoneSecurityBridgeStatus.Verified,
            parsePhoneSecurityBridgeStatus(
                "qqmusic://qq.com/ui/setSecureVerificationStatus?p=%7B%22status%22%3A0%7D#1",
            ),
        )
        assertEquals(
            PhoneSecurityBridgeStatus.Rejected,
            parsePhoneSecurityBridgeStatus(
                "qqmusic://qq.com/ui/setSecureVerificationStatus?p=%7B%22status%22%3A1%7D#2",
            ),
        )
        assertEquals(
            PhoneSecurityBridgeStatus.Verified,
            parsePhoneSecurityBridgeStatus(
                """{"handlerName":"ui.setSecureVerificationStatus","data":"{\"status\":0}"}""",
            ),
        )
        assertEquals(
            PhoneSecurityBridgeStatus.Verified,
            parsePhoneSecurityBridgeStatus(
                """{"handlerName":"setSecureVerificationStatus","data":"[{\"status\":0}]"}""",
            ),
        )
        assertNull(parsePhoneSecurityBridgeStatus("qqmusic://qq.com/ui/openUrl?p=%7B%22status%22%3A0%7D"))
        assertNull(parsePhoneSecurityBridgeStatus("https://example.com/?qqmusic://qq.com/ui/setSecureVerificationStatus?p=%7B%22status%22%3A0%7D"))
        assertNull(parsePhoneSecurityBridgeStatus("qqmusic://qq.com/ui/setSecureVerificationStatus?p=%7B%22status%22%3A%22x%22%7D"))
        assertNull(parsePhoneSecurityBridgeStatus(""))
    }
}
