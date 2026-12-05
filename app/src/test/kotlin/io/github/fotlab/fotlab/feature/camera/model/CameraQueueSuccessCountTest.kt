package io.github.fotlab.fotlab.feature.camera.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only a real millisecond finish stamp means a transfer succeeded. */
class CameraQueueSuccessCountTest {

    private fun item(itemFinish: String?) = CameraQueueItem(
        id = 0L,
        batchAdd = "1764930000000",
        itemFinish = itemFinish,
        direction = CameraTransferDirection.CAMERA_TO_PHONE,
        uriCamera = "ptp://1/2/3/photo.jpg",
        uriPhone = "content://tree/photo.jpg",
    )

    @Test
    fun batchCountIncludesOnlyNumericFinishTimestamps() {
        val batch = CameraQueueBatch(
            batchAdd = "1764930000000",
            items = listOf(
                item(null),
                item("1764930000001"),
                item("1764930000002"),
                item(CameraQueueStates.PAUSED),
                item(CameraQueueStates.CANCELED),
                item(CameraQueueStates.FAILED),
                item(""),
            ),
        )

        assertEquals(2, batch.successCount)
    }

    @Test
    fun stoppedRowsHaveLeftTheQueueButDidNotSucceed() {
        val stoppedStates = listOf(
            CameraQueueStates.PAUSED,
            CameraQueueStates.CANCELED,
            CameraQueueStates.FAILED,
        )
        for (state in stoppedStates) {
            val stopped = item(state)
            assertTrue(stopped.isFinished)
            assertFalse(stopped.isSuccessful)
            assertEquals(state, stopped.stopState)
        }

        val succeeded = item("1764930000001")
        assertTrue(succeeded.isFinished)
        assertTrue(succeeded.isSuccessful)
        assertNull(succeeded.stopState)
    }
}
