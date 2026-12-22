package kapoue.hestia.data.repository

import kapoue.hestia.data.rpc.model.ScheduleJob
import kapoue.hestia.data.rpc.model.ScriptEntry
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Préfixe des scripts de coupure dédiés à un planning (voir `ChargeScriptGenerator.uniquePlanningScriptName`). */
const val PLANNING_CUTOFF_SCRIPT_PREFIX = "hestia_pcut_"

/** Issue de la mise en place du script de coupure d'un planning. */
sealed interface CutoffScriptOutcome {
    data class Ready(val id: Int) : CutoffScriptOutcome

    /** L'appareil refuse un script de plus, même après retrait des scripts de coupure orphelins. */
    data object NoRoom : CutoffScriptOutcome

    /** Appareil injoignable ou écriture ratée. */
    data object Failed : CutoffScriptOutcome
}

/**
 * Scripts de coupure de planning qu'aucun programme n'appelle plus : restes d'une réécriture
 * interrompue (écran quitté, réseau perdu entre la création du script et celle des programmes).
 * Ils ne servent à rien mais comptent dans la limite de scripts de l'appareil, jusqu'à faire
 * refuser tout nouveau planning avec seuil.
 *
 * Un script encore en cours d'exécution n'est jamais listé : il surveille peut-être une charge.
 * [jobs] doit être la liste **complète** des programmes de l'appareil, tous canaux confondus —
 * un script appelé par le planning d'un autre canal n'est pas orphelin.
 */
fun orphanCutoffScriptIds(scripts: List<ScriptEntry>, jobs: List<ScheduleJob>): List<Int> {
    val called = jobs.flatMap { it.calls }
        .filter { it.method.startsWith("Script.", ignoreCase = true) }
        .mapNotNull { it.params?.get("id")?.jsonPrimitive?.intOrNull }
        .toSet()
    return scripts
        .filter { it.name?.startsWith(PLANNING_CUTOFF_SCRIPT_PREFIX) == true && !it.running && it.id !in called }
        .map { it.id }
}
