package io.github.fotlab.fotlab.feature.camera.protocol.opcode

/**
 * Sony JSON-RPC HTTP method constants — the ScalarWebAPI endpoint.
 *
 * Sony exposes two sub-path endpoints under the base URL:
 * - `camera`     → control, live view, events
 * - `avContent`  → content browse, list, get URLs
 *
 * Every method is called as JSON-RPC 2.0:
 * ```json
 * { "method": "...", "params": [ ... ], "id": N, "version": "1.0" }
 * ```
 *
 * The API is stateless — there is no open/close handshake on the HTTP side.
 *
 * File-transfer methods are covered here (browse, original/thumbnail URLs,
 * deleteContent). Upload, remote capture and live view remain out of scope.
 */
object SonyHttp {
    // ── camera endpoint ──────────────────────────────────────────────────
    object Camera {
        const val GET_APPLICATION_INFO: String = "getApplicationInfo"
        const val GET_VERSIONS: String = "getVersions"
        const val GET_METHOD_TYPES: String = "getMethodTypes"
        const val ACCESS_CONTROL: String = "accessControl"
        const val ACT_ENABLE_METHODS: String = "actEnableMethods"
        const val GET_EVENT: String = "getEvent"
        /**
         * Capability probe. Returns `result[0]` = the methods this endpoint
         * accepts **right now**. Availability is scoped to (a) the endpoint the
         * request is posted to and (b) the camera's current mode, so the answer
         * is only valid until the next `setCameraFunction` / `setShootMode`.
         * Sony's own docs make this the only supported way to ask "does this
         * body do X".
         */
        const val GET_AVAILABLE_API_LIST: String = "getAvailableApiList"
        const val START_REC_MODE: String = "startRecMode"
        const val STOP_REC_MODE: String = "stopRecMode"
        /**
         * Mandatory step before using avContent APIs on Sony Camera Remote
         * API beta cameras. The camera defaults to "Remote Shooting" mode
         * after Wi-Fi connect; calling [SET_CAMERA_FUNCTION] with
         * [FUNCTION_CONTENTS_TRANSFER] switches it to file-transfer mode.
         * Some older models (e.g. ILCE-7R) may not support switching — the
         * call will return an error, which we tolerate as "no avContent
         * available on this model".
         */
        const val SET_CAMERA_FUNCTION: String = "setCameraFunction"
        const val GET_CAMERA_FUNCTION: String = "getCameraFunction"
        const val GET_SUPPORTED_CAMERA_FUNCTION: String = "getSupportedCameraFunction"
    }

    // ── cameraFunction argument values ──────────────────────────────────
    object FunctionMode {
        /** Default after Wi-Fi connect — camera control only. */
        const val REMOTE_SHOOTING: String = "Remote Shooting"
        /** File browsing + download. Must be set before avContent calls. */
        const val CONTENTS_TRANSFER: String = "Contents Transfer"
    }

    // ── avContent endpoint ────────────────────────────────────────────────
    object AvContent {
        const val GET_SCHEME_LIST: String = "getSchemeList"
        const val GET_SOURCE_LIST: String = "getSourceList"
        const val GET_CONTENT_COUNT: String = "getContentCount"
        const val GET_CONTENT_LIST: String = "getContentList"
        const val DELETE_CONTENT: String = "deleteContent"
        // NOTE: `getThumbnail` / `getImage` are NOT part of the published
        // Camera Remote API beta surface (they appear in no getMethodTypes
        // dump and in no reference client). Thumbnails arrive inside the
        // getContentList item fields instead. Kept only as documentation of
        // names we probed for; nothing calls them.
        const val GET_THUMBNAIL: String = "getThumbnail"
        const val GET_IMAGE: String = "getImage"
    }

    // ── Endpoint paths (appended to base URL) ────────────────────────────────
    const val ENDPOINT_CAMERA: String = "camera"
    const val ENDPOINT_AV_CONTENT: String = "avContent"

    // ── known version strings ─────────────────────────────────────────────
    // Each value is the version the method is *declared* at in getMethodTypes
    // (`external/sony_camera_api/doc/a5000_dump_methods.txt`), not an arbitrary
    // floor: asking at a lower version than the declaration makes the camera
    // reject the call with Illegal Argument.
    const val VERSION_DEFAULT: String = "1.0"
    const val VERSION_CONTENT_COUNT: String = "1.2"
    const val VERSION_CONTENT_LIST: String = "1.3"
    const val VERSION_DELETE_CONTENT: String = "1.1"

    // ── Error codes known from Sony API docs ─────────────────────────────
    object ErrorCode {
        const val UNSUPPORTED: Int = 40003
        const val INVALID_PARAM: Int = 40004
        const val BUSY: Int = 40005
        const val NOT_FOUND: Int = 40006
        const val TIMEOUT: Int = 40007
    }
}
