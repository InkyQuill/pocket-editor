package net.inkyquill.pocketeditor.source

import net.inkyquill.pocketeditor.storage.BookPaths
import net.inkyquill.pocketeditor.yandex.YandexDiskError
import net.inkyquill.pocketeditor.yandex.RemoteEntry
import net.inkyquill.pocketeditor.yandex.RemoteFile
import net.inkyquill.pocketeditor.yandex.SyncLock

interface BookGateway {
    suspend fun listFolder(path: String): List<RemoteEntry>
    suspend fun download(path: String): RemoteFile
    suspend fun tryAcquireLock(rootPath: String, lock: SyncLock): SyncLock
    suspend fun readLock(rootPath: String): SyncLock
    suspend fun uploadGuarded(rootPath: String, relativePath: String, bytes: ByteArray, ownedLock: SyncLock): String
    /**
     * Publishes the binder without overwriting a canonical remote resource. [beforeTransaction]
     * revalidates sources before publication. Providers must preserve their concurrency contract:
     * Edda uses whole-project version CAS; Yandex uses its cooperative publication protocol.
     */
    suspend fun uploadManifestConditionally(
        rootPath: String,
        bytes: ByteArray,
        expected: RemoteFile?,
        ownedLock: SyncLock,
        beforeTransaction: suspend () -> Boolean = { true },
    ): String
    suspend fun uploadNamedManifestConditionally(
        rootPath: String,
        name: String,
        bytes: ByteArray,
        expected: RemoteFile?,
        ownedLock: SyncLock,
        beforeTransaction: suspend () -> Boolean,
    ): String {
        require(name == BookPaths.MANIFEST_NAME)
        return uploadManifestConditionally(rootPath, bytes, expected, ownedLock, beforeTransaction)
    }
    suspend fun recoverNamedManifestPublication(rootPath: String, name: String, ownedLock: SyncLock) {
        require(name == BookPaths.MANIFEST_NAME)
        recoverManifestPublication(rootPath, ownedLock)
    }
    suspend fun recoverManifestPublication(rootPath: String, ownedLock: SyncLock)
    /** Edda updates both names in a single expected-version publication. */
    suspend fun manageRemoteManifest(rootPath: String, expectedRevision: String, expectedLegacyRevision: String, removeDuplicate: Boolean) {
        throw YandexDiskError.InvalidRemote("Manifest management requires Open Edda")
    }
    suspend fun releaseOwnedLock(rootPath: String, ownedLock: SyncLock)
    suspend fun breakObservedLock(rootPath: String, observedLock: SyncLock)
}

/** A present but invalid canonical entry must not fall through to legacy or raw import. */
internal fun selectRemoteManifest(entries: List<RemoteEntry>): RemoteEntry? {
    for (name in listOf(BookPaths.SPINE_NAME, BookPaths.MANIFEST_NAME)) {
        val matches = entries.filter { it.name == name }
        if (matches.isEmpty()) continue
        val manifest = matches.singleOrNull()
        if (manifest == null || manifest.type != "file") {
            throw YandexDiskError.InvalidRemote("Invalid book manifest entry")
        }
        return manifest
    }
    return null
}
