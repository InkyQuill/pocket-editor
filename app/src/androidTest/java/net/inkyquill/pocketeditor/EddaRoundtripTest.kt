package net.inkyquill.pocketeditor

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import net.inkyquill.pocketeditor.edda.EddaLocation
import net.inkyquill.pocketeditor.book.BookManifest
import net.inkyquill.pocketeditor.book.ChapterEntry
import net.inkyquill.pocketeditor.storage.sha256
import java.util.UUID
import net.inkyquill.pocketeditor.load.ProgressiveLoadPhase
import net.inkyquill.pocketeditor.reader.ReaderLoadState
import net.inkyquill.pocketeditor.review.ReviewJson
import net.inkyquill.pocketeditor.sync.SyncStatus
import net.inkyquill.pocketeditor.sync.SyncTrigger
import net.inkyquill.pocketeditor.storage.BookPaths
import net.inkyquill.pocketeditor.ui.books.ManifestAction
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EddaRoundtripTest {
    @Test fun isolatedBooksOfflineReviewAndWireIdentity() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("eddaRoundtrip") == "true")
        val projects = requireNotNull(arguments.getString("eddaProjects")).split(',')
        val app = ApplicationProvider.getApplicationContext<PocketEditorApp>()
        val c = app.container
        val returning = arguments.getString("eddaPhase") == "return"
        if (returning) {
            // The first instrumentation process signed out. Confirm the same on-disk
            // cache reopened before obtaining network credentials again.
            val cached = c.libraryData.books().single { it.remoteRootPath.endsWith("/${projects[0]}/book-01") }
            assertEquals(BookPaths.SPINE_NAME, c.bookPaths.manifest(cached.bookId).name)
            assertEquals("Offline Edda review", c.bookStore.readReview(cached.bookId, "chapter-01.review.json")?.chapterNote)
            assertEquals(listOf("chapter-02.md", "chapter-01.md"), cached.chapters.map { it.path })
        }
        val account = c.eddaAccounts.signIn(c.eddaClient, "http://127.0.0.1:4199", "pocket-fixture@example.invalid", "pocket-fixture-password")
        val roots = listOf(
            EddaLocation(account.key, projects[0], "book-01"),
            EddaLocation(account.key, projects[0], "book-02"),
            EddaLocation(account.key, projects[1], "book-03"),
            EddaLocation(account.key, projects[0], "book-04"),
            EddaLocation(account.key, projects[0], "book-05"),
            EddaLocation(account.key, projects[0], "book-06"),
        )
        var keepRegistered = false
        try {
            for (root in roots) {
                c.libraryData.startLoad(root.root)
                withTimeout(60_000) {
                    while (c.progressiveLoads.getJobByRemoteRoot(root.root)?.phase != ProgressiveLoadPhase.COMPLETE) {
                        val load = c.libraryData.currentLoads().firstOrNull { it.remoteRootPath == root.root }
                        if (load?.phase == ProgressiveLoadPhase.ACTION_REQUIRED) {
                            // Inspect the same discovery input synchronously for a useful fixture failure.
                            c.progressiveLoader.start(root.root)
                            error("Discovery for ${root.path} needs action: ${load.lastErrorCategory}")
                        }
                        delay(200)
                    }
                }
            }
            val books = c.libraryData.books().filter { it.remoteRootPath in roots.map(EddaLocation::root) }
            assertEquals(roots.size, books.size)
            assertEquals(roots.size, books.map { it.bookId }.distinct().size)
            val first = books.single { it.remoteRootPath == roots[0].root }
            val manifest = c.bookStore.readManifest(first.bookId)
            val chapter = manifest.chapters.single { it.path == "chapter-01.md" }
            // Wait for initial sidecar hydration by the normal sync worker.
            withTimeout(60_000) {
                while (runCatching { c.bookStore.readReview(first.bookId, "chapter-01.review.json")?.signals?.size ?: 0 }.getOrDefault(0) != 1) delay(200)
            }
            if (returning) {
                c.syncScheduler.enqueue(first.bookId, first.remoteRootPath, SyncTrigger.SYNC_NOW)
                withTimeout(60_000) {
                    while (c.bookStore.readReview(first.bookId, "chapter-01.review.json")?.signals?.singleOrNull()?.comment != "Desktop review via Galley" ||
                        c.bookStore.readManifest(first.bookId).chapters.firstOrNull()?.path != "chapter-01.md"
                    ) delay(250)
                }
                val returned = requireNotNull(c.bookStore.readReview(first.bookId, "chapter-01.review.json"))
                assertEquals("Desktop review via Galley", returned.signals.single().comment)
                assertEquals("Offline Edda review", returned.chapterNote)
                assertEquals(2, returned.edits.size)
                assertEquals(listOf("chapter-01.md", "chapter-02.md"), c.bookStore.readManifest(first.bookId).chapters.map { it.path })
                return@runBlocking
            }
            val legacy = books.single { it.remoteRootPath == roots[1].root }
            val duplicate = books.single { it.remoteRootPath == roots[2].root }
            assertEquals(ManifestAction.UPGRADE, legacy.manifestAction)
            assertEquals(ManifestAction.REMOVE_DUPLICATE, duplicate.manifestAction)
            assertEquals("book-03", duplicate.title)
            val legacyBytes = c.bookPaths.manifest(legacy.bookId).readBytes()
            for ((book, remove) in listOf(legacy to false, duplicate to true)) {
                withTimeout(60_000) {
                    // A loaded book can still be publishing its first review into the cache.
                    // Saved is reported after that publication has been acknowledged.
                    val status = c.syncEngine.status(book.bookId)
                    val ready = withTimeoutOrNull(45_000) {
                        // Saved is also the default before the worker starts. Observe the fixture first.
                        while (c.bookStore.readReview(book.bookId, "chapter-01.review.json")?.signals?.size != 1) {
                            delay(200)
                        }
                        status.first { it == SyncStatus.Saved }
                    }
                    check(ready != null) {
                        val action = if (remove) "duplicate removal" else "legacy upgrade"
                        "Initial review sync did not finish before $action (sync=${status.first()::class.simpleName})"
                    }
                    var done = false
                    while (!done) {
                        try {
                            c.libraryData.manageManifest(book.bookId, removeDuplicate = remove)
                            done = true
                        } catch (error: net.inkyquill.pocketeditor.yandex.YandexDiskError) {
                            if (error !is net.inkyquill.pocketeditor.yandex.YandexDiskError.LockHeld &&
                                error !is net.inkyquill.pocketeditor.yandex.YandexDiskError.PublicationPreconditionFailed
                            ) throw error
                            delay(300)
                        }
                    }
                }
            }
            assertEquals(BookPaths.SPINE_NAME, c.bookPaths.manifest(legacy.bookId).name)
            assertArrayEquals(legacyBytes, c.bookPaths.manifest(legacy.bookId).readBytes())
            assertNull(c.libraryData.books().single { it.bookId == duplicate.bookId }.manifestAction)
            val external = books.single { it.remoteRootPath == roots[3].root }
            val empty = books.single { it.remoteRootPath == roots[4].root }
            assertTrue(empty.chapters.isEmpty())
            assertEquals(ManifestAction.UPGRADE, external.manifestAction)
            var published = false
            withTimeout(60_000) {
                while (!published) {
                    val version = c.eddaClient.version(roots[3])
                    if (version.entries.any { it.path.endsWith("/.pocket-editor.sync.lock") }) {
                        delay(300)
                        continue
                    }
                    val externalLegacy = roots[3].child(BookPaths.MANIFEST_NAME).path
                    val emptySpine = version.entries.single { it.path == roots[4].child(BookPaths.SPINE_NAME).path }
                    val oldEmpty = BookManifest.decode(c.eddaClient.download(roots[4], version, emptySpine).decodeToString())
                    val expanded = BookManifest.encode(oldEmpty.copy(chapters = listOf(ChapterEntry(chapter.id, chapter.path)))).encodeToByteArray()
                    c.eddaClient.upload(roots[4], expanded)
                    val addedSource = version.entries.single { it.path == roots[0].child(chapter.path).path }
                        .copy(id = UUID.randomUUID().toString(), path = roots[4].child(chapter.path).path)
                    try {
                        c.eddaClient.publish(roots[3], version, version.entries.map { entry ->
                            when (entry.path) {
                                externalLegacy -> entry.copy(path = roots[3].child(BookPaths.SPINE_NAME).path)
                                emptySpine.path -> entry.copy(sha256 = expanded.sha256(), bytes = expanded.size.toLong())
                                else -> entry
                            }
                        } + addedSource, UUID.randomUUID().toString())
                        published = true
                    } catch (_: net.inkyquill.pocketeditor.yandex.YandexDiskError.PublicationPreconditionFailed) {
                        delay(300)
                    }
                }
            }
            c.syncScheduler.enqueue(external.bookId, external.remoteRootPath, SyncTrigger.SYNC_NOW)
            c.syncScheduler.enqueue(empty.bookId, empty.remoteRootPath, SyncTrigger.SYNC_NOW)
            withTimeout(60_000) {
                while (c.bookPaths.manifest(external.bookId).name != BookPaths.SPINE_NAME ||
                    c.bookStore.readManifest(empty.bookId).chapters.isEmpty()) delay(300)
            }
            assertEquals(external.bookId, c.bookStore.readManifest(external.bookId).bookId)
            val expanded = c.bookStore.readManifest(empty.bookId)
            assertEquals(empty.bookId, expanded.bookId)
            assertEquals(chapter.id, expanded.chapters.single().id)
            val raw = books.single { it.remoteRootPath == roots[5].root }
            withTimeout(60_000) {
                while (c.eddaClient.version(roots[5]).entries.none { it.path == roots[5].child(BookPaths.SPINE_NAME).path }) delay(300)
            }
            assertEquals(BookPaths.SPINE_NAME, c.bookPaths.manifest(raw.bookId).name)
            c.eddaAccounts.signOut(account.key)
            val original = c.bookStore.readSource(first.bookId, chapter.path)
            val loaded = withTimeout(10_000) { c.readerRepository.observeChapter(first.bookId, chapter.id, true).first { it is ReaderLoadState.Ready } }
            assertTrue(loaded is ReaderLoadState.Ready)
            c.readerRepository.saveChapterNote(first.bookId, chapter.id, "Offline Edda review")
            val chapterIds = manifest.chapters.map { it.id }
            c.libraryData.reorder(first.bookId, chapterIds, chapterIds.reversed())
            assertArrayEquals(original, c.bookStore.readSource(first.bookId, chapter.path))
            val offline = requireNotNull(c.bookStore.readReview(first.bookId, "chapter-01.review.json"))
            assertEquals("Offline Edda review", offline.chapterNote)
            assertEquals(2, offline.edits.size)
            assertEquals(1, offline.signals.size)
            c.eddaAccounts.signIn(c.eddaClient, account.server, account.email, "pocket-fixture-password")
            c.syncScheduler.enqueue(first.bookId, first.remoteRootPath, SyncTrigger.SYNC_NOW)
            withTimeout(60_000) {
                while (true) {
                    val version = c.eddaClient.version(roots[0])
                    val entry = version.entries.single { it.path == "book-01/chapter-01.review.json" }
                    val remote = ReviewJson.decode(c.eddaClient.download(roots[0], version, entry).decodeToString(), chapter.id, chapter.path)
                    val binder = version.entries.single { it.path == roots[0].child(BookPaths.SPINE_NAME).path }
                    val wireManifest = BookManifest.decode(c.eddaClient.download(roots[0], version, binder).decodeToString())
                    if (remote.chapterNote == "Offline Edda review" && wireManifest.chapters.map { it.id } == chapterIds.reversed()) {
                        assertEquals(offline, remote)
                        break
                    }
                    delay(200)
                }
            }
            for (book in books.filter { it.bookId != empty.bookId && it.bookId != raw.bookId }) {
                val cached = c.bookStore.readManifest(book.bookId)
                assertEquals(chapterIds.toSet(), cached.chapters.map { it.id }.toSet())
                assertArrayEquals(original, c.bookStore.readSource(book.bookId, chapter.path))
                withTimeout(10_000) {
                    c.readerRepository.observeChapter(book.bookId, chapter.id, true).first { it is ReaderLoadState.Ready }
                }
            }
            keepRegistered = arguments.getString("eddaKeepRegistered") == "true"
        } finally {
            if (!keepRegistered) {
                c.libraryData.books().filter { it.remoteRootPath in roots.map(EddaLocation::root) }.forEach { c.libraryData.forget(it.bookId) }
            }
            c.eddaAccounts.signOut(account.key)
        }
    }
}
