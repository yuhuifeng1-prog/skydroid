package com.skyphone.overlay

import com.skyphone.overlay.input.AppLaunchResolution
import com.skyphone.overlay.input.AppLauncher
import com.skyphone.overlay.input.CommandExecutor
import com.skyphone.overlay.input.LaunchCandidate
import com.skyphone.overlay.input.selectAppLaunch
import com.skyphone.overlay.capture.ScreenGeometry
import com.skyphone.overlay.webrtc.RemoteCommandUpdate
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppLauncherTest {

    private val visibleLaunchers = listOf(
        LaunchCandidate("com.example.notes.alpha", "SkyNote"),
        LaunchCandidate("com.google.android.deskclock", "Clock"),
        LaunchCandidate("com.example.calc", "计算器"),
        LaunchCandidate("com.example.quicknote", "QuickNote"),
    )
    private val installedPackages = setOf("com.example.notes.alpha", "com.google.android.deskclock", "com.example.calc")

    @Test
    fun naturalLanguageNameResolvesExactAndUniquePartialLabel() {
        val (exact, target) = selectAppLaunch("skynote", installedPackages::contains) { visibleLaunchers }
        assertEquals(AppLaunchResolution.EXACT_LABEL, exact)
        assertEquals("com.example.notes.alpha", target?.packageName)

        val (zh, zhTarget) = selectAppLaunch("计算器", installedPackages::contains) { visibleLaunchers }
        assertEquals(AppLaunchResolution.EXACT_LABEL, zh)
        assertEquals("com.example.calc", zhTarget?.packageName)

        val (partial, partialTarget) = selectAppLaunch("Clock", installedPackages::contains) { visibleLaunchers }
        assertEquals(AppLaunchResolution.EXACT_LABEL, partial)
        assertEquals("com.google.android.deskclock", partialTarget?.packageName)

        val (sub, subTarget) = selectAppLaunch("desk", installedPackages::contains) {
            listOf(LaunchCandidate("com.google.android.deskclock", "Desk Clock"))
        }
        assertEquals(AppLaunchResolution.UNIQUE_PARTIAL_LABEL, sub)
        assertEquals("com.google.android.deskclock", subTarget?.packageName)
    }

    @Test
    fun existingPackageNameResolvesDirectlyWithoutEnumeratingApps() {
        var enumerated = false
        val (resolution, target) = selectAppLaunch("com.example.notes.alpha", installedPackages::contains) {
            enumerated = true
            emptyList()
        }
        assertEquals(AppLaunchResolution.EXACT_PACKAGE, resolution)
        assertEquals("com.example.notes.alpha", target?.packageName)
        assertFalse(enumerated)
    }

    @Test
    fun uninstalledOrInvisibleAppReturnsNotFound() {
        for (q in listOf("com.example.notinstalled", "HiddenTool", "com.example.hidden.tool", "", "   ")) {
            val (resolution, target) = selectAppLaunch(q, installedPackages::contains) { visibleLaunchers }
            assertEquals(q, AppLaunchResolution.NOT_FOUND, resolution)
            assertNull(target)
        }
    }

    @Test
    fun duplicateLabelsOrAmbiguousSubstringNeverPickWrongApp() {
        val sameName = listOf(
            LaunchCandidate("com.example.notes.alpha", "SkyNote"),
            LaunchCandidate("com.example.notes.beta", "SkyNote"),
        )
        val (exactDup, exactTarget) = selectAppLaunch("SkyNote", { false }) { sameName }
        assertEquals(AppLaunchResolution.AMBIGUOUS, exactDup)
        assertNull(exactTarget)

        val (partialDup, partialTarget) = selectAppLaunch("Note", { false }) { visibleLaunchers }
        assertEquals(AppLaunchResolution.AMBIGUOUS, partialDup)
        assertNull(partialTarget)

        val (exactWins, exactWinTarget) = selectAppLaunch("Note", { false }) {
            visibleLaunchers + LaunchCandidate("com.example.note", "Note")
        }
        assertEquals(AppLaunchResolution.EXACT_LABEL, exactWins)
        assertEquals("com.example.note", exactWinTarget?.packageName)
    }

    @Test
    fun multipleLauncherAliasesWithinSamePackageAreNotAmbiguous() {
        val aliases = listOf(
            LaunchCandidate("com.example.notes.alpha", "SkyNote"),
            LaunchCandidate("com.example.notes.alpha", "SkyNote"),
        )
        val (resolution, target) = selectAppLaunch("SkyNote", { false }) { aliases }
        assertEquals(AppLaunchResolution.EXACT_LABEL, resolution)
        assertEquals("com.example.notes.alpha", target?.packageName)
    }

    @Test
    fun systemShortcutsMatchExactly() {
        assertEquals(AppLaunchResolution.SETTINGS, selectAppLaunch("Settings", { false }) { emptyList() }.first)
        assertEquals(AppLaunchResolution.SETTINGS, selectAppLaunch("设置", { false }) { emptyList() }.first)
        assertEquals(AppLaunchResolution.CAMERA, selectAppLaunch("Camera", { false }) { emptyList() }.first)
        assertEquals(AppLaunchResolution.CAMERA, selectAppLaunch("相机", { false }) { emptyList() }.first)
    }

    @Test
    fun commandExecutorReportsAmbiguousAndMissingAppsHonestly() = runBlocking {
        for ((status, expectedCode) in listOf(
            AppLauncher.AMBIGUOUS to "app_ambiguous",
            AppLauncher.NOT_FOUND to "app_not_found",
            AppLauncher.LAUNCH_FAILED to "app_launch_failed",
            AppLauncher.SUCCEEDED to null,
        )) {
            val ex = CommandExecutor(
                geometryProvider = { ScreenGeometry(1440, 3168, 480, 1056, 0) },
                overlayBoundsProvider = { null },
                backendProvider = { null },
                appLauncher = { status },
                elapsedClock = { 1_000L },
                wallClock = { 1_797_900_000_000L },
                sleeper = {},
            )
            val cmd = RemoteCommandUpdate("c_app", "ready", null, JSONObject("""{"type":"computer.launch_app","app":"fixture"}"""))
            val batch = ex.executeBatch(listOf(cmd), 0L)
            val result = batch.results.single()
            if (expectedCode == null) {
                assertEquals("succeeded", result.getString("status"))
                assertFalse(result.has("code"))
                assertEquals(1, batch.physicalActions)
            } else {
                assertEquals("failed", result.getString("status"))
                assertEquals(expectedCode, result.getString("code"))
                assertEquals(0, batch.physicalActions)
            }
        }
    }

    @Test
    fun manifestUsesMinimalLauncherQueriesWithoutQueryAllPackages() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse("QUERY_ALL_PACKAGES must not be declared", manifest.contains("QUERY_ALL_PACKAGES"))
        assertTrue(manifest.contains("android.intent.category.LAUNCHER"))
        val inputSources = File("src/main/java/com/skyphone/overlay/input").listFiles()!!
            .filter { it.extension == "kt" }
            .joinToString("\n") { it.readText() }
        assertFalse("Must not enumerate installed applications", inputSources.contains("getInstalledApplications"))
    }
}
