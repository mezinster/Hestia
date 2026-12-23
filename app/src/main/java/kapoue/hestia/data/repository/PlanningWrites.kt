package kapoue.hestia.data.repository

import kapoue.hestia.data.rpc.model.ScheduleJob
import kapoue.hestia.data.rpc.model.ScriptEntry
import kapoue.hestia.data.rpc.ScheduleCodec
import kapoue.hestia.data.rpc.model.ScheduleCall
import kapoue.hestia.domain.model.Planning
import kapoue.hestia.domain.model.PlanningSkip
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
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

/**
 * Appels du programme d'extinction d'un planning **Unique** une fois rendu auto-nettoyant : ses
 * appels d'origine ([offCalls], l'extinction en tête), puis la suppression de ses deux programmes.
 *
 * Pour l'appareil, un Unique est un programme **annuel** : son heure porte un jour et un mois,
 * jamais d'année. Tant que seule l'appli le retirait une fois passé — à condition d'être ouverte
 * entre-temps — il pouvait se rejouer l'année suivante. Avec ces appels, l'appareil s'en charge
 * lui-même, appli fermée. L'extinction reste le premier appel : rien n'est supprimé avant elle.
 * Sans effet si les suppressions y sont déjà.
 */
fun onceSelfCleaningCalls(offCalls: List<ScheduleCall>, onJobId: Int, offJobId: Int): List<ScheduleCall> {
    val kept = offCalls.filterNot { it.method == "Schedule.Delete" }
    val deletes = listOf(onJobId, offJobId).map { id -> ScheduleCall("Schedule.Delete", buildJsonObject { put("id", id) }) }
    return kept + deletes
}

/**
 * Appels du programme de reprise d'un créneau passé : réactiver chaque programme de [reEnable]
 * (extinction d'abord, comme partout), puis supprimer le programme de reprise lui-même ([selfId],
 * connu seulement une fois le programme créé — `null` pour le premier jet, sans cette suppression).
 */
fun resumeCalls(reEnable: List<Int>, selfId: Int?): List<ScheduleCall> =
    reEnable.map { id ->
        ScheduleCall("Schedule.Update", buildJsonObject { put("id", id); put("enable", true) })
    } + listOfNotNull(selfId?.let { ScheduleCall("Schedule.Delete", buildJsonObject { put("id", it) }) })

/**
 * Rattache à chaque planning son programme de reprise, s'il en a un. Un programme de reprise se
 * reconnaît à trois choses : il ne commande aucun canal (uniquement des appels `Schedule.*`), il
 * se supprime lui-même, et son heure est datée. Il vise l'allumage du planning par un
 * `Schedule.Update … enable:true`. Tout le reste est ignoré : rien n'est supposé d'un programme
 * qu'Hestia ne reconnaît pas.
 */
fun attachSkips(plannings: List<Planning>, jobs: List<ScheduleJob>): List<Planning> {
    val skips = jobs.mapNotNull { job ->
        if (job.calls.isEmpty() || job.calls.any { !it.method.startsWith("Schedule.") }) return@mapNotNull null
        val deletesItself = job.calls.any { it.method == "Schedule.Delete" && it.params?.get("id")?.jsonPrimitive?.intOrNull == job.id }
        if (!deletesItself) return@mapNotNull null
        val parsed = ScheduleCodec.parse(job.timespec) ?: return@mapNotNull null
        val date = parsed.date ?: return@mapNotNull null
        val targets = job.calls
            .filter { it.method == "Schedule.Update" && it.params?.get("enable")?.jsonPrimitive?.booleanOrNull == true }
            .mapNotNull { it.params?.get("id")?.jsonPrimitive?.intOrNull }
        targets to PlanningSkip(job.id, date.atTime(parsed.hour, parsed.minute))
    }
    if (skips.isEmpty()) return plannings
    return plannings.map { p ->
        val onId = p.onJobId ?: return@map p
        val skip = skips.firstOrNull { (targets, _) -> onId in targets }?.second ?: return@map p
        p.copy(skip = skip)
    }
}
