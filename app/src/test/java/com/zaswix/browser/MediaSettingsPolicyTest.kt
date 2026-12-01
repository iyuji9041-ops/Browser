package com.zaswix.browser

import com.zaswix.browser.data.AutoplayPolicy
import com.zaswix.browser.engine.BrowserPermissionDelegate
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mozilla.geckoview.GeckoSession.PermissionDelegate

class MediaSettingsPolicyTest {

    @Test
    fun `autoplay policy maps audible and inaudible permissions accurately`() {
        assertEquals(
            PermissionDelegate.ContentPermission.VALUE_ALLOW,
            BrowserPermissionDelegate.resolveAutoplayPermissionValue(
                AutoplayPolicy.ALLOW_ALL,
                PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
            ),
        )
        assertEquals(
            PermissionDelegate.ContentPermission.VALUE_ALLOW,
            BrowserPermissionDelegate.resolveAutoplayPermissionValue(
                AutoplayPolicy.ALLOW_ALL,
                PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE,
            ),
        )

        assertEquals(
            PermissionDelegate.ContentPermission.VALUE_DENY,
            BrowserPermissionDelegate.resolveAutoplayPermissionValue(
                AutoplayPolicy.BLOCK_AUDIBLE,
                PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
            ),
        )
        assertEquals(
            PermissionDelegate.ContentPermission.VALUE_ALLOW,
            BrowserPermissionDelegate.resolveAutoplayPermissionValue(
                AutoplayPolicy.BLOCK_AUDIBLE,
                PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE,
            ),
        )

        assertEquals(
            PermissionDelegate.ContentPermission.VALUE_DENY,
            BrowserPermissionDelegate.resolveAutoplayPermissionValue(
                AutoplayPolicy.BLOCK_ALL,
                PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
            ),
        )
        assertEquals(
            PermissionDelegate.ContentPermission.VALUE_DENY,
            BrowserPermissionDelegate.resolveAutoplayPermissionValue(
                AutoplayPolicy.BLOCK_ALL,
                PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE,
            ),
        )
    }

    @Test
    fun `autoplay policy fromId defaults safely to BLOCK_AUDIBLE`() {
        assertEquals(AutoplayPolicy.ALLOW_ALL, AutoplayPolicy.fromId("allow_all"))
        assertEquals(AutoplayPolicy.BLOCK_ALL, AutoplayPolicy.fromId("block_all"))
        assertEquals(AutoplayPolicy.BLOCK_AUDIBLE, AutoplayPolicy.fromId(null))
        assertEquals(AutoplayPolicy.BLOCK_AUDIBLE, AutoplayPolicy.fromId("unknown"))
    }
}
