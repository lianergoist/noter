package dk.rpix.noter.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dk.rpix.noter.NoterApp
import dk.rpix.noter.R
import dk.rpix.noter.core.CollectionInfo
import dk.rpix.noter.core.CollectionSwitch
import dk.rpix.noter.core.Markdown
import dk.rpix.noter.core.Note
import dk.rpix.noter.core.search
import dk.rpix.noter.data.FileImport
import dk.rpix.noter.data.SyncError
import dk.rpix.noter.data.SyncState
import dk.rpix.noter.sync.SwitchOutcome
import java.util.Date
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ListState(val total: Int, val items: List<Note>)

data class StatusState(
    val running: Boolean = false,
    val configured: Boolean = true,
    val sync: SyncState = SyncState(null, null),
)

class NoteListViewModel(private val app: NoterApp) : ViewModel() {
    val query = MutableStateFlow("")

    val notes: StateFlow<ListState?> = combine(app.store.observeVisible(), query) { all, q ->
        ListState(all.size, all.search(q))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val status: StateFlow<StatusState> = combine(
        app.syncManager.running, app.settings.url, app.settings.hasPassword, app.settings.syncState,
    ) { running, url, hasPassword, sync ->
        StatusState(running, url.isNotBlank() && hasPassword, sync)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), StatusState())

    val conflicts = app.syncManager.conflicts

    fun refresh() {
        viewModelScope.launch { app.syncManager.syncNow() }
    }

    /** Vælgeren i topbjælken: de gemte samlinger og den, adressen peger på. */
    val collections: StateFlow<CollectionSwitch.Menu> = combine(app.settings.collections, app.settings.url) { found, url ->
        CollectionSwitch.menu(found, url)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CollectionSwitch.Menu(emptyList(), null))

    /** Besked efter et skift (strengressource + evt. navn), vist som snackbar. */
    private val _messages = MutableSharedFlow<Notice>(extraBufferCapacity = 4)
    val messages: SharedFlow<Notice> = _messages

    /** Navnet i dialogen "Ny noter-samling"; null = dialogen er lukket. */
    var newCollectionName by mutableStateOf<String?>(null)
        private set

    init {
        refreshCollections()
    }

    /** Hent samlingerne igen (ved start og når menuen åbnes); offline beholdes de gemte. */
    fun refreshCollections() {
        viewModelScope.launch { app.syncManager.refreshCollections() }
    }

    fun switchTo(c: CollectionInfo) {
        if (c == collections.value.current) return
        // appScope: skiftet skal gøres færdigt, selvom skærmen lukkes
        app.appScope.launch { report(app.syncManager.switchTo(c.path, c.name)) }
    }

    fun askCollectionName() {
        newCollectionName = app.getString(R.string.notes)
    }

    fun cancelNewCollection() {
        newCollectionName = null
    }

    fun createCollection(name: String) {
        if (name.isBlank()) return
        newCollectionName = null
        app.appScope.launch { report(app.syncManager.createAndSwitch(name)) }
    }

    private fun report(outcome: SwitchOutcome) {
        val notice = when (outcome) {
            is SwitchOutcome.Ok -> if (outcome.created) Notice(R.string.collection_created, outcome.name, error = false) else null
            is SwitchOutcome.NameTaken -> Notice(R.string.collection_name_taken, outcome.name)
            SwitchOutcome.Unsent -> Notice(R.string.switch_unsent)
            is SwitchOutcome.Failed -> Notice(R.string.switch_failed)
        }
        notice?.let { _messages.tryEmit(it) }
    }
}

fun noterApp(context: android.content.Context) = context.applicationContext as NoterApp

/**
 * Åbn fil med ACTION_GET_CONTENT (ikke OPEN_DOCUMENT), så filvælgeren også viser andre apps under
 * "Gennemse filer i andre apps". Filen læses én gang, så der er ikke brug for varig adgang.
 * Typen er text/*, så kun apps, der kan levere tekst, vises (med */* kom også billedapps med).
 * Androids filvælger bruger EXTRA_MIME_TYPES: .md har ofte typen application/octet-stream,
 * og om det er tekst, afgøres ved indlæsningen.
 */
private class OpenTextFile : ActivityResultContracts.GetContent() {
    override fun createIntent(context: android.content.Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/*", "application/octet-stream"))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NoteListScreen(onOpen: (String) -> Unit, onNew: () -> Unit, onSettings: () -> Unit) {
    val app = noterApp(LocalContext.current)
    val vm: NoteListViewModel = viewModel(factory = viewModelFactory { initializer { NoteListViewModel(app) } })
    val list by vm.notes.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val query by vm.query.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    ConflictMessages(vm.conflicts, snackbar)
    val menu by vm.collections.collectAsStateWithLifecycle()
    LaunchedEffect(vm) {
        vm.messages.collect { n ->
            snackbar.showMessage(if (n.arg != null) app.getString(n.res, n.arg) else app.getString(n.res))
        }
    }
    val scope = rememberCoroutineScope()
    val openFile = rememberLauncherForActivityResult(OpenTextFile()) { uri ->
        if (uri != null) scope.launch {
            val note = FileImport.fromUri(app, uri)
            if (note != null) onOpen(note.uid) else snackbar.showMessage(app.getString(R.string.file_open_failed))
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    CollectionTitle(
                        menu = menu,
                        enabled = status.configured,
                        onOpen = vm::refreshCollections,
                        onChoose = vm::switchTo,
                        onNew = vm::askCollectionName,
                    )
                },
                actions = {
                    IconButton(onClick = { openFile.launch("text/*") }) {
                        Icon(painterResource(R.drawable.ic_file_open), contentDescription = stringResource(R.string.open_file))
                    }
                    IconButton(onClick = onSettings) {
                        Icon(painterResource(R.drawable.ic_settings), contentDescription = stringResource(R.string.settings))
                    }
                },
            )
        },
        floatingActionButton = { NewNoteButton(onNew) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            OutlinedTextField(
                value = query,
                onValueChange = { vm.query.value = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                placeholder = { Text(stringResource(R.string.search_notes)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { vm.query.value = "" }) {
                            Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.clear_search))
                        }
                    }
                },
                singleLine = true,
                shape = MaterialTheme.shapes.extraLarge,
            )
            StatusLine(status, onLogin = onSettings)
            PullToRefreshBox(
                isRefreshing = status.running,
                onRefresh = vm::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                val l = list
                when {
                    l == null -> Unit
                    // Tom, mens en samling hentes (fx lige efter et skift): ingen "Ingen noter endnu"
                    l.total == 0 && status.running -> EmptyText("")
                    l.items.isEmpty() -> EmptyText(
                        stringResource(if (l.total == 0) R.string.empty_notes else R.string.empty_search),
                    )
                    else -> NoteList(l.items, onOpen)
                }
            }
        }
    }
    vm.newCollectionName?.let { initial ->
        NewCollectionDialog(initial, onCreate = vm::createCollection, onDismiss = vm::cancelNewCollection)
    }
}

/**
 * Titlen i topbjælken er den aktuelle samlings navn med en pil; et tryk viser samlingerne og
 * "Ny samling…" (som i WebNotes). Uden konto står der bare "Noter".
 */
@Composable
private fun CollectionTitle(
    menu: CollectionSwitch.Menu,
    enabled: Boolean,
    onOpen: () -> Unit,
    onChoose: (CollectionInfo) -> Unit,
    onNew: () -> Unit,
) {
    val title = menu.title ?: stringResource(R.string.notes)
    if (!enabled) {
        Text(title, style = NoteType.appTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        return
    }
    var open by remember { mutableStateOf(false) }
    val choose = stringResource(R.string.choose_collection)
    Box {
        Row(
            Modifier
                .clickable(role = Role.Button, onClickLabel = choose) { open = true; onOpen() }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                modifier = Modifier.weight(1f, fill = false),
                style = NoteType.appTitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(painterResource(R.drawable.ic_arrow_drop_down), contentDescription = choose)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (c in menu.items) {
                val current = c == menu.current
                DropdownMenuItem(
                    text = { Text(c.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = { open = false; onChoose(c) },
                    leadingIcon = {
                        // Pladsen holdes også uden flueben, så navnene står på linje
                        Icon(
                            painterResource(R.drawable.ic_check),
                            contentDescription = null,
                            tint = if (current) MaterialTheme.colorScheme.primary else Color.Transparent,
                        )
                    },
                    modifier = Modifier.semantics { selected = current },
                )
            }
            if (menu.items.isNotEmpty()) HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.new_collection_option)) },
                onClick = { open = false; onNew() },
                leadingIcon = { Icon(painterResource(R.drawable.ic_add), contentDescription = null) },
            )
        }
    }
}

@Composable
fun NewNoteButton(onClick: () -> Unit) {
    val newNote = stringResource(R.string.new_note)
    ExtendedFloatingActionButton(
        onClick = onClick,
        // Etiketten når ikke frem til TalkBack af sig selv (knappen var navnløs), så sæt den eksplicit.
        // Se NewNoteButtonTest.
        modifier = Modifier.clearAndSetSemantics {
            contentDescription = newNote
            role = Role.Button
            onClick { onClick(); true }
        },
        icon = { Icon(painterResource(R.drawable.ic_add), contentDescription = null) },
        text = { Text(newNote) },
    )
}

@Composable
private fun StatusLine(s: StatusState, onLogin: () -> Unit) {
    val error = when {
        !s.configured -> SyncError.NotConfigured
        else -> s.sync.error
    }
    val text = when {
        s.running -> stringResource(R.string.syncing)
        error != null -> syncErrorText(error)
        s.sync.lastSuccess != null -> {
            val t = Date(s.sync.lastSuccess)
            val now = Date()
            val label = if (DateLabels.dayDiff(t, now) <= 0) DateLabels.shortTime(t, now) else DateLabels.fullTime(t)
            stringResource(R.string.sync_last, label)
        }
        else -> stringResource(R.string.sync_never)
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = if (error != null && !s.running) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!s.running && (error == SyncError.Auth || error == SyncError.NotConfigured)) {
            TextButton(onClick = onLogin) { Text(stringResource(R.string.log_in)) }
        }
        // Tilladelsen bedes der om i indstillingerne, når man trykker Gem
        if (!s.running && error == SyncError.LocalNetwork) {
            TextButton(onClick = onLogin) { Text(stringResource(R.string.settings)) }
        }
    }
}

@Composable
fun syncErrorText(e: SyncError): String = when (e) {
    SyncError.Network -> stringResource(R.string.sync_offline)
    SyncError.Certificate -> stringResource(R.string.sync_certificate)
    SyncError.LocalNetwork -> stringResource(R.string.sync_local_network)
    SyncError.Auth -> stringResource(R.string.sync_auth)
    SyncError.NotConfigured -> stringResource(R.string.sync_not_configured)
    is SyncError.Server -> stringResource(R.string.sync_server_error, e.status)
    is SyncError.Other -> stringResource(R.string.sync_other_error, e.message)
}

@Composable
private fun EmptyText(text: String) {
    // LazyColumn, så træk-for-at-opdatere også virker på en tom liste
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Text(
                text,
                modifier = Modifier.padding(32.dp),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun NoteList(items: List<Note>, onOpen: (String) -> Unit) {
    val now = remember(items) { Date() }
    val grouped = remember(items) {
        items.map { it to DateLabels.parseStamp(it.modified) }
            .groupBy { (_, t) -> DateLabels.groupOf(t, now) }
            .entries
            .sortedBy { (g, _) -> if (g == DateGroup.NoDate) 1 else 0 } // "Uden dato" til sidst
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
        for ((group, notes) in grouped) {
            item(key = "group:$group") { GroupHeader(group) }
            items(notes, key = { it.first.uid }) { (n, t) -> NoteRow(n, t, now, onOpen) }
        }
    }
}

@Composable
private fun GroupHeader(g: DateGroup) {
    val label = when (g) {
        DateGroup.Today -> stringResource(R.string.group_today)
        DateGroup.Yesterday -> stringResource(R.string.group_yesterday)
        DateGroup.Last7Days -> stringResource(R.string.group_last_7_days)
        DateGroup.NoDate -> stringResource(R.string.group_no_date)
        is DateGroup.Month -> DateLabels.monthLabel(g).replaceFirstChar { it.uppercase() }
    }
    Text(
        label,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun NoteRow(n: Note, t: Date?, now: Date, onOpen: (String) -> Unit) {
    Column(
        Modifier.fillMaxWidth().clickable { onOpen(n.uid) }.padding(horizontal = 20.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                n.title.ifEmpty { stringResource(R.string.untitled) },
                modifier = Modifier.weight(1f),
                style = if (n.title.isEmpty()) NoteType.untitled else NoteType.listTitle,
                color = if (n.title.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (t != null) {
                Spacer(Modifier.width(12.dp))
                Text(
                    DateLabels.shortTime(t, now),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        val first = n.body.lineSequence().map { Markdown.plain(it).trim() }.firstOrNull { it.isNotEmpty() }
        if (first != null) {
            Text(
                first,
                style = NoteType.snippet,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val meta = listOfNotNull(
            n.tags.takeIf { it.isNotEmpty() }?.joinToString(", "),
            if (n.dirty) stringResource(R.string.unsent) else null,
        )
        if (meta.isNotEmpty()) {
            Text(
                meta.joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.tertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.outlineVariant)
}
