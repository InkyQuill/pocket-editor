package net.inkyquill.pocketeditor.ui.books

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.OutlinedTextField
import kotlinx.coroutines.launch
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.inkyquill.pocketeditor.R
import net.inkyquill.pocketeditor.ui.russianPluralStringResource

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun BooksScreen(
    books: List<BookSummary>,
    signedIn: Boolean,
    signingIn: Boolean,
    forgetBookId: String?,
    onSignIn: () -> Unit,
    onAddBook: () -> Unit,
    onOpenBook: (String) -> Unit,
    onRequestForget: (String) -> Unit,
    onConfirmForget: () -> Unit,
    onCancelForget: () -> Unit,
    onAppearance: () -> Unit,
    signInError: String? = null,
    modifier: Modifier = Modifier,
    signingOut: Boolean = false,
    signOutError: String? = null,
    onSignOut: () -> Unit = {},
    onRetryBook: (String) -> Unit = {},
    onRenameBook: suspend (String, String) -> Boolean = { _, _ -> false },
    renameError: String? = null,
    sourceDescription: (String) -> String = { it },
    hasSourceAccount: Boolean = signedIn,
    onManageManifest: suspend (String, ManifestAction) -> Boolean = { _, _ -> false },
    manifestError: String? = null,
) {
    val scope = rememberCoroutineScope()
    var confirmManifestId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmManifestAction by rememberSaveable { mutableStateOf<ManifestAction?>(null) }
    var manifestBusy by remember { mutableStateOf(false) }
    var manifestFailed by remember { mutableStateOf(false) }
    val confirming = books.singleOrNull { it.bookId == confirmManifestId }
    val action = confirmManifestAction
    if (confirming != null && action != null && confirming.manifestAction == action) {
        val removal = action == ManifestAction.REMOVE_DUPLICATE
        AlertDialog(
            onDismissRequest = { if (!manifestBusy) confirmManifestId = null },
            title = { Text(if (removal) "Удалить старое оглавление?" else "Обновить оглавление до .spine?") },
            text = { Column {
                Text(if (removal) ".spine уже используется. Будет удалён только .pocket-editor.json."
                    else "Имя оглавления изменится, содержимое, главы и рецензии сохранятся.")
                if (manifestFailed) Text(manifestError ?: "Не удалось изменить оглавление.", color = MaterialTheme.colorScheme.error)
            } },
            confirmButton = {
                Button(enabled = !manifestBusy, onClick = {
                    manifestBusy = true
                    manifestFailed = false
                    scope.launch {
                        try {
                            if (onManageManifest(confirming.bookId, action)) confirmManifestId = null
                            else manifestFailed = true
                        } finally { manifestBusy = false }
                    }
                }, modifier = Modifier.testTag("confirm-manifest-action")) { Text(if (removal) "Удалить" else "Обновить") }
            },
            dismissButton = { TextButton(enabled = !manifestBusy, onClick = { confirmManifestId = null }) { Text("Отмена") } },
        )
    }

    var renameId by rememberSaveable { mutableStateOf<String?>(null) }
    var renameTitle by rememberSaveable { mutableStateOf("") }
    var savingName by remember { mutableStateOf(false) }
    var renameFailed by remember { mutableStateOf(false) }
    renameId?.let { id ->
        AlertDialog(
            onDismissRequest = { if (!savingName) renameId = null },
            title = { Text(stringResource(R.string.rename_book)) },
            text = {
                Column {
                    OutlinedTextField(
                        value = renameTitle,
                        onValueChange = { renameTitle = it; renameFailed = false },
                        label = { Text(stringResource(R.string.book_name)) },
                        singleLine = true,
                        enabled = !savingName,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (renameFailed) Text(renameError ?: "Не удалось сохранить название. Попробуйте ещё раз.", color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                Button(enabled = !savingName && renameTitle.isNotBlank(), onClick = {
                    renameFailed = false
                    savingName = true
                    scope.launch {
                        try {
                            if (onRenameBook(id, renameTitle)) renameId = null else renameFailed = true
                        } finally { savingName = false }
                    }
                }) {
                    if (savingName) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Text(stringResource(R.string.save_book_name))
                }
            },
            dismissButton = {
                TextButton(enabled = !savingName, onClick = { renameId = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    var confirmSignOut by remember { mutableStateOf(false) }
    Scaffold(
        modifier = modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets.systemBars,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.library_title)) },
                actions = {
                    val addDescription = stringResource(R.string.add_book)
                    IconButton(
                        enabled = true,
                        onClick = onAddBook,
                        modifier = Modifier.semantics { contentDescription = addDescription },
                    ) {
                        Icon(Icons.Default.Add, null)
                    }
                    val appearanceDescription = stringResource(R.string.appearance)
                    IconButton(
                        onClick = onAppearance,
                        modifier = Modifier.semantics { contentDescription = appearanceDescription },
                    ) {
                        Icon(Icons.Default.Settings, null)
                    }
                    if (signedIn) {
                        val accountDescription = stringResource(
                            if (signOutError == null) R.string.sign_out_yandex_disk else R.string.retry_sign_out,
                        )
                        IconButton(
                            enabled = !signingOut,
                            onClick = { confirmSignOut = true },
                            modifier = Modifier.semantics { contentDescription = accountDescription },
                        ) {
                            if (signingOut) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            else Icon(Icons.Default.AccountCircle, null)
                        }
                    }
                },
            )
        },
    ) { contentPadding ->
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier.fillMaxSize()
                    .padding(contentPadding)
                    .widthIn(max = 920.dp)
                    .padding(horizontal = 16.dp),
            ) {
                if (!hasSourceAccount) {
                    SignInCard(signingIn, signInError, onSignIn)
                    Spacer(Modifier.size(12.dp))
                }
                if (books.isEmpty()) {
                    EmptyBooks(hasSourceAccount, onAddBook, Modifier.testTag("empty-books"))
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth().weight(1f).testTag("library-list"),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp),
                    ) {
                        items(books, key = BookSummary::bookId) { book ->
                            BookCard(
                                sourceLabel = sourceDescription(book.remoteRootPath),
                                book = book,
                                onOpen = { onOpenBook(book.bookId) },
                                onForget = { onRequestForget(book.bookId) },
                                onRetry = { onRetryBook(book.bookId) },
                                onRename = { renameTitle = book.title; renameFailed = false; renameId = book.bookId },
                                onManageManifest = {
                                    manifestFailed = false
                                    confirmManifestAction = book.manifestAction
                                    confirmManifestId = book.bookId
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    forgetBookId?.let { id ->
        val title = books.singleOrNull { it.bookId == id }?.title ?: stringResource(R.string.this_book)
        AlertDialog(
            onDismissRequest = onCancelForget,
            title = { Text(stringResource(R.string.forget_book_title, title)) },
            text = { Text(stringResource(R.string.forget_book_explanation)) },
            confirmButton = { Button(onClick = onConfirmForget) { Text(stringResource(R.string.forget_local_copy)) } },
            dismissButton = { TextButton(onClick = onCancelForget) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text(stringResource(R.string.sign_out_title)) },
            text = {
                Text(
                    if (signOutError == null) stringResource(R.string.sign_out_explanation)
                    else stringResource(R.string.sign_out_failed, signOutError),
                )
            },
            confirmButton = {
                Button(onClick = { confirmSignOut = false; onSignOut() }) {
                    Text(stringResource(if (signOutError == null) R.string.sign_out else R.string.retry_sign_out))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmSignOut = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun SignInCard(signingIn: Boolean, error: String?, onSignIn: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        modifier = Modifier.fillMaxWidth().testTag("sign-in-card"),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.connect_yandex_disk), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.connect_yandex_disk_explanation),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(top = 4.dp),
                )
                error?.let {
                    Text(
                        stringResource(R.string.sign_in_error, it),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            Button(enabled = !signingIn, onClick = onSignIn, modifier = Modifier.heightIn(min = 48.dp)) {
                if (signingIn) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else Text(stringResource(if (error == null) R.string.sign_in else R.string.retry_sign_in))
            }
        }
    }
}

@Composable
private fun EmptyBooks(signedIn: Boolean, onAddBook: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
    ) {
        Text(stringResource(R.string.empty_books_title), style = MaterialTheme.typography.titleLarge)
        Text(
            stringResource(if (signedIn) R.string.empty_books_signed_in else R.string.empty_books_signed_out),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.widthIn(max = 580.dp),
        )
        Button(
            enabled = true,
            onClick = onAddBook,
            modifier = Modifier.padding(top = 6.dp).heightIn(min = 48.dp),
        ) {
            Text(stringResource(R.string.choose_book_folder))
        }
    }
}

@Composable
private fun BookCard(sourceLabel: String, book: BookSummary, onOpen: () -> Unit, onForget: () -> Unit, onRetry: () -> Unit, onRename: () -> Unit, onManageManifest: () -> Unit) {
    val chapterCount = russianPluralStringResource(R.plurals.chapter_count, book.chapters.size, book.chapters.size)
    val availability = stringResource(R.string.available_offline)
    val relink = stringResource(R.string.relink_yandex_disk)
    Card(
        onClick = { if (book.recoveryError == null && book.chapters.isNotEmpty()) onOpen() },
        modifier = Modifier.fillMaxWidth().testTag("book-card-${book.bookId}"),
    ) {
        ListItem(
            headlineContent = {
                Text(book.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            supportingContent = {
                Column {
                    Text(
                        book.recoveryError ?: buildString {
                            append("$chapterCount · $availability")
                            if (book.needsRelink) append(" · $relink")
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(sourceLabel, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    book.manifestAction?.let { action ->
                        Text(if (action == ManifestAction.REMOVE_DUPLICATE) "Используется .spine. Старый .pocket-editor.json не используется."
                            else "Устаревшее оглавление .pocket-editor.json",
                            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                        if (book.manifestManagedByEdda) {
                            TextButton(onClick = onManageManifest, modifier = Modifier.testTag("manifest-action-${book.bookId}")) {
                                Text(if (action == ManifestAction.REMOVE_DUPLICATE) "Убрать старое оглавление" else "Обновить до .spine")
                            }
                        } else {
                            Text("Для изменения имени воспользуйтесь Limerick или Edda.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (book.recoveryError != null) {
                        TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
                    } else {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                    }
                    BookOverflow(book.title, onForget, onRename)
                }
            },
            colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
        )
    }
}

@Composable
private fun BookOverflow(title: String, onForget: () -> Unit, onRename: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val description = stringResource(R.string.book_actions, title)
    IconButton(
        onClick = { expanded = true },
        modifier = Modifier.semantics { contentDescription = description },
    ) {
        Icon(Icons.Default.MoreVert, null)
    }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.rename_book)) },
            onClick = { expanded = false; onRename() },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.forget_local_copy)) },
            onClick = { expanded = false; onForget() },
        )
    }
}
