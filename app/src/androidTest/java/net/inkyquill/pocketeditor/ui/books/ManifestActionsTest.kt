package net.inkyquill.pocketeditor.ui.books

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ManifestActionsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun upgradeAndDuplicateRemovalRequireSeparateConfirmation() {
        val actions = mutableListOf<ManifestAction>()
        val book = BookSummary("fixture", "Книга", "edda://fixture", emptyList(),
            manifestAction = ManifestAction.UPGRADE, manifestManagedByEdda = true)
        val current = mutableStateOf(book)
        compose.setContent {
            MaterialTheme {
                BooksScreen(
                    books = listOf(current.value), signedIn = true, signingIn = false,
                    forgetBookId = null, onSignIn = {}, onAddBook = {}, onOpenBook = {},
                    onRequestForget = {}, onConfirmForget = {}, onCancelForget = {}, onAppearance = {},
                    onManageManifest = { _, action -> actions += action; true },
                )
            }
        }

        compose.onNodeWithTag("manifest-action-fixture").performClick()
        compose.onNodeWithText("Отмена").performClick()
        compose.runOnIdle { assertEquals(emptyList<ManifestAction>(), actions) }

        compose.onNodeWithTag("manifest-action-fixture").performClick()
        compose.onNodeWithTag("confirm-manifest-action").performClick()
        compose.runOnIdle {
            assertEquals(listOf(ManifestAction.UPGRADE), actions)
            current.value = book.copy(manifestAction = ManifestAction.REMOVE_DUPLICATE)
        }
        compose.onNodeWithTag("manifest-action-fixture").performClick()
        compose.onNodeWithTag("confirm-manifest-action").performClick()
        compose.runOnIdle { assertEquals(listOf(ManifestAction.UPGRADE, ManifestAction.REMOVE_DUPLICATE), actions) }
    }
}
