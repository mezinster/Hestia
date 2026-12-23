package kapoue.hestia.data.rpc

import kapoue.hestia.domain.model.PlanningWeek
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Semaines A / B d'un canal telles que notées **sur l'appareil** (clé KVS [WeekCodec.key]) : la
 * semaine en cours et les programmes `Schedule` (allumage et extinction) de chaque semaine. Un
 * programme absent des deux listes est « toutes les semaines ». Jamais stocké par Hestia : une
 * autre installation, ou une réinstallation, retrouve tout.
 */
data class WeekPlan(
    val current: PlanningWeek,
    val jobsA: Set<Int> = emptySet(),
    val jobsB: Set<Int> = emptySet(),
) {
    fun weekOf(jobId: Int): PlanningWeek? = when (jobId) {
        in jobsA -> PlanningWeek.A
        in jobsB -> PlanningWeek.B
        else -> null
    }

    fun jobsOf(week: PlanningWeek): Set<Int> = if (week == PlanningWeek.A) jobsA else jobsB

    fun without(ids: Collection<Int>): WeekPlan = copy(jobsA = jobsA - ids.toSet(), jobsB = jobsB - ids.toSet())

    /**
     * Ne garde que les programmes encore présents sur l'appareil ([ids]) : il réattribue les
     * numéros libres, un numéro oublié ici finirait par étiqueter un tout autre planning.
     */
    fun retainOnly(ids: Set<Int>): WeekPlan = copy(jobsA = jobsA intersect ids, jobsB = jobsB intersect ids)

    fun with(week: PlanningWeek?, ids: Collection<Int>): WeekPlan = when (week) {
        PlanningWeek.A -> copy(jobsA = jobsA + ids)
        PlanningWeek.B -> copy(jobsB = jobsB + ids)
        null -> this
    }

    /** Plus aucun planning de semaine : la clé n'a plus lieu d'être. */
    val isEmpty: Boolean get() = jobsA.isEmpty() && jobsB.isEmpty()
}

/**
 * Format de la clé : objet JSON `{"cur":"a","a":[1,2],"b":[3,4]}`, sous `hestia_wk_<canal>`.
 *
 * **Volontairement le même que celui d'upstream (Hestia 2.19.0)** : c'est une donnée écrite sur
 * l'appareil, pas un choix interne. Un même appareil piloté par l'appli d'origine sur un autre
 * téléphone doit montrer les mêmes semaines. D'après upstream (vérifié par son auteur sur une Plug
 * M Gen3) : KVS accepte un objet comme valeur et le rend tel quel, dans la limite de 254
 * caractères — les numéros de programme restent petits (20 au plus, réutilisés), soit une centaine
 * de caractères au pire.
 */
object WeekCodec {
    const val KEY_PREFIX = "hestia_wk_"

    /** Motif `KVS.GetMany` : les clés de semaines de tous les canaux de l'appareil, en un appel. */
    const val MATCH = "$KEY_PREFIX*"

    fun key(switchId: Int): String = "$KEY_PREFIX$switchId"

    fun encode(plan: WeekPlan): JsonObject = buildJsonObject {
        put("cur", if (plan.current == PlanningWeek.A) "a" else "b")
        put("a", buildJsonArray { plan.jobsA.sorted().forEach { add(JsonPrimitive(it)) } })
        put("b", buildJsonArray { plan.jobsB.sorted().forEach { add(JsonPrimitive(it)) } })
    }

    /**
     * Relit une valeur : l'objet lui-même, ou une chaîne qui le contient (écriture en texte par
     * une autre version). `null` si illisible : le canal est alors traité comme sans semaines.
     */
    fun decode(value: JsonElement?): WeekPlan? {
        val obj = when (value) {
            is JsonObject -> value
            is JsonPrimitive -> value.contentOrNull?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            else -> null
        } ?: return null
        val current = when (obj["cur"]?.let { it as? JsonPrimitive }?.contentOrNull?.lowercase()) {
            "a" -> PlanningWeek.A
            "b" -> PlanningWeek.B
            else -> return null
        }
        return WeekPlan(current, ids(obj["a"]), ids(obj["b"]))
    }

    private fun ids(element: JsonElement?): Set<Int> =
        (element as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }?.toSet().orEmpty()

    /**
     * Résultat de `KVS.GetMany` → semaines par canal. Deux formes selon le firmware : `items` en
     * tableau d'objets `{key, etag, value}` (firmwares 2.x) ou en objet indexé par clé (1.x).
     */
    fun decodeMany(result: JsonObject): Map<Int, WeekPlan> {
        val entries: List<Pair<String, JsonElement?>> = when (val items = result["items"]) {
            is JsonArray -> items.mapNotNull { item ->
                val o = item as? JsonObject ?: return@mapNotNull null
                val key = (o["key"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                key to o["value"]
            }
            is JsonObject -> items.map { (key, v) -> key to (v as? JsonObject)?.get("value") }
            else -> emptyList()
        }
        return entries.mapNotNull { (key, value) ->
            if (!key.startsWith(KEY_PREFIX)) return@mapNotNull null
            val switchId = key.removePrefix(KEY_PREFIX).toIntOrNull() ?: return@mapNotNull null
            decode(value)?.let { switchId to it }
        }.toMap()
    }
}
