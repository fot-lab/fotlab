package io.github.fotlab.fotlab.feature.camera.model

/**
 * How a response code should be acted on — the part of a refusal that callers actually need.
 *
 * The code itself is never dropped: [PtpResponseInfo.code] and its symbolic name travel with
 * every [PtpResponseException]. This classification exists so callers do not have to repeat a
 * `responseCode == DEVICE_BUSY || responseCode == STORE_NOT_AVAILABLE` chain, and so a new code
 * added to the table is classified once instead of in every `catch`.
 */
enum class PtpResponseKind {
    /** 0x2001 — the device accepted the request. */
    OK,

    /** The request was malformed or not permitted in this state: a bug or a protocol mismatch. */
    PROTOCOL,

    /** The operation, parameter, property or format is not implemented by this device. */
    UNSUPPORTED,

    /** The device is temporarily unable to run the operation; asking again later may work. */
    TRANSIENT,

    /** The store or object the request names cannot be used as requested. */
    STORAGE,

    /** The object itself refused the request (handle, format, write protection, access). */
    OBJECT,

    /** The device failed internally, or has not classified the failure. */
    DEVICE,

    /** The transaction was cancelled — by the device or by an initiator-side cancel. */
    CANCELLED,

    /** Not in the standard table: a vendor-defined code we have no meaning for. */
    VENDOR,
}

/**
 * One row of the PIMA 15740 response-code table.
 *
 * [summary] is the meaning as the standard defines it, not a user-facing sentence — the UI
 * decides how to phrase it. Nothing here is inferred from the device model.
 */
data class PtpResponseInfo(
    val code: Int,
    val symbol: String,
    val summary: String,
    val kind: PtpResponseKind,
) {
    /** Turn it into text for logs and error surfaces: `0x2009 InvalidObjectHandle (…)`. */
    override fun toString(): String = "0x%04X %s — %s".format(code, symbol, summary)

    /** True when the same request may succeed later without anything else changing. */
    val retryable: Boolean
        get() = kind == PtpResponseKind.TRANSIENT || kind == PtpResponseKind.CANCELLED
}

/**
 * The response codes PIMA 15740 defines, with their meanings.
 *
 * Kept in this leaf package so [PtpResponseException] can name a code without depending on the
 * protocol package, and so every layer — session, action, transfer queue, UI — reads the same
 * table instead of inventing its own `when` over hex constants.
 *
 * The wire constants live in `PtpStd.Response`; the two lists describe the same numbers and
 * must stay in sync.
 */
object PtpResponses {
    const val OK: Int = 0x2001

    private val table: Map<Int, PtpResponseInfo> = listOf(
        PtpResponseInfo(0x2000, "Undefined", "The device could not classify the failure", PtpResponseKind.DEVICE),
        PtpResponseInfo(0x2001, "OK", "The operation completed", PtpResponseKind.OK),
        PtpResponseInfo(0x2002, "GeneralError", "Unspecified failure", PtpResponseKind.DEVICE),
        PtpResponseInfo(0x2003, "SessionNotOpen", "The session is not open", PtpResponseKind.PROTOCOL),
        PtpResponseInfo(0x2004, "InvalidTransactionID", "The transaction id is not the expected one", PtpResponseKind.PROTOCOL),
        PtpResponseInfo(0x2005, "OperationNotSupported", "This device does not implement the operation", PtpResponseKind.UNSUPPORTED),
        PtpResponseInfo(0x2006, "ParameterNotSupported", "This device does not accept these parameters", PtpResponseKind.UNSUPPORTED),
        PtpResponseInfo(0x2007, "IncompleteTransfer", "The data phase did not complete", PtpResponseKind.TRANSIENT),
        PtpResponseInfo(0x2008, "InvalidStorageID", "The storage id does not exist", PtpResponseKind.STORAGE),
        PtpResponseInfo(0x2009, "InvalidObjectHandle", "The object handle does not exist", PtpResponseKind.OBJECT),
        PtpResponseInfo(0x200A, "DevicePropNotSupported", "This device does not implement the property", PtpResponseKind.UNSUPPORTED),
        PtpResponseInfo(0x200B, "InvalidObjectFormatCode", "The object format code is not valid here", PtpResponseKind.OBJECT),
        PtpResponseInfo(0x200C, "StoreFull", "The store has no room left for the object", PtpResponseKind.STORAGE),
        PtpResponseInfo(0x200D, "ObjectWriteProtected", "The object is write protected", PtpResponseKind.OBJECT),
        PtpResponseInfo(0x200E, "StoreReadOnly", "The store is read only", PtpResponseKind.STORAGE),
        PtpResponseInfo(0x200F, "AccessDenied", "The object cannot be accessed", PtpResponseKind.OBJECT),
        PtpResponseInfo(0x2010, "NoThumbnailPresent", "The object has no thumbnail", PtpResponseKind.OBJECT),
        PtpResponseInfo(0x2011, "SelfTestFailed", "The device failed its self test", PtpResponseKind.DEVICE),
        PtpResponseInfo(0x2012, "PartialDeletion", "Only part of the requested objects were deleted", PtpResponseKind.OBJECT),
        PtpResponseInfo(0x2013, "StoreNotAvailable", "The store is not currently available", PtpResponseKind.TRANSIENT),
        PtpResponseInfo(0x2014, "SpecificationByFormatUnsupported", "This device cannot create that format", PtpResponseKind.UNSUPPORTED),
        PtpResponseInfo(0x2015, "NoValidObjectInfo", "The object info dataset is not valid", PtpResponseKind.OBJECT),
        PtpResponseInfo(0x2016, "InvalidCodeFormat", "The code format is not valid", PtpResponseKind.PROTOCOL),
        PtpResponseInfo(0x2017, "UnknownVendorCode", "The vendor extension code is unknown", PtpResponseKind.PROTOCOL),
        PtpResponseInfo(0x2018, "CaptureAlreadyTerminated", "The capture is already over", PtpResponseKind.PROTOCOL),
        PtpResponseInfo(0x2019, "DeviceBusy", "The device is busy with another operation", PtpResponseKind.TRANSIENT),
        PtpResponseInfo(0x201A, "InvalidParentObject", "The parent object is not valid for this request", PtpResponseKind.OBJECT),
        PtpResponseInfo(0x201B, "InvalidDevicePropFormat", "The property value has the wrong format", PtpResponseKind.PROTOCOL),
        PtpResponseInfo(0x201C, "InvalidDevicePropValue", "The property value is out of range", PtpResponseKind.PROTOCOL),
        PtpResponseInfo(0x201D, "InvalidParameter", "A parameter is not valid for this operation", PtpResponseKind.PROTOCOL),
        PtpResponseInfo(0x201E, "SessionAlreadyOpen", "A session is already open on this connection", PtpResponseKind.PROTOCOL),
        PtpResponseInfo(0x201F, "TransactionCancelled", "The transaction was cancelled", PtpResponseKind.CANCELLED),
        PtpResponseInfo(0x2020, "SpecificationOfDestinationUnsupported", "The destination specification is not supported", PtpResponseKind.UNSUPPORTED),
    ).associateBy { it.code }

    /**
     * The descriptor for [code].
     *
     * A code outside the standard table is reported as a vendor code rather than guessed at:
     * we know the number, not what the device means by it.
     */
    fun of(code: Int): PtpResponseInfo = table[code] ?: PtpResponseInfo(
        code = code,
        symbol = "VendorResponse",
        summary = "not a PIMA 15740 response code; defined by the device",
        kind = PtpResponseKind.VENDOR,
    )

    fun symbolOf(code: Int): String = of(code).symbol

    fun isRetryable(code: Int): Boolean = of(code).retryable

    /** Every standard code, for tables and diagnostics. */
    fun all(): List<PtpResponseInfo> = table.values.sortedBy { it.code }
}