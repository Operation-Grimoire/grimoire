package io.grimoire.reading.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime

// What HttpSyncRemote sends and reads, as the service's model defines it. A union
// is an object with one key, the name of its member. A time is RFC 3339 text. A
// source id is decimal text. An optional field is left out, never sent as null.
//
// An answer that does not read as the model says is refused with
// IllegalArgumentException. What a later service may add is passed over: a record
// or a deletion of a kind this version does not know, a result or a reason it does
// not know, and a field it does not know.

internal fun registrationJson(device: SyncDevice): JsonObject = buildJsonObject {
    put(
        "platform",
        when (device.platform) {
            SyncDevice.Platform.ANDROID -> "android"
            SyncDevice.Platform.DESKTOP_WINDOWS -> "desktop_windows"
            SyncDevice.Platform.DESKTOP_MACOS -> "desktop_macos"
            SyncDevice.Platform.DESKTOP_LINUX -> "desktop_linux"
        },
    )
    // The service takes 1 to 64 characters, and 1 to 100 for the name.
    put("appVersion", device.appVersion.trim().short(64).ifEmpty { "unknown" })
    text("displayName", device.displayName?.trim()?.short(100)?.ifEmpty { null })
}

internal fun pushJson(
    deviceId: String,
    clientToken: String,
    edits: List<StampedEdit>,
    hiddenLock: StampedHiddenLock? = null,
    cursor: String? = null,
    chapterMarks: ChapterMarks? = null,
): JsonObject = buildJsonObject {
    require(chapterMarks == null || (edits.isEmpty() && hiddenLock == null)) {
        "A push with chapterMarks must carry empty mutations and no hiddenLock"
    }
    put("clientToken", clientToken)
    put("deviceId", deviceId)
    putJsonArray("mutations") { edits.forEach { add(mutationJson(it)) } }
    text("cursor", cursor)
    hiddenLock?.let {
        // The service refuses the whole push for a lock it cannot take: it is never built.
        require(it.lock.isValid) { "Not a lock the service takes" }
        group("hiddenLock") {
            put("hlc", hlcJson(it.hlc))
            put("enabled", it.lock.enabled)
            it.lock.pin?.let { pin -> put("pin", pinJson(pin)) }
        }
    }
    chapterMarks?.let { marks ->
        group("chapterMarks") {
            put("novelId", marks.novelId)
            put("read", marks.read)
            put("cause", readCauseWire(marks.cause))
            put("hlc", hlcJson(marks.hlc))
            if (marks.read) marks.firstReadAt?.let { put("firstReadAt", timeText(it)) }
            putJsonArray("chapters") { marks.chapters.forEach { add(chapterMarkJson(it)) } }
        }
    }
}

internal fun chapterMarkJson(mark: ChapterMark): JsonObject = buildJsonObject {
    put("chapterUrl", mark.chapterUrl)
    chapterLabel(mark.chapterTitle, mark.chapterNumber)
}

private fun readCauseWire(cause: ReadCause): String = when (cause) {
    ReadCause.EXPLICIT -> "explicit"
    ReadCause.AUTOMATIC -> "automatic"
    ReadCause.BULK -> "bulk"
}

private fun pinJson(pin: HiddenPinHash): JsonObject = buildJsonObject {
    put("algorithm", pin.algorithm)
    put("iterations", pin.iterations)
    put("salt", pin.salt)
    put("verifier", pin.verifier)
}

private fun mutationJson(stamped: StampedEdit): JsonObject {
    val hlc = hlcJson(stamped.hlc)
    return when (val edit = stamped.edit) {
        is SyncEdit.PutNovel -> member("putNovel") {
            put("novelId", edit.novelId)
            put("sourceId", edit.sourceId.toString())
            put("novelUrl", edit.novelUrl)
            put("hlc", hlc)
            edit.membership?.let {
                put("inLibrary", it.inLibrary)
                put("baseMembershipRevision", it.baseRevision)
            }
            edit.snapshot?.let {
                group("snapshot") {
                    put("title", it.title)
                    text("author", it.author)
                    text("coverUrl", it.coverUrl)
                    text("sourceName", it.sourceName)
                }
            }
            edit.overrides?.let {
                group("overrides") {
                    text("title", it.title)
                    text("author", it.author)
                }
            }
            when (val category = edit.category) {
                is Choice.Set -> put("categoryId", category.value)
                Choice.Clear -> put("clearCategory", true)
                null -> Unit
            }
            when (val rating = edit.rating) {
                is Choice.Set -> put("rating", rating.value)
                Choice.Clear -> put("clearRating", true)
                null -> Unit
            }
            edit.file?.let { put("file", novelFileJson(it)) }
        }
        is SyncEdit.PutCategory -> member("putCategory") {
            put("categoryId", edit.categoryId)
            put("hlc", hlc)
            text("name", edit.name)
            edit.order?.let { put("order", it) }
            edit.hidden?.let { put("hidden", it) }
        }
        is SyncEdit.DeleteCategory -> member("deleteCategory") {
            put("categoryId", edit.categoryId)
            put("hlc", hlc)
        }
        is SyncEdit.PutChapterState -> member("putChapterState") {
            put("chapterId", edit.chapterId)
            put("novelId", edit.novelId)
            put("chapterUrl", edit.chapterUrl)
            put("hlc", hlc)
            edit.read?.let {
                group("read") {
                    put("read", it.read)
                    put("cause", readCauseWire(it.cause))
                }
            }
            edit.firstReadAt?.let { put("firstReadAt", timeText(it)) }
            edit.progress?.let {
                group("progress") {
                    put("fraction", it.fraction)
                    text("anchor", it.anchor)
                }
            }
            chapterLabel(edit.chapterTitle, edit.chapterNumber)
        }
        is SyncEdit.PutResume -> member("putResume") {
            put("novelId", edit.novelId)
            put("chapterId", edit.chapterId)
            put("hlc", hlc)
            text("anchor", edit.anchor)
            chapterLabel(edit.chapterTitle, edit.chapterNumber)
        }
        is SyncEdit.PutRepo -> {
            val clean = validateAndNormalizeExtensionEdit(edit) as? SyncEdit.PutRepo
                ?: throw IllegalArgumentException("Invalid repository mutation")
            member("putRepo") {
                put("repoId", clean.repoId)
                put("hlc", hlc)
                clean.added?.let { put("added", it) }
                if (clean.added != false) {
                    clean.name?.let { put("name", it) }
                    clean.android?.let {
                        group("android") { put("indexUrl", it.indexUrl) }
                    }
                    clean.desktop?.let {
                        group("desktop") {
                            put("indexUrl", it.indexUrl)
                            text("publicKey", it.publicKey)
                        }
                    }
                }
                put("onlyIfMissing", clean.onlyIfMissing)
            }
        }
        is SyncEdit.PutSource -> {
            val clean = validateAndNormalizeExtensionEdit(edit) as? SyncEdit.PutSource
                ?: throw IllegalArgumentException("Invalid extension mutation")
            member("putSource") {
                put("sourceId", clean.sourceId)
                put("packageName", clean.packageName)
                put("hlc", hlc)
                put("installed", clean.installed)
                if (clean.installed) {
                    text("repoId", clean.repoId)
                    clean.name?.let { put("name", it) }
                    clean.lang?.let { put("lang", it) }
                }
                put("onlyIfMissing", clean.onlyIfMissing)
            }
        }
        is SyncEdit.PutChapterMarks -> throw IllegalArgumentException("PutChapterMarks is sent as chapterMarks, not a mutation")
    }
}

internal fun novelFileJson(file: NovelFile): JsonObject = buildJsonObject {
    put("sha256", file.sha256)
    put("size", file.size)
    put("format", file.format)
    put("mediaType", file.mediaType)
    text("fileName", file.fileName)
}

/** A file this version cannot take as one is passed over, as a field it does not know is. */
private fun readNovelFile(json: JsonObject): NovelFile? = try {
    NovelFile(
        sha256 = json.string("sha256"),
        size = json.required("size").long(),
        format = json.string("format"),
        mediaType = json.string("mediaType"),
        fileName = json.textOrNull("fileName")?.ifEmpty { null },
    )
} catch (_: IllegalArgumentException) {
    null
}

internal fun readBookUpload(json: JsonObject): BookUpload {
    if (json.flag("exists")) return BookUpload.Exists
    val headers = json.optional("requiredHeaders")?.obj()?.mapValues { (_, value) -> value.string() }.orEmpty()
    return BookUpload.Required(json.string("uploadUrl"), json.textOrNull("expiresAt"), headers)
}

internal fun readBookDownload(json: JsonObject): BookDownload = BookDownload(
    downloadUrl = json.string("downloadUrl"),
    expiresAt = json.string("expiresAt"),
    file = readNovelFile(json.required("file").obj()) ?: unreadable("a file out of the model's bounds"),
)

internal fun readDeletedBookFile(json: JsonObject): DeletedBookFile = DeletedBookFile(
    novel = readRecord(buildJsonObject { put("novel", json.required("novel")) }) as? SyncRecord.Novel
        ?: unreadable("no novel"),
    bookBytes = json.required("bookBytes").long(),
)

private fun hlcJson(hlc: Hlc): JsonObject = buildJsonObject {
    put("wallMillis", hlc.wallMillis)
    put("counter", hlc.counter)
    put("deviceId", hlc.deviceId)
}

internal fun readPush(json: JsonObject): PushResponse = PushResponse(
    results = json.list("results").map { readResult(it.obj()) },
    serverTime = json.time("serverTime"),
    hiddenLock = json.optional("hiddenLock")?.let { readLockResult(it.obj()) },
    cursor = json.textOrNull("cursor"),
    chapterMarks = json.optional("chapterMarks")?.let { readChapterMarksResult(it.obj()) },
    features = readFeatures(json.optional("features")?.obj()),
)

internal fun readPull(json: JsonObject): PullResponse = PullResponse(
    changes = json.list("changes").mapNotNull { readRecord(it.obj()) },
    cursor = json.string("cursor"),
    upToDate = json.flag("upToDate"),
    serverTime = json.time("serverTime"),
    hiddenLock = json.optional("hiddenLock")?.let { readLockRecord(it.obj()) },
    blocks = json.optional("blocks")?.let { (it as? JsonArray ?: unreadable("\"blocks\" is no list")).map { b -> readChapterBlock(b.obj()) } }.orEmpty(),
    features = readFeatures(json.optional("features")?.obj()),
)

private fun readFeatures(json: JsonObject?): SyncFeatures = if (json == null) SyncFeatures() else SyncFeatures(
    chapterMarks = json.optionalFlag("chapterMarks") ?: false,
    pushCursor = json.optionalFlag("pushCursor") ?: false,
    blocks = json.optionalFlag("blocks") ?: false,
    actions = json.optionalFlag("actions") ?: false,
    extensions = json.optionalFlag("extensions") ?: false,
    sourceBookFiles = json.optionalFlag("sourceBookFiles") ?: false,
)

private fun readHlc(json: JsonObject): Hlc = Hlc(
    json.required("wallMillis").long(),
    json.required("counter").int(),
    json.string("deviceId"),
)

private fun readRejectionReason(reason: String): Rejection = when (reason) {
    "clock_ahead" -> Rejection.CLOCK_AHEAD
    "invalid_first_read" -> Rejection.INVALID_FIRST_READ
    "id_mismatch" -> Rejection.ID_MISMATCH
    "base_revision_required" -> Rejection.BASE_REVISION_REQUIRED
    "category_name_required" -> Rejection.CATEGORY_NAME_REQUIRED
    "record_too_large" -> Rejection.RECORD_TOO_LARGE
    "quota_exceeded" -> Rejection.QUOTA_EXCEEDED
    else -> Rejection.OTHER
}

private fun readChapterMarksResult(json: JsonObject): ChapterMarksResult {
    val (name, value) = json.member()
    return when (name) {
        "applied" -> {
            val seqs = value.optional("seqs")?.obj()?.let {
                SeqRange(it.required("first").long(), it.required("last").long())
            }
            val records = value.optional("records")?.let { elem ->
                (elem as? JsonArray ?: unreadable("\"records\" is no list")).map { readChapterStateRecord(it.obj()) }
            }.orEmpty()
            val pullNeeded = value.optionalFlag("pullNeeded") ?: false
            val absent = value.optional("absent")?.let { elem ->
                (elem as? JsonArray ?: unreadable("\"absent\" is no list")).map { it.int() }
            }.orEmpty()
            val refused = value.optional("refused")?.let { elem ->
                (elem as? JsonArray ?: unreadable("\"refused\" is no list")).map { r ->
                    val obj = r.obj()
                    RefusedMarks(
                        reason = readRejectionReason(obj.string("reason")),
                        quotaCode = obj.textOrNull("quotaCode"),
                        chapters = obj.list("chapters").map { it.int() },
                    )
                }
            }.orEmpty()
            ChapterMarksResult.Applied(ChapterMarksApplied(seqs, records, pullNeeded, absent, refused))
        }
        "rejected" -> ChapterMarksResult.Rejected(
            reason = readRejectionReason(value.string("reason")),
            serverTime = value.optional("serverTime")?.let { timeMillis(it.string()) },
        )
        else -> ChapterMarksResult.Rejected(Rejection.OTHER)
    }
}

private fun readChapterBlock(json: JsonObject): ChapterBlock = ChapterBlock(
    novelId = json.string("novelId"),
    seq = json.required("seq").long(),
    read = json.flag("read"),
    hlc = readHlc(json.required("hlc").obj()),
    firstReadAt = json.optional("firstReadAt")?.let { timeMillis(it.string()) },
    chapters = json.list("chapters").map { readChapterBlockRow(it.obj()) },
)

private fun readChapterBlockRow(json: JsonObject): ChapterBlockRow {
    val removed = json.optionalFlag("removed") ?: false
    val chapterUrl = json.textOrNull("chapterUrl")
    val chapterId = json.textOrNull("chapterId")
    if (!removed && chapterUrl == null) unreadable("block row missing \"chapterUrl\"")
    if (removed && chapterId == null && chapterUrl == null) unreadable("removed block row missing \"chapterId\"")
    return ChapterBlockRow(
        chapterUrl = chapterUrl,
        chapterId = chapterId,
        removed = removed,
        chapterTitle = json.textOrNull("chapterTitle"),
        chapterNumber = json.optional("chapterNumber")?.double(),
        progress = json.optional("progress")?.obj()?.let {
            ChapterProgress(it.required("fraction").double(), it.textOrNull("anchor"))
        },
        read = json.optionalFlag("read"),
        hlc = json.optional("hlc")?.obj()?.let(::readHlc),
        firstReadAt = json.optional("firstReadAt")?.let { timeMillis(it.string()) },
        noFirstRead = json.optionalFlag("noFirstRead") ?: false,
    )
}

private fun readChapterStateRecord(value: JsonObject): SyncRecord.ChapterState = SyncRecord.ChapterState(
    chapterId = value.string("chapterId"),
    novelId = value.string("novelId"),
    chapterUrl = value.string("chapterUrl"),
    read = value.flag("read"),
    firstReadAt = value.optional("firstReadAt")?.let { timeMillis(it.string()) },
    progress = value.optional("progress")?.obj()?.let {
        ChapterProgress(it.required("fraction").double(), it.textOrNull("anchor"))
    },
    seq = value.required("seq").long(),
    hlc = readHlc(value.required("hlc").obj()),
    chapterTitle = value.textOrNull("chapterTitle"),
    chapterNumber = value.optional("chapterNumber")?.double(),
)

private fun readLockResult(json: JsonObject): HiddenLockResult {
    val (name, value) = json.member()
    val outcome = when (name) {
        "applied" -> EditResult.Outcome.APPLIED
        "alreadyApplied" -> EditResult.Outcome.ALREADY_APPLIED
        "superseded" -> EditResult.Outcome.SUPERSEDED
        "rejected" -> return HiddenLockResult.Rejected(
            if (value.string("reason") == "clock_ahead") Rejection.CLOCK_AHEAD else Rejection.OTHER,
            value.optional("serverTime")?.let { timeMillis(it.string()) },
        )
        // An outcome this version does not know cannot be read as accepted.
        else -> return HiddenLockResult.Rejected(Rejection.OTHER)
    }
    // A lock of an algorithm this version does not know is no answer it can take.
    val record = readLockRecord(value.required("record").obj()) ?: return HiddenLockResult.Rejected(Rejection.OTHER)
    return HiddenLockResult.Accepted(outcome, record)
}

/** Null for a lock whose PIN uses an algorithm this version does not know: it is passed over. */
private fun readLockRecord(json: JsonObject): HiddenLockRecord? {
    val enabled = json.flag("enabled")
    val pin = json.optional("pin")?.obj()?.let {
        HiddenPinHash(it.string("algorithm"), it.required("iterations").int(), it.string("salt"), it.string("verifier"))
    }
    // A lock this version could not check a PIN against is never taken as the account's.
    if (enabled != (pin != null)) unreadable("a lock that is ${if (enabled) "on with no PIN" else "off with a PIN"}")
    if (pin != null && pin.algorithm != HiddenPin.ALGORITHM) return null
    if (pin != null && !pin.isValid) unreadable("a PIN hash out of the model's bounds")
    val stamp = json.required("hlc").obj()
    return HiddenLockRecord(
        enabled = enabled,
        pin = pin,
        seq = json.required("seq").long(),
        hlc = Hlc(stamp.required("wallMillis").long(), stamp.required("counter").int(), stamp.string("deviceId")),
    )
}

internal fun readAccountSummary(json: JsonObject): AccountSummary {
    val account = json.required("account").obj()
    val status = when (account.string("status")) {
        "active" -> AccountStatus.ACTIVE
        "deleting" -> AccountStatus.DELETING
        else -> AccountStatus.UNKNOWN
    }
    val usage = account.required("usage").obj()
    return AccountSummary(
        entitledDevices = ((account["entitlements"] as? JsonObject)?.get("devices") as? JsonPrimitive)
            ?.takeUnless { it.isString }?.longOrNull,
        bookLockerEnabled = account.optional("bookLockerEnabled")?.plain()?.booleanOrNull,
        bookBytes = account.optional("bookBytes")?.long(),
        bookStorageLimitBytes = account.optional("bookStorageLimitBytes")?.long(),
        plan = account.lenientTextOrNull("plan"),
        billingStatus = account.lenientTextOrNull("billingStatus"),
        currentPeriodEnd = account.lenientTextOrNull("currentPeriodEnd"),
        status = status,
        createdAt = account.string("createdAt"),
        usage = AccountUsage(
            novels = usage.required("novels").long(),
            chapterStates = usage.required("chapterStates").long(),
            categories = usage.required("categories").long(),
            sources = usage.required("sources").long(),
            devices = usage.required("devices").long(),
            repos = usage.optional("repos")?.long(),
        ),
    )
}

internal fun readAccountExtensions(json: JsonObject): AccountExtensions = AccountExtensions(
    repos = json.list("repos").map { readRepoRecord(it.obj()) },
    sources = json.list("sources").map { readSourceRecord(it.obj()) },
    hasHiddenContent = json.optionalFlag("hasHiddenContent") ?: true,
    nextToken = json.textOrNull("nextToken"),
)

internal fun readDeviceListPage(json: JsonObject): DeviceListPage = DeviceListPage(
    devices = json.list("devices").map { readRegisteredDevice(it.obj()) },
    nextToken = json.textOrNull("nextToken"),
)

private fun readRegisteredDevice(json: JsonObject): RegisteredDevice = RegisteredDevice(
    id = json.string("id"),
    platform = when (json.string("platform")) {
        "android" -> SyncDevice.Platform.ANDROID
        "desktop_windows" -> SyncDevice.Platform.DESKTOP_WINDOWS
        "desktop_macos" -> SyncDevice.Platform.DESKTOP_MACOS
        "desktop_linux" -> SyncDevice.Platform.DESKTOP_LINUX
        else -> null
    },
    appVersion = json.string("appVersion"),
    displayName = json.textOrNull("displayName"),
    createdAt = json.string("createdAt"),
    lastPushAt = json.textOrNull("lastPushAt"),
    lastPullAt = json.textOrNull("lastPullAt"),
)

internal fun novelRecordJson(record: SyncRecord.Novel): JsonObject = buildJsonObject {
    put("novelId", record.novelId)
    put("sourceId", record.sourceId.toString())
    put("novelUrl", record.novelUrl)
    put("inLibrary", record.inLibrary)
    put("membershipRevision", record.membershipRevision)
    record.snapshot?.let {
        group("snapshot") {
            put("title", it.title)
            text("author", it.author)
            text("coverUrl", it.coverUrl)
            text("sourceName", it.sourceName)
        }
    }
    record.overrides?.let {
        group("overrides") {
            text("title", it.title)
            text("author", it.author)
        }
    }
    text("categoryId", record.categoryId)
    record.rating?.let { put("rating", it) }
    record.file?.let { put("file", novelFileJson(it)) }
    put("seq", record.seq)
    put("hlc", hlcJson(record.hlc))
}

internal fun categoryRecordJson(record: SyncRecord.Category): JsonObject = buildJsonObject {
    put("categoryId", record.categoryId)
    put("name", record.name)
    put("order", record.order)
    put("hidden", record.hidden)
    put("seq", record.seq)
    put("hlc", hlcJson(record.hlc))
}

internal fun chapterStateRecordJson(record: SyncRecord.ChapterState): JsonObject = buildJsonObject {
    put("chapterId", record.chapterId)
    put("novelId", record.novelId)
    put("chapterUrl", record.chapterUrl)
    put("read", record.read)
    record.firstReadAt?.let { put("firstReadAt", timeText(it)) }
    record.progress?.let {
        group("progress") {
            put("fraction", it.fraction)
            text("anchor", it.anchor)
        }
    }
    chapterLabel(record.chapterTitle, record.chapterNumber)
    put("seq", record.seq)
    put("hlc", hlcJson(record.hlc))
}

internal fun resumeRecordJson(record: SyncRecord.Resume): JsonObject = buildJsonObject {
    put("novelId", record.novelId)
    put("chapterId", record.chapterId)
    text("anchor", record.anchor)
    chapterLabel(record.chapterTitle, record.chapterNumber)
    put("seq", record.seq)
    put("hlc", hlcJson(record.hlc))
}

internal fun repoRecordJson(record: SyncRecord.Repo): JsonObject = buildJsonObject {
    put("repoId", record.repoId)
    put("added", record.added)
    text("name", record.name)
    record.android?.let { group("android") { put("indexUrl", it.indexUrl) } }
    record.desktop?.let {
        group("desktop") {
            put("indexUrl", it.indexUrl)
            text("publicKey", it.publicKey)
        }
    }
    put("seq", record.seq)
    put("hlc", hlcJson(record.hlc))
}

internal fun sourceRecordJson(record: SyncRecord.Source): JsonObject = buildJsonObject {
    put("sourceId", record.sourceId)
    put("packageName", record.packageName)
    put("installed", record.installed)
    text("repoId", record.repoId)
    text("name", record.name)
    text("lang", record.lang)
    put("seq", record.seq)
    put("hlc", hlcJson(record.hlc))
}

private fun readRepoRecord(value: JsonObject): SyncRecord.Repo = SyncRecord.Repo(
    repoId = value.string("repoId"),
    added = value.flag("added"),
    name = value.textOrNull("name"),
    android = value.optional("android")?.obj()?.let { AndroidRepoTarget(it.string("indexUrl")) },
    desktop = value.optional("desktop")?.obj()?.let { DesktopRepoTarget(it.string("indexUrl"), it.textOrNull("publicKey")) },
    seq = value.required("seq").long(),
    hlc = readHlc(value.required("hlc").obj()),
)

private fun readSourceRecord(value: JsonObject): SyncRecord.Source = SyncRecord.Source(
    sourceId = value.string("sourceId"),
    packageName = value.string("packageName"),
    installed = value.flag("installed"),
    seq = value.required("seq").long(),
    hlc = readHlc(value.required("hlc").obj()),
    repoId = value.textOrNull("repoId"),
    name = value.textOrNull("name"),
    lang = value.textOrNull("lang"),
)

private fun readResult(json: JsonObject): EditResult {
    val (name, value) = json.member()
    val outcome = when (name) {
        "applied" -> EditResult.Outcome.APPLIED
        "alreadyApplied" -> EditResult.Outcome.ALREADY_APPLIED
        "superseded" -> EditResult.Outcome.SUPERSEDED
        "rejected" -> return EditResult.Rejected(
            readRejectionReason(value.string("reason")),
            value.optional("serverTime")?.let { timeMillis(it.string()) },
            value.textOrNull("detail"),
            value.textOrNull("quotaCode"),
        )
        // An outcome this version does not know cannot be read as accepted.
        else -> return EditResult.Rejected(Rejection.OTHER)
    }
    // Every edit this version sends is of a kind it reads.
    val record = readRecord(value.required("record").obj()) ?: unreadable("a result for a record of an unknown kind")
    return EditResult.Accepted(outcome, record)
}

/** Null for a record, or a deletion, of a kind this version does not know. */
internal fun readRecord(json: JsonObject): SyncRecord? {
    val (name, value) = json.member()
    val seq by lazy { value.required("seq").long() }
    val hlc by lazy {
        val stamp = value.required("hlc").obj()
        Hlc(stamp.required("wallMillis").long(), stamp.required("counter").int(), stamp.string("deviceId"))
    }
    return when (name) {
        "novel" -> SyncRecord.Novel(
            novelId = value.string("novelId"),
            sourceId = value.string("sourceId").toLongOrNull() ?: unreadable("a source id that is not a number"),
            novelUrl = value.string("novelUrl"),
            inLibrary = value.flag("inLibrary"),
            membershipRevision = value.required("membershipRevision").long(),
            snapshot = value.optional("snapshot")?.obj()?.let {
                NovelSnapshot(it.string("title"), it.textOrNull("author"), it.textOrNull("coverUrl"), it.textOrNull("sourceName"))
            },
            overrides = value.optional("overrides")?.obj()?.let { NovelOverrides(it.textOrNull("title"), it.textOrNull("author")) },
            categoryId = value.textOrNull("categoryId"),
            rating = value.optional("rating")?.int(),
            seq = seq,
            hlc = hlc,
            file = value.optional("file")?.obj()?.let(::readNovelFile),
        )
        "category" -> SyncRecord.Category(
            categoryId = value.string("categoryId"),
            name = value.string("name"),
            order = value.required("order").int(),
            hidden = value.flag("hidden"),
            seq = seq,
            hlc = hlc,
        )
        "chapterState" -> readChapterStateRecord(value)
        "resume" -> SyncRecord.Resume(
            novelId = value.string("novelId"),
            chapterId = value.string("chapterId"),
            anchor = value.textOrNull("anchor"),
            seq = seq,
            hlc = hlc,
            chapterTitle = value.textOrNull("chapterTitle"),
            chapterNumber = value.optional("chapterNumber")?.double(),
        )
        "source" -> readSourceRecord(value)
        "repo" -> readRepoRecord(value)
        "tombstone" -> {
            val kind = when (value.string("kind")) {
                "novel" -> RecordKind.NOVEL
                "category" -> RecordKind.CATEGORY
                "chapter_state" -> RecordKind.CHAPTER_STATE
                "resume" -> RecordKind.RESUME
                "source" -> RecordKind.SOURCE
                "repo" -> RecordKind.REPO
                else -> return null
            }
            SyncRecord.Deleted(RecordRef(kind, value.string("id")), seq, hlc)
        }
        else -> null
    }
}

/** RFC 3339 in UTC, to the millisecond. */
internal fun timeText(millis: Long): String = Instant.ofEpochMilli(millis).toString()

/** Epoch milliseconds of RFC 3339 text, with any offset. What is finer than a millisecond is dropped. */
internal fun timeMillis(text: String): Long = try {
    OffsetDateTime.parse(text).toInstant().toEpochMilli()
} catch (_: DateTimeException) {
    unreadable("a time")
} catch (_: ArithmeticException) {
    unreadable("a time")
}

private fun member(name: String, fields: JsonObjectBuilder.() -> Unit): JsonObject =
    buildJsonObject { put(name, buildJsonObject(fields)) }

private fun JsonObjectBuilder.group(name: String, fields: JsonObjectBuilder.() -> Unit) = put(name, buildJsonObject(fields))

private fun JsonObjectBuilder.text(name: String, value: String?) {
    if (value != null) put(name, value)
}

private fun unreadable(what: String): Nothing = throw IllegalArgumentException("Not what the service sends: $what")

/** The one member of a union: its name and its value. */
private fun JsonObject.member(): Pair<String, JsonObject> {
    val (name, value) = entries.singleOrNull() ?: unreadable("a union of $size members")
    return name to value.obj()
}

/** A field that is left out, or null, is absent. */
private fun JsonObject.optional(name: String): JsonElement? = get(name)?.takeUnless { it is JsonNull }

private fun JsonObject.required(name: String): JsonElement = optional(name) ?: unreadable("no \"$name\"")

private fun JsonObject.string(name: String): String = required(name).string()

private fun JsonObject.flag(name: String): Boolean = required(name).plain().booleanOrNull ?: unreadable("\"$name\" is no flag")

private fun JsonObject.optionalFlag(name: String): Boolean? =
    optional(name)?.let { it.plain().booleanOrNull ?: unreadable("\"$name\" is no flag") }

private fun JsonObject.time(name: String): Long = timeMillis(string(name))

private fun JsonObject.list(name: String): JsonArray = required(name) as? JsonArray ?: unreadable("\"$name\" is no list")

/** Text if the field is there and is text; null if it is absent. */
private fun JsonObject.textOrNull(name: String): String? = optional(name)?.string()

/** Non-blank text if the field is a JSON string, or null when absent or another JSON type. */
private fun JsonObject.lenientTextOrNull(name: String): String? =
    (optional(name) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

private fun JsonElement.obj(): JsonObject = this as? JsonObject ?: unreadable("unexpected JSON value where an object belongs")

/** Text, and not a number that happens to print as text. */
private fun JsonElement.string(): String =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: unreadable("unexpected JSON value where text belongs")

/** A number or a flag as JSON writes one, not as text. */
private fun JsonElement.plain(): JsonPrimitive =
    (this as? JsonPrimitive)?.takeUnless { it.isString } ?: unreadable("unexpected JSON value where a number or a flag belongs")

private fun JsonElement.int(): Int = plain().intOrNull ?: unreadable("unexpected JSON value where a number belongs")

private fun JsonElement.long(): Long = plain().longOrNull ?: unreadable("unexpected JSON value where a number belongs")

private fun JsonElement.double(): Double = plain().doubleOrNull ?: unreadable("unexpected JSON value where a number belongs")
