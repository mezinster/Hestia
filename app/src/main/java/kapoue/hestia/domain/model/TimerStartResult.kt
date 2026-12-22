package kapoue.hestia.domain.model

/**
 * Issue d'un allumage avec minuteur ou coupure sur seuil (voir
 * `DeviceRepository.dispatchStartTimer`). Jusqu'au 2026-12-22 ce résultat n'existait pas : un
 * minuteur qui ne partait pas ne disait rien, et une prise allumée dont la coupure sur seuil
 * n'avait pas pu être installée restait allumée sans coupure, sans un mot — pour toujours en mode
 * « sans limite de durée ».
 */
sealed interface TimerStartResult {
    /** Tout est en place : prise allumée, minuteur armé et coupure installée s'il y en avait. */
    data object Started : TimerStartResult

    /** Rien n'a démarré : l'appareil n'a pas répondu ou a refusé. La prise n'a pas été allumée. */
    data object NotStarted : TimerStartResult

    /** La prise s'est allumée mais la coupure sur seuil n'a pas pu être installée : elle a été rééteinte. */
    data object CutoffMissingSwitchedOff : TimerStartResult

    /**
     * Coupure sur seuil non installée **et** extinction ratée : la prise est restée allumée sans
     * coupure automatique (au mieux jusqu'à la fin de la durée, s'il y en avait une).
     */
    data object CutoffMissingStillOn : TimerStartResult
}
