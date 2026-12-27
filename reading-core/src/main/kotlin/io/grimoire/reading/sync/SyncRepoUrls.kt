package io.grimoire.reading.sync

import io.grimoire.api.source.sourceIdFor
import java.util.Base64

/** Result of classifying a raw extension repository index address for sync eligibility. */
sealed interface SyncRepoUrl {
    /** The built-in official Grimoire extension repository (`repoId = "official"`). */
    data object Official : SyncRepoUrl

    /**
     * A public HTTPS repository address eligible for sync.
     * - [normalizedUrl] is the exact canonical URL sent in `android.indexUrl` or `desktop.indexUrl`.
     * - [locator] is the folder URL (including trailing `/`) for exact lowercase `index.json` or
     *   `jar-index.json`, or [normalizedUrl] for any other filename.
     * - [repoId] is `"rep_..."` derived deterministically from [locator].
     */
    data class Eligible(
        val normalizedUrl: String,
        val locator: String,
        val repoId: String,
    ) : SyncRepoUrl

    /** Non-public, non-HTTPS, non-ASCII, or malformed address that stays on this device only. */
    data object LocalOnly : SyncRepoUrl
}

/**
 * Standalone ASCII repository URL classifier, package-name/source-id helper, and canonical
 * Ed25519 public-key validator shared by Android and Desktop.
 *
 * Operates directly on the raw spelling without delegating to `java.net.URI`, `android.net.Uri`,
 * `java.net.IDN`, or any HTTP client URL parser. This check is syntactic only: it never performs
 * DNS lookups or network requests.
 */
object SyncRepoUrls {
    const val OFFICIAL_REPO_ID = "official"
    const val MAX_URL_BYTES = 2_048
    const val MAX_LOCATOR_BYTES = 2_000
    const val MAX_PACKAGE_NAME_LENGTH = 255
    private const val MAX_HOST_BYTES = 253
    private const val MAX_LABEL_BYTES = 63
    private const val HEX = "0123456789ABCDEF"

    private val RESERVED_TLDS = setOf(
        "localhost",
        "local",
        "internal",
        "arpa",
        "lan",
        "home",
        "localdomain",
        "corp",
        "intranet",
        "private",
        "invalid",
        "onion",
    )

    private val REPO_ID_PATTERN = Regex("^rep_[a-z2-7]{26}$")
    private val LANGUAGE_TAG_PATTERN = Regex("^[a-zA-Z0-9-]{1,16}$")
    private val DESKTOP_PUBLIC_KEY_PATTERN = Regex("^[A-Za-z0-9+/]{43}=$")

    /**
     * Classifies [raw] into [SyncRepoUrl.Official], [SyncRepoUrl.Eligible], or
     * [SyncRepoUrl.LocalOnly] using the exact 8-step standalone ASCII parser.
     */
    fun classify(raw: String?): SyncRepoUrl {
        if (raw == null) return SyncRepoUrl.LocalOnly

        // 1. ASCII trim & character screen (only space, tab, CR, LF).
        val trimmed = asciiTrim(raw)
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_BYTES) return SyncRepoUrl.LocalOnly
        for (i in trimmed.indices) {
            val code = trimmed[i].code
            if (code < 0x21 || code > 0x7E || code == 0x5C) return SyncRepoUrl.LocalOnly
        }

        // 2. Scheme: split at first literal "://", ASCII-lowercase, require exact "https".
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) return SyncRepoUrl.LocalOnly
        if (!asciiEqualsIgnoreCase(trimmed.substring(0, schemeEnd), "https")) return SyncRepoUrl.LocalOnly
        val rest = trimmed.substring(schemeEnd + 3)

        // 3. Reject query & fragment anywhere after "://"; split authority and path at first '/'.
        for (i in rest.indices) {
            val c = rest[i]
            if (c == '?' || c == '#') return SyncRepoUrl.LocalOnly
        }
        val slashAt = rest.indexOf('/')
        if (slashAt <= 0) return SyncRepoUrl.LocalOnly
        val authority = rest.substring(0, slashAt)
        val rawPath = rest.substring(slashAt)

        // 4. Authority & port.
        var colonAt = -1
        for (i in authority.indices) {
            when (authority[i]) {
                '@', '[', ']', '%' -> return SyncRepoUrl.LocalOnly
                ':' -> {
                    if (colonAt >= 0) return SyncRepoUrl.LocalOnly
                    colonAt = i
                }
            }
        }
        val rawHost: String
        val canonicalPort: String?
        if (colonAt >= 0) {
            rawHost = authority.substring(0, colonAt)
            val portStr = authority.substring(colonAt + 1)
            if (portStr.isEmpty() || portStr.length > 5) return SyncRepoUrl.LocalOnly
            var portNum = 0
            for (i in portStr.indices) {
                val c = portStr[i]
                if (c !in '0'..'9') return SyncRepoUrl.LocalOnly
                portNum = portNum * 10 + (c - '0')
            }
            if (portNum !in 1..65_535) return SyncRepoUrl.LocalOnly
            canonicalPort = if (portNum == 443) null else portNum.toString()
        } else {
            rawHost = authority
            canonicalPort = null
        }

        // 5. Host: 253-byte check before stripping trailing dot -> ASCII lowercase -> strip one '.' -> LDH -> final label rules.
        if (rawHost.isEmpty() || rawHost.length > MAX_HOST_BYTES) return SyncRepoUrl.LocalOnly
        var host = asciiLowercase(rawHost)
        if (host.endsWith('.')) host = host.substring(0, host.length - 1)
        if (host.isEmpty() || host.startsWith('.') || host.endsWith('.')) return SyncRepoUrl.LocalOnly
        val labels = host.split('.')
        if (labels.size < 2) return SyncRepoUrl.LocalOnly
        for (label in labels) {
            if (label.isEmpty() || label.length > MAX_LABEL_BYTES) return SyncRepoUrl.LocalOnly
            if (label[0] == '-' || label[label.length - 1] == '-') return SyncRepoUrl.LocalOnly
            for (i in label.indices) {
                val c = label[i]
                if (c !in 'a'..'z' && c !in '0'..'9' && c != '-') return SyncRepoUrl.LocalOnly
            }
        }
        val tld = labels.last()
        if (tld[0] !in 'a'..'z') return SyncRepoUrl.LocalOnly
        if (tld in RESERVED_TLDS) return SyncRepoUrl.LocalOnly

        // 6a. Path: RFC 3986 pchar screen + single-pass percent normalization.
        val normalizedRawPath = normalizePathSinglePass(rawPath) ?: return SyncRepoUrl.LocalOnly

        // 6b. Split after leading '/' (retaining empties); reject empty segments or terminal '.'/'..'; resolve dots.
        val rawSegments = normalizedRawPath.substring(1).split('/')
        if (rawSegments.isEmpty()) return SyncRepoUrl.LocalOnly
        val lastRaw = rawSegments.last()
        if (lastRaw == "." || lastRaw == "..") return SyncRepoUrl.LocalOnly
        val stack = ArrayList<String>(rawSegments.size)
        for (segment in rawSegments) {
            if (segment.isEmpty()) return SyncRepoUrl.LocalOnly
            when (segment) {
                "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                else -> stack += segment
            }
        }
        if (stack.isEmpty()) return SyncRepoUrl.LocalOnly

        // 6c. Final segment ASCII-lowercased must end with ".json" and have length > 5.
        val finalSegment = stack.last()
        val finalLower = asciiLowercase(finalSegment)
        if (finalLower.length <= 5 || !finalLower.endsWith(".json")) return SyncRepoUrl.LocalOnly

        // 7. Official check (before custom locator rule; matches mixed-case INDEX.JSON too).
        if (host == "github.com" &&
            canonicalPort == null &&
            stack.size == 6 &&
            asciiEqualsIgnoreCase(stack[0], "operation-grimoire") &&
            asciiEqualsIgnoreCase(stack[1], "grimoire-extensions") &&
            stack[2] == "releases" &&
            stack[3] == "download" &&
            stack[4] == "latest" &&
            (finalLower == "index.json" || finalLower == "jar-index.json")
        ) {
            return SyncRepoUrl.Official
        }

        // 8. Canonical normalizedUrl, exact-lowercase sibling locator, 2,000-byte locator cap, and RepoId.
        val normPath = "/" + stack.joinToString("/")
        val normalizedUrl = buildString {
            append("https://")
            append(host)
            if (canonicalPort != null) append(':').append(canonicalPort)
            append(normPath)
        }
        val locator = if (finalSegment == "index.json" || finalSegment == "jar-index.json") {
            normalizedUrl.substring(0, normalizedUrl.lastIndexOf('/') + 1)
        } else {
            normalizedUrl
        }
        if (locator.length > MAX_LOCATOR_BYTES || normalizedUrl.length > MAX_URL_BYTES) {
            return SyncRepoUrl.LocalOnly
        }
        return SyncRepoUrl.Eligible(
            normalizedUrl = normalizedUrl,
            locator = locator,
            repoId = SyncIds.repoId(locator),
        )
    }

    /**
     * Derives the Desktop sibling `jar-index.json` URL for an Android [androidIndexUrl] ONLY when
     * [androidIndexUrl] classifies as [SyncRepoUrl.Eligible], ends in exact lowercase `"/index.json"`,
     * and the derived sibling URL classifies as [SyncRepoUrl.Eligible] with the same `repoId`.
     */
    fun siblingJarIndexUrl(androidIndexUrl: String): String? {
        val parsed = classify(androidIndexUrl) as? SyncRepoUrl.Eligible ?: return null
        if (!parsed.normalizedUrl.endsWith("/index.json")) return null
        val candidate = parsed.locator + "jar-index.json"
        val sibling = classify(candidate) as? SyncRepoUrl.Eligible ?: return null
        return candidate.takeIf { sibling.repoId == parsed.repoId }
    }

    /**
     * Address shown during Desktop custom-repo review: the folder locator for exact lowercase
     * `index.json` or `jar-index.json`, or the full canonical URL for any other filename.
     */
    fun displayAddress(canonicalUrl: String): String =
        when (val parsed = classify(canonicalUrl)) {
            is SyncRepoUrl.Eligible -> parsed.locator
            else -> canonicalUrl
        }

    /**
     * Returns only the ASCII host (or `"<invalid-url>"`) for safe error/log diagnostics,
     * never including userinfo, path, query, or fragment.
     */
    fun safeHostForLog(raw: String?): String {
        if (raw == null) return "<invalid-url>"
        val trimmed = asciiTrim(raw)
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) return "<invalid-url>"
        val rest = trimmed.substring(schemeEnd + 3)
        val authEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authEnd)
        val afterAt = authority.lastIndexOf('@').let { if (it >= 0) authority.substring(it + 1) else authority }
        val hostPart = if (afterAt.startsWith('[')) {
            val close = afterAt.indexOf(']')
            if (close > 0) afterAt.substring(0, close + 1) else return "<invalid-url>"
        } else {
            val colon = afterAt.indexOf(':')
            if (colon >= 0) afterAt.substring(0, colon) else afterAt
        }
        val clean = asciiLowercase(hostPart)
        if (clean.isEmpty() || clean.length > MAX_HOST_BYTES) return "<invalid-url>"
        for (i in clean.indices) {
            val c = clean[i]
            if (c !in 'a'..'z' && c !in '0'..'9' && c != '.' && c != '-' && c != '[' && c != ']' && c != ':') {
                return "<invalid-url>"
            }
        }
        return clean
    }

    /**
     * True if [packageName] matches the wire ASCII `PackageName` grammar (`<= 255` chars,
     * at least two dot-separated `[A-Za-z][A-Za-z0-9_]*` segments). Iterative to avoid
     * regex backtracking / stack overflow on hostile inputs.
     */
    fun isValidPackageName(packageName: String?): Boolean {
        if (packageName == null || packageName.length < 3 || packageName.length > MAX_PACKAGE_NAME_LENGTH) return false
        var segments = 0
        var segmentStart = true
        for (i in packageName.indices) {
            val c = packageName[i]
            if (c == '.') {
                if (segmentStart) return false
                segments++
                segmentStart = true
            } else if (segmentStart) {
                if (c !in 'A'..'Z' && c !in 'a'..'z') return false
                segmentStart = false
            } else {
                if (c !in 'A'..'Z' && c !in 'a'..'z' && c !in '0'..'9' && c != '_') return false
            }
        }
        return !segmentStart && segments >= 1
    }

    /**
     * Derives the canonical decimal `SourceKey` for [packageName], or null if [packageName]
     * does not match `PackageName` or hashes to the reserved local id `-1`.
     */
    fun sourceIdForPackage(packageName: String): String? {
        if (!isValidPackageName(packageName)) return null
        val id = sourceIdFor(packageName)
        return if (id == -1L) null else id.toString()
    }

    /**
     * Validates a canonical 44-character standard padded RFC 4648 base64 Ed25519 public key
     * decoding to exact 32 bytes with zero unused pad bits.
     */
    fun isValidDesktopPublicKey(key: String?): Boolean = decodeDesktopPublicKey(key) != null

    /** Decodes a canonical [DesktopRepoTarget.publicKey] to its exact 32-byte raw key, or null. */
    fun decodeDesktopPublicKey(key: String?): ByteArray? {
        if (key == null || !DESKTOP_PUBLIC_KEY_PATTERN.matches(key)) return null
        val decoded = try {
            Base64.getDecoder().decode(key)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (decoded.size != 32) return null
        val canonical = Base64.getEncoder().encodeToString(decoded)
        return if (canonical == key) decoded else null
    }

    /** Encodes a raw 32-byte Ed25519 public key into canonical 44-character padded base64. */
    fun encodeDesktopPublicKey(raw32: ByteArray): String {
        require(raw32.size == 32) { "Ed25519 public key must be exactly 32 bytes" }
        return Base64.getEncoder().encodeToString(raw32)
    }

    fun isValidLanguageTag(lang: String?): Boolean =
        lang != null && LANGUAGE_TAG_PATTERN.matches(lang)

    fun isValidRepoId(repoId: String?): Boolean =
        repoId != null && REPO_ID_PATTERN.matches(repoId)

    fun isValidSourceRepoRef(repoId: String?): Boolean =
        repoId == OFFICIAL_REPO_ID || isValidRepoId(repoId)

    private fun asciiTrim(value: String): String {
        var start = 0
        var end = value.length
        while (start < end && isAsciiWhitespace(value[start])) start++
        while (end > start && isAsciiWhitespace(value[end - 1])) end--
        return value.substring(start, end)
    }

    private fun isAsciiWhitespace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\r' || c == '\n'

    private fun asciiLowercase(value: String): String = buildString(value.length) {
        for (i in value.indices) {
            val c = value[i]
            append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
        }
    }

    private fun asciiEqualsIgnoreCase(a: String, lowerTarget: String): Boolean {
        if (a.length != lowerTarget.length) return false
        for (i in a.indices) {
            val c = a[i]
            val lowered = if (c in 'A'..'Z') (c.code + 32).toChar() else c
            if (lowered != lowerTarget[i]) return false
        }
        return true
    }

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun isUnreserved(b: Int): Boolean =
        (b in 'A'.code..'Z'.code) ||
            (b in 'a'.code..'z'.code) ||
            (b in '0'.code..'9'.code) ||
            b == '-'.code || b == '.'.code || b == '_'.code || b == '~'.code

    private fun isLiteralPcharOrSlash(c: Char): Boolean = when (c) {
        in 'A'..'Z', in 'a'..'z', in '0'..'9',
        '-', '.', '_', '~',
        '!', '$', '&', '\'', '(', ')', '*', '+', ',', ';', '=',
        ':', '@', '/' -> true
        else -> false
    }

    private fun normalizePathSinglePass(rawPath: String): String? {
        val out = StringBuilder(rawPath.length)
        var i = 0
        while (i < rawPath.length) {
            val c = rawPath[i]
            if (c == '%') {
                if (i + 2 >= rawPath.length) return null
                val hi = hexValue(rawPath[i + 1])
                val lo = hexValue(rawPath[i + 2])
                if (hi < 0 || lo < 0) return null
                val byte = (hi shl 4) or lo
                if (isUnreserved(byte)) {
                    out.append(byte.toChar())
                } else {
                    out.append('%').append(HEX[(byte ushr 4) and 0xF]).append(HEX[byte and 0xF])
                }
                i += 3
            } else {
                if (!isLiteralPcharOrSlash(c)) return null
                out.append(c)
                i++
            }
        }
        return out.toString()
    }
}
