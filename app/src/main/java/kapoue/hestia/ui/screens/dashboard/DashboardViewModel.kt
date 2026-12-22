package kapoue.hestia.ui.screens.dashboard

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kapoue.hestia.R
import kapoue.hestia.core.log.DiagnosticLogger
import kapoue.hestia.data.local.entity.Device
import kapoue.hestia.data.notifications.NtfyClient
import kapoue.hestia.data.prefs.AppPreferences
import kapoue.hestia.data.rpc.RpcFailure
import kapoue.hestia.data.rpc.RpcResult
import kapoue.hestia.data.rpc.getOrNull
import kapoue.hestia.data.repository.CoverRepository
import kapoue.hestia.data.rpc.AccessIssue
import kapoue.hestia.data.repository.CoverScheduleRepository
import kapoue.hestia.domain.model.CoverEvent
import kapoue.hestia.domain.model.shouldReloadCoverEvents
import kapoue.hestia.data.repository.DeviceRepository
import kapoue.hestia.data.repository.DeviceStatusResult
import kapoue.hestia.data.repository.LightRepository
import kapoue.hestia.domain.model.DeviceType
import kapoue.hestia.domain.model.Planning
import kapoue.hestia.domain.model.PlanningWeek
import kapoue.hestia.domain.model.WeekSwitchResult
import kapoue.hestia.domain.model.TimerStartResult
import kapoue.hestia.domain.model.isActiveNow
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.abs

@HiltViewModel
class DashboardViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: DeviceRepository,
    private val appPreferences: AppPreferences,
    private val logger: DiagnosticLogger,
    private val ntfyClient: NtfyClient,
    private val lightRepository: LightRepository,
    private val coverRepository: CoverRepository,
    private val coverScheduleRepository: CoverScheduleRepository,
) : ViewModel() {

    init {
        // Correctif ponctuel, sûr à rappeler à chaque lancement (sans effet une fois les noms
        // déjà au bon format) : voir DeviceRepository.fixLegacyChannelNames.
        viewModelScope.launch { repository.fixLegacyChannelNames() }
        // Vérification automatique du firmware — une fois par jour maximum, voir
        // DeviceRepository.checkFirmwareUpdatesIfDue (no-op silencieux si déjà faite aujourd'hui).
        // Puis, dans la foulée (pas en parallèle, pour ne pas doubler la charge réseau au
        // lancement) : mise à niveau des scripts de coupure déjà posés, voir
        // DeviceRepository.upgradeCutoffScriptsIfDue.
        viewModelScope.launch {
            repository.checkFirmwareUpdatesIfDue()
            repository.upgradeCutoffScriptsIfDue()
            // Changements de notifications d'un canal restés en attente (injoignable, ou planning
            // avec seuil en cours) : retentés ici seulement, voir applyPendingNotifyResyncs.
            repository.applyPendingNotifyResyncs()
            // Relais des alarmes fumée posés avec un ancien code : réécrits une fois.
            repository.upgradeSmokeRelayIfDue()
        }
    }

    /**
     * Outil de support (pas une fonctionnalité) : envoie d'un coup tous les textes de notif
     * possibles, pour les relire et les valider sans attendre que chaque cas réel se produise.
     * Déclenché par 3 appuis rapprochés sur le titre du Tableau — jamais visible ailleurs.
     */
    fun debugSendAllNtfyTexts() {
        if (!appPreferences.ntfyEnabled.value) return
        val topic = appPreferences.ntfyTopic.value ?: return
        viewModelScope.launch {
            val title = "Hestia (test)"
            listOf(
                context.getString(R.string.notif_planning_started, "09:00", "17:00"),
                context.getString(R.string.notif_planning_ended, "09:00", "17:00"),
                context.getString(R.string.notif_ntfy_presence_started),
                context.getString(R.string.notif_ntfy_presence_ended),
                context.getString(R.string.notif_timer_ended, "30 min"),
                context.getString(R.string.notif_cutoff_triggered),
            ).forEach { body ->
                ntfyClient.send(topic, title, body)
                delay(1_500)
            }
        }
    }

    private val statuses = MutableStateFlow<Map<Long, TileStatus>>(emptyMap())
    private val refreshing = MutableStateFlow(false)
    private val loaded = MutableStateFlow(false)

    // Simulations de présence réellement en cours, relevées sur les appareils à chaque cycle.
    private val presences = MutableStateFlow<Map<Long, PresenceInfo>>(emptyMap())

    // Plannings présents sur chaque appareil (la tuile affiche celui en cours, le cas échéant).
    private val plannings = MutableStateFlow<Map<Long, List<Planning>>>(emptyMap())

    // Seuil du minuteur en attente par appareil (mémo local, lecture instantanée — pas de RPC).
    // La tuile ne l'affiche que si l'appareil confirme lui-même un minuteur en cours.
    private val pendingThresholds = MutableStateFlow<Map<Long, Int>>(emptyMap())

    // Instant d'allumage du canal (référentiel SystemClock.elapsedRealtime), déduit du compteur
    // natif counts.on_time — voir le calcul dans fetch() et la doc de TileUiState.onSinceElapsed.
    private val onSinceElapsed = MutableStateFlow<Map<Long, Long>>(emptyMap())

    // État des détecteurs de fumée (voir SMOKE-DETECTOR.md) — jamais mélangé à [statuses], qui
    // ne concerne que les canaux avec relais (Switch.GetStatus).
    private val sensorStatuses = MutableStateFlow<Map<Long, SensorStatus>>(emptyMap())
    private val lightStatuses = MutableStateFlow<Map<Long, LightStatus>>(emptyMap())
    private val coverStatuses = MutableStateFlow<Map<Long, CoverStatus>>(emptyMap())

    // Événements programmés des volets : relus au plus toutes les 30 s par volet (pas à chaque
    // relevé de 5 s), dernière liste conservée entre deux relectures ou si la lecture échoue.
    private val coverEvents = MutableStateFlow<Map<Long, List<CoverEvent>>>(emptyMap())
    private val coverEventsLoadedAt = mutableMapOf<Long, Long>()

    /** Dernière lecture des plannings de chaque canal (ms), voir [planningReadGroups]. */
    private val planningsLoadedAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /**
     * Semaine A / B en cours de chaque canal, relue avec ses plannings. Toujours écrite juste
     * **avant** [plannings] : c'est l'émission de [plannings] qui recompose les tuiles, et elles
     * lisent cette carte à ce moment-là.
     */
    private val currentWeeks = java.util.concurrent.ConcurrentHashMap<Long, PlanningWeek>()

    /** Canaux dont la semaine est en train de changer : choix grisé, second appui ignoré. */
    private val _weekSwitching = MutableStateFlow<Set<Long>>(emptySet())
    val weekSwitching: StateFlow<Set<Long>> = _weekSwitching.asStateFlow()

    /** Bascule de semaine ratée, à montrer une fois. */
    private val _weekSwitchIssue = MutableStateFlow<WeekSwitchResult?>(null)
    val weekSwitchIssue: StateFlow<WeekSwitchResult?> = _weekSwitchIssue.asStateFlow()

    fun consumeWeekSwitchIssue() {
        _weekSwitchIssue.value = null
    }

    /** Change la semaine en cours d'un canal depuis sa feuille rapide, puis relit ses plannings. */
    fun switchWeek(device: Device, target: PlanningWeek) {
        if (!_permissionUsable.value || device.id in _weekSwitching.value) return
        _weekSwitching.value = _weekSwitching.value + device.id
        viewModelScope.launch {
            logger.info(DiagnosticLogger.UI, "Semaine ${device.ipAddress}#${device.switchId} → $target demandée (Tableau)")
            val result = repository.switchWeek(device, target)
            if (result != WeekSwitchResult.Done) _weekSwitchIssue.value = result
            // Relevé forcé : plannings et état de la prise relus tout de suite. Le choix reste
            // grisé jusque-là, pour ne pas montrer l'ancienne semaine entre-temps.
            refresh(force = true)
            refreshJob?.join()
            _weekSwitching.value = _weekSwitching.value - device.id
        }
    }

    // Renseigné par la couche UI (qui seule connaît le Context) à chaque reprise d'écran.
    private val _permissionUsable = MutableStateFlow(true)

    /** Lu par l'écran pour afficher (ou non) le bandeau de permission manquante. */
    val permissionUsable: StateFlow<Boolean> = _permissionUsable.asStateFlow()

    /** Problèmes d'accès HTTPS par adresse (fork, lot C1) : bandeaux des tuiles. */
    val accessIssues: StateFlow<Map<String, AccessIssue>> get() = repository.accessIssues

    /** Détecteurs dont la coupure sur alarme vise un appareil devenu protégé. */
    val smokeCutoffToReview: StateFlow<Set<Long>> get() = repository.smokeCutoffToReview

    // combine plafonne à 5 flux typés : on regroupe présence + planning + seuils + on_since +
    // capteurs en un seul.
    private val extras = combine(
        combine(
            combine(presences, plannings, pendingThresholds, onSinceElapsed, sensorStatuses) { p, pl, th, os, ss -> Extras(p, pl, th, os, ss) },
            lightStatuses,
        ) { e, ls -> e.copy(lightStatuses = ls) },
        combine(coverStatuses, coverEvents) { cs, ce -> cs to ce },
    ) { e, (cs, ce) -> e.copy(coverStatuses = cs, coverEvents = ce) }

    val uiState: StateFlow<DashboardUiState> =
        combine(repository.observeDevices(), statuses, refreshing, loaded, extras) { devices, statusMap, isRefreshing, isLoaded, extras ->
            val ordered = repository.groupedForDisplay(devices)
            val byKey = ordered.groupBy { it.groupKey() }
            val flags = computeGroupFlags(ordered)
            DashboardUiState(
                tiles = ordered.mapIndexed { index, device ->
                    val members = byKey.getValue(device.groupKey())
                    val isMultiChannel = flags[index].isMultiChannel
                    val isFirstInGroup = flags[index].isFirstInGroup
                    TileUiState(
                        device = device,
                        status = statusMap[device.id] ?: TileStatus.Loading,
                        sensorStatus = if (device.type == DeviceType.SMOKE_DETECTOR) {
                            extras.sensorStatuses[device.id] ?: SensorStatus.Loading
                        } else {
                            null
                        },
                        lightStatus = if (device.isLight) extras.lightStatuses[device.id] ?: LightStatus.Loading else null,
                        coverStatus = if (device.isCover) extras.coverStatuses[device.id] ?: CoverStatus.Loading else null,
                        coverEvents = extras.coverEvents[device.id].orEmpty(),
                        presence = extras.presence[device.id],
                        plannings = extras.plannings[device.id].orEmpty(),
                        currentWeek = currentWeeks[device.id],
                        pendingThresholdW = extras.pendingThresholds[device.id],
                        onSinceElapsed = extras.onSinceElapsed[device.id],
                        // Lecture locale pure (SharedPreferences), pas de RPC : recalculée à
                        // chaque recomposition de ce combine, pas besoin d'un flux dédié.
                        presenceDisabledToday = appPreferences.isPresenceDisabledToday(device.id),
                        planningDisabledToday = appPreferences.isPlanningDisabledToday(device.id),
                        groupLabel = groupDisplayName(members),
                        isFirstInGroup = isFirstInGroup,
                        isMultiChannel = isMultiChannel,
                    )
                },
                isRefreshing = isRefreshing,
                loaded = isLoaded,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DashboardUiState())

    /** Mis à jour à chaque reprise d'écran. Si la permission tombe, le bandeau global le reflète. */
    fun updatePermission(usable: Boolean) {
        _permissionUsable.value = usable
    }

    private var refreshJob: Job? = null

    /**
     * Interroge tous les appareils en parallèle. Ne relance jamais tout seul en boucle.
     *
     * L'indicateur de rafraîchissement (spinner « pull to refresh ») n'apparaît **que** pour un
     * tirage manuel (`userInitiated`) — jamais pour un cycle automatique (arrivée, polling toutes
     * les 5 s, `force`), quelle que soit sa durée. Un cycle automatique lent ne doit jamais se
     * traduire par un spinner qui clignote tout seul sans action de l'utilisateur.
     */
    fun refresh(userInitiated: Boolean = false, force: Boolean = false) {
        // Ne pas empiler les cycles de polling ; un tirage manuel (ou un relevé forcé) relance
        // en priorité. [force] sert p. ex. à confirmer vite l'extinction en fin de créneau de
        // planning, sans afficher le spinner immédiatement (indicateur temporisé comme un cycle
        // automatique).
        if (!userInitiated && !force && refreshJob?.isActive == true) return
        if (userInitiated || force) refreshJob?.cancel()
        if (userInitiated) coverEventsLoadedAt.clear()
        // Tirage manuel ou relevé forcé (fin d'un créneau) : plannings relus sans attendre 30 s.
        if (userInitiated || force) planningsLoadedAt.clear()
        refreshJob = viewModelScope.launch {
            if (!_permissionUsable.value) {
                // Aucune interrogation tentée, aucune tuile affichée : le bandeau global du
                // Tableau porte le message et l'action (voir DashboardScreen.PermissionBanner).
                loaded.value = true
                return@launch
            }
            val devices = repository.getDevicesOnce()
            val fetch = launch {
                // États, présences et plannings relevés en parallèle : le temps total reste celui
                // du plus lent, pas la somme.
                val statusResults = async {
                    // Local d'abord pour chacun, puis un seul appel cloud groupé pour ceux
                    // injoignables (voir DeviceRepository.getStatuses) — jamais un appel cloud par
                    // appareil, jamais de sondage cloud pour un appareil déjà joignable en local.
                    // Détecteurs de fumée exclus (pas de relais, Switch.GetStatus n'a aucun sens
                    // pour eux) — voir sensorResults ci-dessous.
                    val switchDevices = devices.filter { it.supportsSwitch }
                    val byDevice = repository.getStatuses(switchDevices)
                    switchDevices.map { device ->
                        val statusResult = byDevice[device.id]
                            ?: DeviceStatusResult(RpcResult.Failure(RpcFailure.UNREACHABLE), viaCloud = false)
                        val tileStatus = statusResult.toTileStatus()
                        // Rattrapage ntfy best-effort : l'appareil répond, on en profite pour
                        // vérifier s'il a raté une resynchro (aucune requête si déjà à jour).
                        // Détaché du cycle de relevé (pas annulé par un tirage manuel suivant).
                        if (tileStatus is TileStatus.Online) {
                            viewModelScope.launch { repository.ntfyCatchUpIfNeeded(device) }
                            // Rattrapage best-effort du nom (lot 3, nom des prises, 2026-09-07) :
                            // même principe, détaché du cycle de relevé.
                            viewModelScope.launch { repository.nameCatchUpIfNeeded(device) }
                        }
                        device.id to tileStatus
                    }
                }
                val sensorResults = async {
                    // Détecteurs de fumée (voir SMOKE-DETECTOR.md) : chemin entièrement séparé du
                    // relevé switch ci-dessus, jamais mélangé.
                    devices.filter { it.type == DeviceType.SMOKE_DETECTOR }.map { device ->
                        async {
                            val sensorResult = repository.getSensorStatus(device)
                            // Rattrapage best-effort du relais webhook (Lot 4a) : seule fenêtre où
                            // le poser a un sens est un réveil réel en local, jamais via le cloud.
                            // Détaché du cycle de relevé, même principe que le rattrapage ntfy.
                            if (!sensorResult.viaCloud && sensorResult.result is RpcResult.Success) {
                                viewModelScope.launch { repository.smokeWebhookCatchUpIfNeeded(device) }
                                // Rattrapage best-effort du nom (lot 3, nom des prises, 2026-09-07).
                                viewModelScope.launch { repository.nameCatchUpIfNeeded(device) }
                            }
                            device.id to sensorResult.toSensorStatus()
                        }
                    }.awaitAll()
                }
                val lightResults = async {
                    // Variateurs (light:N, 2026-10-07) : chemin séparé du relevé switch, comme les
                    // détecteurs de fumée.
                    devices.filter { it.isLight }.map { device ->
                        async {
                            val lightStatus = lightRepository.getStatus(device).toLightStatus()
                            // Rattrapage best-effort du nom (variateurs C1) : même principe que pour un
                            // relais, détaché du cycle de relevé.
                            if (lightStatus is LightStatus.Online) {
                                // Rattrapage ntfy des plannings du variateur (leurs tâches embarquent
                                // l'appel ntfy), comme pour un relais.
                                viewModelScope.launch { repository.ntfyCatchUpIfNeeded(device) }
                                viewModelScope.launch { repository.nameCatchUpIfNeeded(device) }
                            }
                            device.id to lightStatus
                        }
                    }.awaitAll()
                }
                val coverResults = async {
                    // Volets (cover:N, 2026-10-07) : chemin séparé, aucun repli cloud.
                    devices.filter { it.isCover }.map { device ->
                        async {
                            val coverStatus = coverRepository.getStatus(device).toCoverStatus()
                            if (coverStatus is CoverStatus.Online) {
                                // Rattrapage ntfy des plannings du volet (leurs tâches embarquent
                                // l'appel ntfy), comme pour un variateur.
                                viewModelScope.launch { repository.ntfyCatchUpIfNeeded(device) }
                                viewModelScope.launch { repository.nameCatchUpIfNeeded(device) }
                                refreshCoverEventsIfDue(device)
                            }
                            device.id to coverStatus
                        }
                    }.awaitAll()
                }
                // Relevé précédent conservé avant écrasement — sert de référence ci-dessous pour
                // exiger une vraie transition allumé→éteint, pas juste « actuellement éteint ».
                val previousStatuses = statuses.value
                statuses.value = statusResults.await().toMap()
                sensorStatuses.value = sensorResults.await().toMap()
                val previousLightStatuses = lightStatuses.value
                lightStatuses.value = lightResults.await().toMap()
                coverStatuses.value = coverResults.await().toMap()
                // Ne garde que les volets actuels (appareil supprimé ou changé de type).
                val coverIds = devices.filter { it.isCover }.map { it.id }.toSet()
                coverEvents.value = coverEvents.value.filterKeys { it in coverIds }
                coverEventsLoadedAt.keys.retainAll(coverIds)
                // Plannings : après les états, pour ne lire que les canaux qui répondent en local,
                // au plus toutes les 30 s, les canaux d'un même appareil l'un après l'autre (voir
                // planningReadGroups). Une lecture ratée garde la liste précédente.
                val planningDevices = devices.filter { it.supportsSwitch || it.isLight }
                val nowMs = System.currentTimeMillis()
                val groups = planningReadGroups(planningDevices, planningsLoadedAt, nowMs) { device ->
                    if (device.isLight) {
                        lightStatuses.value[device.id] is LightStatus.Online
                    } else {
                        (statuses.value[device.id] as? TileStatus.Online)?.viaCloud == false
                    }
                }
                val freshPlannings = groups.map { members ->
                    async {
                        members.mapNotNull { device ->
                            // Horodatage posé avant l'appel : un échec n'est pas réessayé à chaque relevé de 5 s.
                            planningsLoadedAt[device.id] = nowMs
                            repository.getPlanningState(device).getOrNull()?.let { state ->
                                val week = state.currentWeek
                                if (week != null) currentWeeks[device.id] = week else currentWeeks.remove(device.id)
                                device.id to state.plannings
                            }
                        }
                    }
                }.awaitAll().flatten()
                val planningIds = planningDevices.map { it.id }.toSet()
                planningsLoadedAt.keys.retainAll(planningIds)
                currentWeeks.keys.retainAll(planningIds)
                plannings.value = plannings.value.filterKeys { it in planningIds } + freshPlannings
                // Présence en cours déduite de la même liste, sans seconde lecture ; recalculée à
                // chaque relevé (l'heure avance même quand la liste n'est pas relue). Scripts
                // relais seulement : jamais pour un variateur ni un volet.
                val now = java.time.LocalDateTime.now()
                presences.value = devices.filter { it.hasScripting && !it.isLight && !it.isCover }
                    .mapNotNull { device -> activePresence(plannings.value[device.id].orEmpty(), now)?.let { device.id to it } }
                    .toMap()
                // Planning récurrent désactivé pour aujourd'hui : un appui bouton physique pendant
                // sa fenêtre est détectable sans rien changer côté appareil (pas de script à
                // modifier, contrairement à la présence) — juste mémoriser localement, la coupure
                // elle-même est déjà faite par l'appui. Lecture locale pure (source déjà dans le
                // relevé de statut de ce cycle), jamais de RPC en plus.
                //
                // [wasOn] : bug trouvé en direct le 2026-08-24 — sans cette exigence, une source
                // bouton qui traîne depuis des heures (dernier appui réel bien plus tôt, prise
                // restée éteinte depuis) redéclenchait la détection à **chaque** cycle de 5 s,
                // indéfiniment, empêchant toute présence/planning nouvellement créé sur ce canal de
                // s'allumer un jour. Exiger que le cycle **précédent** ait vu la prise allumée
                // restreint la détection à une vraie transition allumé→éteint survenue entre deux
                // cycles — un vrai appui, pas un souvenir. Contrepartie acceptée : un appui survenu
                // pendant que l'app était fermée (rien à comparer au premier relevé) ne sera pas
                // rattrapé rétroactivement — la présence elle-même continue de tourner en autonomie
                // sur l'appareil (voir CLAUDE.md), l'utilisateur peut toujours couper à la main.
                devices.filter { it.supportsSwitch }.forEach { device ->
                    val status = statuses.value[device.id] as? TileStatus.Online ?: return@forEach
                    val wasOn = (previousStatuses[device.id] as? TileStatus.Online)?.output == true
                    val activePlanning = plannings.value[device.id]
                        ?.firstOrNull { !it.isPresence && !it.once && it.isActiveNow() }
                    if (disablesPlanningToday(status.output, isButtonSource(status.source), wasOn, activePlanning != null)) {
                        appPreferences.markPlanningDisabledToday(device.id)
                    }
                }
                // Même détection pour un variateur (lot C3) : appui mural pendant un planning récurrent.
                devices.filter { it.isLight }.forEach { device ->
                    val status = lightStatuses.value[device.id] as? LightStatus.Online ?: return@forEach
                    val wasOn = (previousLightStatuses[device.id] as? LightStatus.Online)?.on == true
                    val activePlanning = plannings.value[device.id]?.firstOrNull { !it.isPresence && !it.once && it.isActiveNow() }
                    if (disablesPlanningToday(status.on, isButtonSource(status.source), wasOn, activePlanning != null)) {
                        appPreferences.markPlanningDisabledToday(device.id)
                    }
                }
                // Même détection pour un appui bouton pendant une présence — mais contrairement à
                // Planning, le script tourne en continu et réimposerait l'état voulu au tick
                // suivant si on se contentait de mémoriser localement. Il faut donc réellement
                // déclencher la coupure du jour (même appel que le bouton de l'app), pas juste
                // l'enregistrer — coûte un vrai aller-retour RPC, mais seulement dans ce cas rare
                // précis (canal éteint, source bouton, présence active, pas déjà marqué) : jamais
                // pour tous les canaux à chaque cycle. Même garde [wasOn] que ci-dessus, pour la
                // même raison (sans elle, `stopPresenceForToday` était rappelé en boucle dès qu'une
                // présence fraîchement créée croisait une vieille source bouton).
                devices.filter { it.hasScripting && !it.isLight && !it.isCover }.forEach { device ->
                    val status = statuses.value[device.id] as? TileStatus.Online ?: return@forEach
                    if (status.output || !isButtonSource(status.source)) return@forEach
                    val wasOn = (previousStatuses[device.id] as? TileStatus.Online)?.output == true
                    if (!wasOn) return@forEach
                    if (appPreferences.isPresenceDisabledToday(device.id)) return@forEach
                    if (presences.value[device.id] == null) return@forEach
                    if (repository.stopPresenceForToday(device) is RpcResult.Success) {
                        appPreferences.markPresenceDisabledToday(device.id)
                        logger.info(
                            DiagnosticLogger.RPC,
                            "Présence coupée pour aujourd'hui (appui bouton physique détecté, ${device.ipAddress})",
                        )
                    }
                }
                // Seuil d'un minuteur « sans limite de durée » surveillé par hestia_charge (lancé
                // depuis l'app) ou hestia_button_timer (armé par un vrai appui bouton — deux
                // scripts distincts, jamais les deux à la fois pour un même canal), pour les
                // canaux « Actif » sans autre explication (pas de décompte natif, pas de présence,
                // pas de planning en cours) — le seul cas où ce seuil serait sinon invisible
                // (aucun `timerEndsAtElapsed` pour le signaler autrement, voir BACKLOG.md). Coûte
                // un Script.List + Eval par canal concerné (× 2 scripts vérifiés), mais seulement
                // pour ceux-là, jamais pour tous les canaux à chaque cycle (voir
                // DeviceRepository.getActiveChargeThreshold/getActiveButtonThreshold, mécanismes
                // validés en direct le 2026-08-22).
                val activeChargeThresholds = devices.filter { it.hasScripting && !it.isLight && !it.isCover }.map { device ->
                    async {
                        val status = statuses.value[device.id] as? TileStatus.Online
                        val hasActivePlanning = plannings.value[device.id]?.any { it.isActiveNow() } == true
                        val bareActive = status != null && status.output && status.timerEndsAtElapsed == null &&
                            presences.value[device.id] == null && !hasActivePlanning
                        if (!bareActive) return@async null
                        val threshold = repository.getActiveChargeThreshold(device)
                            ?: repository.getActiveButtonThreshold(device)
                        threshold?.let { device.id to it }
                    }
                }.awaitAll().filterNotNull().toMap()
                // Lecture locale (SharedPreferences), pas de RPC : pas besoin de la paralléliser.
                // Ce souvenir ne date que des minuteurs lancés depuis l'app (Manuel/Perso) — un
                // minuteur bouton (armé par un appui physique) ne le touche jamais, ni pour
                // l'écrire ni pour l'effacer. Sans vérification, un vieux souvenir resterait donc
                // affiché indéfiniment (jusqu'au prochain passage du nettoyage en tâche de fond,
                // toutes les 15 min) même sur un tout autre minuteur en cours, y compris sans
                // seuil — bug vécu en direct le 2026-08-18. On ne le garde que s'il correspond
                // (à quelques secondes près) au minuteur natif réellement en cours sur l'appareil ;
                // sinon on l'efface tout de suite, pas la peine d'attendre le nettoyage périodique.
                val nowWall = System.currentTimeMillis()
                val nowElapsed = SystemClock.elapsedRealtime()
                // Durée du ON en cours, déduite de counts.on_time (compteur natif cumulé, jamais
                // remis à zéro par Hestia) : on retient sa valeur à chaque extinction observée, la
                // différence avec la valeur actuelle donne la durée exacte du allumage en cours —
                // fiable même après une app fermée ou hors réseau entre-temps, contrairement à un
                // simple horodatage local pris à la première ouverture qui voit le canal allumé
                // (voir échange avec David, 2026-08-22).
                //
                // Le point de départ (onSinceEpoch) n'est calculé QU'UNE FOIS par allumage, au
                // premier cycle où on le voit allumé avec une référence d'extinction connue —
                // jamais recalculé aux cycles suivants tant que le canal reste allumé. Recalculer
                // à chaque cycle à partir de la dernière valeur de on_time faisait dériver
                // l'affichage (précision du compteur natif pas garantie à la seconde près d'un
                // cycle à l'autre) : le compte à rebours semblait revenir en arrière en rouvrant
                // la modale — bug remonté par David le 2026-08-22. Rien à afficher tant qu'aucune
                // référence n'a encore été observée (première fois que Hestia voit ce canal).
                onSinceElapsed.value = statuses.value.mapNotNull { (deviceId, status) ->
                    if (status !is TileStatus.Online) return@mapNotNull null
                    if (!status.output) {
                        status.onTimeSec?.let { appPreferences.setOnTimeBaseline(deviceId, it) }
                        appPreferences.clearOnSinceEpoch(deviceId)
                        return@mapNotNull null
                    }
                    var epoch = appPreferences.onSinceEpoch(deviceId)
                    if (epoch == null) {
                        val onTimeSec = status.onTimeSec ?: return@mapNotNull null
                        val baseline = appPreferences.onTimeBaseline(deviceId) ?: return@mapNotNull null
                        val streakSec = onTimeSec - baseline
                        if (streakSec < 0) return@mapNotNull null // compteur remis à zéro côté appareil, référence invalide
                        epoch = nowWall - (streakSec * 1000).toLong()
                        appPreferences.setOnSinceEpoch(deviceId, epoch)
                    }
                    deviceId to (nowElapsed - (nowWall - epoch))
                }.toMap()
                // Fusionné avec le seuil calculé ci-dessus pour les canaux "Actif" sans décompte :
                // même concept (un seuil surveille actuellement ce canal), deux sources selon le
                // cas (souvenir local confirmé par le minuteur natif, ou lecture live du script).
                pendingThresholds.value = appPreferences.pendingTimers().mapNotNull { timer ->
                    val thresholdW = timer.thresholdW ?: return@mapNotNull null
                    val deviceEndsAtElapsed = (statuses.value[timer.deviceId] as? TileStatus.Online)?.timerEndsAtElapsed
                    val remainingLocalSec = (timer.endMillis - nowWall) / 1000
                    val remainingDeviceSec = deviceEndsAtElapsed?.let { (it - nowElapsed) / 1000 }
                    if (remainingDeviceSec == null || abs(remainingDeviceSec - remainingLocalSec) > STALE_PENDING_TIMER_TOLERANCE_SEC) {
                        appPreferences.removePendingTimer(timer.deviceId)
                        return@mapNotNull null
                    }
                    timer.deviceId to thresholdW
                }.toMap() + activeChargeThresholds
                loaded.value = true
            }
            if (userInitiated) refreshing.value = true
            fetch.join()
            if (userInitiated) refreshing.value = false
        }
    }

    /**
     * Bascule un canal, puis relit son état réel (jamais supposé). Couper alors qu'un planning
     * **récurrent** (jamais Unique, pas de « lendemain » à distinguer) est en cours désactive ce
     * planning pour aujourd'hui (mémo local, voir `AppPreferences.markPlanningDisabledToday`) —
     * pas de dialogue, contrairement à la présence : un planning ne dépend d'aucun script Hestia,
     * l'action est déjà sans risque (retour David, 2026-08-22).
     */
    fun toggle(device: Device, turnOn: Boolean) {
        if (!_permissionUsable.value) return
        viewModelScope.launch {
            if (!turnOn) {
                val activePlanning = plannings.value[device.id]?.firstOrNull { !it.isPresence && !it.once && it.isActiveNow() }
                if (activePlanning != null) appPreferences.markPlanningDisabledToday(device.id)
            }
            applyToggle(device, turnOn)
        }
    }

    /**
     * Coupe la présence **pour aujourd'hui seulement** — seule action du bouton ON/OFF pendant
     * qu'une présence est active, jamais suivie d'une bascule (visuellement un interrupteur
     * ON/OFF, l'utilisateur s'attend à couper le programme en cours, pas à en relancer un autre
     * à la place). Ne touche pas la configuration permanente (jours, horaires, marge) : la
     * présence reprend normalement le lendemain — arrêt définitif réservé à une suppression
     * explicite depuis l'écran Détail (retour David, 2026-08-22 : un simple bouton ON/OFF ne
     * doit pas supprimer une config récurrente, trop radical pour « je rentre, j'éteins pour
     * aujourd'hui »).
     */
    fun stopPresenceToday(device: Device) {
        if (!_permissionUsable.value) return
        viewModelScope.launch {
            when (repository.stopPresenceForToday(device)) {
                is RpcResult.Success -> {
                    logger.info(DiagnosticLogger.RPC, "Présence coupée pour aujourd'hui depuis le Tableau (${device.ipAddress})")
                    appPreferences.markPresenceDisabledToday(device.id)
                    fetchOne(device)
                }
                else -> setStatus(device.id, TileStatus.Offline)
            }
        }
    }

    /**
     * Lance un minuteur (1h/2h/3h, Perso, ou Manuel) depuis la modale rapide d'un canal — même
     * dispatcher que l'écran Configurer (voir `DeviceRepository.dispatchStartTimer`), pour que les
     * deux points d'entrée restent synchronisés (bug du 2026-09-21, `stopPresenceThenStartTimer`
     * avait raté un correctif fait uniquement sur l'autre écran).
     */
    fun startTimer(device: Device, seconds: Int?, label: String, thresholdW: Int? = null) {
        if (!_permissionUsable.value) return
        viewModelScope.launch {
            reportTimerStart(repository.dispatchStartTimer(device, seconds, thresholdW, label))
            fetchOne(device)
        }
    }

    /**
     * Allumage qui ne s'est pas passé comme demandé (voir [TimerStartResult]), à montrer dans un
     * dialogue : le cas « restée allumée sans coupure » ne doit pas pouvoir passer inaperçu.
     */
    private val _timerStartIssue = MutableStateFlow<TimerStartResult?>(null)
    val timerStartIssue: StateFlow<TimerStartResult?> = _timerStartIssue.asStateFlow()

    fun consumeTimerStartIssue() {
        _timerStartIssue.value = null
    }

    private fun reportTimerStart(result: TimerStartResult) {
        if (result != TimerStartResult.Started) _timerStartIssue.value = result
    }

    /** Comme [startTimer], après avoir coupé la présence en cours (résolution du dialogue de conflit). */
    fun stopPresenceThenStartTimer(device: Device, seconds: Int?, label: String, thresholdW: Int? = null) {
        if (!_permissionUsable.value) return
        viewModelScope.launch {
            repository.stopPresence(device)
            reportTimerStart(repository.dispatchStartTimer(device, seconds, thresholdW, label))
            fetchOne(device)
        }
    }

    private suspend fun applyToggle(device: Device, turnOn: Boolean) {
        // Éteindre reste toujours un Switch.Set direct, quel que soit ce qui a déclenché
        // l'allumage (bouton physique ou app) — jamais concerné par le minuteur bouton.
        if (turnOn) {
            when (val started = startRespectingButtonTimer(device)) {
                TimerStartResult.Started -> {
                    logger.info(DiagnosticLogger.RPC, "Bascule ${device.ipAddress}#${device.switchId} → true")
                    fetchOne(device)
                }
                TimerStartResult.NotStarted -> setStatus(device.id, TileStatus.Offline)
                // La prise a répondu : elle n'est pas hors ligne, c'est sa coupure qui manque.
                else -> {
                    reportTimerStart(started)
                    fetchOne(device)
                }
            }
            return
        }
        when (repository.userToggle(device, false)) {
            is RpcResult.Success -> {
                logger.info(DiagnosticLogger.RPC, "Bascule ${device.ipAddress}#${device.switchId} → false")
                fetchOne(device)
            }
            else -> setStatus(device.id, TileStatus.Offline)
        }
    }

    /**
     * Allumer depuis l'app reprend la même durée/seuil que le minuteur configuré pour le bouton
     * physique de cet appareil, s'il y en a un (2026-08-17) — sinon un allumage classique,
     * immédiat et indéfini, comme avant. Limite connue : le script du minuteur bouton distingue
     * une annulation volontaire (appui bouton) d'une fin naturelle via le champ `source` de
     * l'appareil, détecté par le matériel — un allumage déclenché ici ne peut pas se faire passer
     * pour un appui physique, seule la notification de fin en serait potentiellement affectée,
     * jamais l'action elle-même.
     */
    private suspend fun startRespectingButtonTimer(device: Device): TimerStartResult {
        val config = repository.getButtonTimerConfig(device)
        // Config incohérente (activée, ni durée ni seuil) : ne devrait pas arriver, simple allumage.
        val seconds = if (config.enabled) config.durationSeconds else null
        val thresholdW = if (config.enabled) config.thresholdW else null
        return repository.dispatchStartTimer(device, seconds, thresholdW, device.name)
    }

    /**
     * Mode démo (build debug uniquement) : ajoute/retire des appareils fictifs pour les
     * captures d'écran. Déclenché par un appui long sur le titre « Hestia ».
     */
    fun toggleDemo() {
        val debuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return
        viewModelScope.launch {
            if (repository.hasDemoDevices()) repository.removeDemoDevices() else repository.addDemoDevices()
        }
    }

    private suspend fun fetchOne(device: Device) {
        // getStatus (pas getStatuses) : un seul appareil, pas besoin du regroupement en un seul
        // appel cloud — cette fonction gère aussi le repli si nécessaire.
        setStatus(device.id, repository.getStatus(device).toTileStatus())
    }

    private fun setStatus(deviceId: Long, status: TileStatus) {
        statuses.value = statuses.value + (deviceId to status)
    }

    /** Marche/arrêt d'un variateur depuis sa tuile — garde la luminosité courante. */
    fun toggleLight(device: Device, turnOn: Boolean) {
        if (!_permissionUsable.value) return
        viewModelScope.launch {
            logger.info(DiagnosticLogger.UI, "Variateur ${device.ipAddress}#${device.switchId} → ${if (turnOn) "allumé" else "éteint"}")
            // Même règle que toggle() : éteindre pendant un planning récurrent le désactive pour la journée.
            if (!turnOn) {
                val activePlanning = plannings.value[device.id]?.firstOrNull { !it.isPresence && !it.once && it.isActiveNow() }
                if (activePlanning != null) appPreferences.markPlanningDisabledToday(device.id)
            }
            lightRepository.set(device, on = turnOn, brightness = null)
            lightStatuses.value = lightStatuses.value + (device.id to lightRepository.getStatus(device).toLightStatus())
        }
    }

    /** Ouvre un volet depuis sa tuile. */
    fun coverOpen(device: Device) = coverAction(device, "ouverture") { coverRepository.open(device) }

    /** Ferme un volet depuis sa tuile. */
    fun coverClose(device: Device) = coverAction(device, "fermeture") { coverRepository.close(device) }

    /** Arrête un volet en mouvement depuis sa tuile. */
    fun coverStop(device: Device) = coverAction(device, "arrêt") { coverRepository.stop(device) }

    /** Au retour sur le Tableau (ex. depuis le Détail) : les événements sont relus au prochain relevé, sans attendre 30 s. */
    fun invalidateCoverEvents() = coverEventsLoadedAt.clear()

    /** Au retour sur le Tableau (ex. depuis le Détail, où un planning a pu changer) : plannings relus au prochain relevé. */
    fun invalidatePlannings() = planningsLoadedAt.clear()

    /** Relit les événements du volet s'ils datent de plus de 30 s ; en cas d'échec, garde la liste précédente. */
    private suspend fun refreshCoverEventsIfDue(device: Device) {
        val now = System.currentTimeMillis()
        if (!shouldReloadCoverEvents(coverEventsLoadedAt[device.id], now)) return
        // Horodatage posé avant l'appel : un échec n'est pas réessayé à chaque relevé de 5 s.
        coverEventsLoadedAt[device.id] = now
        coverScheduleRepository.getEvents(device).getOrNull()?.let { coverEvents.value = coverEvents.value + (device.id to it) }
    }

    private fun coverAction(device: Device, label: String, call: suspend () -> Unit) {
        if (!_permissionUsable.value) return
        viewModelScope.launch {
            logger.info(DiagnosticLogger.UI, "Volet ${device.ipAddress}#${device.switchId} → $label")
            call()
            coverStatuses.value = coverStatuses.value + (device.id to coverRepository.getStatus(device).toCoverStatus())
        }
    }

    private companion object {
        /** Tolérance pour considérer qu'un souvenir local de minuteur correspond bien au minuteur
         * natif actuellement en cours sur l'appareil (voir le calcul dans [fetch]). */
        const val STALE_PENDING_TIMER_TOLERANCE_SEC = 5

        /** Même liste que `isButtonSource` côté script (voir `ButtonTimerScriptGenerator`) — la
         * valeur exacte varie selon le modèle (`button` sur Plug M, `short_push` sur Strip 4). */
        fun isButtonSource(source: String?): Boolean =
            source == "button" || source == "short_push" || source == "long_push" ||
                source == "double_push" || source == "triple_push"
    }
}

/**
 * Nom affiché dans l'en-tête : [Device.deviceName], stable et identique sur tous les canaux d'un
 * même appareil (renseigné une fois à l'ajout, jamais affecté par le renommage d'un canal
 * individuel — voir `DeviceRepository.fixLegacyChannelNames` pour les appareils enregistrés
 * avant l'existence de ce champ). Repli sur le nom du 1ᵉʳ canal dans le cas résiduel où il serait
 * encore vide (ne devrait pas arriver après le correctif de démarrage).
 */
private fun groupDisplayName(members: List<Device>): String {
    val deviceName = members.first().deviceName
    return deviceName.ifBlank { (members.minByOrNull { it.switchId } ?: members.first()).name }
}

/** Regroupe les flux dérivés annexes pour ne pas dépasser le plafond de 5 flux de `combine`. */
private data class Extras(
    val presence: Map<Long, PresenceInfo>,
    val plannings: Map<Long, List<Planning>>,
    val pendingThresholds: Map<Long, Int>,
    val onSinceElapsed: Map<Long, Long>,
    val sensorStatuses: Map<Long, SensorStatus>,
    val lightStatuses: Map<Long, LightStatus> = emptyMap(),
    val coverStatuses: Map<Long, CoverStatus> = emptyMap(),
    val coverEvents: Map<Long, List<CoverEvent>> = emptyMap(),
)
