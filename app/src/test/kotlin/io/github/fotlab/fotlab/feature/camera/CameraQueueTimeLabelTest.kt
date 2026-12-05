package io.github.fotlab.fotlab.feature.camera

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.util.TimeZone

/** The queue's batch label must follow the device's current zone, not a fixed offset. */
class CameraQueueTimeLabelTest {

    @Test
    fun batchLabelFollowsTheDeviceTimeZone() {
        val batchAdd = Instant.parse("2026-12-05T14:00:00Z").toEpochMilli().toString()
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertEquals("2026-12-05 14:00", batchTimeLabel(batchAdd))

            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            assertEquals("2026-12-05 22:00", batchTimeLabel(batchAdd))

            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            assertEquals("2026-12-05 06:00", batchTimeLabel(batchAdd))
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    fun nonNumericBatchKeyIsShownVerbatim() {
        assertEquals("paused", batchTimeLabel("paused"))
    }
}
