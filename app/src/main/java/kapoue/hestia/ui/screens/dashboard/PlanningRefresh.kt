package kapoue.hestia.ui.screens.dashboard

import kapoue.hestia.data.local.entity.Device
import kapoue.hestia.domain.model.Planning
import kapoue.hestia.domain.model.isActiveAt
import java.time.LocalDateTime

/** Intervalle minimal entre deux relectures des plannings d'un canal pendant le relevé périodique. */
internal const val PLANNINGS_RELOAD_MS = 30_000L

/**
 * Canaux dont relire les plannings à ce relevé, **groupés par appareil physique** (même adresse).
 *
 * Jusqu'au 2026-12-22 le Tableau relisait les plannings de chaque canal **deux fois** toutes les
 * 5 s (une fois pour la liste, une fois pour en déduire la présence), tous les canaux d'un bloc
 * en même temps : programmes, script de présence et un script de coupure par planning à seuil, en
 * rafale sur un petit appareil. Désormais :
 *  - au plus une lecture par canal toutes les [PLANNINGS_RELOAD_MS] (les plannings ne changent que
 *    par une action dans l'appli, qui invalide ce délai) ; « en cours » reste recalculé à chaque
 *    relevé, à partir de la liste gardée ;
 *  - rien pour un canal qui ne répond pas en local à ce relevé ([locallyOnline] faux : hors ligne,
 *    ou vu par le repli Cloud qui ne sait pas lire les plannings) — sa liste précédente est gardée ;
 *  - les canaux d'un même groupe sont à lire l'un après l'autre, les groupes en parallèle.
 */
internal fun planningReadGroups(
    devices: List<Device>,
    loadedAt: Map<Long, Long>,
    nowMs: Long,
    locallyOnline: (Device) -> Boolean,
): List<List<Device>> = devices
    .filter { locallyOnline(it) && isPlanningReadDue(loadedAt[it.id], nowMs) }
    .groupBy { it.ipAddress }
    .values.toList()

/** Vrai au premier relevé, puis au plus une fois par [PLANNINGS_RELOAD_MS]. */
internal fun isPlanningReadDue(lastLoadMs: Long?, nowMs: Long): Boolean =
    lastLoadMs == null || nowMs - lastLoadMs >= PLANNINGS_RELOAD_MS

/** Simulation de présence en cours à [now] parmi [plannings] (déjà lus sur l'appareil), ou null. */
internal fun activePresence(plannings: List<Planning>, now: LocalDateTime): PresenceInfo? {
    val active = plannings.firstOrNull { it.isPresence && it.isActiveAt(now) } ?: return null
    return PresenceInfo(active.startHour, active.startMinute, active.endHour, active.endMinute)
}
