/*
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.profile

import android.util.Patterns
import androidx.annotation.StringRes
import com.google.i18n.phonenumbers.NumberParseException
import com.google.i18n.phonenumbers.PhoneNumberUtil
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberFormat
import com.nextcloud.talk.R
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

sealed interface ProfileFieldValidationResult {
    data class Valid(val normalizedValue: String) : ProfileFieldValidationResult
    data class Invalid(@param:StringRes val messageRes: Int) : ProfileFieldValidationResult
}

object ProfileFieldValidator {
    private val phoneNumberUtil: PhoneNumberUtil = PhoneNumberUtil.getInstance()
    private val schemeRegex = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
    private val twitterRegex = Regex("^@?([A-Za-z0-9_]{2,15})$")
    private val blueskyLocalRegex = Regex("^[a-z0-9][a-z0-9-]{2,17}$")
    private val fediverseRegex = Regex("""^@?([^@\s/\\]+)@([^\s/\\]+)$""")

    fun validate(field: ProfileActivity.Field, rawValue: String): ProfileFieldValidationResult =
        when (field) {
            ProfileActivity.Field.EMAIL -> validateEmail(rawValue)
            ProfileActivity.Field.PHONE -> validatePhone(rawValue)
            ProfileActivity.Field.WEBSITE -> validateWebsite(rawValue)
            ProfileActivity.Field.TWITTER -> validateTwitter(rawValue)
            ProfileActivity.Field.BLUESKY -> validateBluesky(rawValue)
            ProfileActivity.Field.FEDIVERSE -> validateFediverse(rawValue)
            else -> ProfileFieldValidationResult.Valid(rawValue)
        }

    private fun validateEmail(rawValue: String): ProfileFieldValidationResult {
        val value = rawValue.trim()
        if (value.isEmpty()) {
            return ProfileFieldValidationResult.Valid("")
        }

        val valid = value.length <= MAX_EMAIL_LENGTH &&
            Patterns.EMAIL_ADDRESS.matcher(value).matches()
        return if (valid) {
            ProfileFieldValidationResult.Valid(value)
        } else {
            ProfileFieldValidationResult.Invalid(R.string.profile_invalid_email)
        }
    }

    @Suppress("Detekt.ReturnCount")
    private fun validateWebsite(rawValue: String): ProfileFieldValidationResult {
        val value = rawValue.trim()
        if (value.isEmpty()) {
            return ProfileFieldValidationResult.Valid("")
        }
        if (value.any { it.isWhitespace() }) {
            return ProfileFieldValidationResult.Invalid(R.string.profile_invalid_website)
        }

        val normalized = schemeRegex.find(value)?.let { match ->
            value.replaceRange(match.range, match.value.lowercase(Locale.ROOT))
        } ?: value
        val url = normalized.toHttpUrlOrNull()
        if (url == null || url.host.isBlank()) {
            return ProfileFieldValidationResult.Invalid(R.string.profile_invalid_website)
        }
        return ProfileFieldValidationResult.Valid(normalized)
    }

    @Suppress("Detekt.ReturnCount")
    private fun validatePhone(rawValue: String): ProfileFieldValidationResult {
        val value = rawValue.trim()
        if (value.isEmpty()) {
            return ProfileFieldValidationResult.Valid("")
        }

        // The server only accepts national numbers when default_phone_region is configured,
        // but that setting is not exposed by the profile API. Requiring the international
        // prefix matches the server's no-default-region validation without false acceptances.
        if (!value.startsWith("+")) {
            return ProfileFieldValidationResult.Invalid(R.string.profile_invalid_phone)
        }

        val parsed = try {
            phoneNumberUtil.parse(value, "ZZ")
        } catch (e: NumberParseException) {
            return ProfileFieldValidationResult.Invalid(R.string.profile_invalid_phone)
        }
        if (!phoneNumberUtil.isValidNumber(parsed)) {
            return ProfileFieldValidationResult.Invalid(R.string.profile_invalid_phone)
        }

        return ProfileFieldValidationResult.Valid(
            phoneNumberUtil.format(parsed, PhoneNumberFormat.E164)
        )
    }

    @Suppress("Detekt.ReturnCount")
    private fun validateTwitter(rawValue: String): ProfileFieldValidationResult {
        val value = rawValue.trim()
        if (value.isEmpty()) {
            return ProfileFieldValidationResult.Valid("")
        }

        val match = twitterRegex.matchEntire(value)
            ?: return ProfileFieldValidationResult.Invalid(R.string.profile_invalid_twitter)
        return ProfileFieldValidationResult.Valid(match.groupValues[1])
    }

    @Suppress("Detekt.ReturnCount")
    private fun validateBluesky(rawValue: String): ProfileFieldValidationResult {
        val value = rawValue.trim()
        if (value.isEmpty()) {
            return ProfileFieldValidationResult.Valid("")
        }

        val lowerValue = value.lowercase(Locale.ROOT)
        if (lowerValue == "bsky.social") {
            return ProfileFieldValidationResult.Invalid(R.string.profile_invalid_bluesky)
        }

        if (lowerValue.endsWith(".bsky.social")) {
            val parts = lowerValue.split('.')
            val valid = parts.size == BLUESKY_HANDLE_PARTS &&
                parts[1] == "bsky" &&
                parts[2] == "social" &&
                blueskyLocalRegex.matches(parts[0])
            return if (valid) {
                ProfileFieldValidationResult.Valid(value)
            } else {
                ProfileFieldValidationResult.Invalid(R.string.profile_invalid_bluesky)
            }
        }

        val url = "https://$value".toHttpUrlOrNull()
        val validCustomDomain = url != null &&
            url.host == lowerValue &&
            url.encodedPath == "/" &&
            url.query == null &&
            url.fragment == null &&
            url.username.isEmpty() &&
            url.password.isEmpty()
        return if (validCustomDomain) {
            ProfileFieldValidationResult.Valid(value)
        } else {
            ProfileFieldValidationResult.Invalid(R.string.profile_invalid_bluesky)
        }
    }

    @Suppress("Detekt.ReturnCount")
    private fun validateFediverse(rawValue: String): ProfileFieldValidationResult {
        val value = rawValue.trim()
        if (value.isEmpty()) {
            return ProfileFieldValidationResult.Valid("")
        }
        val match = fediverseRegex.matchEntire(value)
            ?: return ProfileFieldValidationResult.Invalid(R.string.profile_invalid_fediverse)
        val username = match.groupValues[1]
        val instance = match.groupValues[2]
        val host = "https://$instance/".toHttpUrlOrNull()?.host
        if (host.isNullOrBlank()) {
            return ProfileFieldValidationResult.Invalid(R.string.profile_invalid_fediverse)
        }
        return ProfileFieldValidationResult.Valid("$username@$instance")
    }

    private const val MAX_EMAIL_LENGTH = 320
    private const val BLUESKY_HANDLE_PARTS = 3
}
