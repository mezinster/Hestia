package kapoue.hestia.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kapoue.hestia.R
import kapoue.hestia.domain.model.PlanningWeek
import kapoue.hestia.domain.model.WeekSwitchEffects
import kapoue.hestia.core.util.formatTimeRange

// Semaine A / B : choix de la semaine en cours et confirmation, partagés par l'écran Configurer
// et la feuille rapide du Tableau.

@StringRes
internal fun weekLabel(week: PlanningWeek): Int = if (week == PlanningWeek.A) R.string.planning_week_a else R.string.planning_week_b

/**
 * Choix de la semaine en cours du canal. Le libellé dit toujours laquelle est en cours (jamais la
 * seule couleur de la puce) ; pendant une bascule les puces sont grisées et le texte le dit.
 */
@Composable
internal fun WeekSelector(current: PlanningWeek, switching: Boolean, onSelect: (PlanningWeek) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = if (switching) {
                stringResource(R.string.planning_week_switching)
            } else {
                stringResource(R.string.planning_week_in_use, stringResource(weekLabel(current)))
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PlanningWeek.entries.forEach { week ->
                FilterChip(
                    selected = week == current,
                    enabled = !switching,
                    onClick = { if (week != current) onSelect(week) },
                    label = { Text(stringResource(weekLabel(week))) },
                )
            }
        }
    }
}

/** Confirmation d'une bascule de semaine qui allume ou éteint la prise tout de suite. */
@Composable
internal fun WeekSwitchConfirmDialog(
    target: PlanningWeek,
    effects: WeekSwitchEffects,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.planning_week_switch_title, stringResource(weekLabel(target)))) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                effects.stops?.let {
                    Text(stringResource(R.string.planning_week_switch_stops, formatTimeRange(it.startHour, it.startMinute, it.endHour, it.endMinute)))
                }
                effects.starts?.let {
                    Text(stringResource(R.string.planning_week_switch_starts, formatTimeRange(it.startHour, it.startMinute, it.endHour, it.endMinute)))
                }
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.planning_week_switch_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
