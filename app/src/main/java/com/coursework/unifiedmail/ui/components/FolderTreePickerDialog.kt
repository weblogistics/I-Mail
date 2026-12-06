package com.coursework.unifiedmail.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.coursework.unifiedmail.data.local.FolderEntity
import com.coursework.unifiedmail.domain.folders.FolderTree

/**
 * Single-choice folder picker for an account's special-folder settings (Sent/Trash/Archive/Spam).
 * Replaces a flat RadioOptionDialog that couldn't scroll — folders past the first screenful were
 * unreachable — and that showed bare display names, so two "Sent" folders under different parents
 * were indistinguishable. Shows the real hierarchy instead (FolderTree.build), expandable per
 * node, opening with the current selection's ancestors expanded and scrolled into view.
 *
 * The first row is "Auto-detect" ([selectedFullName] == null), captioned with the folder
 * auto-detect currently resolves to ([autoDetected]) so it's never a guess either.
 */
@Composable
fun FolderTreePickerDialog(
    title: String,
    folders: List<FolderEntity>,
    selectedFullName: String?,
    autoDetected: FolderEntity?,
    onDismiss: () -> Unit,
    onSelect: (fullName: String?) -> Unit,
    extraContent: (@Composable () -> Unit)? = null,
) {
    val tree = remember(folders) { FolderTree.build(folders) }
    var collapsed by remember(folders) {
        mutableStateOf(FolderTree.initiallyCollapsed(folders, listOfNotNull(selectedFullName ?: autoDetected?.fullName)))
    }
    val visible = FolderTree.flattenVisible(tree, collapsed)
    val listState = rememberLazyListState()

    // Bring the current selection into view once on open — the whole reason this is a tree is so
    // the user can see exactly which folder is selected. Index + 1 skips the Auto-detect row.
    LaunchedEffect(Unit) {
        val index = selectedFullName?.let { name -> visible.indexOfFirst { it.folder.fullName == name } } ?: -1
        if (index > 0) listState.scrollToItem(index + 1)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(state = listState, modifier = Modifier.heightIn(max = 440.dp)) {
                item(key = "auto") {
                    ListItem(
                        modifier = Modifier.fillMaxWidth().clickable { onSelect(null) },
                        leadingContent = { RadioButton(selected = selectedFullName == null, onClick = null) },
                        headlineContent = { Text("Auto-detect") },
                        supportingContent = {
                            Text(
                                autoDetected?.let { "Currently: ${FolderTree.pathLabel(it, folders)}" } ?: "No matching folder found",
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
                item(key = "divider") { HorizontalDivider() }
                if (visible.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            "No folders synced yet for this account — refresh its folder list, then try again.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
                items(visible, key = { "folder-${it.folder.id}" }) { node ->
                    val fullName = node.folder.fullName
                    val hasChildren = node.children.isNotEmpty()
                    val isCollapsed = fullName in collapsed
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(fullName) }
                            .padding(start = (node.depth * INDENT_DP).dp, end = 8.dp),
                    ) {
                        if (hasChildren) {
                            IconButton(onClick = { collapsed = if (isCollapsed) collapsed - fullName else collapsed + fullName }) {
                                Icon(
                                    imageVector = if (isCollapsed) Icons.Filled.ChevronRight else Icons.Filled.ExpandMore,
                                    contentDescription = if (isCollapsed) "Expand ${node.folder.displayName}" else "Collapse ${node.folder.displayName}",
                                )
                            }
                        } else {
                            Spacer(Modifier.size(48.dp))
                        }
                        RadioButton(selected = fullName == selectedFullName, onClick = null)
                        Text(
                            text = node.folder.displayName,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp),
                        )
                    }
                }
                extraContent?.let { content ->
                    item(key = "extra-divider") { HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp)) }
                    item(key = "extra") { content() }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

private const val INDENT_DP = 20
