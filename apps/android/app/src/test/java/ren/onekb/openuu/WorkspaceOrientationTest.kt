package ren.onekb.openuu

import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceOrientationTest {
    @Test fun openingAndLeavingRemoteRequestsPortraitEvenWithAutomaticRotation() {
        val initial = workspaceOrientation(SCREEN_ORIENTATION_UNSPECIFIED, remoteOpen = false)
        assertEquals(SCREEN_ORIENTATION_UNSPECIFIED, initial)
        val remote = workspaceOrientation(initial, remoteOpen = true)
        assertEquals(SCREEN_ORIENTATION_SENSOR_LANDSCAPE, remote)
        val devices = workspaceOrientation(remote, remoteOpen = false)
        assertEquals(SCREEN_ORIENTATION_PORTRAIT, devices)
        assertEquals(devices, workspaceOrientation(devices, remoteOpen = false))
        assertEquals(remote, workspaceOrientation(devices, remoteOpen = true))
    }

    @Test fun leavingARecreatedSessionAlwaysRestoresPortrait() {
        assertEquals(SCREEN_ORIENTATION_PORTRAIT,
            workspaceOrientation(SCREEN_ORIENTATION_UNSPECIFIED, remoteOpen = false, restorePortrait = true))
        assertEquals(SCREEN_ORIENTATION_UNSPECIFIED,
            workspaceOrientation(SCREEN_ORIENTATION_UNSPECIFIED, remoteOpen = false, restorePortrait = false))
        assertEquals(SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            workspaceOrientation(SCREEN_ORIENTATION_UNSPECIFIED, remoteOpen = true, restorePortrait = true))
    }
}
