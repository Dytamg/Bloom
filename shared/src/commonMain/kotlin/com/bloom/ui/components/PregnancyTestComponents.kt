package com.bloom.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.bloom.db.CycleQueries
import com.bloom.db.PregnancyTest
import com.bloom.ui.LocalAppColors
import com.bloom.utils.AppStrings
import com.bloom.utils.formatDateByRegion
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus

internal val PregnancyTestIndicatorColor = Color(0xFF7E57C2)
private val CanonicalPregnancyResults = listOf("Negative", "Positive", "Invalid/Wrong")

/**
 * Inserts or updates a [PregnancyTest] inside a single database transaction.
 * If editing an existing record whose date changed, deletes the old row first.
 */
fun saveOrUpdatePregnancyTest(
    queries: CycleQueries,
    existingTest: PregnancyTest?,
    newDate: String,
    newResult: String
) {
    queries.transaction {
        if (existingTest != null && existingTest.date != newDate) {
            queries.deletePregnancyTest(existingTest.id)
        }
        queries.insertPregnancyTest(newDate, newResult)
    }
}

private fun normalizeCanonicalResult(rawResult: String): String {
    return when {
        rawResult.equals("Positive", ignoreCase = true) -> "Positive"
        rawResult.equals("Negative", ignoreCase = true) -> "Negative"
        else -> "Invalid/Wrong"
    }
}

private fun pregnancyTestResultDisplay(
    rawResult: String,
    strings: AppStrings
): Pair<String, Color> {
    return when (normalizeCanonicalResult(rawResult)) {
        "Positive" -> strings.get("pregnancy_result_positive") to Color(0xFFD32F2F)
        "Negative" -> strings.get("pregnancy_result_negative") to Color(0xFF388E3C)
        else -> strings.get("pregnancy_result_invalid") to Color(0xFF5C5C5C)
    }
}

/**
 * Displays a logged [PregnancyTest] card with localized result styling and optional edit/delete actions.
 */
@Composable
fun PregnancyTestItemCard(
    test: PregnancyTest,
    isPartner: Boolean,
    strings: AppStrings = AppStrings,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val (resultLabel, resultColor) = pregnancyTestResultDisplay(test.result, strings)
    val appColors = LocalAppColors.current
    val accentColor = appColors.primaryAccent
    val cardModifier = modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(12.dp))
        .let { base -> if (!isPartner) base.clickable(onClick = onEdit) else base }

    Card(
        modifier = cardModifier,
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        border = BorderStroke(1.dp, Color.LightGray.copy(alpha = 0.5f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(PregnancyTestIndicatorColor)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = strings.get("pregnancy_test_label"),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = PregnancyTestIndicatorColor
                )
                Text(
                    text = formatDateByRegion(test.date),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                )
                Text(
                    text = resultLabel,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                    color = resultColor
                )
            }
            if (!isPartner) {
                IconButton(
                    onClick = onEdit,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = strings.get("edit_pregnancy_test_title"),
                        tint = accentColor,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = strings.get("delete"),
                        tint = appColors.textSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

/**
 * Dialog for creating or editing a pregnancy test with a date stepper and canonical result selection.
 */
@Composable
fun PregnancyTestFormDialog(
    initialDate: LocalDate,
    initialResult: String,
    isEditing: Boolean,
    strings: AppStrings = AppStrings,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    val appColors = LocalAppColors.current
    val accentColor = appColors.primaryAccent
    var selectedDate by remember(initialDate) { mutableStateOf(initialDate) }
    var selectedResult by remember(initialResult) { mutableStateOf(normalizeCanonicalResult(initialResult)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = appColors.surface,
        title = {
            Text(
                text = strings.get(
                    if (isEditing) "edit_pregnancy_test_title" else "log_pregnancy_test"
                )
            )
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { selectedDate = selectedDate.minus(1, DateTimeUnit.DAY) },
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ChevronLeft,
                            contentDescription = "Previous day",
                            tint = accentColor
                        )
                    }
                    Text(
                        text = formatDateByRegion(selectedDate.toString()),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = accentColor
                    )
                    IconButton(
                        onClick = { selectedDate = selectedDate.plus(1, DateTimeUnit.DAY) },
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ChevronRight,
                            contentDescription = "Next day",
                            tint = accentColor
                        )
                    }
                }
                HorizontalDivider(color = Color.LightGray.copy(alpha = 0.3f))
                Spacer(Modifier.height(12.dp))
                CanonicalPregnancyResults.forEach { canonical ->
                    val (label, _) = pregnancyTestResultDisplay(canonical, strings)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { selectedResult = canonical }
                            .padding(horizontal = 4.dp)
                    ) {
                        RadioButton(
                            selected = selectedResult == canonical,
                            onClick = { selectedResult = canonical },
                            colors = RadioButtonDefaults.colors(selectedColor = accentColor)
                        )
                        Text(label, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(selectedDate.toString(), selectedResult) },
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(strings.get("save"), color = accentColor)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(strings.get("cancel"), color = LocalAppColors.current.textSecondary)
            }
        }
    )
}

/**
 * Confirmation dialog before permanently deleting a pregnancy test entry.
 */
@Composable
fun PregnancyTestDeleteConfirmDialog(
    testDate: String,
    strings: AppStrings = AppStrings,
    onDismiss: () -> Unit,
    onConfirmDelete: () -> Unit
) {
    val formattedDate = formatDateByRegion(testDate)
    val bodyText = strings.get("delete_pregnancy_test_body")
        .replace("%s", formattedDate)
        .replace("{0}", formattedDate)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = LocalAppColors.current.surface,
        title = { Text(strings.get("delete_pregnancy_test_title")) },
        text = { Text(bodyText) },
        confirmButton = {
            TextButton(
                onClick = onConfirmDelete,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(strings.get("delete"), color = Color(0xFFD32F2F))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(strings.get("cancel"), color = LocalAppColors.current.textSecondary)
            }
        }
    )
}
