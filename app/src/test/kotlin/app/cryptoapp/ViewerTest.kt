package app.cryptoapp

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Test

class ViewerTest {
    // portrait phone, 1000 x 2000 px
    @Test fun landscapePhotoPansSidewaysOnly() {
        // 4000x3000 fits as 1000x750; at 2x it is 2000x1500: 500 px spare each side, still shorter than the screen
        assertEquals(Offset(500f, 0f), clampPan(Offset(900f, 300f), 1000, 2000, 4000, 3000, 2f))
    }

    @Test fun portraitPhotoPansBothWays() {
        // 3000x4000 fits as 1000x1333; at 3x it is 3000x4000: 1000 px spare each way
        assertEquals(Offset(-1000f, 1000f), clampPan(Offset(-5000f, 5000f), 1000, 2000, 3000, 4000, 3f))
    }

    @Test fun noPanWhenNotZoomedOrNotLaidOut() {
        assertEquals(Offset.Zero, clampPan(Offset(50f, 50f), 1000, 2000, 3000, 4000, 1f))
        assertEquals(Offset.Zero, clampPan(Offset(50f, 50f), 0, 0, 3000, 4000, 3f))
    }
}
