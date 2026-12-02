package com.v2ray.ang.ui.main

import com.v2ray.ang.ui.mobile.main.component.MainDestination
import com.v2ray.ang.ui.mobile.main.component.drawerItems
import com.v2ray.ang.ui.mobile.main.component.primaryDrawerItems
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MainDrawerTest {
    @Test
    fun drawerKeepsOnlySupportedDestinationsInOrder() {
        val primary = listOf(
            MainDestination.Subscriptions,
            MainDestination.PerAppProxy,
            MainDestination.Routing,
            MainDestination.UserAssets,
            MainDestination.Settings
        )
        val secondary = listOf(
            MainDestination.Logcat,
            MainDestination.CheckUpdate,
            MainDestination.BackupRestore,
            MainDestination.About
        )

        assertEquals(primary, primaryDrawerItems)
        assertEquals(primary + secondary, drawerItems)
        assertEquals(drawerItems, MainDestination.entries)
    }
}
