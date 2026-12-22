package kapoue.hestia.domain.model

import java.time.LocalDateTime

/**
 * Saut d'un créneau (« Passer la prochaine fois ») : [jobId] est le programme de reprise posé sur
 * l'appareil, qui réactive l'allumage et l'extinction du planning à [resumeAt] puis se supprime
 * lui-même. D'après upstream 3.0.0 (vérifié par son auteur sur une vraie prise), un programme peut
 * appeler `Schedule.Update` sur d'autres programmes et `Schedule.Delete` sur lui-même.
 */
data class PlanningSkip(val jobId: Int, val resumeAt: LocalDateTime)

/** Un créneau daté d'un planning récurrent : début et fin (le lendemain pour un créneau de nuit). */
data class PlanningSlot(val start: LocalDateTime, val end: LocalDateTime)

/**
 * Prochain créneau d'un planning **récurrent** qui commence strictement après [now] — celui que
 * « Passer la prochaine fois » saute. Null pour un Unique, une présence ou un planning sans jour.
 */
fun Planning.nextSlot(now: LocalDateTime): PlanningSlot? {
    if (once || isPresence || days.isEmpty()) return null
    for (offset in 0..7) {
        val day = now.toLocalDate().plusDays(offset.toLong())
        if (day.dayOfWeek.value % 7 !in days) continue
        val start = day.atTime(startHour, startMinute)
        if (!start.isAfter(now)) continue
        val endDay = if (endMinutes <= startMinutes) day.plusDays(1) else day
        return PlanningSlot(start, endDay.atTime(endHour, endMinute))
    }
    return null
}

/**
 * Peut-on proposer de passer le prochain créneau de ce planning à [now] ?
 *  - planning précis récurrent, actif sur l'appareil, sans saut déjà posé ;
 *  - **pas en cours** : sauter désactive aussi son extinction, et le créneau en cours ne
 *    s'éteindrait plus. Pour celui-là il y a l'interrupteur de la tuile.
 */
fun Planning.canSkipNext(now: LocalDateTime): Boolean =
    !once && !isPresence && enabled && skip == null && onJobId != null && offJobId != null &&
        !isActiveAt(now) && nextSlot(now) != null

/** Instant où le planning reprend après le saut de [slot] : une minute après la fin du créneau. */
fun resumeInstant(slot: PlanningSlot): LocalDateTime = slot.end.plusMinutes(1)

/** Issue de « Passer la prochaine fois » (voir `DeviceRepository.skipNextSlot`). */
sealed interface SkipResult {
    data object Done : SkipResult

    /** Rien à passer : planning en cours, déjà passé, désactivé, ou sans prochain créneau. */
    data object NotApplicable : SkipResult

    /** Le programme de reprise demande un programme libre et l'appareil est plein. */
    data object DeviceFull : SkipResult

    /** Appareil injoignable ou écriture refusée : rien n'a changé. */
    data object Failed : SkipResult
}
