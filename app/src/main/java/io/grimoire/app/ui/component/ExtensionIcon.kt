package io.grimoire.app.ui.component

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.SubcomposeAsyncImage
import coil.decode.DataSource
import coil.fetch.DrawableResult
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.key.Keyer
import coil.request.Options
import dagger.Lazy
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.ExtensionOrigin
import java.io.IOException

/**
 * Coil model for loading an installed extension's launcher icon regardless of
 * whether it is a system-installed ("shared") APK or a Grimoire-private `.ext`.
 * Including [versionCode] in the key ensures icon updates bust the memory cache.
 */
data class ExtensionIconRequest(
    val packageName: String,
    val versionCode: Long,
)

class ExtensionIconKeyer : Keyer<ExtensionIconRequest> {
    override fun key(data: ExtensionIconRequest, options: Options): String =
        "ext_icon:${data.packageName}:${data.versionCode}"
}

class ExtensionIconFetcher(
    private val context: Context,
    private val extensionManager: Lazy<ExtensionManager>,
    private val data: ExtensionIconRequest,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val pm = context.packageManager
        val info = extensionManager.get().findInstalledInfo(data.packageName)
        val drawable = if (info != null && info.origin == ExtensionOrigin.PRIVATE) {
            loadPrivateArchiveIcon(pm, info.apkPath)
        } else {
            runCatching { pm.getApplicationIcon(data.packageName) }.getOrNull()
                ?: info?.takeIf { it.apkPath.isNotBlank() }?.let { loadPrivateArchiveIcon(pm, it.apkPath) }
        } ?: throw IOException("No launcher icon for ${data.packageName}")

        return DrawableResult(
            drawable = drawable,
            isSampled = false,
            dataSource = DataSource.DISK,
        )
    }

    private fun loadPrivateArchiveIcon(pm: PackageManager, apkPath: String) = runCatching {
        val pkg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkPath, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkPath, 0)
        } ?: return@runCatching null
        val appInfo = pkg.applicationInfo ?: return@runCatching null
        appInfo.sourceDir = apkPath
        appInfo.publicSourceDir = apkPath
        appInfo.loadIcon(pm)
    }.getOrNull()

    class Factory(
        private val context: Context,
        private val extensionManager: Lazy<ExtensionManager>,
    ) : Fetcher.Factory<ExtensionIconRequest> {
        override fun create(
            data: ExtensionIconRequest,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher = ExtensionIconFetcher(context, extensionManager, data)
    }
}

/**
 * Shows an extension's launcher icon:
 * - For installed extensions ([installedVersionCode] != null), loads directly
 *   from the winning APK (shared or private `.ext`) via [ExtensionIconFetcher],
 *   falling back to [iconUrl] and then [LangBadge].
 * - For uninstalled catalogue items, loads [iconUrl] with [LangBadge] fallback.
 */
@Composable
fun ExtensionIcon(
    packageName: String,
    lang: String,
    iconUrl: String? = null,
    modifier: Modifier = Modifier,
    installedVersionCode: Long? = null,
    /** Shows the [LangBadge] until the picture is there, instead of an empty space. */
    badgeWhileLoading: Boolean = false,
) {
    val model: Any? = remember(packageName, iconUrl, installedVersionCode) {
        if (installedVersionCode != null) {
            ExtensionIconRequest(packageName, installedVersionCode)
        } else {
            iconUrl
        }
    }

    if (model == null) {
        LangBadge(lang = lang, modifier = modifier)
        return
    }
    SubcomposeAsyncImage(
        model = model,
        contentDescription = null,
        modifier = modifier.size(40.dp),
        loading = if (badgeWhileLoading) ({ LangBadge(lang = lang) }) else null,
        error = {
            if (model is ExtensionIconRequest && !iconUrl.isNullOrBlank()) {
                SubcomposeAsyncImage(
                    model = iconUrl,
                    contentDescription = null,
                    modifier = Modifier.size(40.dp),
                    error = { LangBadge(lang = lang) },
                )
            } else {
                LangBadge(lang = lang)
            }
        },
    )
}

@Composable
fun LangBadge(lang: String, modifier: Modifier = Modifier) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = modifier.size(40.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = lang.take(2).uppercase(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}
