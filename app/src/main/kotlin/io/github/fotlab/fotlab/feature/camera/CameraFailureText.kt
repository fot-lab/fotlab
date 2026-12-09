package io.github.fotlab.fotlab.feature.camera

import android.content.Context
import io.github.fotlab.fotlab.R
import io.github.fotlab.fotlab.feature.camera.model.PtpResponseException

/**
 * Turns a transfer failure into text a user can act on.
 *
 * Two facts are never merged here. *Which* refusal it was comes from [PtpResponseException.response]
 * (the response table), and *whether we already gave up after retrying* comes from
 * [PtpResponseException.retries]. A busy camera on the first ask and a busy camera on the third
 * ask are different situations — the first invites another tap, the second does not — and they are
 * phrased differently on purpose.
 *
 * Two renderings: [describe] for dialogs and the notification, [describeShort] for the single-line
 * transfer status, where a full standard meaning would not fit.
 */
object CameraFailureText {

    /** Full sentence: the refusal, its meaning, and the retries spent on it. */
    fun describe(context: Context, error: Throwable?): String? {
        if (error == null) return null
        val detail = detailOf(error)
        return if (error is PtpResponseException && error.retryExhausted) {
            context.getString(R.string.camera_error_retry_exhausted, error.retries, detail)
        } else {
            detail
        }
    }

    /** Compact form for the one-line status row: `retried 2× · 0x2019 DeviceBusy`. */
    fun describeShort(context: Context, error: Throwable?): String? {
        if (error == null) return null
        val detail = shortDetailOf(error)
        return if (error is PtpResponseException && error.retryExhausted) {
            context.getString(R.string.camera_error_attempts_short, error.retries, detail)
        } else {
            detail
        }
    }

    private fun detailOf(error: Throwable): String = when (error) {
        // `0x200C StoreFull — The store has no room left for the object`
        is PtpResponseException -> error.response.toString()
        else -> error.message ?: error.javaClass.simpleName
    }

    private fun shortDetailOf(error: Throwable): String = when (error) {
        is PtpResponseException -> "0x%04X %s".format(error.responseCode, error.responseName)
        else -> error.message ?: error.javaClass.simpleName
    }
}