package net.inkyquill.pocketeditor.sync

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import net.inkyquill.pocketeditor.database.MergeBaseEntity
import net.inkyquill.pocketeditor.database.OutboxEntity
import net.inkyquill.pocketeditor.database.PendingDeletionEntity
import net.inkyquill.pocketeditor.database.PendingPublicationEntity
import net.inkyquill.pocketeditor.database.ProgressiveLoadFileEntity
import net.inkyquill.pocketeditor.database.RemoteRevisionEntity
import net.inkyquill.pocketeditor.database.SyncDao
import net.inkyquill.pocketeditor.book.BookManifest
import net.inkyquill.pocketeditor.book.ChapterEntry
import net.inkyquill.pocketeditor.book.ChapterTitleExtractor
import net.inkyquill.pocketeditor.book.isOrdinaryMarkdownFile
import net.inkyquill.pocketeditor.merge.MergeResult
import net.inkyquill.pocketeditor.merge.RecordConflict
import net.inkyquill.pocketeditor.merge.RecordValue
import net.inkyquill.pocketeditor.merge.ReviewMerge
import net.inkyquill.pocketeditor.review.ReviewDocument
import net.inkyquill.pocketeditor.review.ReviewJson
import net.inkyquill.pocketeditor.review.ReviewMutationCoordinator
import net.inkyquill.pocketeditor.storage.BookStore
import net.inkyquill.pocketeditor.storage.SourceCache
import net.inkyquill.pocketeditor.source.SyncIssue
import net.inkyquill.pocketeditor.storage.DirectorySyncStatus
import net.inkyquill.pocketeditor.storage.ContentChangeNotifier
import net.inkyquill.pocketeditor.storage.StrictUtf8
import net.inkyquill.pocketeditor.storage.BookPaths
import net.inkyquill.pocketeditor.yandex.RemoteFile
import net.inkyquill.pocketeditor.yandex.RemoteEntry
import net.inkyquill.pocketeditor.load.BACKGROUND_PRIORITY
import net.inkyquill.pocketeditor.load.ProgressiveLoadFileState
import net.inkyquill.pocketeditor.yandex.SyncLock
import net.inkyquill.pocketeditor.yandex.YandexDiskError
import net.inkyquill.pocketeditor.source.BookGateway
import net.inkyquill.pocketeditor.source.selectRemoteManifest

internal sealed interface SyncFailureClass {
    data object Retryable : SyncFailureClass
    data object SignIn : SyncFailureClass
    data object InvalidRemote : SyncFailureClass
    data object Conflict : SyncFailureClass
}

sealed interface SyncStatus {
    data object Saved : SyncStatus
    data class WaitingToSync(val retryAfter: Duration? = null) : SyncStatus
    data object Syncing : SyncStatus
    data object SignInRequired : SyncStatus
    data class ActionRequired(val reason: String, val lock: SyncLock? = null, val issue: SyncIssue = SyncIssue.UNKNOWN) : SyncStatus
}

interface SyncMetadataStore : RemoteRevisionMetadata {
    override suspend fun outbox(bookId: String): List<OutboxEntity>
    suspend fun mergeBase(bookId: String, path: String): MergeBaseEntity?
    suspend fun recordRemote(value: RemoteRevisionEntity)
    suspend fun recordBase(value: MergeBaseEntity)
    suspend fun recordOutbox(value: OutboxEntity)
    suspend fun removeOutbox(bookId: String, path: String)
    suspend fun removeRemote(bookId: String, path: String)
    suspend fun removeBase(bookId: String, path: String)
    suspend fun stagePublication(bookId: String, path: String)
    suspend fun acceptRemoteDeletion(bookId: String, path: String)
    suspend fun acknowledgePublication(bookId: String, path: String)
}

data class IndexedChapter(val chapterId: String, val title: String, val bytes: ByteArray)

fun interface SourceIndexUpdater {
    suspend fun rebuildBook(bookId: String, chapters: List<IndexedChapter>)
}

fun interface ProgressiveSpineReconciler {
    suspend fun replace(bookId: String, rows: List<ProgressiveLoadFileEntity>)
}

class RoomSyncMetadataStore(private val dao: SyncDao) : SyncMetadataStore {
    override suspend fun outbox(bookId: String): List<OutboxEntity> =
        dao.getOutbox(bookId)

    override suspend fun confirmedRevisions(bookId: String): List<RemoteRevisionEntity> =
        dao.getRemoteRevisions(bookId)

    override suspend fun pendingPublicationPaths(bookId: String): List<String> =
        dao.getPendingPublicationPaths(bookId)

    override suspend fun mergeBase(bookId: String, path: String): MergeBaseEntity? = dao.getMergeBase(bookId, path)

    override suspend fun recordRemote(value: RemoteRevisionEntity) = dao.upsertRemoteRevision(value)

    override suspend fun recordBase(value: MergeBaseEntity) = dao.upsertMergeBase(value)

    override suspend fun recordOutbox(value: OutboxEntity) = dao.upsertOutbox(value)

    override suspend fun removeOutbox(bookId: String, path: String) = dao.deleteOutbox(bookId, path)

    override suspend fun removeRemote(bookId: String, path: String) = dao.deleteRemoteRevision(bookId, path)

    override suspend fun removeBase(bookId: String, path: String) = dao.deleteMergeBase(bookId, path)

    override suspend fun stagePublication(bookId: String, path: String) =
        dao.upsertPendingPublication(PendingPublicationEntity(bookId, path))

    override suspend fun acceptRemoteDeletion(bookId: String, path: String) =
        dao.acceptRemoteDeletion(bookId, path)

    override suspend fun acknowledgePublication(bookId: String, path: String) =
        dao.deletePendingPublication(bookId, path)
}

interface PendingDeletionStore {
    suspend fun put(value: PendingDeletionEntity)
    suspend fun get(tokenId: String): PendingDeletionEntity?
    suspend fun pendingForBook(bookId: String): List<PendingDeletionEntity>
    suspend fun remove(tokenId: String): Boolean
    suspend fun complete(tokenId: String, outbox: OutboxEntity?): Boolean
}

class RoomPendingDeletionStore(private val dao: SyncDao) : PendingDeletionStore {
    override suspend fun put(value: PendingDeletionEntity) = dao.upsertPendingDeletion(value)
    override suspend fun get(tokenId: String): PendingDeletionEntity? = dao.getPendingDeletion(tokenId)
    override suspend fun pendingForBook(bookId: String): List<PendingDeletionEntity> = dao.pendingDeletions(bookId)
    override suspend fun remove(tokenId: String): Boolean = dao.deletePendingDeletion(tokenId) == 1
    override suspend fun complete(tokenId: String, outbox: OutboxEntity?): Boolean =
        dao.completePendingDeletion(tokenId, outbox) == 1
}

class SyncEngine internal constructor(
    private val gateway: BookGateway,
    private val bookStore: BookStore,
    private val sourceCache: SourceCache,
    private val metadata: SyncMetadataStore,
    private val baseStore: SyncBaseStore,
    private val conflicts: ConflictRepository,
    private val reviewMutations: ReviewMutationCoordinator,
    private val pendingDeletions: PendingDeletionStore,
    private val contentChanges: ContentChangeNotifier,
    private val holderId: String,
    private val lockFactory: () -> SyncLock,
    private val sourceIndexUpdater: SourceIndexUpdater = SourceIndexUpdater { _, _ -> },
    private val eligibility: SyncEligibility = SyncEligibility { true },
    private val progressiveSpine: ProgressiveSpineReconciler = ProgressiveSpineReconciler { _, _ -> },
    private val refreshManifestBinding: suspend (String) -> Unit = {},
) {
    private val statuses = MutableStateFlow<Map<String, SyncStatus>>(emptyMap())

    fun status(bookId: String): Flow<SyncStatus> = statuses
        .map { it[bookId] ?: SyncStatus.Saved }
        .distinctUntilChanged()

    suspend fun breakObservedLock(bookId: String, remoteRootPath: String, observedLock: SyncLock): SyncStatus {
        val current = statuses.value[bookId] as? SyncStatus.ActionRequired
            ?: throw IllegalStateException("Активная блокировка для снятия не найдена")
        require(current.lock == observedLock) { "Наблюдаемая блокировка изменилась. Обновите данные перед её снятием" }
        return syncBook(bookId, remoteRootPath, observedLock)
    }

    suspend fun resolveReviewConflict(
        bookId: String,
        path: String,
        expectedConflictIdentity: String,
        choices: Map<String, ConflictChoice>,
    ) = reviewMutations.withReview(bookId, path) {
        val conflict = conflicts.conflict(bookId, path) as? SyncConflict.Review
            ?: throw IllegalArgumentException("Review conflict was not found")
        check(conflict.identity == expectedConflictIdentity) { "Review conflict was replaced" }
        resolveReviewConflictLocked(bookId, path, conflict, choices)
    }

    private suspend fun resolveReviewConflictLocked(
        bookId: String,
        path: String,
        conflict: SyncConflict.Review,
        choices: Map<String, ConflictChoice>,
    ) {
        val resolved = conflicts.previewReviewResolution(bookId, conflict, choices)
        if (conflict.remoteDeleted) {
            when (choices.getValue(REMOTE_REVIEW_DELETION_RECORD_ID)) {
                ConflictChoice.KEEP_MINE -> {
                    val local = writeReview(bookId, path, resolved)
                    metadata.recordOutbox(
                        OutboxEntity(
                            bookId,
                            path,
                            local.sha256,
                            null,
                            net.inkyquill.pocketeditor.database.OutboxState.PENDING,
                        ),
                    )
                }
                ConflictChoice.KEEP_YANDEX -> {
                    requireDeletionDurable(bookStore.deleteReview(bookId, path), "Review cache")
                    metadata.removeOutbox(bookId, path)
                }
            }
            requireDeletionDurable(baseStore.delete(bookId, path), "Review sync base")
            metadata.removeBase(bookId, path)
            metadata.removeRemote(bookId, path)
            check(conflicts.removeIfCurrent(bookId, conflict)) { "Review conflict was replaced during resolution" }
            contentChanges.changed(bookId, path)
            contentChanges.bookChanged(bookId)
            refreshStatusAfterConflictResolution(bookId)
            return
        }
        require(conflict.remoteRevision.isNotBlank() && conflict.remoteBytes.isNotEmpty()) {
            "Review conflict has no confirmed remote base"
        }
        val remoteBase = writeDurableBase(bookId, path, conflict.remoteBytes, conflict.remoteRevision)
        metadata.recordBase(MergeBaseEntity(bookId, path, remoteBase.sha256, conflict.remoteRevision))
        metadata.recordRemote(RemoteRevisionEntity(bookId, path, conflict.remoteRevision, remoteBase.sha256))
        val local = writeReview(bookId, path, resolved)
        if (local.sha256 == remoteBase.sha256) {
            metadata.removeOutbox(bookId, path)
        } else {
            metadata.recordOutbox(
                OutboxEntity(
                    bookId,
                    path,
                    local.sha256,
                    remoteBase.sha256,
                    net.inkyquill.pocketeditor.database.OutboxState.PENDING,
                ),
            )
        }
        check(conflicts.removeIfCurrent(bookId, conflict)) { "Review conflict was replaced during resolution" }
        contentChanges.changed(bookId, path)
        contentChanges.bookChanged(bookId)
        refreshStatusAfterConflictResolution(bookId)
    }

    suspend fun resolveManifestConflict(
        bookId: String,
        expectedConflictIdentity: String,
        choice: ConflictChoice,
    ) = reviewMutations.withReview(bookId, bookStore.manifestName(bookId)) {
        val conflict = conflicts.conflict(bookId, bookStore.manifestName(bookId)) as? SyncConflict.Manifest
            ?: throw IllegalArgumentException("Manifest conflict was not found")
        check(conflict.identity == expectedConflictIdentity) { "Manifest conflict was replaced" }
        resolveManifestConflictLocked(bookId, conflict, choice)
    }

    private suspend fun resolveManifestConflictLocked(
        bookId: String,
        conflict: SyncConflict.Manifest,
        choice: ConflictChoice,
    ) {
        require(conflict.remoteRevision.isNotBlank() && conflict.remoteBytes.isNotEmpty()) {
            "Manifest conflict has no confirmed remote base"
        }
        val resolved = conflicts.previewManifestResolution(bookId, conflict, choice)
        val pendingPaths = metadata.outbox(bookId).map(OutboxEntity::path) +
            pendingDeletions.pendingForBook(bookId).map { it.reviewPath }
        require(!pendingReviewWouldBeOrphaned(bookStore.readManifest(bookId), resolved, pendingPaths)) {
            "Manifest resolution would orphan a pending review or deletion"
        }
        val remoteBase = writeDurableBase(bookId, bookStore.manifestName(bookId), conflict.remoteBytes, conflict.remoteRevision)
        metadata.recordBase(MergeBaseEntity(bookId, bookStore.manifestName(bookId), remoteBase.sha256, conflict.remoteRevision))
        metadata.recordRemote(RemoteRevisionEntity(bookId, bookStore.manifestName(bookId), conflict.remoteRevision, remoteBase.sha256))
        val local = writeManifest(bookId, resolved)
        rebuildSourceIndex(bookId, resolved)
        if (choice == ConflictChoice.KEEP_YANDEX || local.sha256 == remoteBase.sha256) {
            metadata.removeOutbox(bookId, bookStore.manifestName(bookId))
        } else {
            metadata.recordOutbox(
                OutboxEntity(
                    bookId,
                    bookStore.manifestName(bookId),
                    local.sha256,
                    remoteBase.sha256,
                    net.inkyquill.pocketeditor.database.OutboxState.PENDING,
                ),
            )
        }
        check(conflicts.removeIfCurrent(bookId, conflict)) { "Manifest conflict was replaced during resolution" }
        contentChanges.changed(bookId, bookStore.manifestName(bookId))
        contentChanges.bookChanged(bookId)
        refreshStatusAfterConflictResolution(bookId)
    }

    suspend fun syncBook(
        bookId: String,
        remoteRootPath: String,
        breakObservedLock: SyncLock? = null,
    ): SyncStatus {
        if (!eligibility.allowsSync(bookId)) {
            return SyncStatus.Saved.also { setStatus(bookId, it) }
        }
        setStatus(bookId, SyncStatus.Syncing)
        var ownedLock: SyncLock? = null
        var result: SyncStatus? = null
        var primaryFailure: Throwable? = null
        val publication = SyncPublication()
        try {
            refreshManifestBinding(bookId)
            metadata.pendingPublicationPaths(bookId).forEach(publication::recover)
            if (breakObservedLock != null) {
                gateway.breakObservedLock(remoteRootPath, breakObservedLock)
            }
            val requestedLock = lockFactory().also { lock ->
                require(lock.holderId == holderId) { "Lock factory must use this device holder ID" }
            }
            ownedLock = try {
                gateway.tryAcquireLock(remoteRootPath, requestedLock)
            } catch (error: YandexDiskError.NotFound) {
                throw YandexDiskError.InvalidRemote("Configured remote root is missing", error)
            }
            val manifestName = bookStore.manifestName(bookId)
            if (manifestName == BookPaths.MANIFEST_NAME) gateway.recoverManifestPublication(remoteRootPath, ownedLock)
            else gateway.recoverNamedManifestPublication(remoteRootPath, manifestName, ownedLock)
            result = reviewMutations.withBookShared(bookId) {
                synchronizeUnderLock(bookId, remoteRootPath, ownedLock, publication, this)
            }
        } catch (cancelled: CancellationException) {
            primaryFailure = cancelled
            throw cancelled
        } catch (error: Exception) {
            result = syncFailureClass(bookId, error).status(error)
        } finally {
            ownedLock?.let { lock ->
                val releaseFailure = runCatching {
                    withContext(NonCancellable) { gateway.releaseOwnedLock(remoteRootPath, lock) }
                }.exceptionOrNull()
                if (releaseFailure != null && primaryFailure != null) {
                    var cancellation: Throwable? = primaryFailure
                    while (cancellation != null) {
                        cancellation.addSuppressed(releaseFailure)
                        cancellation = cancellation.cause
                    }
                } else if (releaseFailure != null) {
                    result = result.afterReleaseFailure(releaseFailure)
                }
            }
            val publicationFailure = runCatching {
                withContext(NonCancellable) { publication.publish(bookId, contentChanges, metadata) }
            }.exceptionOrNull()
            if (publicationFailure != null && primaryFailure != null) {
                var cancellation: Throwable? = primaryFailure
                while (cancellation != null) {
                    cancellation.addSuppressed(publicationFailure)
                    cancellation = cancellation.cause
                }
            } else if (publicationFailure != null) {
                result = result.afterPublicationFailure(publicationFailure)
            }
        }
        return requireNotNull(result).also {
            setStatus(bookId, it)
        }
    }

    private fun SyncStatus?.afterReleaseFailure(error: Throwable): SyncStatus = when (error.syncFailureClass()) {
        SyncFailureClass.Retryable -> when (this) {
            is SyncStatus.ActionRequired,
            SyncStatus.SignInRequired,
            -> this
            else -> SyncStatus.WaitingToSync(
                mergeRetryAfter((this as? SyncStatus.WaitingToSync)?.retryAfter, error.retryAfter()),
            )
        }
        SyncFailureClass.SignIn -> SyncStatus.SignInRequired
        SyncFailureClass.InvalidRemote -> this as? SyncStatus.ActionRequired
            ?: SyncFailureClass.InvalidRemote.status(error)
        SyncFailureClass.Conflict -> this as? SyncStatus.ActionRequired
            ?: SyncFailureClass.Conflict.status(error)
    }

    private fun SyncStatus?.afterPublicationFailure(error: Throwable): SyncStatus =
        if (error.syncFailureClass() == SyncFailureClass.Retryable) {
            SyncStatus.WaitingToSync(
                mergeRetryAfter((this as? SyncStatus.WaitingToSync)?.retryAfter, error.retryAfter()),
            )
        } else {
            afterReleaseFailure(error)
        }

    private suspend fun syncFailureClass(bookId: String, error: Throwable): SyncFailureClass {
        val errorClass = error.syncFailureClass()
        return if (errorClass == SyncFailureClass.Retryable && conflicts.conflicts(bookId).first().isNotEmpty()) {
            SyncFailureClass.Conflict
        } else {
            errorClass
        }
    }

    private fun Throwable.syncFailureClass(): SyncFailureClass = when (this) {
        is YandexDiskError.Offline,
        is YandexDiskError.CandidateCleanupUnconfirmed,
        is YandexDiskError.LockHeld,
        is YandexDiskError.LockLost,
        is YandexDiskError.RateLimited,
        is YandexDiskError.ServerFailure,
        is YandexDiskError.UploadIncomplete,
        is YandexDiskError.PublicationPreconditionFailed,
        -> SyncFailureClass.Retryable
        is YandexDiskError.Unauthorized -> SyncFailureClass.SignIn
        is YandexDiskError.InvalidRemote,
        is IllegalArgumentException,
        -> SyncFailureClass.InvalidRemote
        else -> SyncFailureClass.Retryable
    }

    private fun SyncFailureClass.status(error: Throwable? = null): SyncStatus = when (this) {
        SyncFailureClass.Retryable -> SyncStatus.WaitingToSync(error?.retryAfter())
        SyncFailureClass.SignIn -> SyncStatus.SignInRequired
        SyncFailureClass.InvalidRemote -> SyncStatus.ActionRequired("Удалённое состояние книги некорректно", issue = SyncIssue.INVALID_REMOTE)
        SyncFailureClass.Conflict -> SyncStatus.ActionRequired("Разрешите конфликты синхронизации", issue = SyncIssue.CONFLICT)
    }

    private fun Throwable.retryAfter(): Duration? = when (this) {
        is YandexDiskError.RateLimited -> retryAfterSeconds
        is YandexDiskError.ServerFailure -> retryAfterSeconds
        else -> null
    }?.coerceAtLeast(0L)?.let(Duration::ofSeconds)

    private fun mergeRetryAfter(current: Duration?, next: Duration?): Duration? =
        listOfNotNull(current, next)
            .map { it.coerceAtLeast(Duration.ZERO) }
            .maxOrNull()

    private suspend fun synchronizeUnderLock(
        bookId: String,
        rootPath: String,
        lock: SyncLock,
        publication: SyncPublication,
        mutations: ReviewMutationCoordinator.BookMutationScope,
    ): SyncStatus {
        val listing = try {
            gateway.listFolder(rootPath)
        } catch (error: YandexDiskError.NotFound) {
            throw YandexDiskError.InvalidRemote("Configured remote root is missing", error)
        }
        val activeRemote = selectRemoteManifest(listing)
        if (activeRemote != null && activeRemote.name != bookStore.manifestName(bookId)) {
            return SyncStatus.ActionRequired("Имя оглавления изменилось. Нужна проверка привязки книги.", issue = SyncIssue.CONFLICT)
        }
        val entries = listing.filter { it.type == "file" }.associateBy { it.name }
        val pending = metadata.outbox(bookId).associateBy(OutboxEntity::path).toMutableMap()
        val confirmed = metadata.confirmedRevisions(bookId).associateBy(RemoteRevisionEntity::path)
        val pendingPublications = metadata.pendingPublicationPaths(bookId).toSet()
        val deferredReviewPaths = pendingDeletions.pendingForBook(bookId).mapTo(mutableSetOf()) { it.reviewPath }

        val localManifest = bookStore.readManifest(bookId)
        if (conflicts.conflict(bookId, bookStore.manifestName(bookId)) != null) {
            return SyncStatus.ActionRequired("Разрешите конфликты синхронизации", issue = SyncIssue.CONFLICT)
        }
        val localManifestSha = sha256(BookManifest.encode(localManifest).encodeToByteArray())
        val manifestEntry = entries[bookStore.manifestName(bookId)]
        var manifestOutbox = pending[bookStore.manifestName(bookId)]
        if (manifestOutbox == null && bookStore.manifestName(bookId) in pendingPublications) {
            val metadataBase = metadata.mergeBase(bookId, bookStore.manifestName(bookId))
            val durableBase = baseStore.read(bookId, bookStore.manifestName(bookId))
            val confirmedDurableBase = durableBase?.takeIf { durableBaseMatchesMetadata(metadataBase, it) }
            if (confirmedDurableBase != null) {
                if (localManifestSha != confirmedDurableBase.sha256) {
                    manifestOutbox = OutboxEntity(
                        bookId,
                        bookStore.manifestName(bookId),
                        localManifestSha,
                        confirmedDurableBase.sha256,
                        net.inkyquill.pocketeditor.database.OutboxState.PENDING,
                    ).also {
                        metadata.recordOutbox(it)
                        pending[bookStore.manifestName(bookId)] = it
                    }
                }
            } else if (confirmed[bookStore.manifestName(bookId)]?.sha256 != localManifestSha) {
                missingBase(bookId, bookStore.manifestName(bookId), "Interrupted manifest publication has no exact merge base")
                return SyncStatus.ActionRequired("Разрешите конфликты синхронизации", issue = SyncIssue.CONFLICT)
            }
        }
        val preliminaryUnlistedMarkdown = entries.values.any { entry ->
            entry.name.isOrdinaryMarkdownFile() &&
                localManifest.chapters.none { it.path == entry.name } &&
                entry.name !in localManifest.ignoredFiles
        }
        val shouldDownloadManifest = manifestEntry != null && (
            manifestOutbox != null || preliminaryUnlistedMarkdown ||
                confirmed[bookStore.manifestName(bookId)]?.remoteRevision != manifestEntry.revision
        )
        // Download and validate changed metadata before replacing any last-valid cache file.
        val remoteManifestFile = manifestEntry?.takeIf { shouldDownloadManifest }?.let { gateway.download(it.path) }
        val remoteManifest = remoteManifestFile?.let { BookManifest.decode(StrictUtf8.decode(it.bytes, "Remote manifest")) }
        require((remoteManifest ?: localManifest).bookId == bookId) {
            "Remote manifest book_id does not match the registered book"
        }
        // Resolve every naming conflict before publishing sources, manifests, or sidecars.
        val knownReviewPaths = entries.keys + pending.keys + confirmed.keys + deferredReviewPaths
        try {
            localManifest.chapters.forEach { chapter ->
                bookStore.resolveReviewPath(bookId, chapter.path, knownReviewPaths)
            }
            remoteManifest?.chapters?.forEach { chapter ->
                val path = BookPaths.selectReviewPath(chapter.path, knownReviewPaths)
                require(BookPaths.reviewSourcePath(remoteManifest, path) == chapter.path)
            }
        } catch (conflict: IllegalStateException) {
            return SyncStatus.ActionRequired(conflict.message ?: "Conflicting review filenames", issue = SyncIssue.DUPLICATE_REVIEW)
        } catch (conflict: IllegalArgumentException) {
            return SyncStatus.ActionRequired(conflict.message ?: "Ambiguous review filename", issue = SyncIssue.DUPLICATE_REVIEW)
        }
        if (manifestEntry == null) {
            when {
                manifestOutbox == null -> throw YandexDiskError.InvalidRemote("Remote manifest is missing")
                manifestOutbox.baseSha256 != null -> {
                    conflicts.replace(
                        bookId,
                        SyncConflict.MissingBase(
                            bookStore.manifestName(bookId),
                            "Remote manifest was deleted while a based local mutation was pending",
                        ),
                    )
                    return SyncStatus.ActionRequired("Манифест удалён в хранилище при неотправленном локальном изменении", issue = SyncIssue.MISSING_MANIFEST)
                }
            }
        }

        val sourcePaths = (localManifest.chapters + remoteManifest?.chapters.orEmpty())
            .map { it.path }
            .distinct()
        val remoteManifestPaths = when {
            remoteManifest != null -> remoteManifest.chapters.mapTo(mutableSetOf()) { it.path }
            manifestEntry != null -> localManifest.chapters.mapTo(mutableSetOf()) { it.path }
            else -> mutableSetOf()
        }
        val introducedSourcePaths = remoteManifest?.chapters.orEmpty()
            .mapTo(mutableSetOf()) { it.path }
            .apply { removeAll(localManifest.chapters.map(ChapterEntry::path).toSet()) }
        remoteManifest?.chapters.orEmpty().forEach { chapter ->
            require(entries[chapter.path] != null) {
                "Remote manifest references a missing source: ${chapter.path}"
            }
        }
        val remoteReplacementIsPossible = manifestOutbox == null ||
            manifestOutbox.localSha256 == localManifestSha && manifestOutbox.localSha256 == manifestOutbox.baseSha256
        if (
            remoteManifestFile != null && remoteManifest != null && remoteReplacementIsPossible &&
            pendingReviewWouldBeOrphaned(localManifest, remoteManifest, pending.keys + deferredReviewPaths)
        ) {
            conflicts.replace(
                bookId,
                SyncConflict.Manifest(
                    bookStore.manifestName(bookId),
                    localManifest,
                    remoteManifest,
                    remoteManifestFile.bytes,
                    remoteManifestFile.revision,
                    allowedChoices = setOf(ConflictChoice.KEEP_MINE),
                ),
            )
            return SyncStatus.ActionRequired("Удалённый манифест исключает неотправленную локальную рецензию", issue = SyncIssue.ORPHANED_REVIEW)
        }
        val manifestBase = adoptionBaseManifest(
            bookId = bookId,
            local = localManifest,
            localSha = localManifestSha,
            remote = remoteManifest,
            remoteFile = remoteManifestFile,
            outbox = manifestOutbox,
        )
        val adoptionEntries = manifestBase?.let { base ->
            val known = base.chapters.mapTo(mutableSetOf(), ChapterEntry::path) + base.ignoredFiles
            entries.values
                .filter { it.name.isOrdinaryMarkdownFile() && it.name !in known }
                .sortedBy(RemoteEntry::name)
        }.orEmpty()
        val adoptedDownloads = adoptionEntries.associate { entry ->
            entry.name to gateway.download(entry.path).also { file -> validateSource(file.bytes) }
        }
        val adoptedManifest = manifestBase?.takeIf { adoptionEntries.isNotEmpty() }?.let { base ->
            val usedIds = base.chapters.mapTo(mutableSetOf(), ChapterEntry::id)
            base.copy(
                chapters = base.chapters + adoptionEntries.map { entry ->
                    ChapterEntry(stableChapterId(bookId, entry.name, usedIds), entry.name)
                },
            ).also(BookManifest::encode)
        }
        val effectiveSourcePaths = (sourcePaths + adoptedManifest?.chapters.orEmpty().map(ChapterEntry::path)).distinct()
        val stagedSources = effectiveSourcePaths.mapNotNull { path ->
            if (path in adoptedDownloads) return@mapNotNull null
            val entry = entries[path]
            require(entry != null || path !in remoteManifestPaths) {
                "Remote manifest references a missing source: $path"
            }
            entry?.takeIf {
                path in introducedSourcePaths || confirmed[path]?.remoteRevision != entry.revision
            }?.let { path to gateway.download(it.path).also { file -> validateSource(file.bytes) } }
        }
        stagedSources.forEach { (path, file) ->
            sourceCache.replaceDownloadedSource(bookId, path, file.bytes)
            publication.stage(bookId, path, metadata)
            metadata.recordRemote(RemoteRevisionEntity(bookId, path, file.revision, sha256(file.bytes)))
        }
        val downloadedSources = stagedSources.toMap() + adoptedDownloads
        val remoteSpine = remoteManifest?.let { manifest ->
            buildProgressiveSpine(bookId, manifest, entries, downloadedSources, confirmed)
        }
        val localSpine = manifestOutbox?.let {
            buildProgressiveSpine(bookId, localManifest, entries, downloadedSources, confirmed)
        }

        var blocked = false
        var retryAdoption = false
        if (adoptedManifest != null) {
            when (publishAdoptedManifest(
                bookId = bookId,
                adopted = adoptedManifest,
                remoteFile = remoteManifestFile,
                outbox = manifestOutbox,
                rootPath = rootPath,
                lock = lock,
                publication = publication,
                downloadedSources = downloadedSources,
                adoptedDownloads = adoptedDownloads,
                entries = entries,
            )) {
                AdoptionPublicationResult.Done -> Unit
                AdoptionPublicationResult.Blocked -> blocked = true
                AdoptionPublicationResult.Retry -> retryAdoption = true
            }
        } else if (remoteManifestFile != null && remoteManifest != null) {
            blocked = processManifest(
                bookId,
                remoteManifestFile,
                remoteManifest,
                localManifest,
                pending[bookStore.manifestName(bookId)],
                rootPath,
                lock,
                publication,
                mutations,
                remoteSpine,
                localSpine,
            ) || blocked
        } else if (pending[bookStore.manifestName(bookId)] != null) {
            blocked = uploadNewManifest(
                bookId,
                localManifest,
                pending.getValue(bookStore.manifestName(bookId)),
                rootPath,
                lock,
            ) || blocked
        }

        val activeManifest = bookStore.readManifest(bookId)
        rebuildSourceIndex(bookId, activeManifest)
        // A manifest conflict freezes sidecar projection: remote identities may no longer match the local cache.
        if (blocked || retryAdoption) {
            publication.commit()
            return if (blocked) {
                SyncStatus.ActionRequired("Разрешите конфликты синхронизации", issue = SyncIssue.CONFLICT)
            } else {
                SyncStatus.WaitingToSync()
            }
        }
        val identityChangedReviewPaths = remoteManifest?.chapters.orEmpty()
            .filter { chapter -> localManifest.chapters.singleOrNull { it.path == chapter.path }?.id != chapter.id }
            .flatMap { BookPaths.reviewCandidates(it.path) }.toSet()
        val remoteReviews = buildMap<String, Pair<RemoteFile, ReviewDocument>> {
            activeManifest.chapters.forEach { chapter ->
                val reviewPath = bookStore.resolveReviewPath(bookId, chapter.path, knownReviewPaths)
                if (reviewPath in deferredReviewPaths) return@forEach
                entries[reviewPath]?.takeIf { entry ->
                    pending[reviewPath] != null ||
                        reviewPath in identityChangedReviewPaths ||
                        confirmed[reviewPath]?.remoteRevision != entry.revision
                }?.let { entry ->
                    val file = gateway.download(entry.path)
                    put(
                        reviewPath,
                        file to ReviewJson.decode(StrictUtf8.decode(file.bytes, "Remote review $reviewPath"), chapter.id, chapter.path),
                    )
                }
            }
        }
        activeManifest.chapters.forEach { chapter ->
            val path = bookStore.resolveReviewPath(bookId, chapter.path, knownReviewPaths)
            if (path in deferredReviewPaths) return@forEach
            val remote = remoteReviews[path]
            val remoteEntry = entries[path]
            when {
                remote != null -> {
                    blocked = processReview(
                        bookId,
                        path,
                        remote.first,
                        remote.second,
                        rootPath,
                        lock,
                        publication,
                        mutations,
                    ) || blocked
                }
                remoteEntry != null -> Unit
                else -> when (
                    processMissingRemoteReview(
                        bookId,
                        path,
                        confirmedBeforeSync = path in confirmed,
                        publication,
                        mutations,
                    )
                ) {
                    MissingRemoteReviewProcess.Upload -> uploadNewReview(bookId, path, rootPath, lock, mutations)
                    MissingRemoteReviewProcess.Blocked -> blocked = true
                    MissingRemoteReviewProcess.Unchanged -> Unit
                }
            }
        }
        val currentlyDeferredReviewPaths = pendingDeletions.pendingForBook(bookId).mapTo(mutableSetOf()) { it.reviewPath }
        val remaining = metadata.outbox(bookId).filterNot { it.path in currentlyDeferredReviewPaths }
        return when {
            blocked -> SyncStatus.ActionRequired("Разрешите конфликты синхронизации", issue = SyncIssue.CONFLICT)
            remaining.isNotEmpty() -> SyncStatus.WaitingToSync()
            else -> SyncStatus.Saved
        }.also { publication.commit() }
    }

    private suspend fun rebuildSourceIndex(bookId: String, manifest: BookManifest) {
        sourceIndexUpdater.rebuildBook(
            bookId,
            manifest.chapters.map { chapter ->
                bookStore.readSource(bookId, chapter.path).let { source ->
                    IndexedChapter(chapter.id, ChapterTitleExtractor.extract(chapter.path, source).title, source)
                }
            },
        )
    }

    private suspend fun buildProgressiveSpine(
        bookId: String,
        manifest: BookManifest,
        entries: Map<String, RemoteEntry>,
        downloadedSources: Map<String, RemoteFile> = emptyMap(),
        confirmedSources: Map<String, RemoteRevisionEntity> = emptyMap(),
    ): List<ProgressiveLoadFileEntity> = manifest.chapters.mapIndexed { index, chapter ->
        val entry = requireNotNull(entries[chapter.path])
        val downloaded = downloadedSources[chapter.path]
        val confirmed = confirmedSources[chapter.path]
        val bytes = bookStore.readSource(bookId, chapter.path)
        val expectedSize = when {
            downloaded != null -> downloaded.bytes.size.toLong()
            confirmed != null -> bytes.size.toLong()
            entry.size != null -> entry.size
            else -> bytes.size.toLong()
        }
        ProgressiveLoadFileEntity(
            bookId = bookId,
            path = chapter.path,
            chapterId = chapter.id,
            spineIndex = index,
            expectedRevision = downloaded?.revision ?: confirmed?.remoteRevision ?: entry.revision,
            expectedSize = expectedSize,
            sha256 = sha256(bytes),
            state = ProgressiveLoadFileState.CACHED,
            priority = BACKGROUND_PRIORITY,
            remoteName = entry.name,
        )
    }

    private suspend fun adoptionBaseManifest(
        bookId: String,
        local: BookManifest,
        localSha: String,
        remote: BookManifest?,
        remoteFile: RemoteFile?,
        outbox: OutboxEntity?,
    ): BookManifest? {
        if (remoteFile == null || remote == null) {
            return local.takeIf { outbox == null || outbox.localSha256 == localSha }
        }
        if (outbox == null) return remote
        if (outbox.localSha256 != localSha) return null
        val remoteSha = sha256(remoteFile.bytes)
        if (outbox.baseSha256 == null) {
            return local.takeIf { remoteSha == outbox.localSha256 }
        }
        val base = trustedBase(bookId, bookStore.manifestName(bookId), outbox) ?: return null
        return when {
            remoteSha == base.sha256 -> local
            outbox.localSha256 == base.sha256 -> remote
            remoteSha == outbox.localSha256 -> local
            else -> null
        }
    }

    private suspend fun publishAdoptedManifest(
        bookId: String,
        adopted: BookManifest,
        remoteFile: RemoteFile?,
        outbox: OutboxEntity?,
        rootPath: String,
        lock: SyncLock,
        publication: SyncPublication,
        downloadedSources: Map<String, RemoteFile>,
        adoptedDownloads: Map<String, RemoteFile>,
        entries: Map<String, RemoteEntry>,
    ): AdoptionPublicationResult {
        val expectation = remoteFile?.let(ManifestUploadExpectation::Exact)
            ?: ManifestUploadExpectation.Absent
        if (!revalidateManifest(bookId, rootPath, expectation)) return AdoptionPublicationResult.Blocked
        if (!adoptedDownloads.values.all { downloaded -> revalidateAdoptedSource(downloaded) }) {
            return AdoptionPublicationResult.Retry
        }
        adoptedDownloads.forEach { (path, file) ->
            sourceCache.replaceDownloadedSource(bookId, path, file.bytes)
            publication.stage(bookId, path, metadata)
            metadata.recordRemote(RemoteRevisionEntity(bookId, path, file.revision, sha256(file.bytes)))
        }
        val baseSha = when {
            remoteFile == null -> {
                if (outbox?.baseSha256 != null) {
                    missingBase(bookId, bookStore.manifestName(bookId), "Remote manifest is missing for a based local mutation")
                    return AdoptionPublicationResult.Blocked
                }
                null
            }
            outbox == null -> {
                confirmRemote(bookId, bookStore.manifestName(bookId), remoteFile.bytes, remoteFile.revision)
                sha256(remoteFile.bytes)
            }
            else -> {
                val remoteSha = sha256(remoteFile.bytes)
                if (outbox.baseSha256 == null) {
                    if (remoteSha != outbox.localSha256) {
                        missingBase(bookId, bookStore.manifestName(bookId), "New remote manifest does not match the pending publication")
                        return AdoptionPublicationResult.Blocked
                    }
                    confirmRemote(bookId, bookStore.manifestName(bookId), remoteFile.bytes, remoteFile.revision)
                    remoteSha
                } else {
                    val trusted = trustedBase(bookId, bookStore.manifestName(bookId), outbox)
                        ?: run {
                            missingBase(bookId, bookStore.manifestName(bookId), "Exact manifest merge base is unavailable")
                            return AdoptionPublicationResult.Blocked
                        }
                    if (
                        remoteSha != trusted.sha256 &&
                        (outbox.localSha256 == trusted.sha256 || remoteSha == outbox.localSha256)
                    ) {
                        confirmRemote(bookId, bookStore.manifestName(bookId), remoteFile.bytes, remoteFile.revision)
                        remoteSha
                    } else {
                        trusted.sha256
                    }
                }
            }
        }
        progressiveSpine.replace(bookId, buildProgressiveSpine(bookId, adopted, entries, downloadedSources))
        publication.stage(bookId, bookStore.manifestName(bookId), metadata)
        val local = bookStore.writeManifest(bookId, adopted)
        metadata.recordOutbox(
            OutboxEntity(
                bookId = bookId,
                path = bookStore.manifestName(bookId),
                localSha256 = local.sha256,
                baseSha256 = baseSha,
                state = net.inkyquill.pocketeditor.database.OutboxState.PENDING,
            ),
        )
        return try {
            if (uploadConfirmed(
                bookId,
                bookStore.manifestName(bookId),
                BookManifest.encode(adopted).encodeToByteArray(),
                rootPath,
                lock,
                expectation,
                beforeTransaction = {
                    adoptedDownloads.values.all { downloaded -> revalidateAdoptedSource(downloaded) }
                },
            )) {
                AdoptionPublicationResult.Blocked
            } else {
                AdoptionPublicationResult.Done
            }
        } catch (_: YandexDiskError.PublicationPreconditionFailed) {
            AdoptionPublicationResult.Retry
        }
    }

    private fun pendingReviewWouldBeOrphaned(
        local: BookManifest,
        remote: BookManifest,
        pendingPaths: Collection<String>,
    ): Boolean {
        val localByPath = local.chapters.associateBy(ChapterEntry::path)
        val remoteByPath = remote.chapters.associateBy(ChapterEntry::path)
        return pendingPaths.asSequence()
            .filter { it.endsWith(REVIEW_SUFFIX) }
            .map { runCatching { BookPaths.reviewSourcePath(local, it) }.getOrNull() }
            .any { sourcePath ->
                val localChapter = localByPath[sourcePath]
                localChapter == null || remoteByPath[sourcePath]?.id != localChapter.id
            }
    }

    private suspend fun processManifest(
        bookId: String,
        remoteFile: RemoteFile,
        remote: BookManifest,
        local: BookManifest,
        outbox: OutboxEntity?,
        rootPath: String,
        lock: SyncLock,
        publication: SyncPublication,
        mutations: ReviewMutationCoordinator.BookMutationScope,
        remoteSpine: List<ProgressiveLoadFileEntity>?,
        localSpine: List<ProgressiveLoadFileEntity>?,
    ): Boolean = mutations.withReview(bookStore.manifestName(bookId)) {
        processManifestLocked(bookId, remoteFile, remote, local, outbox, rootPath, lock, publication, remoteSpine, localSpine)
    }

    private suspend fun processManifestLocked(
        bookId: String,
        remoteFile: RemoteFile,
        remote: BookManifest,
        local: BookManifest,
        outbox: OutboxEntity?,
        rootPath: String,
        lock: SyncLock,
        publication: SyncPublication,
        remoteSpine: List<ProgressiveLoadFileEntity>?,
        localSpine: List<ProgressiveLoadFileEntity>?,
    ): Boolean {
        // Recheck under the manifest lock: an undo window may have opened after the sync snapshot.
        val pendingPaths = metadata.outbox(bookId).map(OutboxEntity::path) +
            pendingDeletions.pendingForBook(bookId).map { it.reviewPath }
        val remoteReplacementIsPossible = outbox == null ||
            outbox.localSha256 == outbox.baseSha256 && outbox.localSha256 == sha256(BookManifest.encode(local).encodeToByteArray())
        if (remoteReplacementIsPossible && pendingReviewWouldBeOrphaned(local, remote, pendingPaths)) {
            conflicts.replace(
                bookId,
                SyncConflict.Manifest(
                    bookStore.manifestName(bookId), local, remote, remoteFile.bytes, remoteFile.revision,
                    allowedChoices = setOf(ConflictChoice.KEEP_MINE),
                ),
            )
            return true
        }
        if (outbox == null) {
            bookStore.replaceDownloadedManifest(bookId, remoteFile.bytes)
            progressiveSpine.replace(bookId, requireNotNull(remoteSpine))
            publication.stage(bookId, bookStore.manifestName(bookId), metadata)
            confirmRemote(bookId, bookStore.manifestName(bookId), remoteFile.bytes, remoteFile.revision)
            conflicts.remove(bookId, bookStore.manifestName(bookId))
            return false
        }
        val localBytes = BookManifest.encode(local).encodeToByteArray()
        if (sha256(localBytes) != outbox.localSha256) return missingBase(bookId, bookStore.manifestName(bookId), "Local manifest changed outside outbox")
        val remoteHash = sha256(remoteFile.bytes)
        if (outbox.baseSha256 == null) {
            return if (remoteHash == outbox.localSha256) {
                progressiveSpine.replace(bookId, requireNotNull(remoteSpine))
                confirmRemote(bookId, bookStore.manifestName(bookId), remoteFile.bytes, remoteFile.revision)
                metadata.removeOutbox(bookId, bookStore.manifestName(bookId))
                conflicts.remove(bookId, bookStore.manifestName(bookId))
                false
            } else {
                missingBase(bookId, bookStore.manifestName(bookId), "New remote manifest does not match the pending publication")
            }
        }
        val base = trustedBase(bookId, bookStore.manifestName(bookId), outbox) ?: return missingBase(
            bookId,
            bookStore.manifestName(bookId),
            "Exact manifest merge base is unavailable",
        )
        return when {
            remoteHash == outbox.localSha256 -> {
                progressiveSpine.replace(bookId, requireNotNull(remoteSpine))
                confirmRemote(bookId, bookStore.manifestName(bookId), remoteFile.bytes, remoteFile.revision)
                metadata.removeOutbox(bookId, bookStore.manifestName(bookId))
                conflicts.remove(bookId, bookStore.manifestName(bookId))
                false
            }
            remoteHash == base.sha256 -> {
                progressiveSpine.replace(bookId, requireNotNull(localSpine))
                uploadConfirmed(
                    bookId,
                    bookStore.manifestName(bookId),
                    localBytes,
                    rootPath,
                    lock,
                    ManifestUploadExpectation.Exact(remoteFile),
                    beforeTransaction = { revalidateManifestSources(bookId, rootPath, local, remote) },
                )
            }
            outbox.localSha256 == base.sha256 -> {
                bookStore.replaceDownloadedManifest(bookId, remoteFile.bytes)
                progressiveSpine.replace(bookId, requireNotNull(remoteSpine))
                publication.stage(bookId, bookStore.manifestName(bookId), metadata)
                confirmRemote(bookId, bookStore.manifestName(bookId), remoteFile.bytes, remoteFile.revision)
                metadata.removeOutbox(bookId, bookStore.manifestName(bookId))
                false
            }
            else -> {
                conflicts.replace(
                    bookId,
                    SyncConflict.Manifest(
                        bookStore.manifestName(bookId),
                        local,
                        remote,
                        remoteFile.bytes,
                        remoteFile.revision,
                    ),
                )
                true
            }
        }
    }

    private suspend fun processReview(
        bookId: String,
        path: String,
        remoteFile: RemoteFile,
        remote: ReviewDocument,
        rootPath: String,
        lock: SyncLock,
        publication: SyncPublication,
        mutations: ReviewMutationCoordinator.BookMutationScope,
    ): Boolean {
        val result = mutations.withReview(path) {
            if (isReviewDeferred(bookId, path)) return@withReview ReviewProcess.Deferred
            val outbox = metadata.outbox(bookId).singleOrNull { it.path == path }
            if (outbox == null) {
                writeReview(bookId, path, remote, publication)
                confirmRemote(bookId, path, remoteFile.bytes, remoteFile.revision)
                conflicts.remove(bookId, path)
                return@withReview ReviewProcess.Done
            }
            val local = bookStore.readReview(bookId, path)
                ?: return@withReview ReviewProcess.Blocked(
                    missingBase(bookId, path, "Pending review is missing from the local cache"),
                )
            val localBytes = ReviewJson.encode(local).encodeToByteArray()
            if (sha256(localBytes) != outbox.localSha256) {
                return@withReview ReviewProcess.Blocked(missingBase(bookId, path, "Local review changed outside outbox"))
            }
            val base = trustedBase(bookId, path, outbox)
                ?: return@withReview ReviewProcess.Blocked(
                    missingBase(bookId, path, "Exact review merge base is unavailable"),
                )
            val remoteHash = sha256(remoteFile.bytes)
            if (remoteHash == base.sha256) {
                return@withReview ReviewProcess.Upload(localBytes)
            }
            if (outbox.localSha256 == base.sha256) {
                writeReview(bookId, path, remote, publication)
                confirmRemote(bookId, path, remoteFile.bytes, remoteFile.revision)
                metadata.removeOutbox(bookId, path)
                return@withReview ReviewProcess.Done
            }
            val baseDocument = ReviewJson.decode(StrictUtf8.decode(base.bytes, "Review sync base"), remote.chapterId, remote.sourcePath)
            when (val merge = ReviewMerge.merge(baseDocument, local, remote)) {
                is MergeResult.Conflicted -> {
                    conflicts.replace(
                        bookId,
                        SyncConflict.Review(path, merge.partial, merge.conflicts, remoteFile.bytes, remoteFile.revision),
                    )
                    ReviewProcess.Blocked(true)
                }
                is MergeResult.Merged -> {
                    val revision = writeReview(bookId, path, merge.document, publication)
                    metadata.recordOutbox(outbox.copy(localSha256 = revision.sha256, baseSha256 = base.sha256))
                    ReviewProcess.Upload(ReviewJson.encode(merge.document).encodeToByteArray())
                }
            }
        }
        return when (result) {
            ReviewProcess.Done -> false
            ReviewProcess.Deferred -> false
            is ReviewProcess.Blocked -> result.value
            is ReviewProcess.Upload -> {
                uploadReviewConfirmed(bookId, path, result.bytes, rootPath, lock, mutations)
                false
            }
        }
    }

    private suspend fun processMissingRemoteReview(
        bookId: String,
        path: String,
        confirmedBeforeSync: Boolean,
        publication: SyncPublication,
        mutations: ReviewMutationCoordinator.BookMutationScope,
    ): MissingRemoteReviewProcess = mutations.withReview(path) {
        if (isReviewDeferred(bookId, path)) return@withReview MissingRemoteReviewProcess.Unchanged
        val outbox = metadata.outbox(bookId).singleOrNull { it.path == path }
        if (outbox == null) {
            if (!confirmedBeforeSync) return@withReview MissingRemoteReviewProcess.Unchanged
            requireDeletionDurable(bookStore.deleteReview(bookId, path), "Review cache")
            requireDeletionDurable(baseStore.delete(bookId, path), "Review sync base")
            metadata.acceptRemoteDeletion(bookId, path)
            conflicts.remove(bookId, path)
            publication.stagePersisted(path)
            return@withReview MissingRemoteReviewProcess.Unchanged
        }
        val baseSha = outbox.baseSha256 ?: return@withReview MissingRemoteReviewProcess.Upload
        val local = requireNotNull(bookStore.readReview(bookId, path)) { "Pending review is missing from the local cache" }
        val localBytes = ReviewJson.encode(local).encodeToByteArray()
        require(sha256(localBytes) == outbox.localSha256) { "Local review changed outside outbox" }
        val base = baseStore.read(bookId, path)
        val metadataBase = metadata.mergeBase(bookId, path)
        if (base == null || base.sha256 != baseSha || metadataBase?.sha256 != baseSha) {
            conflicts.replace(bookId, SyncConflict.MissingBase(path, "Exact review merge base is unavailable"))
        } else {
            conflicts.replace(
                bookId,
                SyncConflict.Review(
                    path = path,
                    partial = local,
                    records = listOf(
                        RecordConflict(
                            REMOTE_REVIEW_DELETION_RECORD_ID,
                            base = null,
                            local = RecordValue.ChapterNoteValue("Локальная рецензия изменена"),
                            remote = null,
                        ),
                    ),
                    remoteDeleted = true,
                ),
            )
        }
        MissingRemoteReviewProcess.Blocked
    }

    private suspend fun uploadNewManifest(
        bookId: String,
        local: BookManifest,
        outbox: OutboxEntity,
        rootPath: String,
        lock: SyncLock,
    ): Boolean {
        val bytes = BookManifest.encode(local).encodeToByteArray()
        require(sha256(bytes) == outbox.localSha256) { "Local manifest changed outside outbox" }
        return uploadConfirmed(
            bookId,
            bookStore.manifestName(bookId),
            bytes,
            rootPath,
            lock,
            ManifestUploadExpectation.Absent,
            beforeTransaction = { revalidateManifestSources(bookId, rootPath, local, remote = null) },
        )
    }

    private suspend fun uploadNewReview(
        bookId: String,
        path: String,
        rootPath: String,
        lock: SyncLock,
        mutations: ReviewMutationCoordinator.BookMutationScope,
    ) {
        val bytes = mutations.withReview(path) {
            if (isReviewDeferred(bookId, path)) return@withReview null
            val outbox = metadata.outbox(bookId).singleOrNull { it.path == path }
                ?: return@withReview null
            val local = requireNotNull(bookStore.readReview(bookId, path)) { "Pending review is missing from the local cache" }
            ReviewJson.encode(local).encodeToByteArray().also {
                require(sha256(it) == outbox.localSha256) { "Local review changed outside outbox" }
            }
        } ?: return
        uploadReviewConfirmed(bookId, path, bytes, rootPath, lock, mutations)
    }

    private suspend fun uploadReviewConfirmed(
        bookId: String,
        path: String,
        bytes: ByteArray,
        rootPath: String,
        lock: SyncLock,
        mutations: ReviewMutationCoordinator.BookMutationScope,
    ) {
        val prepared = mutations.withReview(path) {
            if (isReviewDeferred(bookId, path)) return@withReview null
            val outbox = metadata.outbox(bookId).singleOrNull { it.path == path }
                ?: return@withReview null
            val snapshot = bytes.copyOf()
            val snapshotHash = sha256(snapshot)
            if (outbox.localSha256 != snapshotHash) return@withReview null
            PreparedReviewUpload(snapshot, snapshotHash, outbox)
        } ?: return
        val revision = gateway.uploadGuarded(rootPath, path, prepared.bytes, lock)
        mutations.withReview(path) {
            confirmRemote(bookId, path, prepared.bytes, revision)
            val current = metadata.outbox(bookId).singleOrNull { it.path == path }
            if (current?.localSha256 == prepared.outbox.localSha256) {
                metadata.removeOutbox(bookId, path)
            } else if (current != null) {
                metadata.recordOutbox(
                    current.copy(
                        baseSha256 = prepared.sha256,
                        state = net.inkyquill.pocketeditor.database.OutboxState.PENDING,
                    ),
                )
            }
            conflicts.remove(bookId, path)
        }
    }

    private suspend fun isReviewDeferred(bookId: String, path: String): Boolean =
        pendingDeletions.pendingForBook(bookId).any { it.reviewPath == path }

    private fun validateSource(bytes: ByteArray) {
        runCatching {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
        }.getOrElse { throw IllegalArgumentException("Canonical source must be valid UTF-8", it) }
    }

    private suspend fun revalidateAdoptedSource(downloaded: RemoteFile): Boolean {
        val current = try {
            gateway.download(downloaded.path)
        } catch (_: YandexDiskError.NotFound) {
            return false
        }
        return current.revision == downloaded.revision && current.bytes.contentEquals(downloaded.bytes)
    }

    private fun durableBaseMatchesMetadata(metadataBase: MergeBaseEntity?, durableBase: SyncBase): Boolean =
        metadataBase != null &&
            metadataBase.sha256 == durableBase.sha256 &&
            metadataBase.remoteRevision == durableBase.remoteRevision

    private suspend fun revalidateManifestSources(
        bookId: String,
        rootPath: String,
        local: BookManifest,
        remote: BookManifest?,
    ): Boolean {
        val remotePaths = remote?.chapters.orEmpty().mapTo(mutableSetOf(), ChapterEntry::path)
        val introduced = local.chapters.map(ChapterEntry::path).filterNot(remotePaths::contains)
        if (introduced.isEmpty()) return true
        val revisions = metadata.confirmedRevisions(bookId).associateBy(RemoteRevisionEntity::path)
        return introduced.all { path ->
            val expected = revisions[path] ?: return@all false
            val cached = runCatching { bookStore.readSource(bookId, path) }.getOrNull() ?: return@all false
            val current = try {
                gateway.download("${rootPath.trimEnd('/')}/$path")
            } catch (_: YandexDiskError.NotFound) {
                return@all false
            }
            current.revision == expected.remoteRevision &&
                sha256(current.bytes) == expected.sha256 &&
                current.bytes.contentEquals(cached)
        }
    }

    private fun stableChapterId(bookId: String, path: String, usedIds: MutableSet<String>): String {
        var attempt = 0
        while (true) {
            val suffix = if (attempt == 0) "" else ":$attempt"
            val candidate = UUID.nameUUIDFromBytes(
                "pocket-editor:$bookId:$path$suffix".toByteArray(StandardCharsets.UTF_8),
            ).toString()
            if (usedIds.add(candidate)) return candidate
            attempt++
        }
    }

    private suspend fun uploadConfirmed(
        bookId: String,
        path: String,
        bytes: ByteArray,
        rootPath: String,
        lock: SyncLock,
        manifestExpectation: ManifestUploadExpectation,
        beforeTransaction: suspend () -> Boolean = { true },
    ): Boolean {
        if (!revalidateManifest(bookId, rootPath, manifestExpectation)) {
            return true
        }
        val expectedRemote = when (manifestExpectation) {
            ManifestUploadExpectation.Absent -> null
            is ManifestUploadExpectation.Exact -> manifestExpectation.file
        }
        val revision = try {
            val manifestName = bookStore.manifestName(bookId)
            if (manifestName == BookPaths.MANIFEST_NAME) {
                gateway.uploadManifestConditionally(rootPath, bytes, expectedRemote, lock, beforeTransaction)
            } else {
                gateway.uploadNamedManifestConditionally(rootPath, manifestName, bytes, expectedRemote, lock, beforeTransaction)
            }
        } catch (changed: YandexDiskError.ConcurrentRemoteChange) {
            changed.observed?.let { recordChangedManifest(bookId, it) }
                ?: missingBase(bookId, bookStore.manifestName(bookId), "Remote manifest disappeared during conditional publication")
            return true
        }
        confirmRemote(bookId, path, bytes, revision)
        metadata.removeOutbox(bookId, path)
        conflicts.remove(bookId, path)
        return false
    }

    private suspend fun revalidateManifest(
        bookId: String,
        rootPath: String,
        expectation: ManifestUploadExpectation,
    ): Boolean {
        val entry = selectRemoteManifest(gateway.listFolder(rootPath))
        if (entry != null && entry.name != bookStore.manifestName(bookId)) return false
        return when (expectation) {
            ManifestUploadExpectation.Absent -> {
                if (entry == null) {
                    true
                } else {
                    recordChangedManifest(bookId, gateway.download(entry.path))
                    false
                }
            }
            is ManifestUploadExpectation.Exact -> {
                if (entry == null) {
                    missingBase(bookId, bookStore.manifestName(bookId), "Remote manifest changed or disappeared during synchronization")
                    false
                } else {
                    val current = gateway.download(entry.path)
                    if (
                        entry.revision == expectation.file.revision &&
                        current.revision == expectation.file.revision &&
                        current.bytes.contentEquals(expectation.file.bytes)
                    ) {
                        true
                    } else {
                        recordChangedManifest(bookId, current)
                        false
                    }
                }
            }
        }
    }

    private suspend fun recordChangedManifest(bookId: String, remoteFile: RemoteFile) {
        val remote = BookManifest.decode(StrictUtf8.decode(remoteFile.bytes, "Remote manifest"))
        require(remote.bookId == bookId) { "Remote manifest book_id does not match the registered book" }
        conflicts.replace(
            bookId,
            SyncConflict.Manifest(
                bookStore.manifestName(bookId),
                bookStore.readManifest(bookId),
                remote,
                remoteFile.bytes,
                remoteFile.revision,
            ),
        )
    }

    private sealed interface ManifestUploadExpectation {
        data object Absent : ManifestUploadExpectation
        data class Exact(val file: RemoteFile) : ManifestUploadExpectation
    }

    private enum class AdoptionPublicationResult {
        Done,
        Blocked,
        Retry,
    }

    private sealed interface ReviewProcess {
        data object Done : ReviewProcess
        data object Deferred : ReviewProcess
        data class Blocked(val value: Boolean) : ReviewProcess
        data class Upload(val bytes: ByteArray) : ReviewProcess
    }

    private data class PreparedReviewUpload(
        val bytes: ByteArray,
        val sha256: String,
        val outbox: OutboxEntity,
    )

    private suspend fun confirmRemote(bookId: String, path: String, bytes: ByteArray, revision: String) {
        val base = writeDurableBase(bookId, path, bytes, revision)
        metadata.recordBase(MergeBaseEntity(bookId, path, base.sha256, revision))
        metadata.recordRemote(RemoteRevisionEntity(bookId, path, revision, base.sha256))
    }

    private fun writeDurableBase(bookId: String, path: String, bytes: ByteArray, revision: String): SyncBase {
        val base = baseStore.write(bookId, path, bytes, revision)
        require(base.directorySyncStatus == DirectorySyncStatus.SYNCED) {
            "Sync base directory durability is unsupported; remote confirmation remains pending"
        }
        return base
    }

    private fun requireDeletionDurable(status: DirectorySyncStatus, label: String) {
        require(status == DirectorySyncStatus.SYNCED) {
            "$label directory durability is unsupported; deletion confirmation remains pending"
        }
    }

    private suspend fun trustedBase(bookId: String, path: String, outbox: OutboxEntity): SyncBase? {
        val metadataBase = metadata.mergeBase(bookId, path) ?: return null
        val base = baseStore.read(bookId, path) ?: return null
        return base.takeIf {
            outbox.baseSha256 == it.sha256 &&
                metadataBase.sha256 == it.sha256 &&
                metadataBase.remoteRevision == it.remoteRevision
        }
    }

    private fun missingBase(bookId: String, path: String, detail: String): Boolean {
        conflicts.replace(bookId, SyncConflict.MissingBase(path, detail))
        return true
    }

    private fun setStatus(bookId: String, status: SyncStatus) {
        statuses.update { current -> current + (bookId to status) }
    }

    private suspend fun writeManifest(bookId: String, value: BookManifest) =
        bookStore.writeManifest(bookId, value)

    private suspend fun writeReview(
        bookId: String,
        path: String,
        value: ReviewDocument,
        publication: SyncPublication? = null,
    ) = bookStore.writeReview(bookId, path, value).also {
        publication?.stage(bookId, path, metadata)
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private suspend fun refreshStatusAfterConflictResolution(bookId: String) {
        val status = when {
            metadata.pendingPublicationPaths(bookId).isNotEmpty() -> SyncStatus.WaitingToSync()
            conflicts.conflicts(bookId).first().isNotEmpty() -> SyncStatus.ActionRequired("Разрешите конфликты синхронизации", issue = SyncIssue.CONFLICT)
            metadata.outbox(bookId).isNotEmpty() -> SyncStatus.WaitingToSync()
            else -> SyncStatus.Saved
        }
        setStatus(bookId, status)
    }

    private companion object {
        const val REVIEW_SUFFIX = ".review.json"
    }

    private class SyncPublication {
        private val staged = linkedSetOf<String>()
        private val committed = linkedSetOf<String>()

        suspend fun stage(bookId: String, path: String, metadata: SyncMetadataStore) {
            metadata.stagePublication(bookId, path)
            staged += path
        }

        fun stagePersisted(path: String) {
            staged += path
        }

        fun recover(path: String) {
            committed += path
        }

        fun commit() {
            committed += staged
            staged.clear()
        }

        suspend fun publish(bookId: String, notifier: ContentChangeNotifier, metadata: SyncMetadataStore) {
            if (committed.isEmpty()) return
            notifier.changed(bookId, committed)
            notifier.bookChanged(bookId)
            committed.forEach { path -> metadata.acknowledgePublication(bookId, path) }
        }
    }

    private enum class MissingRemoteReviewProcess { Unchanged, Upload, Blocked }
}
