package com.foldlink.app.scrcpy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DexDisplayHelperTest {

    @Test
    fun parseNewDisplayIdFromServerLog_extractsValidId() {
        assertEquals(
            7,
            DexDisplayHelper.parseNewDisplayIdFromServerLog("[server] INFO: New display: 1920x1200/160 (id=7)")
        )
        assertEquals(
            14,
            DexDisplayHelper.parseNewDisplayIdFromServerLog("New display: 2560x1440/240 (id=14)")
        )
        assertNull(DexDisplayHelper.parseNewDisplayIdFromServerLog("[server] INFO: New display: 1920x1200/160 (id=0)"))
        assertNull(DexDisplayHelper.parseNewDisplayIdFromServerLog("[server] INFO: Device: Samsung SM-F971B"))
    }

    @Test
    fun parseScrcpyVirtualDisplayId_prefersExactSizeMatchOverOtherVirtualDisplays() {
        val sample = """
            Displays:
            Display id 0: DisplayInfo{"Built-in Screen", displayId 0, real 2448 x 1848, type INTERNAL, uniqueId "local:4619827259835644672"}
            Display id 4: DisplayInfo{"scrcpy", displayId 4, real 608 x 960, type VIRTUAL, uniqueId "virtual:com.android.shell,2000,scrcpy,0"}
            Display id 7: DisplayInfo{"scrcpy", displayId 7, real 1920 x 1200, type VIRTUAL, uniqueId "virtual:com.android.shell,2000,scrcpy,1"}
            Display id 9: DisplayInfo{"scrcpy", displayId 9, real 540 x 960, type VIRTUAL, uniqueId "virtual:com.android.shell,2000,scrcpy,2"}
        """.trimIndent()

        assertEquals(7, DexDisplayHelper.parseScrcpyVirtualDisplayId(sample, expectedW = 1920, expectedH = 1200))
        // When size doesn't match any display, pick the newest (highest ID) scrcpy virtual display
        assertEquals(9, DexDisplayHelper.parseScrcpyVirtualDisplayId(sample, expectedW = 2560, expectedH = 1600))
    }

    @Test
    fun parseScrcpyVirtualDisplayId_parsesDumpsysDisplayBlocks() {
        val dump = """
            mDisplayId=0
            DisplayDeviceInfo{"Built-in Screen": uniqueId="local:0", 2448 x 1848, type INTERNAL}
            mDisplayId=11
            DisplayDeviceInfo{"scrcpy": uniqueId="virtual:com.android.shell,2000,scrcpy,0", 1920 x 1080, type VIRTUAL}
        """.trimIndent()

        assertEquals(11, DexDisplayHelper.parseScrcpyVirtualDisplayId(dump, expectedW = 1920, expectedH = 1080))
    }

    @Test
    fun parseScrcpyVirtualDisplayId_ignoresNonShellAndPhysicalDisplays() {
        val sample = """
            Display id 0: DisplayInfo{"Built-in Screen", displayId 0, real 1920 x 1200, type INTERNAL, uniqueId "local:0"}
            Display id 3: DisplayInfo{"MediaProjection", displayId 3, real 1920 x 1200, type VIRTUAL, uniqueId "virtual:com.example.recorder:1"}
        """.trimIndent()

        assertNull(DexDisplayHelper.parseScrcpyVirtualDisplayId(sample, expectedW = 1920, expectedH = 1200))
    }
}
