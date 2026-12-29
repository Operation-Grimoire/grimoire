package io.grimoire.app

import io.grimoire.app.auth.github.GitHubAuthRepository
import io.grimoire.app.auth.github.GitHubAuthStore
import io.grimoire.app.di.GitHubAuthModule
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.ui.cloud.CloudIntroViewModel
import io.grimoire.app.ui.component.LibraryRemovalViewModel
import io.grimoire.app.ui.screen.extensions.ExtensionsViewModel
import io.grimoire.app.ui.screen.library.LibraryViewModel
import io.grimoire.app.ui.screen.more.MoreViewModel
import io.grimoire.app.ui.screen.onboarding.OnboardingViewModel
import io.grimoire.app.ui.update.AppUpdateViewModel
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import javax.inject.Inject

/** What Hilt builds on the main thread before the first frame of every start: all that [GrimoireApp] asks for directly. */
class GrimoireAppStartTest {
    /** The GitHub account's store opens the keystore and an encrypted file. */
    private val slow = GitHubAuthStore::class.java

    /** What Hilt needs for the HTTP client that knows the GitHub account. */
    private val client = GitHubAuthModule::class.java.declaredMethods.single { it.name == "provideAuthorizedHttpClient" }.genericParameterTypes

    private fun raw(type: Type): Class<*>? = when (type) {
        is Class<*> -> type
        is ParameterizedType -> type.rawType as Class<*>
        is WildcardType -> raw(type.upperBounds[0])
        else -> null
    }

    /** The way to something slow through constructors Hilt calls. A `Lazy` or `Provider` is an interface: nothing is built behind it. */
    private fun way(type: Type, seen: MutableSet<Class<*>>): List<Class<*>>? {
        val name = raw(type) ?: return null
        if (name == slow) return listOf(name)
        if (!seen.add(name)) return null
        val needs = if (name == OkHttpClient::class.java) client else
            name.declaredConstructors.firstOrNull { it.isAnnotationPresent(Inject::class.java) }?.genericParameterTypes ?: return null
        return needs.firstNotNullOfOrNull { way(it, seen) }?.let { listOf(name) + it }
    }

    @Test fun theAppDoesNotOpenTheGitHubAccountAtItsStart() {
        val asked = GrimoireApp::class.java.declaredFields.filter { it.isAnnotationPresent(Inject::class.java) }
        assertTrue(asked.size > 10)
        assertEquals(emptyList<Any>(), asked.mapNotNull { field -> way(field.genericType, mutableSetOf())?.let { field.name to it } })
    }

    /** The view models of the first screens, and the update check of the repositories, which would make them wait. */
    @Test fun theFirstScreensDoNotOpenTheGitHubAccount() {
        val first = listOf(
            MoreViewModel::class.java, LibraryViewModel::class.java, LibraryRemovalViewModel::class.java,
            CloudIntroViewModel::class.java, OnboardingViewModel::class.java, AppUpdateViewModel::class.java,
            ExtensionRepository::class.java,
        )
        assertEquals(emptyList<Any>(), first.mapNotNull { way(it, mutableSetOf()) })
        val seen = mutableSetOf<Class<*>>().also { way(MoreViewModel::class.java, it) }
        assertTrue("More asks for the client, so the way through it was looked at", OkHttpClient::class.java in seen)
    }

    @Test fun constructingTheExtensionsPageDoesNotOpenTheEncryptedStore() {
        assertNull(way(ExtensionsViewModel::class.java, mutableSetOf()))
    }

    @Test fun theWayIsFoundThroughAConstructor() =
        assertEquals(slow, way(GitHubAuthRepository::class.java, mutableSetOf())?.last())
}
