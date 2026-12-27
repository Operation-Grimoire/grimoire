package io.grimoire.app.ui.screen.extensions

import android.content.Context
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import io.grimoire.app.MainActivity
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.preferences.ExtensionInstallerMode
import io.grimoire.app.extension.ExtensionInstallCoordinator
import io.grimoire.app.extension.StagedExtension
import io.grimoire.app.extension.repo.RemoteExtension
import io.grimoire.app.extension.sha256
import io.grimoire.app.testing.IntegrationTestEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Opt-in on a disposable English emulator with install permission and the debug Cale fixture. */
class SystemInstallerDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val automation get() = instrumentation.uiAutomation

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    private suspend fun installerButton(label: String): AccessibilityNodeInfo = withTimeout(45000) {
        var button: AccessibilityNodeInfo? = null
        while (button == null) {
            delay(250)
            val root = automation.rootInActiveWindow ?: continue
            if ("packageinstaller" !in root.packageName.toString().lowercase()) continue
            // The staging progress window also has Cancel. Only act on the confirmation dialog.
            fun action(name: String) = root.findAccessibilityNodeInfosByText(name).firstOrNull {
                it.isEnabled && it.text?.toString()?.equals(name, ignoreCase = true) == true
            }
            if (action("Install") == null || action("Cancel") == null) continue
            button = action(label)
        }
        button
    }

    @Test fun systemInstallerReturnsAfterCancelNavigationAndSuccess() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("systemFixture") == "true")
        val bindings = EntryPointAccessors.fromApplication(context, IntegrationTestEntryPoint::class.java)
        val fixture = File(context.cacheDir, "en-caleredhair.apk")
        val descriptor = automation.executeShellCommand("cat /data/local/tmp/ext-fixtures/en-caleredhair.apk")
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { source ->
            fixture.outputStream().use { source.copyTo(it) }
        }
        val parsed = requireNotNull(bindings.extensionPackageParser().parseArchive(context.packageManager, fixture))
        val pkg = parsed.packageName
        assertEquals("io.grimoire.extension.en.caleredhair", pkg)
        assertFalse(shell("pm list packages $pkg").contains(pkg))
        val source = RepoEntity(1, "Fixture", "https://example.org/index.json")
        val entry = RemoteExtension(
            "Cale", pkg, "en", "https://example.org", parsed.versionCode.toInt(), parsed.versionName,
            fixture.name, "https://example.org/fixture.apk", sha256 = fixture.sha256(),
        )
        val returns = AtomicInteger()
        val approvals = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val coordinator = ExtensionInstallCoordinator(
            scope, { ExtensionInstallerMode.SYSTEM }, { source }, { false },
            stage = { selection, _ ->
                val file = bindings.privateExtensionStore().newStagingFile(pkg)
                fixture.copyTo(file)
                check(file.setReadOnly())
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
                check(context.contentResolver.getType(uri) == "application/vnd.android.package-archive")
                StagedExtension(selection, file, fixture.sha256(), requireNotNull(parsed.currentSigner))
            },
            recheck = bindings.privateExtensionInstaller()::recheck,
            trusted = { _, _ -> approvals.get() != 0 },
            approve = { url, key ->
                check(url == source.indexUrl && key == parsed.currentSigner)
                approvals.incrementAndGet()
            },
            systemCopy = { bindings.extensionPackageParser().getInstalledPackageSummary(context.packageManager, it) },
            commit = { _, _ -> error("unexpected private install") },
            onSystemInstallFinished = { returns.incrementAndGet() },
            errorMapper = { it.toString() to false },
        )
        val destination = mutableStateOf(true)
        try {
            bindings.extensionManager().awaitReady()
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                instrumentation.waitForIdleSync()
                activity.onActivity { host ->
                    host.setContent {
                        SystemInstallPrompt(host, coordinator)
                        if (destination.value) Text("Extensions") else Text("Library")
                    }
                }
                for (pass in 1..3) {
                    coordinator.install(entry, source)
                    val question = withTimeout(15000) { coordinator.pendingTofu.first { it != null }!! }
                    coordinator.answer(question, true)
                    val action = if (pass == 3) "Install" else "Cancel"
                    val button = installerButton(action)
                    assertEquals(0, approvals.get())
                    if (pass == 2) {
                        instrumentation.runOnMainSync { destination.value = false }
                        instrumentation.waitForIdleSync()
                    }
                    assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    withTimeout(45000) { while (returns.get() < pass) delay(150) }
                    assertEquals(if (pass == 3) 1 else 0, approvals.get())
                    assertTrue(coordinator.installStates.value.isEmpty())
                    assertNull(coordinator.pendingSystemInstall.value)
                    assertEquals(pass == 3, shell("pm list packages $pkg").contains(pkg))
                }
            }
        } finally {
            scope.cancel()
            fixture.delete()
            shell("pm uninstall $pkg")
        }
        Unit
    }
}
