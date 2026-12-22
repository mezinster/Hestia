package kapoue.hestia.domain.model

/**
 * Semaine d'un planning précis récurrent : « A », « B », ou aucune (`null` = toutes les semaines).
 *
 * Cas d'usage : des horaires qui alternent d'une semaine à l'autre (travail posté, garde alternée).
 * Une seule semaine est active à la fois sur un canal, **choisie à la main** — jamais d'alternance
 * automatique, qui demanderait une tâche de fond. Les programmes de l'autre semaine restent sur
 * l'appareil, désactivés : la prise ne joue que la semaine choisie, téléphone éteint ou non.
 * Jamais pour un Unique (une date précise) ni pour une simulation de présence.
 */
enum class PlanningWeek {
    A, B;

    val other: PlanningWeek get() = if (this == A) B else A
}

/**
 * Vrai si deux plannings ne sont jamais actifs en même temps du seul fait de leurs semaines : l'un
 * en A, l'autre en B. Ils peuvent alors se chevaucher. « Toutes les semaines » croise les deux.
 */
fun neverSameWeek(a: PlanningWeek?, b: PlanningWeek?): Boolean = a != null && b != null && a != b

/**
 * Vrai si ce planning est désactivé **parce que sa semaine n'est pas celle en cours** : état
 * normal, à dire comme tel, à distinguer d'un planning coupé à la main depuis l'interface web de
 * l'appareil ([Planning.enabled] faux sans cette raison).
 */
fun Planning.isOffWeek(currentWeek: PlanningWeek?): Boolean =
    week != null && currentWeek != null && week != currentWeek

/**
 * Les programmes d'un planning doivent-ils être actifs sur l'appareil après écriture ?
 *  - planning de l'autre semaine : jamais ;
 *  - planning gardant sa semaine (ou restant « toutes les semaines ») : il garde son état, pour
 *    qu'un planning coupé depuis l'interface web de l'appareil le reste quand Hestia le réécrit ;
 *  - planning qui change de semaine pour rejoindre celle en cours, ou tout nouveau planning : actif.
 * [previous] : le planning réécrit, `null` pour une création.
 */
fun jobsEnabledAfterWrite(newWeek: PlanningWeek?, currentWeek: PlanningWeek?, previous: Planning?): Boolean = when {
    newWeek != null && currentWeek != null && newWeek != currentWeek -> false
    previous != null && previous.week == newWeek -> previous.enabled
    else -> true
}

/**
 * Plannings d'un canal tels que relus sur l'appareil, avec ce qui les entoure.
 * [currentWeek] : semaine en cours, non nulle seulement si le canal a au moins un planning A ou B —
 * c'est ce qui fait apparaître le choix de la semaine. [freeJobs] : programmes encore libres sur
 * l'**appareil**, tous canaux confondus (20 au plus par appareil Shelly, partagés par les sorties
 * d'un bloc).
 */
data class PlanningState(
    val plannings: List<Planning>,
    val currentWeek: PlanningWeek? = null,
    val freeJobs: Int = MAX_SCHEDULE_JOBS,
) {
    /** Un planning précis prend deux programmes (allumage, extinction). */
    val deviceFull: Boolean get() = freeJobs < JOBS_PER_PLANNING

    companion object {
        const val MAX_SCHEDULE_JOBS = 20
        const val JOBS_PER_PLANNING = 2
    }
}

/**
 * Ce qu'une bascule vers [target] change tout de suite sur la prise, pour demander confirmation
 * seulement quand elle l'allume ou l'éteint :
 *  - [stops] : planning de la semaine quittée en cours. La bascule éteint la prise — sinon, son
 *    extinction une fois désactivée, elle resterait allumée sans fin prévue ;
 *  - [starts] : planning de la nouvelle semaine dont le créneau couvre l'heure actuelle, que la
 *    bascule démarre aussitôt, comme à la création d'un planning.
 */
data class WeekSwitchEffects(val stops: Planning?, val starts: Planning?) {
    val changesOutput: Boolean get() = stops != null || starts != null
}

fun weekSwitchEffects(plannings: List<Planning>, target: PlanningWeek, now: java.time.LocalDateTime): WeekSwitchEffects =
    WeekSwitchEffects(
        stops = plannings.firstOrNull { it.week == target.other && it.isActiveAt(now) },
        // Désactivé pour l'instant (autre semaine) : jugé comme s'il était actif.
        starts = plannings.firstOrNull { it.week == target && it.copy(enabled = true).isActiveAt(now) },
    )

/** Issue d'une bascule de semaine (voir `DeviceRepository.switchWeek`). */
sealed interface WeekSwitchResult {
    data object Done : WeekSwitchResult

    /** Rien n'a changé : appareil injoignable, ou bascule interrompue puis annulée proprement. */
    data object NotSwitched : WeekSwitchResult

    /** Bascule interrompue et retour en arrière incomplet : l'état de l'appareil est à vérifier. */
    data object Incomplete : WeekSwitchResult
}
