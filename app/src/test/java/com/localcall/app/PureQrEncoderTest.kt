package com.localcall.app

import com.localcall.app.net.PeerQrCodec
import com.localcall.app.ui.settings.PureQrEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PureQrEncoderTest {

    @Test
    fun `generates valid QR matrix with finder patterns and dark module`() {
        val payload = PeerQrCodec.encodeQrPayload(
            uuid = "123e4567-e89b-12d3-a456-426614174000",
            name = "Living Room Phone",
            ip = "192.168.1.105",
            port = 45455
        )
        val matrix = PureQrEncoder.encode(payload)
        assertTrue("Size should be 4*version+17 >= 21", matrix.size >= 21)
        assertEquals(0, (matrix.size - 17) % 4)

        // Top-left finder corners + center
        assertTrue(matrix[0, 0])
        assertTrue(matrix[6, 0])
        assertTrue(matrix[0, 6])
        assertTrue(matrix[3, 3])
        assertFalse(matrix[1, 1])

        // Top-right finder center
        assertTrue(matrix[matrix.size - 4, 3])
        // Bottom-left finder center
        assertTrue(matrix[3, matrix.size - 4])
        // Mandatory dark module at (8, size - 8)
        assertTrue(matrix[8, matrix.size - 8])
    }
}
