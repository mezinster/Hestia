package kapoue.hestia.data.repository

import kapoue.hestia.data.rpc.model.WebhookEntry

/** Un webhook à créer sur un détecteur : un événement et les adresses qu'il appelle. */
data class WebhookToCreate(val event: String, val urls: List<String>)

/**
 * Écritures à mener sur un détecteur pour que ses webhooks d'un même nom soient ceux voulus.
 * L'ordre fait partie du contrat : [create] en entier d'abord, [deleteIds] seulement ensuite.
 */
data class WebhookSyncPlan(val create: List<WebhookToCreate>, val deleteIds: List<Int>) {
    val isNoOp: Boolean get() = create.isEmpty() && deleteIds.isEmpty()
}

/**
 * Règle pure : que faut-il écrire pour que les webhooks nommés [name] soient exactement un par
 * événement de [events], visant `urlsFor(événement)` (liste vide = aucun webhook pour lui) ?
 *
 * Un détecteur sur pile ne reste éveillé que quelques secondes. Deux garanties en découlent :
 *  - un webhook déjà en place à l'identique (actif, même événement, mêmes adresses dans le même
 *    ordre) n'est ni recréé ni supprimé : le moins d'écritures possible pendant l'éveil ;
 *  - rien n'est supprimé avant que son remplaçant existe. Si le détecteur se rendort en route, il
 *    garde au moins ses anciens webhooks, et rejouer le plan reprend où il faut.
 *
 * Un doublon (deux webhooks identiques pour un même événement, laissés par deux passes menées de
 * front) n'est gardé qu'une fois : l'autre part dans [WebhookSyncPlan.deleteIds].
 */
fun planWebhookSync(
    existing: List<WebhookEntry>,
    name: String,
    events: List<String>,
    urlsFor: (String) -> List<String>,
): WebhookSyncPlan {
    val mine = existing.filter { it.name == name }
    val kept = mutableSetOf<Int>()
    val create = mutableListOf<WebhookToCreate>()
    for (event in events) {
        val urls = urlsFor(event)
        if (urls.isEmpty()) continue
        val inPlace = mine.firstOrNull { it.id !in kept && it.enable && it.event == event && it.urls == urls }
        if (inPlace != null) kept += inPlace.id else create += WebhookToCreate(event, urls)
    }
    return WebhookSyncPlan(create, mine.filter { it.id !in kept }.map { it.id })
}

/** Issue du déploiement du script relais sur un appareil candidat. */
sealed interface RelayDeploy {
    /** Script en place et démarré à [ip], prêt à recevoir les appels des détecteurs. */
    data class Ready(val ip: String, val scriptId: Int) : RelayDeploy

    /** Appareil saturé : refus net, rien à retenter tant qu'un réglage n'a pas libéré de place. */
    data object NoRoom : RelayDeploy

    /** Appareil injoignable ou écriture ratée : simple aléa, à retenter au prochain passage. */
    data object Failed : RelayDeploy
}

/**
 * Faut-il laisser les webhooks d'un détecteur tels quels plutôt que les réécrire ? Oui quand aucun
 * relais n'est prêt **et** qu'au moins un candidat n'a simplement pas répondu : la liste vide ne
 * prouve alors rien, et retirer les webhooks couperait le relais des alarmes pour un aléa réseau.
 */
fun keepWebhooksUntouched(deployed: List<RelayDeploy>): Boolean =
    deployed.none { it is RelayDeploy.Ready } && deployed.any { it is RelayDeploy.Failed }
