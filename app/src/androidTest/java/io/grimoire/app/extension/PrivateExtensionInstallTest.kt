package io.grimoire.app.extension

import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil.fetch.DrawableResult
import dagger.Lazy
import dagger.hilt.android.EntryPointAccessors
import dalvik.system.PathClassLoader
import io.grimoire.api.source.Source
import io.grimoire.app.extension.repo.RemoteExtension
import io.grimoire.app.testing.IntegrationTestEntryPoint
import io.grimoire.app.ui.component.ExtensionIconFetcher
import io.grimoire.app.ui.component.ExtensionIconRequest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/**
 * End-to-end instrumented tests for private extension installation, Android 14+
 * DCL read-only enforcement, shared/private precedence, signer conflict
 * rejection, uninstall planning, icon loading, and archive signer extraction.
 *
 * Pass `-e privateFixtures /data/local/tmp/ext-fixtures` containing the debug
 * extension fixture APKs (`en-caleredhair.apk`, `en-webnovel.apk`,
 * `en-webnovel-vnext.apk`, `en-webnovel-resigned.apk`).
 */
@RunWith(AndroidJUnit4::class)
class PrivateExtensionInstallTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val bindings: IntegrationTestEntryPoint by lazy {
        EntryPointAccessors.fromApplication(context.applicationContext, IntegrationTestEntryPoint::class.java)
    }

    private lateinit var fixturesDir: String
    private val testRepoUrl = "https://fixtures.grimoire.test/index.json"

    @Before
    fun requireFixtures() {
        val arg = InstrumentationRegistry.getArguments().getString("privateFixtures")
        assumeTrue(
            "Push extension fixture APKs and pass -e privateFixtures /data/local/tmp/ext-fixtures",
            !arg.isNullOrBlank(),
        )
        fixturesDir = arg!!
    }

    @After
    fun cleanUpPrivateExtensions() = runBlocking {
        if (!::fixturesDir.isInitialized) return@runBlocking
        val store = bindings.privateExtensionStore()
        for (pkg in listOf(PKG_CALEREDHAIR, PKG_WEBNOVEL)) {
            runCatching { store.delete(pkg) }
        }
        File(context.filesDir, "exts-test").deleteRecursively()
        bindings.extensionManager().refresh()
    }

    @Test
    fun privateInstallLoadsAndSharesHostApi() = runBlocking {
        // Ensure en.caleredhair is not installed as a shared Android app.
        shell("pm uninstall $PKG_CALEREDHAIR")
        bindings.privateExtensionStore().delete(PKG_CALEREDHAIR)
        bindings.extensionManager().refresh()

        val apk = resolveFixture("en-caleredhair.apk")
        val entry = remoteEntryFor(apk, "Cale Red Hair")
        val installed = bindings.privateExtensionInstaller().installFromFile(
            sourceFile = apk,
            entry = entry,
            repoIndexUrl = testRepoUrl,
            tofuApproved = true,
        ).getOrThrow()

        assertEquals(ExtensionOrigin.PRIVATE, installed.origin)
        assertFalse("Committed .ext must be read-only", File(installed.apkPath).canWrite())

        val loaded = bindings.extensionManager().extensions.value
            .firstOrNull { it.info.packageName == PKG_CALEREDHAIR }
        assertNotNull("Privately installed extension must appear in usable extensions", loaded)
        assertEquals(ExtensionOrigin.PRIVATE, loaded!!.origin)
        assertTrue(loaded.isCompatible)

        val source = requireNotNull(loaded.source)
        val cookies = source.javaClass.classLoader!!.loadClass("io.grimoire.api.network.SourceCookies")
        assertSame(
            "Private PathClassLoader must stay parent-first so host APIs are shared",
            Source::class.java.classLoader,
            cookies.classLoader,
        )
    }

    @Test
    fun dclReadOnlyEnforcementOnAndroid14Plus() = runBlocking {
        assumeTrue("Android 14+ Safer DCL applies on API 34+", Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        val apk = resolveFixture("en-caleredhair.apk")
        val testDir = File(context.filesDir, "exts-test").apply { mkdirs() }
        val writableExt = File(testDir, "x.ext")
        apk.copyTo(writableExt, overwrite = true)
        writableExt.setWritable(true)
        assertTrue("Fixture copy must start writable", writableExt.canWrite())

        // Prove the Android 14+ platform rule rejects writable dex files.
        try {
            PathClassLoader(writableExt.path, context.classLoader)
            fail("Expected SecurityException when constructing PathClassLoader on a writable file on API 34+")
        } catch (_: SecurityException) {
            // expected
        }

        // Making the file read-only satisfies DCL.
        assertTrue(writableExt.setReadOnly())
        assertFalse(writableExt.canWrite())
        val parsed = requireNotNull(bindings.extensionPackageParser().parseArchive(context.packageManager, writableExt))
        val readOnlyLoader = PathClassLoader(writableExt.path, context.classLoader)
        val instance = readOnlyLoader.loadClass(requireNotNull(parsed.sourceClassName))
            .getDeclaredConstructor()
            .newInstance() as Source
        assertNotNull(instance)

        // ExtensionLoader on an outside path returns INVALID_FILE without crashing.
        val outsideInfo = parsed.toExtensionInfo(ExtensionOrigin.PRIVATE, writableExt.path, "outside")
        val rejectedOutside = ExtensionLoader(context).load(outsideInfo)
        assertNotNull(rejectedOutside)
        assertNull(rejectedOutside!!.source)
        assertEquals(ExtensionLoadFailure.INVALID_FILE, rejectedOutside.loadFailure)

        // ExtensionLoader on a writable file inside filesDir/exts self-heals to read-only.
        val extsDir = bindings.privateExtensionStore().rootDir.apply { mkdirs() }
        val insideWritable = File(extsDir, "$PKG_CALEREDHAIR.ext")
        apk.copyTo(insideWritable, overwrite = true)
        insideWritable.setWritable(true)
        assertTrue(insideWritable.canWrite())

        val insideInfo = parsed.toExtensionInfo(ExtensionOrigin.PRIVATE, insideWritable.path, "healed")
        val healed = ExtensionLoader(context).load(insideInfo)
        assertNotNull(healed?.source)
        assertFalse("ExtensionLoader must mark writable private archive read-only", insideWritable.canWrite())
    }

    @Test
    fun precedenceSharedTieBreaksAndNewerPrivateHotSwaps() = runBlocking {
        // Precondition: en.webnovel is installed as a shared Android app.
        assertTrue(
            "Precondition failed: $PKG_WEBNOVEL must be installed as a shared app",
            bindings.extensionPackageParser().isInstalledOnSystem(context.packageManager, PKG_WEBNOVEL),
        )
        bindings.privateExtensionStore().delete(PKG_WEBNOVEL)
        bindings.extensionManager().refresh()

        val sharedBefore = bindings.extensionManager().extensions.value
            .first { it.info.packageName == PKG_WEBNOVEL }
        assertEquals(ExtensionOrigin.SHARED, sharedBefore.origin)
        val sharedSource = requireNotNull(sharedBefore.source)

        // Privately install equal versionCode -> shared tie-breaks and sweeps duplicate private file.
        val sameApk = resolveFixture("en-webnovel.apk")
        bindings.privateExtensionInstaller().installFromFile(
            sourceFile = sameApk,
            entry = remoteEntryFor(sameApk, "Webnovel"),
            repoIndexUrl = testRepoUrl,
            allowReinstall = true,
            tofuApproved = true,
        ).getOrThrow()

        val afterTie = bindings.extensionManager().extensions.value
            .first { it.info.packageName == PKG_WEBNOVEL }
        assertEquals("Equal versionCode must tie-break to SHARED", ExtensionOrigin.SHARED, afterTie.origin)
        assertFalse(
            "Stale duplicate private file must be swept on scan",
            bindings.privateExtensionStore().hasPackage(PKG_WEBNOVEL),
        )

        // Privately install versionCode+1 -> private wins and hot-swaps Source without restart.
        val vNextApk = resolveFixture("en-webnovel-vnext.apk")
        bindings.privateExtensionInstaller().installFromFile(
            sourceFile = vNextApk,
            entry = remoteEntryFor(vNextApk, "Webnovel"),
            repoIndexUrl = testRepoUrl,
            tofuApproved = true,
        ).getOrThrow()

        val afterTakeover = bindings.extensionManager().extensions.value
            .first { it.info.packageName == PKG_WEBNOVEL }
        assertEquals(ExtensionOrigin.PRIVATE, afterTakeover.origin)
        assertTrue(afterTakeover.info.hasSharedCopy)
        assertTrue(afterTakeover.info.hasPrivateCopy)
        assertNotSame(
            "Takeover must hot-swap Source instance without process restart",
            sharedSource,
            requireNotNull(afterTakeover.source),
        )
    }

    @Test
    fun signerConflictIsRejectedAndKeepsSharedLoaded() = runBlocking {
        assertTrue(
            "Precondition failed: $PKG_WEBNOVEL must be installed as a shared app",
            bindings.extensionPackageParser().isInstalledOnSystem(context.packageManager, PKG_WEBNOVEL),
        )
        bindings.privateExtensionStore().delete(PKG_WEBNOVEL)
        bindings.extensionManager().refresh()

        val resignedApk = resolveFixture("en-webnovel-resigned.apk")
        val result = bindings.privateExtensionInstaller().installFromFile(
            sourceFile = resignedApk,
            entry = remoteEntryFor(resignedApk, "Webnovel"),
            repoIndexUrl = testRepoUrl,
            tofuApproved = true,
        )

        assertTrue("Re-signed APK over shared copy must fail", result.isFailure)
        val err = result.exceptionOrNull() as? ExtensionInstallException
        assertNotNull("Expected ExtensionInstallException, got ${result.exceptionOrNull()}", err)
        assertEquals(ExtensionInstallFailureReason.SIGNER_MISMATCH, err!!.reason)

        val stillLoaded = bindings.extensionManager().extensions.value
            .firstOrNull { it.info.packageName == PKG_WEBNOVEL }
        assertNotNull(stillLoaded)
        assertEquals(ExtensionOrigin.SHARED, stillLoaded!!.origin)
        assertFalse(bindings.privateExtensionStore().hasPackage(PKG_WEBNOVEL))
    }

    @Test
    fun uninstallRemovesPrivateImmediatelyAndReturnsSystemPlanWhenBothExist() = runBlocking {
        // 1. Private-only extension removes immediately with no system uninstall plan.
        shell("pm uninstall $PKG_CALEREDHAIR")
        val caleApk = resolveFixture("en-caleredhair.apk")
        bindings.privateExtensionInstaller().installFromFile(
            sourceFile = caleApk,
            entry = remoteEntryFor(caleApk, "Cale Red Hair"),
            repoIndexUrl = testRepoUrl,
            tofuApproved = true,
        ).getOrThrow()

        val privatePlan = bindings.extensionManager().uninstall(PKG_CALEREDHAIR)
        assertEquals(UninstallPlan.RemovedPrivately, privatePlan)
        assertFalse(bindings.privateExtensionStore().hasPackage(PKG_CALEREDHAIR))
        assertNull(
            bindings.extensionManager().extensions.value.firstOrNull { it.info.packageName == PKG_CALEREDHAIR },
        )

        // 2. Shared + private removes the private copy and produces a system uninstall plan.
        val vNextApk = resolveFixture("en-webnovel-vnext.apk")
        bindings.privateExtensionInstaller().installFromFile(
            sourceFile = vNextApk,
            entry = remoteEntryFor(vNextApk, "Webnovel"),
            repoIndexUrl = testRepoUrl,
            tofuApproved = true,
        ).getOrThrow()
        assertTrue(bindings.privateExtensionStore().hasPackage(PKG_WEBNOVEL))

        val bothPlan = bindings.extensionManager().uninstall(PKG_WEBNOVEL)
        assertTrue("Expected LaunchSystemUninstall, got $bothPlan", bothPlan is UninstallPlan.LaunchSystemUninstall)
        val launch = bothPlan as UninstallPlan.LaunchSystemUninstall
        assertEquals(PKG_WEBNOVEL, launch.packageName)
        assertTrue(launch.removedPrivateCopyFirst)
        assertFalse(bindings.privateExtensionStore().hasPackage(PKG_WEBNOVEL))
    }

    @Test
    fun privateExtensionIconFetcherReturnsDrawable() = runBlocking {
        shell("pm uninstall $PKG_CALEREDHAIR")
        val apk = resolveFixture("en-caleredhair.apk")
        val info = bindings.privateExtensionInstaller().installFromFile(
            sourceFile = apk,
            entry = remoteEntryFor(apk, "Cale Red Hair"),
            repoIndexUrl = testRepoUrl,
            tofuApproved = true,
        ).getOrThrow()

        val fetcher = ExtensionIconFetcher(
            context = context,
            extensionManager = Lazy { bindings.extensionManager() },
            data = ExtensionIconRequest(info.packageName, info.versionCode),
        )
        val result = fetcher.fetch()
        assertTrue("Expected DrawableResult, got $result", result is DrawableResult)
        assertNotNull((result as DrawableResult).drawable)
    }

    @Test
    fun archiveParserExtractsNonEmptySignersFromFixture() {
        val apk = resolveFixture("en-caleredhair.apk")
        val parsed = bindings.extensionPackageParser().parseArchive(context.packageManager, apk)
        assertNotNull("Archive must parse cleanly", parsed)
        assertTrue("Extracted signer set must be non-empty", parsed!!.signerSha256.isNotEmpty())
        assertEquals(PKG_CALEREDHAIR, parsed.packageName)
        assertFalse("Pure JVM extension fixture must have no native libs", parsed.hasNativeLibs)
    }

    private fun remoteEntryFor(apk: File, name: String): RemoteExtension {
        val parsed = requireNotNull(bindings.extensionPackageParser().parseArchive(context.packageManager, apk)) {
            "Could not parse fixture ${apk.path}"
        }
        return RemoteExtension(
            name = name,
            pkg = parsed.packageName,
            lang = "en",
            baseUrl = "https://fixture.test",
            versionCode = parsed.versionCode.toInt(),
            versionName = parsed.versionName,
            apk = apk.name,
            url = "https://fixture.test/${apk.name}",
            sha256 = sha256File(apk),
        )
    }

    private fun resolveFixture(name: String): File {
        val direct = File(fixturesDir, name)
        if (direct.isFile && direct.canRead()) return direct

        val cached = File(File(context.cacheDir, "private-ext-fixtures").apply { mkdirs() }, name)
        val pfd = instrumentation.uiAutomation.executeShellCommand("cat ${direct.path}")
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            cached.outputStream().use { out -> input.copyTo(out) }
        }
        assertTrue("Fixture $name was empty or missing at ${direct.path}", cached.isFile && cached.length() > 0L)
        return cached
    }

    private fun shell(cmd: String): String {
        val pfd = instrumentation.uiAutomation.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val PKG_CALEREDHAIR = "io.grimoire.extension.en.caleredhair"
        private const val PKG_WEBNOVEL = "io.grimoire.extension.en.webnovel"
    }
}
