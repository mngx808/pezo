package com.pezo.agent.service

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.pezo.agent.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PezoForegroundServiceTest {

    private var activeService: PezoForegroundService? = null

    @After
    fun tearDown() {
        activeService?.let {
            runCatching { it.onDestroy() }
        }
        activeService = null
    }

    @Test
    fun manifestRequestsWakeLockAndRemovesAllBootAutoStartPaths() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val pm = ctx.packageManager
        val pkgInfo = pm.getPackageInfo(
            ctx.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_RECEIVERS,
        )

        val permissions = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(
            "Manifest must declare WAKE_LOCK for Termux-style notification toggle",
            Manifest.permission.WAKE_LOCK in permissions,
        )
        assertFalse(
            "Manifest must NOT declare RECEIVE_BOOT_COMPLETED",
            Manifest.permission.RECEIVE_BOOT_COMPLETED in permissions,
        )

        val receivers = pkgInfo.receivers?.map { it.name.orEmpty() }.orEmpty()
        assertTrue(
            "BootReceiver must NOT be registered in manifest: found $receivers",
            receivers.none { it.contains("BootReceiver", ignoreCase = true) },
        )
    }

    @Test
    fun serviceReturnsNotStickyTogglesWakeLockAndExitsCleanly() {
        val service = Robolectric.buildService(PezoForegroundService::class.java).create().get()
        activeService = service

        val startRes = service.onStartCommand(Intent(), 0, 1)
        assertEquals(Service.START_NOT_STICKY, startRes)
        assertTrue("Service should report running after create", PezoForegroundService.isRunning.value)
        assertFalse("WakeLock MUST be OFF by default", PezoForegroundService.isWakeLockHeld.value)

        val initialNotif = service.lastNotification
        assertNotNull("Foreground notification must be created", initialNotif)
        assertEquals(
            "Notification must use Pezo's real monochrome silhouette icon",
            R.drawable.ic_pezo_notification,
            initialNotif!!.smallIcon.resId,
        )
        assertEquals(2, initialNotif.actions?.size ?: 0)
        assertTrue(
            "Action 0 must offer enabling WakeLock, got: ${initialNotif.actions[0].title}",
            initialNotif.actions[0].title.toString().contains("تفعيل قفل منع السكون"),
        )
        assertEquals("خروج", initialNotif.actions[1].title.toString())

        // Toggle WakeLock ON
        val onRes = service.onStartCommand(
            Intent().apply { action = PezoForegroundService.ACTION_TOGGLE_WAKELOCK },
            0,
            2,
        )
        assertEquals(Service.START_NOT_STICKY, onRes)
        assertTrue("WakeLock must be held after toggle ON", PezoForegroundService.isWakeLockHeld.value)
        val heldNotif = service.lastNotification!!
        val heldText = heldNotif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertTrue(
            "Held notification text must show WakeLock active, got: $heldText",
            heldText.contains("قفل منع السكون مُفعّل"),
        )
        assertTrue(
            "Action 0 must switch to releasing WakeLock, got: ${heldNotif.actions[0].title}",
            heldNotif.actions[0].title.toString().contains("تحرير قفل منع السكون"),
        )

        // Toggle WakeLock OFF
        val offRes = service.onStartCommand(
            Intent().apply { action = PezoForegroundService.ACTION_TOGGLE_WAKELOCK },
            0,
            3,
        )
        assertEquals(Service.START_NOT_STICKY, offRes)
        assertFalse("WakeLock must be released after toggle OFF", PezoForegroundService.isWakeLockHeld.value)
        assertTrue(
            "Action 0 must return to enable label",
            service.lastNotification!!.actions[0].title.toString().contains("تفعيل قفل منع السكون"),
        )

        // Re-acquire WakeLock and trigger clean Exit
        service.onStartCommand(
            Intent().apply { action = PezoForegroundService.ACTION_TOGGLE_WAKELOCK },
            0,
            4,
        )
        assertTrue(PezoForegroundService.isWakeLockHeld.value)

        val exitRes = service.onStartCommand(
            Intent().apply { action = PezoForegroundService.ACTION_EXIT },
            0,
            5,
        )
        assertEquals(Service.START_NOT_STICKY, exitRes)
        assertFalse("Exit must release active WakeLock", PezoForegroundService.isWakeLockHeld.value)
        assertFalse("Exit must mark service stopped", PezoForegroundService.isRunning.value)
        assertTrue("Exit must call stopSelf()", Shadows.shadowOf(service).isStoppedBySelf)
    }
}
