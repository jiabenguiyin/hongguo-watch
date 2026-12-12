package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerStatusHudSourceTest {
    @Test
    fun localCacheTakesPriorityOverNetwork() {
        assertEquals(
            PlaybackSourceKind.LOCAL_CACHE,
            PlayerStatusHud.resolvePlaybackSourceKind(
                playingFromCache = true,
                hasWifi = true,
                hasCellular = true,
                hasOtherInternet = true,
            ),
        )
        assertEquals(
            PlaybackSourceKind.LOCAL_CACHE,
            PlayerStatusHud.resolvePlaybackSourceKind(
                playingFromCache = true,
                hasWifi = false,
                hasCellular = false,
                hasOtherInternet = false,
            ),
        )
    }

    @Test
    fun onlineDistinguishesWifiCellularAndOffline() {
        assertEquals(
            PlaybackSourceKind.WIFI,
            PlayerStatusHud.resolvePlaybackSourceKind(
                playingFromCache = false,
                hasWifi = true,
                hasCellular = true,
                hasOtherInternet = true,
            ),
        )
        assertEquals(
            PlaybackSourceKind.CELLULAR,
            PlayerStatusHud.resolvePlaybackSourceKind(
                playingFromCache = false,
                hasWifi = false,
                hasCellular = true,
                hasOtherInternet = true,
            ),
        )
        assertEquals(
            PlaybackSourceKind.OFFLINE,
            PlayerStatusHud.resolvePlaybackSourceKind(
                playingFromCache = false,
                hasWifi = false,
                hasCellular = false,
                hasOtherInternet = false,
            ),
        )
    }
}
