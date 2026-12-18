package net.polis.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.polis.core.Pages
import net.polis.core.Perm

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebateScreen(ui: Ui, orgId: String, debateId: String) {
    val org = ui.st.orgs[orgId]
    val d = org?.debates?.firstOrNull { it.id == debateId }
    val listState = rememberLazyListState()
    LaunchedEffect(d?.posts?.size) { if ((d?.posts?.size ?: 0) > 0) listState.animateScrollToItem(d!!.posts.size) }
    OrgTheme(org) {
        PolisScaffold(
            ui,
            topBar = {
                BackTopBar(
                    onBack = { ui.nav.back() },
                    title = { Text(d?.title ?: "…", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    actions = {
                        if (d != null) PageAction(ui, PageOwner.Org(orgId, Pages.debate(debateId)))
                        if (d != null && org != null && !d.closed && (d.author == ui.me || org.can(ui.me, Perm.MODERATE))) {
                            TextButton(onClick = { ui.act { ui.node.closeDebate(orgId, debateId) } }) { Text("Cerrar mesa") }
                        }
                    },
                )
            },
        ) { pad ->
            if (org == null || d == null) {
                Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) { Text("Mesa no disponible") }
                return@PolisScaffold
            }
            Column(Modifier.padding(pad).fillMaxSize().imePadding()) {
                LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        Column {
                            if (d.description.isNotBlank()) Text(d.description, style = MaterialTheme.typography.bodyMedium)
                            Text("Abierta por @${d.authorHandle} · ${ui.platform.formatTime(d.time)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    items(d.posts, key = { it.id }) { p -> MessageBubble(ui, p.authorHandle, p.text, p.files, p.time, p.author == ui.me) }
                }
                if (d.closed) {
                    Text("Mesa cerrada", Modifier.fillMaxWidth().padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (org.can(ui.me, Perm.POST)) {
                    Composer(ui, "Tu intervención") { text, files -> ui.node.post(orgId, debateId, text, files) }
                } else {
                    Text("Tu cargo no permite intervenir en los debates", Modifier.fillMaxWidth().padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
