package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.ProjectionTilePolicy.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #82, #77: what the lent tile shows, and when the phone must connect again for its size. */
class ProjectionTilePolicyTest {

    @Test fun `without the extra map in the tile, nothing, never the main picture (MG4Dash #164)`() {
        assertEquals(Source.NONE, ProjectionTilePolicy.source(mapForTile = false, mapRunning = false, mapRanThisSession = false, declaredAgoMs = null))
        assertEquals(Source.NONE, ProjectionTilePolicy.source(mapForTile = false, mapRunning = true, mapRanThisSession = true, declaredAgoMs = 500))
    }

    @Test fun `the map as soon as its stream runs`() {
        assertEquals(Source.MAP, ProjectionTilePolicy.source(mapForTile = true, mapRunning = true, mapRanThisSession = true, declaredAgoMs = 900))
    }

    /** The main picture has another shape: on the tile it would be cut. */
    @Test fun `while the map is expected, nothing rather than the main picture`() {
        // No session yet.
        assertEquals(Source.NONE, ProjectionTilePolicy.source(mapForTile = true, mapRunning = false, mapRanThisSession = false, declaredAgoMs = null))
        // The session just declared the map: its stream is about to start.
        assertEquals(Source.NONE, ProjectionTilePolicy.source(mapForTile = true, mapRunning = false, mapRanThisSession = false, declaredAgoMs = 0))
        assertEquals(Source.NONE, ProjectionTilePolicy.source(mapForTile = true, mapRunning = false, mapRanThisSession = false,
            declaredAgoMs = ProjectionTilePolicy.MAP_WAIT_MS - 1))
        // The stream ran and stopped (a decoder restart): it is coming back.
        assertEquals(Source.NONE, ProjectionTilePolicy.source(mapForTile = true, mapRunning = false, mapRanThisSession = true, declaredAgoMs = 600_000))
    }

    @Test fun `a session that never gets its map leaves the tile empty, with the reason`() {
        assertEquals(Source.NONE, ProjectionTilePolicy.source(mapForTile = true, mapRunning = false, mapRanThisSession = false,
            declaredAgoMs = ProjectionTilePolicy.MAP_WAIT_MS))
        assertEquals(ProjectionTileService.REASON_NO_MAP, ProjectionTilePolicy.reason(true, true, false, false, ProjectionTilePolicy.MAP_WAIT_MS))
    }

    @Test fun `the reasons and their values are the contract's (MG4Dash #164)`() {
        assertEquals(0, ProjectionTileService.REASON_NONE)
        assertEquals(1, ProjectionTileService.REASON_MAP_ON_CLUSTER)
        assertEquals(2, ProjectionTileService.REASON_MAP_OFF)
        assertEquals(3, ProjectionTileService.REASON_NO_MAP)
        // Map off, or meant for the cluster, with or without a session.
        assertEquals(2, ProjectionTilePolicy.reason(false, true, false, false, null))
        assertEquals(1, ProjectionTilePolicy.reason(true, false, false, false, null))
        assertEquals(1, ProjectionTilePolicy.reason(true, false, false, false, 60_000))
        // For the tile: no session, map on its way, map running, or restarting: none.
        assertEquals(0, ProjectionTilePolicy.reason(true, true, false, false, null))
        assertEquals(0, ProjectionTilePolicy.reason(true, true, false, false, ProjectionTilePolicy.MAP_WAIT_MS - 1))
        assertEquals(0, ProjectionTilePolicy.reason(true, true, true, true, 60_000))
        assertEquals(0, ProjectionTilePolicy.reason(true, true, false, true, 60_000))
        assertEquals(3, ProjectionTilePolicy.reason(true, true, false, false, 60_000))
    }

    @Test fun `a new tile size needs a reconnection, the same one does not`() {
        val declared = ClusterGeometry.forTile(587, 696)
        assertFalse(ProjectionTilePolicy.needsReconnect(true, declared, ClusterGeometry.forTile(587, 696)))
        assertTrue(ProjectionTilePolicy.needsReconnect(true, declared, ClusterGeometry.forTile(587, 411)))
        // One pixel is another size: the picture must be exact.
        assertTrue(ProjectionTilePolicy.needsReconnect(true, declared, ClusterGeometry.forTile(588, 696)))
        // A session that declared no map at all.
        assertTrue(ProjectionTilePolicy.needsReconnect(true, null, ClusterGeometry.forTile(587, 696)))
        // The map is not for the tile: its size changes nothing for the phone.
        assertFalse(ProjectionTilePolicy.needsReconnect(false, declared, ClusterGeometry.forTile(879, 688)))
    }

    /** Each reconnection cuts the sound for a moment. */
    @Test fun `reconnections for a size are spaced out`() {
        assertEquals(0L, ProjectionTilePolicy.reconnectDelay(nowMs = 50_000, recentMs = emptyList()))
        assertEquals(15_000L, ProjectionTilePolicy.reconnectDelay(nowMs = 105_000, recentMs = listOf(100_000L)))
        assertEquals(0L, ProjectionTilePolicy.reconnectDelay(nowMs = 120_000, recentMs = listOf(100_000L)))
        assertEquals(0L, ProjectionTilePolicy.reconnectDelay(nowMs = 900_000, recentMs = listOf(100_000L)))
        assertTrue(ProjectionTilePolicy.RECONNECT_SETTLE_MS >= 1_000)
    }

    /** #107: an app that keeps sending sizes cannot cut the sound every 20 s. */
    @Test fun `no more than three reconnections for a size in ten minutes`() {
        val three = listOf(100_000L, 120_000L, 140_000L)
        // Two so far: only the spacing after the last one.
        assertEquals(10_000L, ProjectionTilePolicy.reconnectDelay(nowMs = 130_000, recentMs = listOf(100_000L, 120_000L)))
        assertEquals(0L, ProjectionTilePolicy.reconnectDelay(nowMs = 140_000, recentMs = listOf(100_000L, 120_000L)))
        // The fourth waits until the first is ten minutes old.
        assertEquals(540_000L, ProjectionTilePolicy.reconnectDelay(nowMs = 160_000, recentMs = three))
        assertEquals(0L, ProjectionTilePolicy.reconnectDelay(nowMs = 700_000, recentMs = three))
    }

    /** #107: an app that lost the tile to another one and goes away does not cut its map. */
    @Test fun `only the app holding the tile gives it back`() {
        assertTrue(ProjectionTilePolicy.mayDetach(callerUid = 10_050, holderUid = 10_050))
        assertFalse(ProjectionTilePolicy.mayDetach(callerUid = 10_051, holderUid = 10_050))
        assertTrue(ProjectionTilePolicy.mayDetach(callerUid = 10_051, holderUid = null))
    }

    @Test fun `the tile stays marked as showing while our own reconnection brings the map back`() {
        assertTrue(ProjectionTilePolicy.holdShowing(nowMs = 10_000, holdUntilMs = 25_000))
        assertFalse(ProjectionTilePolicy.holdShowing(nowMs = 25_000, holdUntilMs = 25_000))
        assertFalse(ProjectionTilePolicy.holdShowing(nowMs = 10_000, holdUntilMs = 0))
    }
}
