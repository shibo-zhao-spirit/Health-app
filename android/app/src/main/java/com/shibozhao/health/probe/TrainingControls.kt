package com.shibozhao.health.probe

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
fun TrainingSetCard(
    index: Int, set: SetDraft, name: String, reference: String?, enabled: Boolean,
    onChange: (SetDraft) -> Unit, onDelete: () -> Unit, onAdd: () -> Unit, onCopy: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = colors.surface)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("第 ${index + 1} 组", color = colors.primary, style = MaterialTheme.typography.labelLarge)
                Text(name, Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onDelete, enabled = enabled) { Text("删组", color = colors.error) }
            }
            if (reference != null) {
                Text(reference, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SetNumber("重量 kg", set.weightKg, Modifier.weight(1.45f), enabled, KeyboardType.Decimal) {
                    onChange(set.copy(weightKg = it))
                }
                SetNumber("次数", set.reps, Modifier.weight(1f), enabled) {
                    onChange(set.copy(reps = it))
                }
                SetNumber("RIR", set.rir, Modifier.weight(1f), enabled, imeAction = ImeAction.Done) {
                    onChange(set.copy(rir = it))
                }
            }
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(
                    value = set.warmup, enabled = enabled, role = Role.Switch,
                    onValueChange = { onChange(set.copy(warmup = it)) },
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("热身组", Modifier.weight(1f))
                Switch(checked = set.warmup, onCheckedChange = null, enabled = enabled)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onAdd, enabled = enabled,
                    modifier = Modifier.weight(1f).heightIn(min = 50.dp)) { Text("加组") }
                FilledTonalButton(onClick = onCopy, enabled = enabled,
                    modifier = Modifier.weight(1.45f).heightIn(min = 50.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp)) { Text("复制上一组") }
            }
        }
    }
}

@Composable
private fun SetNumber(
    label: String, value: String, modifier: Modifier, enabled: Boolean,
    keyboard: KeyboardType = KeyboardType.Number, imeAction: ImeAction = ImeAction.Next,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value, onValueChange = onChange, modifier = modifier.heightIn(min = 60.dp),
        label = { Text(label, style = MaterialTheme.typography.labelMedium) },
        enabled = enabled, singleLine = true, textStyle = MaterialTheme.typography.titleLarge,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = imeAction),
    )
}

@Composable
fun ExercisePicker(
    type: TrainingType, exercises: List<Exercise>, reference: (Long) -> String?,
    onPick: (Exercise) -> Unit, onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(horizontal = 12.dp).widthIn(max = 600.dp).fillMaxWidth().fillMaxHeight(0.88f),
            shape = MaterialTheme.shapes.extraLarge,
        ) {
            ExercisePickerContent(type, exercises, reference, onPick, onDismiss)
        }
    }
}

@Composable
private fun ExercisePickerContent(
    type: TrainingType, exercises: List<Exercise>, reference: (Long) -> String?,
    onPick: (Exercise) -> Unit, onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(top = 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("选择动作", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = onDismiss) { Text("取消") }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (part in type.parts) {
                val group = exercises.filter { it.bodyPart == part }
                val title = when (part) {
                    "legs" -> "腿部"
                    "abs" -> "腹部"
                    else -> type.label
                }
                item(key = part) {
                    Text("$title · ${group.size} 个动作", Modifier.padding(vertical = 6.dp),
                        style = MaterialTheme.typography.titleMedium, color = colors.primary)
                }
                items(group, key = { it.id }) { exercise ->
                    Surface(onClick = { onPick(exercise) }, modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium, color = colors.surface) {
                        Row(Modifier.heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(exercise.name, style = MaterialTheme.typography.titleMedium)
                                reference(exercise.id)?.let {
                                    Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                                }
                            }
                            Text("添加", Modifier.padding(start = 8.dp), color = colors.primary)
                        }
                    }
                }
            }
        }
    }
}
