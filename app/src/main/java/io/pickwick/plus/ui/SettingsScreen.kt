package io.pickwick.plus.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.pickwick.plus.data.AiModel
import io.pickwick.plus.data.AiSettings
import io.pickwick.plus.data.ModelCatalog

/**
 * App-wide settings, a full-screen destination opened from the board menu.
 * Built as a stack of sections ([SettingsSection]) so a future setting is a
 * new block here, not a new dialog somewhere.
 */
@Composable
fun SettingsScreen(
    state: SettingsState,
    onApiKeyChange: (String) -> Unit,
    onModelChange: (String) -> Unit,
    onRefreshModels: () -> Unit,
    onBack: () -> Unit
) {
    var pickingModel by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Default.ArrowBack, contentDescription = "Back")
            }
            Text(
                "Settings",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection(
                title = "AI · Music Discover",
                description = "Discover sends a list's song titles to an AI model through " +
                    "OpenRouter, which reads the taste and suggests similar music. " +
                    "Get a key at openrouter.ai/keys."
            ) {
                ApiKeyField(state.apiKey, onApiKeyChange)
                Spacer(Modifier.size(4.dp))
                ModelRow(state, onClick = { pickingModel = true })
            }
        }
    }
    if (pickingModel) {
        ModelPicker(
            state = state,
            onPick = { id ->
                onModelChange(id)
                pickingModel = false
            },
            onRefresh = onRefreshModels,
            onDismiss = { pickingModel = false }
        )
    }
}

/** A titled group of settings. */
@Composable
private fun SettingsSection(
    title: String,
    description: String? = null,
    content: @Composable () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold
        )
        description?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 12.dp)
            )
        }
        content()
    }
    HorizontalDivider(Modifier.padding(top = 8.dp))
}

@Composable
private fun ApiKeyField(apiKey: String, onChange: (String) -> Unit) {
    var reveal by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(
        value = apiKey,
        onValueChange = onChange,
        label = { Text("OpenRouter API key") },
        placeholder = { Text("sk-or-…") },
        singleLine = true,
        visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "Hide" else "Show") }
        },
        supportingText = {
            Text(if (apiKey.isBlank()) "Not set — Discover is off" else "Saved on this device only")
        },
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun ModelRow(state: SettingsState, onClick: () -> Unit) {
    val current = state.models.firstOrNull { it.id == state.model }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("Model", style = MaterialTheme.typography.bodyLarge)
            Text(
                current?.let {
                    "${ModelCatalog.PROVIDERS[it.provider] ?: it.provider} ${it.name} · " +
                        ModelCatalog.formatRunCost(it.runCostUsd)
                } ?: state.model,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Icon(Icons.Default.KeyboardArrowRight, contentDescription = null)
    }
}

/**
 * The model list: OpenRouter's major providers, newest first, filterable,
 * with a custom-id escape hatch for anything the list leaves out.
 */
@Composable
private fun ModelPicker(
    state: SettingsState,
    onPick: (String) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    var filter by rememberSaveable { mutableStateOf("") }
    // Prefilled with the current model when it isn't one of the listed ones.
    var custom by rememberSaveable {
        mutableStateOf(state.model.takeIf { id -> state.models.none { it.id == id } }.orEmpty())
    }
    val shown = remember(state.models, filter) {
        val q = filter.trim().lowercase()
        if (q.isEmpty()) state.models
        else state.models.filter {
            q in it.name.lowercase() || q in it.id.lowercase() ||
                q in (ModelCatalog.PROVIDERS[it.provider] ?: "").lowercase()
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close")
                    }
                    Text(
                        "Choose model",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    if (state.modelsLoading) {
                        CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
                    } else {
                        IconButton(onClick = onRefresh) {
                            Icon(Icons.Default.Refresh, contentDescription = "Reload model list")
                        }
                    }
                }
                OutlinedTextField(
                    value = filter,
                    onValueChange = { filter = it },
                    placeholder = { Text("Filter models") },
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                )
                state.modelsError?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }
                LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 8.dp)) {
                    if (state.models.isEmpty() && state.modelsLoading) {
                        item { Text("Loading models…", Modifier.padding(16.dp)) }
                    }
                    shown.groupBy { it.provider }.forEach { (provider, models) ->
                        item(key = "h:$provider") {
                            Text(
                                ModelCatalog.PROVIDERS[provider] ?: provider,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 2.dp)
                            )
                        }
                        items(models, key = { it.id }) { model ->
                            ModelOption(model, selected = model.id == state.model, onClick = { onPick(model.id) })
                        }
                    }
                }
                HorizontalDivider()
                // Anything on OpenRouter that supports structured output works,
                // listed or not.
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = custom,
                        onValueChange = { custom = it },
                        label = { Text("Custom model ID") },
                        placeholder = { Text("provider/model") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = {
                            if (custom.isNotBlank()) onPick(custom.trim())
                        }),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { onPick(custom.trim()) }, enabled = custom.isNotBlank()) {
                        Text("Use")
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelOption(model: AiModel, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(Modifier.weight(1f).padding(start = 4.dp), verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    model.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (model.id == AiSettings.DEFAULT_MODEL) {
                    Text(
                        "default",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 6.dp)
                    )
                }
            }
            Text(
                "${model.id} · ${ModelCatalog.formatRunCost(model.runCostUsd)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
