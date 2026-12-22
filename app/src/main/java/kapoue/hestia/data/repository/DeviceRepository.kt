package kapoue.hestia.data.repository

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kapoue.hestia.R
import kapoue.hestia.core.log.DiagnosticLogger
import kapoue.hestia.core.util.formatClockTime
import kapoue.hestia.data.cloud.ShellyCloudClient
import kapoue.hestia.data.local.dao.DeviceDao
import kapoue.hestia.data.local.dao.PausedPlanningDao
import kapoue.hestia.data.local.entity.Device
import kapoue.hestia.data.local.entity.PausedPlanning
import kapoue.hestia.data.notifications.NtfyScriptSupport
import kapoue.hestia.data.notifications.PendingTimer
import kapoue.hestia.data.prefs.AppPreferences
import kapoue.hestia.data.presence.ButtonTimerScriptGenerator
import kapoue.hestia.data.presence.ChargeScriptGenerator
import kapoue.hestia.data.presence.DeviceClock
import kapoue.hestia.data.presence.PresenceScriptGenerator
import kapoue.hestia.data.presence.SmokeRelayScriptGenerator
import kapoue.hestia.data.presence.TimerNotifyScriptGenerator
import kapoue.hestia.data.rpc.AccessIssue
import kapoue.hestia.data.rpc.ChannelControl
import kapoue.hestia.data.rpc.DeviceAccessRegistry
import kapoue.hestia.data.rpc.PasswordState
import kapoue.hestia.data.rpc.PeekedCertificate
import kapoue.hestia.data.rpc.DeviceCapabilities
import kapoue.hestia.data.rpc.RpcFailure
import kapoue.hestia.data.rpc.RpcResult
import kapoue.hestia.data.rpc.ScheduleCodec
import kapoue.hestia.data.rpc.CoverRpcClient
import kapoue.hestia.data.rpc.LightRpcClient
import kapoue.hestia.data.rpc.ShellyRpcClient
import kapoue.hestia.data.rpc.actionFor
import kapoue.hestia.data.rpc.channelControlFor
import kapoue.hestia.data.rpc.hasNativePlannings
import kapoue.hestia.data.rpc.planningRequestAllowed
import kapoue.hestia.data.rpc.errorOrNull
import kapoue.hestia.data.rpc.getOrNull
import kapoue.hestia.data.rpc.model.ScheduleJob
import kapoue.hestia.data.rpc.model.ScriptEntry
import kapoue.hestia.data.rpc.model.SensorReadingResult
import kapoue.hestia.data.rpc.model.SwitchSetResult
import kapoue.hestia.data.rpc.model.SwitchStatusResult
import kapoue.hestia.di.ApplicationScope
import kapoue.hestia.domain.model.CloudInfo
import kapoue.hestia.domain.model.CreatePlanningResult
import kapoue.hestia.domain.model.TimerStartResult
import kapoue.hestia.domain.model.PlanningState
import kapoue.hestia.domain.model.SkipResult
import kapoue.hestia.domain.model.canSkipNext
import kapoue.hestia.domain.model.isOffWeek
import kapoue.hestia.domain.model.nextSlot
import kapoue.hestia.domain.model.resumeInstant
import kapoue.hestia.domain.model.PlanningWeek
import kapoue.hestia.domain.model.WeekSwitchResult
import kapoue.hestia.domain.model.jobsEnabledAfterWrite
import kapoue.hestia.domain.model.neverSameWeek
import kapoue.hestia.domain.model.weekSwitchEffects
import kapoue.hestia.data.rpc.WeekCodec
import kapoue.hestia.data.rpc.WeekPlan
import kapoue.hestia.domain.model.DeviceType
import kapoue.hestia.domain.model.FirmwareCheckResult
import kapoue.hestia.domain.model.LedNightModeState
import kapoue.hestia.domain.model.NotifyKind
import kapoue.hestia.domain.model.notifies
import kapoue.hestia.domain.model.Planning
import kapoue.hestia.domain.model.PresenceWindow
import kapoue.hestia.domain.model.isActiveNow
import kapoue.hestia.domain.model.isExpiredOnce
import kapoue.hestia.domain.model.onceEndAt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Résultat d'une lecture d'état, avec sa provenance — jamais silencieuse (voir CLAUDE.md) : le
 * Tableau affiche un petit picto nuage quand [viaCloud] est vrai, pour ne jamais laisser croire
 * qu'on est sur le réseau local alors que non.
 */
data class DeviceStatusResult(
    val result: RpcResult<SwitchStatusResult>,
    val viaCloud: Boolean,
)

/** Même principe que [DeviceStatusResult], pour un détecteur de fumée (voir SMOKE-DETECTOR.md). */
data class SensorStatusResult(
    val result: RpcResult<SensorReadingResult>,
    val viaCloud: Boolean,
)

/** Point d'accès unique aux appareils : persistance locale, interrogation réseau. */
@Singleton
class DeviceRepository @Inject constructor(
    private val deviceDao: DeviceDao,
    private val pausedPlanningDao: PausedPlanningDao,
    private val rpcClient: ShellyRpcClient,
    private val lightRpc: LightRpcClient,
    private val coverRpc: CoverRpcClient,
    private val coverSchedules: dagger.Lazy<CoverScheduleRepository>,
    private val cloudClient: ShellyCloudClient,
    private val appPreferences: AppPreferences,
    private val logger: DiagnosticLogger,
    private val accessRegistry: DeviceAccessRegistry,
    private val devicePasswords: DevicePasswords,
    @ApplicationContext private val context: Context,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    /** Un Unique expiré n'est supprimé qu'une fois, même vu par plusieurs relevés à la fois. */
    private val expiredOnceGuard = ExpiredOnceGuard()

    /** Resynchronisations ntfy d'un même canal jamais simultanées (bascules rapprochées, rattrapage du Tableau). */
    private val ntfyResyncLocks = DeviceLocks()

    // --- Bascule automatique entre les 1 ou 2 adresses IP d'un appareil ---

    /** Cache mémoire de l'emplacement (1 ou 2) qui a répondu en dernier, pour ne pas relire la base à chaque appel. */
    private val workingIpSlot = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    private fun currentSlot(device: Device): Int = workingIpSlot[device.id] ?: device.lastWorkingIpSlot ?: 1

    /** IP de l'emplacement actuellement jugé fonctionnel, sans aucun appel réseau. */
    private fun currentIp(device: Device): String =
        if (currentSlot(device) == 2 && device.ip2Address != null) device.ip2Address else device.ipAddress

    /**
     * IP réellement utilisée lors du dernier appel RPC réussi pour cet appareil (peut différer de
     * [Device.ipAddress] si la bascule a eu lieu sur le 2ᵉ emplacement) — pour affichage UI
     * seulement, aucun appel réseau. À lire après un appel comme [getStatus] pour être à jour.
     */
    fun activeIp(device: Device): String = currentIp(device)

    private suspend fun rememberWorkingSlot(device: Device, slot: Int) {
        if (workingIpSlot[device.id] == slot && device.lastWorkingIpSlot == slot) return
        workingIpSlot[device.id] = slot
        deviceDao.updateLastWorkingIpSlot(device.id, slot)
    }

    private fun RpcResult<*>.isConnectivityFailure(): Boolean =
        this is RpcResult.Failure && (kind == RpcFailure.TIMEOUT || kind == RpcFailure.UNREACHABLE)

    /**
     * Exécute [call] sur l'emplacement IP jugé fonctionnel ; en cas d'échec réseau (pas une erreur
     * applicative de l'appareil, qui elle prouve que l'adresse est la bonne) et si une deuxième
     * adresse existe, retente automatiquement dessus. Mémorise le changement d'emplacement pour
     * les appels suivants. Retourne l'IP effectivement utilisée, pour que l'appelant enchaîne
     * dessus le reste d'une séquence d'appels sans repasser par cette résolution à chaque fois.
     */
    internal suspend fun <T> withIp(device: Device, call: suspend (ip: String) -> RpcResult<T>): Pair<String, RpcResult<T>> {
        val slots = if (currentSlot(device) == 2 && device.ip2Address != null) {
            listOf(2 to device.ip2Address, 1 to device.ipAddress)
        } else {
            listOfNotNull(1 to device.ipAddress, device.ip2Address?.let { 2 to it })
        }
        var last: Pair<String, RpcResult<T>>? = null
        for ((slot, ip) in slots) {
            val result = call(ip)
            last = ip to result
            if (!result.isConnectivityFailure()) {
                rememberWorkingSlot(device, slot)
                return last
            }
        }
        return last!!
    }

    /**
     * Tant qu'au moins un appareil démo existe, masque tous les vrais appareils — jamais les deux
     * mélangés (retour David, 2026-09-21 : le mode démo doit remplacer entièrement la liste
     * réelle pour des captures propres, pas s'y ajouter comme avant). Un seul point de filtrage,
     * valable pour tous les écrans qui listent les appareils (Tableau, Réglages…) puisqu'ils
     * passent tous par [observeDevices] ou [getDevicesOnce].
     */
    fun observeDevices(): Flow<List<Device>> = deviceDao.observeAll()
        // Le registre relit lui-même la base (jamais cette émission, peut-être déjà périmée).
        .onEach { reloadSavedPins("liste des appareils") }
        .map { filterForDemo(it) }

    private fun filterForDemo(devices: List<Device>): List<Device> {
        val demo = devices.filter { it.ipAddress.startsWith(DEMO_IP_PREFIX) }
        return demo.ifEmpty { devices }
    }

    /**
     * Vrai si [devices] (déjà filtrée par [observeDevices]/[getDevicesOnce]) est la liste démo —
     * sert à `AppShellViewModel.demoModeActive`, pour forcer la locale anglaise de toute l'appli
     * pendant le mode démo (captures F-Droid), indépendamment de la langue du téléphone.
     */
    fun isDemoDeviceList(devices: List<Device>): Boolean =
        devices.isNotEmpty() && devices.first().ipAddress.startsWith(DEMO_IP_PREFIX)

    fun observeDevice(id: Long): Flow<Device?> = deviceDao.observeById(id)

    /** Même filtrage démo que [observeDevices] — voir sa doc. */
    suspend fun getDevicesOnce(): List<Device> {
        val all = deviceDao.getAllOnce()
        reloadSavedPins("liste des appareils")
        return filterForDemo(all)
    }

    // --- Épingle HTTPS (lot C1, fork) ---

    /** Problèmes d'accès par adresse (HTTPS requis, certificat changé). */
    val accessIssues: StateFlow<Map<String, AccessIssue>> get() = accessRegistry.issues

    /** Règle « cible interdite » des détecteurs de fumée, recalculée à chaque changement d'accès. */
    fun observeSmokeTargetGate(): Flow<SmokeTargetGate> =
        combine(observeDevices(), accessIssues, accessRegistry.passwordAddresses, ::SmokeTargetGate)

    // Coffre illisible : voir SmokeTargetGate, la règle échoue ouverte (jamais d'exposition d'identifiants).
    suspend fun currentSmokeTargetGate(): SmokeTargetGate =
        SmokeTargetGate(getDevicesOnce(), accessIssues.value, accessRegistry.passwordAddresses.value)

    /** Détecteurs dont la coupure vise une cible devenue protégée (voir [AppPreferences.smokeCutoffToReview]). */
    val smokeCutoffToReview: StateFlow<Set<Long>> get() = appPreferences.smokeCutoffToReview

    suspend fun peekCertificate(ip: String): RpcResult<PeekedCertificate> = rpcClient.peekCertificate(ip)

    fun trustCertificateProvisionally(ip: String, pin: String) = accessRegistry.trustProvisionally(ip, pin)

    fun forgetProvisionalCertificate(ip: String) = accessRegistry.forgetProvisional(ip)

    /**
     * Fait relire au registre les épingles en base (lecture sérialisée par le registre : une
     * lecture lancée après une écriture validée la voit toujours). En cas d'échec, le registre
     * garde ses épingles précédentes ; on le trace sans plus.
     */
    private suspend fun reloadSavedPins(reason: String) {
        if (!accessRegistry.reload()) {
            logger.warn(DiagnosticLogger.DB, "Épingles HTTPS illisibles ($reason), épingles précédentes conservées")
        }
    }

    /**
     * Écrit [pin] (ou null) sur tous les canaux de [ip] par une requête ciblée (jamais de réécriture
     * de ligne entière), fait relire le registre, efface les problèmes.
     */
    private suspend fun writePin(device: Device, pin: String?): Int {
        val n = deviceDao.updateCertPin(device.ipAddress, pin)
        reloadSavedPins("épingle modifiée")
        accessRegistry.report(device.ipAddress, null)
        device.ip2Address?.takeIf { it.isNotBlank() }?.let { accessRegistry.report(it, null) }
        return n
    }

    suspend fun trustCertificate(device: Device, pin: String) {
        // Certificat changé : le mot de passe enregistré ne doit jamais partir vers une identité
        // inconnue. On relit la ligne en base (pas l'instantané de l'écran) et on retire le mot de
        // passe AVANT d'accorder la nouvelle confiance (ordre imposé, décision D1).
        val fresh = deviceDao.getAllOnce().firstOrNull { it.id == device.id }
        val hadNoPin = fresh != null && fresh.certPin == null
        if (fresh != null && passwordMustBeSuspended(fresh.certPin, pin, devicePasswords.hasPassword(fresh))) {
            devicePasswords.remove(device.ipAddress)
            reloadSavedPins("mot de passe suspendu")
            logger.info(DiagnosticLogger.RPC, "Mot de passe suspendu (certificat changé) ${device.ipAddress}")
        }
        // Confiance provisoire sur les deux adresses AVANT l'écriture en base : ferme la fenêtre où un
        // appel lancé entre l'écriture et la relecture du registre partait en HTTP (point laissé par C1).
        val ips = listOfNotNull(device.ipAddress, device.ip2Address?.takeIf { it.isNotBlank() })
        ips.forEach { accessRegistry.trustProvisionally(it, pin) }
        val n = try {
            writePin(device, pin)
        } finally {
            ips.forEach { accessRegistry.forgetProvisional(it) }
        }
        logger.info(DiagnosticLogger.RPC, "Certificat accepté ${device.ipAddress} ($n canal/canaux)")
        // Premier certificat sur cet appareil : il devient protégé, des cibles de coupure peuvent être périmées.
        if (hadNoPin && device.type != DeviceType.SMOKE_DETECTOR) markDetectorsForReview("certificat accepté")
    }

    suspend fun commitProvisionalCertificate(ip: String) {
        val pin = accessRegistry.pinFor(ip) ?: return
        val device = deviceDao.getAllOnce().firstOrNull { it.ipAddress == ip } ?: return
        val n = writePin(device, pin)
        accessRegistry.forgetProvisional(ip)
        logger.info(DiagnosticLogger.RPC, "Certificat provisoire enregistré $ip ($n canal/canaux)")
    }

    // --- Mot de passe de l'appareil (lot C2, fork) ---

    /** État du mot de passe stocké (lecture du coffre hors thread principal, sans réseau) ; null = aucun. */
    suspend fun passwordStateOf(device: Device): PasswordState? = devicePasswords.stateOf(device)

    fun trustPasswordProvisionally(ip: String, password: String) =
        accessRegistry.trustPasswordProvisionally(ip, password)

    fun forgetProvisionalPassword(ip: String) = accessRegistry.forgetProvisionalPassword(ip)

    /**
     * Enregistre l'épingle provisoire (inchangé) puis le mot de passe provisoire. À appeler APRÈS
     * l'insertion des canaux en base : le coffre élague les entrées dont l'id n'est plus dans la liste.
     * Un mot de passe que la sonde d'ajout vient de faire accepter est enregistré comme accepté
     * (sinon la nouvelle tuile afficherait « mot de passe à vérifier »).
     */
    suspend fun commitProvisionalAccess(ip: String) {
        commitProvisionalCertificate(ip)
        val password = accessRegistry.provisionalPasswordFor(ip) ?: return
        val state = if (accessRegistry.provisionalPasswordAccepted(ip)) PasswordState.ACCEPTED else PasswordState.UNVERIFIED
        val n = devicePasswords.save(ip, password, state)
        reloadSavedPins("mot de passe ajouté")
        accessRegistry.forgetProvisionalPassword(ip)
        val label = if (state == PasswordState.ACCEPTED) "accepté" else "non vérifié"
        logger.info(DiagnosticLogger.RPC, "Mot de passe provisoire enregistré $ip, $label ($n canal/canaux)")
    }

    /** Enregistre un mot de passe pour tous les canaux de l'adresse puis le vérifie par un appel. */
    suspend fun savePassword(device: Device, password: String) {
        // Capturé AVANT l'enregistrement : un appareil déjà bloqué ou un détecteur ne change rien aux cibles.
        val alreadyBlocked = currentSmokeTargetGate().blockOf(device) != null
        val n = devicePasswords.save(device.ipAddress, password)
        clearDigestSessions(device)
        reloadSavedPins("mot de passe enregistré")
        clearPasswordIssues(device)
        // Marquage AVANT la vérification réseau : si l'écran se ferme pendant l'appel, rien n'est perdu.
        if (!alreadyBlocked && device.type != DeviceType.SMOKE_DETECTOR) markDetectorsForReview("mot de passe enregistré")
        logger.info(DiagnosticLogger.RPC, "Mot de passe enregistré ${device.ipAddress} ($n canal/canaux)")
        val (ip, result) = withIp(device) { rpcClient.getDeviceInfo(it) }
        logger.info(DiagnosticLogger.RPC, "Vérification du mot de passe $ip : ${if (result is RpcResult.Success) "ok" else "non concluante"}")
    }

    suspend fun removePassword(device: Device) {
        val n = devicePasswords.remove(device.ipAddress)
        clearDigestSessions(device)
        reloadSavedPins("mot de passe retiré")
        clearPasswordIssues(device)
        logger.info(DiagnosticLogger.RPC, "Mot de passe retiré ${device.ipAddress} ($n canal/canaux)")
    }

    /**
     * Oublie les sessions digest des deux adresses : un nouveau mot de passe ne part pas d'abord sur
     * l'ancien nonce (un essai raté de plus pour l'anti-brute-force de l'appareil).
     */
    private fun clearDigestSessions(device: Device) {
        listOfNotNull(device.ipAddress, device.ip2Address?.takeIf { it.isNotBlank() }).forEach {
            accessRegistry.clearSessions(it)
        }
    }

    /** Lève PASSWORD_REQUIRED/PASSWORD_WRONG sans toucher aux problèmes de certificat. */
    private fun clearPasswordIssues(device: Device) {
        listOfNotNull(device.ipAddress, device.ip2Address?.takeIf { it.isNotBlank() }).forEach { addr ->
            val issue = accessRegistry.issues.value[addr]
            if (issue == AccessIssue.PASSWORD_REQUIRED || issue == AccessIssue.PASSWORD_WRONG) {
                accessRegistry.report(addr, null)
            }
        }
    }

    suspend fun forgetCertificate(device: Device) {
        // Sans épingle, l'appareil repasse en HTTP : un mot de passe conservé partirait en digest
        // (craquable hors ligne) dès le premier 401 en clair. On le retire AVANT d'effacer l'épingle
        // (même règle que [trustCertificate], décision D1 ; ferme aussi « oublier puis faire confiance »).
        val fresh = deviceDao.getAllOnce().firstOrNull { it.id == device.id } ?: device
        val hadPassword = devicePasswords.hasPassword(fresh)
        val suspended = passwordMustBeSuspended(fresh.certPin, null, hadPassword)
        if (suspended) {
            devicePasswords.remove(device.ipAddress)
            clearDigestSessions(device)
            reloadSavedPins("mot de passe suspendu")
            logger.info(DiagnosticLogger.RPC, "Mot de passe suspendu (certificat oublié) ${device.ipAddress}")
        }
        val n = writePin(device, null)
        // Plus aucun mot de passe : l'appareil peut de nouveau être contacté en HTTP simple sans que
        // la consigne « HTTPS vu » du processus bloque le signalement d'un futur HTTPS requis.
        if (!hadPassword || suspended) {
            listOfNotNull(device.ipAddress, device.ip2Address?.takeIf { it.isNotBlank() }).forEach {
                accessRegistry.clearHttpsSeen(it)
            }
        }
        logger.info(DiagnosticLogger.RPC, "Certificat oublié ${device.ipAddress} ($n canal/canaux)")
    }

    suspend fun getDevice(id: Long): Device? = deviceDao.getById(id)

    /**
     * Lit l'état courant d'un canal (allumé/éteint, minuteur, puissance) — repli cloud automatique
     * si injoignable en local, la clé du compte est configurée dans Réglages, et le MAC de
     * l'appareil est en cache (voir [Device.cloudId], lot 2). Pour rafraîchir plusieurs appareils
     * d'un coup, préférer [getStatuses] : un seul appel cloud groupé au lieu d'un par appareil.
     */
    suspend fun getStatus(device: Device): DeviceStatusResult {
        val local = getLocalStatus(device)
        if (!local.isConnectivityFailure()) return DeviceStatusResult(local, viaCloud = false)
        val cloud = cloudStatusFallback(device)
        return if (cloud != null) DeviceStatusResult(cloud, viaCloud = true) else DeviceStatusResult(local, viaCloud = false)
    }

    /**
     * Comme [getStatus], mais pour plusieurs appareils à la fois : le local reste interrogé en
     * parallèle pour chacun comme avant, puis **un seul** appel cloud groupé (jusqu'à 10 appareils
     * physiques distincts par appel Shelly) couvre tous ceux qui ont échoué en local — jamais un
     * appel cloud par canal (un bloc à 4 canaux ne compte que pour 1 identifiant cloud), jamais de
     * sondage cloud pour un appareil déjà joignable en local.
     */
    suspend fun getStatuses(devices: List<Device>): Map<Long, DeviceStatusResult> = coroutineScope {
        val local = devices.map { device -> async { device to getLocalStatus(device) } }.awaitAll().toMap()
        val needFallback = local.filterValues { it.isConnectivityFailure() }.keys.filter { it.cloudDeviceId() != null }
        if (needFallback.isEmpty()) return@coroutineScope local.mapValues { DeviceStatusResult(it.value, viaCloud = false) }.mapKeys { it.key.id }

        val (authKey, server) = cloudCredentialsOrNull()
            ?: return@coroutineScope local.mapValues { DeviceStatusResult(it.value, viaCloud = false) }.mapKeys { it.key.id }
        val cloudIds = needFallback.mapNotNull { it.cloudDeviceId() }
        val cloudStatus = cloudClient.getBatchStatus(server, authKey, cloudIds)

        local.mapValues { (device, result) ->
            val cloudId = device.cloudDeviceId()
            if (result.isConnectivityFailure() && cloudId != null) {
                cloudStatus[cloudId]?.let { DeviceStatusResult(parseCloudSwitchStatus(it, device.switchId), viaCloud = true) }
                    ?: DeviceStatusResult(result, viaCloud = false)
            } else {
                DeviceStatusResult(result, viaCloud = false)
            }
        }.mapKeys { it.key.id }
    }

    /**
     * Lit l'état d'un détecteur de fumée (alarme, batterie, température) — même principe que
     * [getStatus]/[getStatuses] côté prises : RPC local en priorité, repli cloud groupé sinon
     * (voir SMOKE-DETECTOR.md). [device.hasPowerMetering]/[device.supportsSwitch] ne s'appliquent
     * pas à ce type, jamais appelés ici.
     */
    suspend fun getSensorStatus(device: Device): SensorStatusResult {
        val local = getLocalSensorStatus(device)
        if (!local.isConnectivityFailure()) return SensorStatusResult(local, viaCloud = false)
        val cloud = cloudSensorStatusFallback(device)
        return if (cloud != null) SensorStatusResult(cloud, viaCloud = true) else SensorStatusResult(local, viaCloud = false)
    }

    /** Comme [getStatuses], pour plusieurs détecteurs de fumée à la fois (un seul appel cloud groupé). */
    suspend fun getSensorStatuses(devices: List<Device>): Map<Long, SensorStatusResult> = coroutineScope {
        val local = devices.map { device -> async { device to getLocalSensorStatus(device) } }.awaitAll().toMap()
        val needFallback = local.filterValues { it.isConnectivityFailure() }.keys.filter { it.cloudDeviceId() != null }
        if (needFallback.isEmpty()) return@coroutineScope local.mapValues { SensorStatusResult(it.value, viaCloud = false) }.mapKeys { it.key.id }

        val (authKey, server) = cloudCredentialsOrNull()
            ?: return@coroutineScope local.mapValues { SensorStatusResult(it.value, viaCloud = false) }.mapKeys { it.key.id }
        val cloudIds = needFallback.mapNotNull { it.cloudDeviceId() }
        val cloudStatus = cloudClient.getBatchStatus(server, authKey, cloudIds)

        local.mapValues { (device, result) ->
            val cloudId = device.cloudDeviceId()
            if (result.isConnectivityFailure() && cloudId != null) {
                cloudStatus[cloudId]?.let { SensorStatusResult(parseCloudSensorStatus(it), viaCloud = true) }
                    ?: SensorStatusResult(result, viaCloud = false)
            } else {
                SensorStatusResult(result, viaCloud = false)
            }
        }.mapKeys { it.key.id }
    }

    /**
     * Coupe l'alarme sonore en cours (`Smoke.Mute`, voir SMOKE-DETECTOR.md) — action locale
     * uniquement, jamais de repli cloud (l'API Cloud Control ne propose pas d'appel de contrôle
     * pour ce composant, seulement de la lecture d'état).
     */
    suspend fun muteSmokeAlarm(device: Device): RpcResult<Unit> {
        val (_, result) = withIp(device) { ip -> rpcClient.muteSmoke(ip, device.switchId) }
        return when (result) {
            is RpcResult.Success -> RpcResult.Success(Unit)
            is RpcResult.RpcError -> result
            is RpcResult.Failure -> result
        }
    }

    private suspend fun getLocalSensorStatus(device: Device): RpcResult<SensorReadingResult> {
        // Détecteur démo : aucun réseau, un des 3 états visuels factices — voir demoSensorStatus.
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return demoSensorStatus(device)
        val (ip, result) = withIp(device) { i -> rpcClient.getFullStatus(i) }
        // Même raison que getLocalStatus côté prises : remplir Device.cloudId dès qu'on en a
        // l'occasion, jamais garanti avant le moment précis où le repli cloud en a besoin.
        if (result is RpcResult.Success && device.cloudId == null) backfillCloudId(device, ip)
        return when (result) {
            is RpcResult.Success -> {
                val full = result.value
                RpcResult.Success(
                    SensorReadingResult(
                        alarm = full.smoke?.alarm ?: false,
                        mute = full.smoke?.mute ?: false,
                        batteryPercent = full.devicePower?.battery?.percent,
                        batteryError = !full.devicePower?.errors.isNullOrEmpty(),
                        temperatureC = full.temperature?.tC,
                        updatedAtEpochSec = System.currentTimeMillis() / 1000,
                    ),
                )
            }
            is RpcResult.RpcError -> result
            is RpcResult.Failure -> result
        }
    }

    private suspend fun cloudSensorStatusFallback(device: Device): RpcResult<SensorReadingResult>? {
        val cloudId = device.cloudDeviceId() ?: return null
        val (authKey, server) = cloudCredentialsOrNull() ?: return null
        val cloudStatus = cloudClient.getBatchStatus(server, authKey, listOf(cloudId))
        return cloudStatus[cloudId]?.let { parseCloudSensorStatus(it) }
    }

    /**
     * Reconstruit un [SensorReadingResult] à partir du bloc `status` du cloud — mêmes champs que
     * le RPC local. `_updated` (ex. `"2026-08-31 17:04:07"`) n'est pas documenté explicitement par
     * Shelly mais confirmé présent en pratique le 2026-08-31 (voir SMOKE-DETECTOR.md) ; supposé en
     * UTC faute de certitude — à corriger si un décalage est constaté à l'usage.
     */
    private fun parseCloudSensorStatus(deviceStatus: JsonObject): RpcResult<SensorReadingResult> {
        val smoke = deviceStatus["smoke:0"]?.jsonObject
        val devicePower = deviceStatus["devicepower:0"]?.jsonObject
        val battery = devicePower?.get("battery")?.jsonObject
        val errors = devicePower?.get("errors")?.jsonArray
        val temperature = deviceStatus["temperature:0"]?.jsonObject
        val updated = deviceStatus["_updated"]?.jsonPrimitive?.contentOrNull
        return RpcResult.Success(
            SensorReadingResult(
                alarm = smoke?.get("alarm")?.jsonPrimitive?.booleanOrNull ?: false,
                mute = smoke?.get("mute")?.jsonPrimitive?.booleanOrNull ?: false,
                batteryPercent = battery?.get("percent")?.jsonPrimitive?.intOrNull,
                batteryError = errors != null && errors.isNotEmpty(),
                temperatureC = temperature?.get("tC")?.jsonPrimitive?.doubleOrNull,
                updatedAtEpochSec = updated?.let { parseCloudUpdatedTimestamp(it) },
            ),
        )
    }

    /** Parse `"yyyy-MM-dd HH:mm:ss"` (format `_updated` du cloud), supposé UTC — voir [parseCloudSensorStatus]. */
    private fun parseCloudUpdatedTimestamp(text: String): Long? = runCatching {
        LocalDateTime.parse(text, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")).toEpochSecond(ZoneOffset.UTC)
    }.getOrNull()

    /**
     * Identifiant cloud tel qu'attendu par l'API Shelly : MAC en minuscules, sans séparateur.
     * [Device.cloudId] est mis en cache tel que lu (`Shelly.GetDeviceInfo.mac`, en MAJUSCULES —
     * pour rester identique au « Cloud ID » affiché par l'interface native de l'appareil, voir
     * l'écran Modifier), donc jamais utilisable tel quel pour appeler le cloud : bug vécu en
     * direct le 2026-08-20, un appel qui réussit (200 OK) mais ne trouve aucun appareil, faute de
     * casse correcte — normalisé ici, au point d'usage, plutôt que supposé correct en cache.
     */
    private fun Device.cloudDeviceId(): String? = cloudId?.lowercase()

    private suspend fun getLocalStatus(device: Device): RpcResult<SwitchStatusResult> {
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return demoStatus(device)
        val (ip, result) = withIp(device) { i -> rpcClient.getSwitchStatus(i, device.switchId) }
        // Sans ça, Device.cloudId ne se remplirait qu'en ouvrant Modifier sur un appareil
        // joignable — jamais garanti avant le moment précis où on en a besoin (repli cloud, lot 3,
        // bug vécu en direct le 2026-08-20 : clé configurée mais jamais utilisée faute de MAC en
        // cache). Best-effort, détaché de ce relevé : ne retarde ni ne fait jamais échouer l'affichage.
        if (result is RpcResult.Success && device.cloudId == null) backfillCloudId(device, ip)
        return result
    }

    private fun backfillCloudId(device: Device, ip: String) {
        appScope.launch {
            rpcClient.getDeviceInfo(ip).getOrNull()?.mac?.let { mac ->
                cacheCloudId(listOf(device) + siblingsSharingIp(device), mac)
            }
        }
    }

    private suspend fun cloudStatusFallback(device: Device): RpcResult<SwitchStatusResult>? {
        val cloudId = device.cloudDeviceId() ?: return null
        val (authKey, server) = cloudCredentialsOrNull() ?: return null
        val cloudStatus = cloudClient.getBatchStatus(server, authKey, listOf(cloudId))
        return cloudStatus[cloudId]?.let { parseCloudSwitchStatus(it, device.switchId) }
    }

    private fun cloudCredentialsOrNull(): Pair<String, String>? {
        val authKey = appPreferences.cloudAuthKey.value ?: return null
        val server = appPreferences.cloudServer.value ?: return null
        return authKey to server
    }

    /** Reconstruit un [SwitchStatusResult] à partir du bloc `status` du cloud — mêmes champs que le RPC local. */
    private fun parseCloudSwitchStatus(deviceStatus: JsonObject, switchId: Int): RpcResult<SwitchStatusResult> {
        val switchJson = deviceStatus["switch:$switchId"]?.jsonObject
            ?: return RpcResult.Failure(RpcFailure.UNREACHABLE)
        return RpcResult.Success(
            SwitchStatusResult(
                id = switchId,
                output = switchJson["output"]?.jsonPrimitive?.booleanOrNull ?: false,
                apower = switchJson["apower"]?.jsonPrimitive?.doubleOrNull,
                timerStartedAt = switchJson["timer_started_at"]?.jsonPrimitive?.doubleOrNull,
                timerDuration = switchJson["timer_duration"]?.jsonPrimitive?.doubleOrNull,
                source = switchJson["source"]?.jsonPrimitive?.contentOrNull,
            ),
        )
    }

    /**
     * Bascule d'un canal déclenchée par l'utilisateur — repli cloud automatique si injoignable en
     * local (mêmes conditions que [getStatus]).
     */
    suspend fun userToggle(device: Device, on: Boolean): RpcResult<SwitchSetResult> {
        // Appareils démo : succès sans réseau (l'état affiché reste piloté par demoStatus).
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return RpcResult.Success(SwitchSetResult())
        // Extinction manuelle : retirer le script de notif de fin de minuteur AVANT de couper —
        // contrairement au script de coupure, il ne sait pas distinguer une fin naturelle d'une
        // extinction manuelle ; le supprimer avant l'extinction est ce qui l'empêche de se déclencher.
        // Retire aussi ce canal du superviseur de seuil s'il y était suivi (retour David,
        // 2026-09-21 : le bouton On/Off de la modale rapide sert maintenant aussi à « annuler » un
        // minuteur, plus seulement l'ancien bouton dédié de l'écran Détail — même nettoyage que
        // DeviceRepository.cancelTimer, pour ne pas laisser une entrée de canal orpheline si
        // d'autres canaux du même appareil restent surveillés).
        if (!on) {
            removeTimerNotifyScript(device)
            removeChargeSupervisorChannel(device)
        }
        val (_, local) = withIp(device) { ip -> rpcClient.setSwitch(ip, device.switchId, on) }
        val result = if (local.isConnectivityFailure()) cloudToggleFallback(device, on) ?: local else local
        if (result is RpcResult.Success) {
            // Extinction manuelle : un éventuel minuteur en attente est interrompu → pas de notif de fin.
            if (!on) appPreferences.removePendingTimer(device.id)
        }
        return result
    }

    private suspend fun cloudToggleFallback(device: Device, on: Boolean): RpcResult<SwitchSetResult>? {
        val cloudId = device.cloudDeviceId() ?: return null
        val (authKey, server) = cloudCredentialsOrNull() ?: return null
        val ok = cloudClient.setSwitch(server, authKey, cloudId, device.switchId, on)
        logger.info(DiagnosticLogger.RPC, "Repli cloud ${device.ipAddress}#${device.switchId} → ${if (ok) "réussi" else "échoué"}")
        return if (ok) RpcResult.Success(SwitchSetResult()) else null
    }

    /**
     * Choisit et lance le bon mécanisme de minuteur selon les paramètres fournis — seul point
     * d'entrée pour ce branchement, appelé par le Tableau et l'écran Détail (Configurer). Centralisé
     * ici depuis le 2026-09-21 : chacun des deux avait sa propre copie du même `when`, et
     * `stopPresenceThenStartTimer` avait raté le correctif « sans aucune limite » du 2026-09-11
     * ajouté seulement sur `startTimer`, laissant la prise éteinte après avoir coupé la présence.
     * [seconds] null = sans limite de durée. Les deux peuvent être absents : simple allumage, sans
     * aucune limite automatique, comme la bascule de la tuile.
     *
     * @return ce qui s'est réellement passé sur l'appareil — à montrer à l'utilisateur dès que ce
     * n'est pas [TimerStartResult.Started] (voir [TimerStartResult]).
     */
    suspend fun dispatchStartTimer(device: Device, seconds: Int?, thresholdW: Int?, detail: String?): TimerStartResult {
        val result = when {
            seconds == null && thresholdW != null -> startUnlimitedChargeTimer(device, thresholdW)
            seconds != null && thresholdW != null -> startChargeTimer(device, seconds, thresholdW, detail)
            seconds != null -> startedOrNot(startTimer(device, seconds, detail))
            else -> startedOrNot(userToggle(device, on = true))
        }
        if (result != TimerStartResult.Started) {
            logger.warn(DiagnosticLogger.RPC, "Minuteur ${device.ipAddress}#${device.switchId} : $result")
        }
        return result
    }

    private fun startedOrNot(result: RpcResult<*>): TimerStartResult =
        if (result is RpcResult.Success) TimerStartResult.Started else TimerStartResult.NotStarted

    /**
     * La prise vient d'être allumée mais sa coupure sur seuil n'a pas pu être installée : on la
     * rééteint plutôt que de la laisser allumée sans la coupure demandée. Éteindre annule aussi
     * un éventuel minuteur natif.
     */
    private suspend fun switchOffForMissingCutoff(ip: String, device: Device): TimerStartResult {
        val off = rpcClient.setSwitch(ip, device.switchId, on = false)
        return if (off is RpcResult.Success) TimerStartResult.CutoffMissingSwitchedOff else TimerStartResult.CutoffMissingStillOn
    }

    /**
     * Allume le canal en armant un minuteur **one-shot** sur l'appareil (`toggle_after`).
     * Autonome ensuite : l'appareil gère le compte à rebours, le téléphone peut être fermé.
     *
     * Un seul appel RPC, et surtout **aucune écriture dans la configuration de l'appareil** : le
     * minuteur ne vaut que pour cet allumage-ci. C'est le correctif du bug où un minuteur arrivé
     * à son terme laissait `auto_off` armé, si bien que tout allumage ultérieur — y compris via
     * le bouton physique — se coupait tout seul.
     */
    suspend fun startTimer(device: Device, seconds: Int, detail: String?): RpcResult<Unit> {
        val (_, set) = withIp(device) { ip -> rpcClient.setSwitch(ip, device.switchId, on = true, toggleAfterSec = seconds) }
        if (set is RpcResult.RpcError) return set
        if (set is RpcResult.Failure) return set
        // Notification de fin best-effort : un souci ici ne doit jamais remettre en cause le
        // minuteur, déjà armé avec succès sur l'appareil.
        // Notif de fin coupée pour ce canal : aucun script, et retrait d'une éventuelle entrée
        // laissée par un minuteur précédent (elle notifierait la fin de celui-ci).
        ntfyTopic()?.let { topic ->
            if (device.notifies(NotifyKind.TIMER_END)) {
                deployTimerNotifyScript(device, topic, context.getString(R.string.notif_timer_ended, detail.orEmpty()))
            } else {
                removeTimerNotifyScript(device)
            }
        }
        rememberPendingTimer(device.id, seconds, detail, thresholdW = null)
        return RpcResult.Success(Unit)
    }

    /** Sujet ntfy si le service est activé, sinon null — condition unique à tester partout. */
    private fun ntfyTopic(): String? = if (appPreferences.ntfyEnabled.value) appPreferences.ntfyTopic.value else null

    /**
     * Vrai si ntfy n'a **jamais** été réglé sur cette installation (voir
     * [AppPreferences.ntfyNeverSet]) : neuve, réinstallée, ou tout juste importée — l'export ne
     * contient pas le sujet ntfy, qui est un secret.
     *
     * Règle (2026-12-22) : une telle installation ne réécrit **rien** de ce qui touche ntfy sur
     * les appareils de sa propre initiative — rattrapage au premier contact, choix des
     * notifications, mise à niveau des textes, sujet du relais fumée. Elle laisse en place ce
     * qu'une autre installation y a posé. Sans cette règle, un second téléphone (ou le même après
     * un import) retirait sans prévenir les notifications des plannings et du minuteur de bouton,
     * et effaçait le sujet du relais des alarmes fumée. Le premier vrai réglage (ntfy activé avec
     * un sujet) fait passer la génération à 1, et la resynchronisation normale reprend la main.
     *
     * Limite connue : créer ou modifier soi-même un planning, un minuteur de bouton ou une
     * présence depuis une telle installation les réécrit sans ntfy — d'où le rappel, à l'import,
     * de ressaisir le sujet.
     */
    private fun ntfyNeverSetHere(): Boolean = appPreferences.ntfyNeverSet

    /**
     * Déploie (ou met à jour) le script partagé qui notifie la fin naturelle d'un minuteur sans
     * coupure sur seuil — seul cas sans aucun script associé sinon. Best-effort, ne fait jamais
     * échouer l'appelant. Partagé par appareil (consolidation 2026-09-29, voir
     * [TimerNotifyScriptGenerator]) : ajoute/remplace juste ce canal via `Script.Eval` si le
     * script tourne déjà, sans toucher aux autres canaux suivis — jamais de redéploiement complet
     * tant qu'il est en vie, même raison que [upsertChargeSupervisorChannel].
     */
    private suspend fun deployTimerNotifyScript(device: Device, topic: String, body: String) {
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        val scripts = listResult.getOrNull()?.scripts ?: return
        val existing = scripts.firstOrNull { it.name == TimerNotifyScriptGenerator.SCRIPT_NAME }
        val config = TimerNotifyScriptGenerator.ChannelConfig(device.switchId, device.name, body)

        if (existing != null && existing.running) {
            rpcClient.scriptEval(ip, existing.id, TimerNotifyScriptGenerator.evalUpsertChannel(config))
            rpcClient.scriptSetConfig(ip, existing.id, enable = false)
            return
        }

        val scriptId = existing?.id ?: rpcClient.scriptCreate(ip, TimerNotifyScriptGenerator.SCRIPT_NAME).getOrNull()?.id ?: return
        if (existing != null) rpcClient.scriptStop(ip, scriptId)
        val code = TimerNotifyScriptGenerator.generateSupervisor(listOf(config), selfId = scriptId, ntfyTopic = topic)
        rpcClient.scriptPutCode(ip, scriptId, code)
        // enable=false (2026-08-22) : script transitoire — le minuteur natif qu'il accompagne ne
        // survit pas à un redémarrage de l'appareil, lui non plus ne doit pas redémarrer au boot.
        // Avec enable=true, il repartait avec la prise et envoyait une notification « minuteur
        // terminé » périmée à la première extinction manuelle venue, même des jours plus tard.
        // Même choix que le script de coupure d'un planning (seul à faire déjà enable=false).
        rpcClient.scriptSetConfig(ip, scriptId, enable = false)
        rpcClient.scriptStart(ip, scriptId)
    }

    /**
     * Retire [device] du suivi du script de notif de fin de minuteur, sans toucher aux autres
     * canaux (consolidation 2026-09-29) — ne fait rien si le script n'existe pas ou n'est pas en
     * cours d'exécution (rien à retirer), même logique que [removeChargeSupervisorChannel].
     */
    private suspend fun removeTimerNotifyScript(device: Device) {
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        val existing = listResult.getOrNull()?.scripts?.firstOrNull { it.name == TimerNotifyScriptGenerator.SCRIPT_NAME }
        if (existing == null || !existing.running) return
        rpcClient.scriptEval(ip, existing.id, TimerNotifyScriptGenerator.evalRemoveChannel(device.switchId))
        logger.info(DiagnosticLogger.RPC, "Notif fin de minuteur retirée @ $ip#${device.switchId}")
    }

    /**
     * Comme [startTimer] (minuteur natif + compte à rebours), mais déploie en plus une entrée
     * dans le script superviseur de **coupure sur seuil de consommation** : la prise se coupe
     * avant la fin si `apower` reste sous [thresholdW] pendant 60 s. Réservé aux prises qui
     * mesurent la puissance.
     */
    suspend fun startChargeTimer(device: Device, seconds: Int, thresholdW: Int, detail: String?): TimerStartResult {
        // 1. Minuteur natif (durée max + compte à rebours).
        val (ip, set) = withIp(device) { i -> rpcClient.setSwitch(i, device.switchId, on = true, toggleAfterSec = seconds) }
        if (set !is RpcResult.Success) return TimerStartResult.NotStarted

        // 2. Ce canal dans le script superviseur de coupure — les autres canaux qu'il surveille
        // éventuellement déjà ne sont jamais touchés (voir upsertChargeSupervisorChannel).
        cleanupLegacyChargeScripts(ip, device)
        // Notif de fin coupée = corps vide (voir ChannelConfig.endBody) ; la coupure reste armée.
        val endBody = if (device.notifies(NotifyKind.TIMER_END)) context.getString(R.string.notif_timer_ended, detail.orEmpty()) else ""
        val config = ChargeScriptGenerator.ChannelConfig(
            device.switchId, thresholdW, graceSec = 0, device.name, endBody, notifyCutoff = device.notifies(NotifyKind.CUTOFF),
        )
        if (upsertChargeSupervisorChannel(ip, config, listOf(device) + siblingsSharingIp(device)) !is RpcResult.Success) {
            return switchOffForMissingCutoff(ip, device)
        }

        rememberPendingTimer(device.id, seconds, detail, thresholdW = thresholdW)
        return TimerStartResult.Started
    }

    /**
     * Comme [startChargeTimer], mais **sans limite de durée** : aucun minuteur natif armé, la
     * prise reste allumée jusqu'à la coupure sur seuil. Période de grâce fixe de 15 minutes avant
     * toute surveillance de la consommation (voir [ChargeScriptGenerator]) — sans elle, un
     * appareil qui met un instant à vraiment tirer du courant risquerait une coupure immédiate,
     * plus gênant ici qu'avec une durée maximale en filet de sécurité comme dans [startChargeTimer].
     * Pas de fin naturelle à notifier ici (pas de minuteur natif), donc [ChargeScriptGenerator.
     * ChannelConfig.endBody] vide.
     */
    suspend fun startUnlimitedChargeTimer(device: Device, thresholdW: Int): TimerStartResult {
        val (ip, set) = withIp(device) { i -> rpcClient.setSwitch(i, device.switchId, on = true) }
        if (set !is RpcResult.Success) return TimerStartResult.NotStarted

        cleanupLegacyChargeScripts(ip, device)
        val config = ChargeScriptGenerator.ChannelConfig(
            device.switchId, thresholdW, graceSec = UNLIMITED_CHARGE_GRACE_SEC, device.name, endBody = "",
            notifyCutoff = device.notifies(NotifyKind.CUTOFF),
        )
        // Sans limite de durée, la coupure sur seuil est la seule chose qui éteindra la prise :
        // si elle n'est pas en place, la prise resterait allumée pour toujours.
        if (upsertChargeSupervisorChannel(ip, config, listOf(device) + siblingsSharingIp(device)) !is RpcResult.Success) {
            return switchOffForMissingCutoff(ip, device)
        }
        return TimerStartResult.Started
    }

    /**
     * Supprime d'éventuels scripts hérités (un par canal, avant le 2026-08-17) : transitoires par
     * nature (se désactivent seuls après usage), donc aucun état en cours à migrer contrairement
     * au minuteur bouton — un simple nettoyage best-effort suffit.
     */
    private suspend fun cleanupLegacyChargeScripts(ip: String, device: Device) {
        val scripts = rpcClient.scriptList(ip).getOrNull()?.scripts.orEmpty()
        (listOf(device) + siblingsSharingIp(device)).forEach { d ->
            scripts.firstOrNull { it.name == "hestia_charge_${d.switchId}" }?.let {
                rpcClient.scriptStop(ip, it.id)
                rpcClient.scriptDelete(ip, it.id)
            }
        }
    }

    /**
     * Ajoute [config] au script superviseur partagé de coupure sur seuil, ou le remplace s'il
     * suivait déjà ce canal (nouveau minuteur relancé dessus). **Ne touche jamais** aux autres
     * canaux déjà surveillés : si le script tourne déjà **et** est à jour, la mutation passe par
     * `Script.Eval` (mémoire du script inchangée pour tout le reste, voir [ChargeScriptGenerator])
     * — seul un premier déploiement (aucun script, existant mais arrêté, ou périmé — voir
     * [ChargeScriptGenerator.parseNotifVersion]) réécrit le code en dur.
     */
    private suspend fun upsertChargeSupervisorChannel(
        ip: String,
        config: ChargeScriptGenerator.ChannelConfig,
        rows: List<Device>,
    ): RpcResult<Unit> {
        val list = rpcClient.scriptList(ip)
        list.errorOrNull()?.let { return it }
        val existing = list.getOrNull()?.scripts?.firstOrNull { it.name == ChargeScriptGenerator.SUPERVISOR_SCRIPT_NAME }

        // Script périmé (généré par une version de Hestia antérieure à l'ajout de la durée de
        // charge dans la notif, 2026-09-17) : Script.Eval laisserait l'ancien texte en place
        // indéfiniment, aucune action dans l'appli ne le rattraperait jamais autrement (retour
        // David : « un utilisateur lambda ne va pas redémarrer sa prise pour ça »). On relit sa
        // config complète pendant qu'il tourne encore (Eval fonctionne, PutCode non), pour ne rien
        // perdre des autres canaux déjà suivis, puis on force un redéploiement complet ci-dessous.
        var otherChannels = emptyList<ChargeScriptGenerator.ChannelConfig>()
        var stale = false
        if (existing != null && existing.running) {
            val code = rpcClient.scriptGetCode(ip, existing.id).getOrNull()?.data
            val upToDate = code != null && ChargeScriptGenerator.parseNotifVersion(code) >= ChargeScriptGenerator.NOTIF_VERSION
            if (upToDate) {
                val eval = rpcClient.scriptEval(ip, existing.id, ChargeScriptGenerator.evalUpsertChannel(config))
                eval.errorOrNull()?.let { return it }
                // Rattrapage des scripts déployés avant le 2026-08-22 en enable=true : couper
                // l'auto-démarrage sans arrêter le script (enable ne joue qu'au boot). Sans ça, un
                // redémarrage de l'appareil relancerait le script avec la config flash d'origine —
                // canaux périmés compris, qui couperaient une prise allumée manuellement dès 60 s
                // sous leur seuil (variante du bug de persistance, trouvée à l'audit du 2026-08-21).
                rpcClient.scriptSetConfig(ip, existing.id, enable = false)
                return RpcResult.Success(Unit)
            }
            stale = true
            otherChannels = rpcClient.scriptEval(ip, existing.id, ChargeScriptGenerator.evalReadFullConfig())
                .getOrNull()?.result?.let { ChargeScriptGenerator.parseFullEvalResult(it) }
                ?.filterNot { it.switchId == config.switchId }
                .orEmpty()
                // Script périmé = sans drapeaux de notif : les lignes Device des autres canaux font foi.
                .let { applyMaskToChargeConfigs(it, rows) }
        }

        // Pas d'éviction du relais ici, volontairement : ce script reste enable:false en
        // permanence (voir plus bas), il ne consomme donc jamais de slot dans la limite des 3
        // scripts activés — l'évincer avant sa création serait inutile (bug trouvé le 2026-09-01,
        // en creusant pourquoi le relais disparaissait sans raison lors d'un test de saturation).
        val scriptId = existing?.id ?: run {
            val create = rpcClient.scriptCreate(ip, ChargeScriptGenerator.SUPERVISOR_SCRIPT_NAME)
            create.errorOrNull()?.let { return it }
            create.getOrNull()!!.id
        }
        if (existing != null || stale) rpcClient.scriptStop(ip, scriptId)
        val topic = ntfyTopic()
        val code = ChargeScriptGenerator.generateSupervisor(
            otherChannels + config, selfId = scriptId, ntfyTopic = topic,
            ntfyCutoffBody = if (topic != null) cutoffBodyTemplate() else "",
        )
        rpcClient.scriptPutCode(ip, scriptId, code).errorOrNull()?.let { return it }
        // enable=false (2026-08-22) : script transitoire — le minuteur natif qu'il surveille ne
        // survit pas à un redémarrage de l'appareil, lui non plus ne doit pas redémarrer au boot.
        // Avec enable=true, il repartait avec la config flash d'origine (canaux périmés compris)
        // et pouvait couper une prise allumée manuellement, sans aucun minuteur en cours.
        rpcClient.scriptSetConfig(ip, scriptId, enable = false).errorOrNull()?.let { return it }
        rpcClient.scriptStart(ip, scriptId).errorOrNull()?.let { return it }
        return RpcResult.Success(Unit)
    }

    /**
     * Retire [switchId] du suivi du script superviseur, sans toucher aux autres canaux. Ne fait
     * rien si le script n'existe pas ou n'est pas en cours d'exécution (rien à retirer) — s'il
     * n'a plus aucun canal après ce retrait, il se désactive lui-même au prochain top (voir
     * [ChargeScriptGenerator.generateSupervisor]), pas besoin de le faire depuis Hestia.
     */
    private suspend fun removeChargeSupervisorChannel(device: Device) {
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        val existing = listResult.getOrNull()?.scripts?.firstOrNull { it.name == ChargeScriptGenerator.SUPERVISOR_SCRIPT_NAME }
        if (existing == null || !existing.running) return
        rpcClient.scriptEval(ip, existing.id, ChargeScriptGenerator.evalRemoveChannel(device.switchId))
    }

    /** Mémorise un minuteur en attente pour la notification de fin (voir [PendingTimer]). */
    private fun rememberPendingTimer(deviceId: Long, seconds: Int, detail: String?, thresholdW: Int?) {
        appPreferences.putPendingTimer(
            PendingTimer(deviceId, System.currentTimeMillis() + seconds * 1000L, detail.orEmpty(), thresholdW),
        )
    }

    /**
     * Vrai si ce canal a été coupé par **un script**, peu importe lequel — basé sur `source ==
     * "loopback"` (`Switch.GetStatus`), validé en direct le 2026-08-17. Remplace l'ancienne
     * détection (« le script de coupure a disparu/s'est désactivé »), qui ne se généralisait pas
     * à un script partagé entre plusieurs canaux : `source` est une propriété du canal lui-même,
     * indépendante du nombre de scripts sur l'appareil.
     */
    suspend fun cutoffScriptFired(device: Device): Boolean {
        val (_, result) = withIp(device) { ip -> rpcClient.getSwitchStatus(ip, device.switchId) }
        return result.getOrNull()?.source == "loopback"
    }

    /** Horloge de l'appareil pour le contrôle de dérive (epoch + heure rapportée). */
    suspend fun getDeviceClock(device: Device): RpcResult<DeviceClock?> {
        val (_, r) = withIp(device) { ip -> rpcClient.getFullStatus(ip) }
        return when (r) {
            is RpcResult.Success -> {
                val sys = r.value.sys
                RpcResult.Success(sys?.unixtime?.let { DeviceClock(it, sys.time) })
            }
            is RpcResult.RpcError -> r
            is RpcResult.Failure -> r
        }
    }

    /**
     * Lit les plages de présence de **ce canal** depuis le script partagé de l'appareil (jamais
     * supposées). Privé depuis la fusion Planning/Présence (2026-08-18) : la présence est
     * désormais une simple variante de [Planning] ([Planning.isPresence]) — [getPlannings] est le
     * seul point d'entrée public, il fusionne les deux réalisations en une seule liste.
     *
     * Lit par `Script.Eval` si le script tourne (mémoire vivante, seule à jour dès qu'un canal a
     * été modifié sans redéploiement — voir [PresenceScriptGenerator]), sinon par le texte
     * enregistré (`Script.GetCode`, fiable uniquement dans ce cas puisque rien n'a pu diverger).
     */
    private suspend fun getPresenceWindows(device: Device): RpcResult<List<PresenceWindow>> {
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return RpcResult.Success(emptyList())
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        listResult.errorOrNull()?.let { return it }
        val running = listResult.getOrNull()?.scripts?.firstOrNull { it.name == PresenceScriptGenerator.SCRIPT_NAME && it.running }

        val channels = if (running != null) {
            val json = rpcClient.scriptEval(ip, running.id, PresenceScriptGenerator.evalReadConfig()).getOrNull()?.result
            json?.let { PresenceScriptGenerator.parseChannels(it) }.orEmpty()
        } else {
            loadOrMigratePresenceScript(device).second.map { it.switchId to it.windows }
        }
        return RpcResult.Success(channels.firstOrNull { it.first == device.switchId }?.second.orEmpty())
    }

    /**
     * Déploie **l'ensemble des plages de ce canal** dans le script de présence partagé de
     * l'appareil, sans toucher aux autres canaux qu'il suit déjà. Liste vide → retire ce canal
     * ([stopPresence]). Neutralise d'abord un `auto_off` posé hors d'Hestia. Privé depuis la
     * fusion Planning/Présence — voir [createPlanning]/[updatePlanning]/[deletePlanning].
     */
    private suspend fun setPresenceWindows(device: Device, windows: List<PresenceWindow>): RpcResult<Unit> {
        if (windows.isEmpty()) return stopPresence(device)
        val (_, clear) = withIp(device) { i -> rpcClient.clearAutoOff(i, device.switchId) }
        clear.errorOrNull()?.let { return it }
        return applyPresenceChannel(
            device, PresenceScriptGenerator.ChannelConfig(device.switchId, device.name, windows, device.notifies(NotifyKind.PRESENCE)),
        )
    }

    /**
     * Retire **ce canal** du suivi du script de présence partagé — les autres canaux qu'il suit
     * éventuellement restent inchangés (jusqu'au 2026-08-18, ceci arrêtait et supprimait tout le
     * script, y compris pour un bloc multi-canaux : bug de portée corrigé par la mutualisation).
     */
    suspend fun stopPresence(device: Device): RpcResult<Unit> = applyPresenceChannel(device, null)

    /**
     * Coupe la présence de **ce canal pour aujourd'hui seulement** — la configuration permanente
     * (jours, horaires, marge) n'est pas touchée, la présence reprend normalement le lendemain.
     * Contrairement à [stopPresence] (retrait définitif, tous les jours), c'est l'action du
     * bouton ON/OFF pendant une présence en cours (demande de David, 2026-08-22) : « couper
     * Présence » se comprend comme « pas aujourd'hui », pas comme « supprimer la config ».
     * Mutation `Script.Eval` sur `STATE` uniquement (voir [PresenceScriptGenerator.evalStopToday]),
     * jamais sur `CFG` — même famille de mutation que le reste des lots de ce soir. Réaligne la
     * flash tout de suite après (voir [realignPresenceFlash]) : sans ça, la coupure du jour
     * n'existe qu'en mémoire vive et disparaît si le script redémarre pour une raison quelconque
     * (pas forcément une coupure secteur complète) — bug vécu en direct le 2026-08-22, la présence
     * repartait d'elle-même après une coupure censée tenir jusqu'au lendemain.
     */
    suspend fun stopPresenceForToday(device: Device): RpcResult<Unit> {
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        listResult.errorOrNull()?.let { return it }
        val running = listResult.getOrNull()?.scripts?.firstOrNull { it.name == PresenceScriptGenerator.SCRIPT_NAME && it.running }
            ?: return RpcResult.Success(Unit) // rien en cours, rien à couper
        val eval = rpcClient.scriptEval(ip, running.id, PresenceScriptGenerator.evalStopToday(device.switchId))
        eval.errorOrNull()?.let { return it }
        realignPresenceFlash(ip, running.id, listOf(device) + siblingsSharingIp(device))
        pushBlockedOffTodayToButtonTimer(ip, device)
        return RpcResult.Success(Unit)
    }

    /**
     * Suspend, pour aujourd'hui seulement, le blocage du minuteur bouton sur ce canal (voir
     * [ButtonTimerScriptGenerator.evalSetBlockedOffToday]) — pendant de [stopPresenceForToday]
     * côté bouton. Best-effort et silencieux : si le canal n'a pas de minuteur bouton configuré,
     * ou si son script n'est pas en cours d'exécution, il n'y a simplement rien à débloquer.
     */
    private suspend fun pushBlockedOffTodayToButtonTimer(ip: String, device: Device) = withContext(NonCancellable) {
        val listResult = rpcClient.scriptList(ip)
        val running = listResult.getOrNull()?.scripts?.firstOrNull { it.name == ButtonTimerScriptGenerator.SCRIPT_NAME && it.running }
            ?: return@withContext
        val eval = rpcClient.scriptEval(ip, running.id, ButtonTimerScriptGenerator.evalSetBlockedOffToday(device.switchId))
        if (eval.errorOrNull() != null) {
            logger.warn(DiagnosticLogger.RPC, "Déblocage bouton (aujourd'hui) @ $ip : Eval refusé")
            return@withContext
        }
        realignButtonTimerFlash(ip, running.id, listOf(device) + siblingsSharingIp(device))
    }

    /**
     * Ajoute/remplace [config] pour son canal dans le script de présence partagé, ou retire ce
     * canal si [config] est nul — sans jamais toucher aux autres canaux déjà suivis. Si le script
     * tourne déjà, la mutation passe par `Script.Eval` (mémoire des autres canaux inchangée) ; sinon
     * (script absent, arrêté, ou reprise d'anciens scripts par canal), un premier déploiement
     * classique reprend les réglages déjà connus des autres canaux avant de tout réécrire — sans
     * risque puisqu'il n'y a alors rien de vivant à perdre.
     */
    private suspend fun applyPresenceChannel(device: Device, config: PresenceScriptGenerator.ChannelConfig?): RpcResult<Unit> {
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        listResult.errorOrNull()?.let { return it }
        val running = listResult.getOrNull()?.scripts?.firstOrNull { it.name == PresenceScriptGenerator.SCRIPT_NAME && it.running }

        if (running != null) {
            val evalCode = if (config != null) {
                PresenceScriptGenerator.evalUpsertChannel(config)
            } else {
                PresenceScriptGenerator.evalRemoveChannel(device.switchId)
            }
            val eval = rpcClient.scriptEval(ip, running.id, evalCode)
            eval.errorOrNull()?.let { return it }
            // La mutation n'existe qu'en mémoire vive à ce stade : réaligner la flash tout de
            // suite, sinon le prochain redémarrage de l'appareil la ferait disparaître (bug de
            // fond vécu en direct le 2026-08-21, un planning supprimé ressuscité au rebranchement).
            realignPresenceFlash(ip, running.id, listOf(device) + siblingsSharingIp(device))
            pushBlockedToButtonTimer(ip, device, config?.windows.orEmpty())
            return RpcResult.Success(Unit)
        }

        val (_, existing) = loadOrMigratePresenceScript(device)
        val others = existing.filterNot { it.switchId == device.switchId }
        val updated = if (config != null) others + config else others
        val result = deployPresenceScript(ip, updated)
        if (result is RpcResult.Success) pushBlockedToButtonTimer(ip, device, config?.windows.orEmpty())
        return result
    }

    /**
     * Pousse les plages interdites d'armement du minuteur bouton sur ce canal (voir
     * [ButtonTimerScriptGenerator.evalSetBlocked]) — pendant de [applyPresenceChannel] côté
     * bouton, seul point de synchronisation nécessaire puisque `createPlanning`/`updatePlanning`/
     * `deletePlanning`/`stopPresence` passent tous par lui. [windows] vide = plus aucune présence
     * sur ce canal, débloque totalement. Best-effort et silencieux : si le canal n'a pas de
     * minuteur bouton configuré, ou si son script n'est pas en cours d'exécution, il n'y a
     * simplement rien à bloquer pour l'instant — se corrigera au prochain passage par ici.
     */
    private suspend fun pushBlockedToButtonTimer(ip: String, device: Device, windows: List<PresenceWindow>) =
        withContext(NonCancellable) {
            val listResult = rpcClient.scriptList(ip)
            val running = listResult.getOrNull()?.scripts
                ?.firstOrNull { it.name == ButtonTimerScriptGenerator.SCRIPT_NAME && it.running }
                ?: return@withContext
            val eval = rpcClient.scriptEval(ip, running.id, ButtonTimerScriptGenerator.evalSetBlocked(device.switchId, windows))
            if (eval.errorOrNull() != null) {
                logger.warn(DiagnosticLogger.RPC, "Synchro blocage bouton @ $ip : Eval refusé")
                return@withContext
            }
            realignButtonTimerFlash(ip, running.id, listOf(device) + siblingsSharingIp(device))
        }

    /**
     * Réécrit le texte enregistré (flash) du script de présence pour qu'il corresponde exactement
     * à sa mémoire vive — config **et** état, minuteurs de plages tirés au sort compris — puis le
     * redémarre : le script repart avec la mémoire qu'il avait (~1-2 s d'interruption, invisible
     * pour un tick à la minute). Mécanisme validé en direct le 2026-08-22 (Lot 1, y compris la
     * survie à une vraie coupure secteur). Sans ce réalignement, toute mutation `Eval` disparaît
     * au prochain redémarrage de l'appareil, le script relisant la flash au boot.
     *
     * Best-effort : un échec laisse le script tourner avec une flash en retard — pas pire
     * qu'avant ce correctif, et le prochain passage retente. [NonCancellable] : une fois commencé,
     * va au bout même si l'écran appelant se ferme (jamais un script laissé à l'arrêt parce qu'un
     * ViewModel a été détruit entre le Stop et le Start — leçon du bug de renommage ntfy).
     *
     * [rows] : lignes Device des canaux de l'appareil, dont les choix de notif priment sur la mémoire du script.
     */
    private suspend fun realignPresenceFlash(ip: String, scriptId: Int, rows: List<Device>) = withContext(NonCancellable) {
        val json = rpcClient.scriptEval(ip, scriptId, PresenceScriptGenerator.evalReadFull()).getOrNull()?.result
        val snapshot = json?.let { PresenceScriptGenerator.parseLiveSnapshot(it) }
        if (snapshot == null) {
            logger.warn(DiagnosticLogger.RPC, "Réalignement présence @ $ip : snapshot illisible, flash laissée en l'état")
            return@withContext
        }
        val (liveConfigs, stateJson) = snapshot
        val configs = applyMaskToPresenceConfigs(liveConfigs, rows)
        if (configs.isEmpty()) {
            // Plus aucun canal suivi : suppression complète, comme deployPresenceScript avec une
            // liste vide — libère au passage un des 3 emplacements de script de l'appareil.
            rpcClient.scriptStop(ip, scriptId)
            rpcClient.scriptDelete(ip, scriptId)
            logger.info(DiagnosticLogger.RPC, "Script présence supprimé (plus aucun canal) @ $ip")
            return@withContext
        }
        val topic = ntfyTopic()
        val code = PresenceScriptGenerator.generateSupervisor(
            configs,
            ntfyTopic = topic,
            ntfyStartBody = if (topic != null) context.getString(R.string.notif_ntfy_presence_started) else "",
            ntfyEndBody = if (topic != null) context.getString(R.string.notif_ntfy_presence_ended) else "",
            initialStateJson = stateJson,
        )
        rpcClient.scriptStop(ip, scriptId).errorOrNull()?.let {
            logger.warn(DiagnosticLogger.RPC, "Réalignement présence @ $ip : Stop refusé, flash laissée en l'état")
            return@withContext
        }
        val put = rpcClient.scriptPutCode(ip, scriptId, code)
        if (put.errorOrNull() != null) {
            // Flash inchangée (ancienne version toujours valide) : on relance simplement le script.
            logger.warn(DiagnosticLogger.RPC, "Réalignement présence @ $ip : PutCode refusé, redémarrage sur l'ancien texte")
            rpcClient.scriptStart(ip, scriptId)
            return@withContext
        }
        rpcClient.scriptSetConfig(ip, scriptId, enable = true)
        rpcClient.scriptStart(ip, scriptId)
        logger.info(DiagnosticLogger.RPC, "Flash présence réalignée @ $ip (${configs.size} canal(aux))")
    }

    /**
     * Lit les canaux actuellement suivis par le script de présence partagé, en reprenant
     * d'éventuels scripts hérités (un par canal, avant le 2026-08-18) si le script partagé
     * n'existe pas encore — transparent pour l'utilisateur, fusionnés puis les anciens supprimés.
     */
    private suspend fun loadOrMigratePresenceScript(device: Device): Pair<String, List<PresenceScriptGenerator.ChannelConfig>> {
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        val scripts = listResult.getOrNull()?.scripts.orEmpty()
        val allDevices = listOf(device) + siblingsSharingIp(device)

        val shared = scripts.firstOrNull { it.name == PresenceScriptGenerator.SCRIPT_NAME }
        if (shared != null) {
            val code = rpcClient.scriptGetCode(ip, shared.id).getOrNull()?.data ?: return ip to emptyList()
            // Texte enregistré sans mémoire des choix de notif : chaque canal reprend ceux de SA
            // ligne (canal frère compris), jamais les valeurs par défaut.
            val configs = PresenceScriptGenerator.parseSupervisor(code).orEmpty().mapNotNull { (switchId, windows) ->
                val owner = allDevices.firstOrNull { it.switchId == switchId } ?: return@mapNotNull null
                PresenceScriptGenerator.ChannelConfig(switchId, owner.name, windows, owner.notifies(NotifyKind.PRESENCE))
            }
            return ip to configs
        }

        // Pas de script partagé : reprendre d'éventuels scripts hérités (ancien format, un par
        // canal), les fusionner dans le nouveau, puis nettoyer les anciens — best-effort, jamais
        // bloquant si un des scripts hérités est illisible (juste ignoré).
        val legacy = allDevices.mapNotNull { d ->
            val entry = scripts.firstOrNull { it.name == PresenceScriptGenerator.legacyScriptName(d.switchId) } ?: return@mapNotNull null
            val code = rpcClient.scriptGetCode(ip, entry.id).getOrNull()?.data ?: return@mapNotNull null
            val windows = PresenceScriptGenerator.parseLegacyChannel(code) ?: return@mapNotNull null
            entry to PresenceScriptGenerator.ChannelConfig(d.switchId, d.name, windows, d.notifies(NotifyKind.PRESENCE))
        }
        if (legacy.isEmpty()) return ip to emptyList()
        val migrated = legacy.map { it.second }
        deployPresenceScript(ip, migrated)
        legacy.forEach { (entry, _) ->
            rpcClient.scriptStop(ip, entry.id)
            rpcClient.scriptDelete(ip, entry.id)
        }
        return ip to migrated
    }

    /** Réécrit le script de présence partagé avec exactement [configs] ; le supprime si la liste est vide. */
    private suspend fun deployPresenceScript(ip: String, configs: List<PresenceScriptGenerator.ChannelConfig>): RpcResult<Unit> {
        val list = rpcClient.scriptList(ip)
        list.errorOrNull()?.let { return it }
        val existing = list.getOrNull()?.scripts?.firstOrNull { it.name == PresenceScriptGenerator.SCRIPT_NAME }

        if (configs.isEmpty()) {
            existing?.let {
                rpcClient.scriptStop(ip, it.id)
                rpcClient.scriptDelete(ip, it.id).errorOrNull()?.let { e -> return e }
                // Un slot vient de se libérer : le relais peut désormais y avoir sa place (point
                // laissé en attente le 2026-09-03 — sans ça, il ne revenait que lors du prochain
                // changement ntfy ou ajout de détecteur, jamais juste parce qu'un réglage a été
                // retiré ; retour David : « prévoir un retrait aussi à la suppression »).
                resyncSmokeRelay()
            }
            return RpcResult.Success(Unit)
        }

        // Évince le relais avant toute transition vers enable:true — création comme réactivation
        // d'un script existant mais désactivé (jamais le cas normalement pour celui-ci, mais reste
        // défensif : voir DeviceRepository.evictSmokeRelayIfNeeded).
        if (existing == null || !existing.enable) evictSmokeRelayIfNeeded(ip, list.getOrNull()?.scripts.orEmpty())
        val scriptId = existing?.id ?: run {
            val create = rpcClient.scriptCreate(ip, PresenceScriptGenerator.SCRIPT_NAME)
            create.errorOrNull()?.let { return it }
            create.getOrNull()!!.id
        }
        if (existing != null) rpcClient.scriptStop(ip, scriptId)
        val topic = ntfyTopic()
        // Plusieurs plages possibles par canal : le script ne sait pas, au moment où il bascule,
        // laquelle a déclenché — texte générique plutôt qu'un horaire qui serait celui de la
        // mauvaise plage (contrairement au planning, qui n'a qu'un seul créneau).
        val code = PresenceScriptGenerator.generateSupervisor(
            configs,
            ntfyTopic = topic,
            ntfyStartBody = if (topic != null) context.getString(R.string.notif_ntfy_presence_started) else "",
            ntfyEndBody = if (topic != null) context.getString(R.string.notif_ntfy_presence_ended) else "",
        )
        rpcClient.scriptPutCode(ip, scriptId, code).errorOrNull()?.let { return it }
        rpcClient.scriptSetConfig(ip, scriptId, enable = true).errorOrNull()?.let { return it }
        rpcClient.scriptStart(ip, scriptId).errorOrNull()?.let { return it }
        return RpcResult.Success(Unit)
    }

    // --- Minuteur déclenché par le bouton physique ---
    // Un seul script partagé par appareil physique depuis le 2026-08-17 (voir
    // ButtonTimerScriptGenerator) — la limite Shelly de 3 scripts activés par appareil rendait
    // un script par canal intenable dès 3 canaux configurés sur un même bloc.

    /** [durationSeconds] null = sans limite de durée (seuil alors obligatoire, voir [ButtonTimerScriptGenerator]). */
    data class ButtonTimerConfig(val enabled: Boolean, val durationSeconds: Int?, val thresholdW: Int?)

    /** Tous les autres canaux du même appareil physique (même IP), [device] exclu. */
    private suspend fun siblingsSharingIp(device: Device): List<Device> =
        deviceDao.getAllOnce().filter { it.ipAddress == device.ipAddress && it.id != device.id }

    /**
     * Lit la config réellement déployée sur l'appareil (jamais supposée, jamais stockée par
     * Hestia) — tous canaux confondus. Migre au passage d'éventuels scripts hérités (un par
     * canal, avant le 2026-08-17) vers le script partagé, de façon transparente et automatique.
     */
    private suspend fun loadOrMigrateButtonTimerScript(device: Device): Pair<String, List<ButtonTimerScriptGenerator.ChannelConfig>> {
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        val scripts = listResult.getOrNull()?.scripts.orEmpty()

        val shared = scripts.firstOrNull { it.name == ButtonTimerScriptGenerator.SCRIPT_NAME }
        if (shared != null) {
            val code = rpcClient.scriptGetCode(ip, shared.id).getOrNull()?.data ?: return ip to emptyList()
            val allDevices = listOf(device) + siblingsSharingIp(device)
            // Même règle que la présence : choix de notif repris de la ligne de chaque canal.
            val configs = ButtonTimerScriptGenerator.parse(code).orEmpty().mapNotNull { (switchId, dur, thr) ->
                val owner = allDevices.firstOrNull { it.switchId == switchId } ?: return@mapNotNull null
                buttonTimerChannel(owner, dur, thr)
            }
            return ip to configs
        }

        // Pas de script partagé : reprendre d'éventuels scripts hérités (ancien format, un par
        // canal), les fusionner dans le nouveau, puis nettoyer les anciens — best-effort, jamais
        // bloquant si un des scripts hérités est illisible (juste ignoré).
        val allDevices = listOf(device) + siblingsSharingIp(device)
        val legacy = allDevices.mapNotNull { d ->
            val entry = scripts.firstOrNull { it.name == "hestia_button_timer_${d.switchId}" } ?: return@mapNotNull null
            val code = rpcClient.scriptGetCode(ip, entry.id).getOrNull()?.data ?: return@mapNotNull null
            val (dur, thr) = parseLegacyButtonTimerMarker(code) ?: return@mapNotNull null
            entry to buttonTimerChannel(d, dur, thr)
        }
        if (legacy.isEmpty()) return ip to emptyList()
        val migrated = legacy.map { it.second }
        deployButtonTimerScript(ip, migrated)
        legacy.forEach { (entry, _) ->
            rpcClient.scriptStop(ip, entry.id)
            rpcClient.scriptDelete(ip, entry.id)
        }
        return ip to migrated
    }

    /** Config bouton d'un canal, notifs de fin et de coupure selon les choix de [device]. */
    private fun buttonTimerChannel(device: Device, durationSec: Int?, thresholdW: Int?) =
        ButtonTimerScriptGenerator.ChannelConfig(
            device.switchId, durationSec, thresholdW, device.name,
            notifyEnd = device.notifies(NotifyKind.TIMER_END),
            notifyCutoff = device.notifies(NotifyKind.CUTOFF),
        )

    /** Ancien format (avant le 2026-08-17) : un marqueur `[durée,seuil]` par script, un script par canal. */
    private fun parseLegacyButtonTimerMarker(code: String): Pair<Int?, Int?>? {
        val line = code.lineSequence().firstOrNull { it.trimStart().startsWith("// hestia_button_timer:") } ?: return null
        val payload = line.trim().removePrefix("// hestia_button_timer:").trim()
        val rows = runCatching { kotlinx.serialization.json.Json.decodeFromString<List<Int?>>(payload) }.getOrNull() ?: return null
        if (rows.size < 2) return null
        return rows[0] to rows[1]
    }

    /** Réécrit le script partagé avec exactement [configs] ; le supprime si la liste est vide. */
    private suspend fun deployButtonTimerScript(ip: String, configs: List<ButtonTimerScriptGenerator.ChannelConfig>): RpcResult<Unit> {
        val list = rpcClient.scriptList(ip)
        list.errorOrNull()?.let { return it }
        val existing = list.getOrNull()?.scripts?.firstOrNull { it.name == ButtonTimerScriptGenerator.SCRIPT_NAME }

        if (configs.isEmpty()) {
            existing?.let {
                rpcClient.scriptStop(ip, it.id)
                rpcClient.scriptDelete(ip, it.id).errorOrNull()?.let { e -> return e }
                // Un slot vient de se libérer : le relais peut désormais y avoir sa place (point
                // laissé en attente le 2026-09-03 — sans ça, il ne revenait que lors du prochain
                // changement ntfy ou ajout de détecteur, jamais juste parce qu'un réglage a été
                // retiré ; retour David : « prévoir un retrait aussi à la suppression »).
                resyncSmokeRelay()
            }
            return RpcResult.Success(Unit)
        }

        // Évince le relais avant toute transition vers enable:true — création comme réactivation
        // d'un script existant mais désactivé (jamais le cas normalement pour celui-ci, mais reste
        // défensif : voir DeviceRepository.evictSmokeRelayIfNeeded).
        if (existing == null || !existing.enable) evictSmokeRelayIfNeeded(ip, list.getOrNull()?.scripts.orEmpty())
        val scriptId = existing?.id ?: run {
            val create = rpcClient.scriptCreate(ip, ButtonTimerScriptGenerator.SCRIPT_NAME)
            create.errorOrNull()?.let { return it }
            create.getOrNull()!!.id
        }
        rpcClient.scriptStop(ip, scriptId)
        val topic = ntfyTopic()
        val code = ButtonTimerScriptGenerator.generate(
            configs,
            ntfyTopic = topic,
            ntfyEndBody = if (topic != null) context.getString(R.string.notif_button_timer_ended) else "",
            ntfyCutoffBody = if (topic != null) cutoffBodyTemplate() else "",
        )
        rpcClient.scriptPutCode(ip, scriptId, code).errorOrNull()?.let { return it }
        // enable:true (contrairement au script de coupure d'un planning) : doit redémarrer seul
        // après un redémarrage de l'appareil, la fonctionnalité ne doit pas se désactiver silencieusement.
        rpcClient.scriptSetConfig(ip, scriptId, enable = true).errorOrNull()?.let { return it }
        rpcClient.scriptStart(ip, scriptId).errorOrNull()?.let { return it }
        return RpcResult.Success(Unit)
    }

    suspend fun getButtonTimerConfig(device: Device): ButtonTimerConfig {
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return ButtonTimerConfig(false, DEFAULT_BUTTON_TIMER_SEC, null)
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        val running = listResult.getOrNull()?.scripts?.firstOrNull { it.name == ButtonTimerScriptGenerator.SCRIPT_NAME && it.running }

        val mine = if (running != null) {
            // Script déjà en cours d'exécution : sa mémoire vivante est la seule source à jour,
            // le texte enregistré peut être en retard depuis un ajout/retrait via Script.Eval.
            val json = rpcClient.scriptEval(ip, running.id, ButtonTimerScriptGenerator.evalReadConfig()).getOrNull()?.result
            json?.let { ButtonTimerScriptGenerator.parseEvalResult(it) }.orEmpty().firstOrNull { it.first == device.switchId }
        } else {
            val (_, configs) = loadOrMigrateButtonTimerScript(device)
            configs.firstOrNull { it.switchId == device.switchId }?.let { Triple(it.switchId, it.durationSec, it.thresholdW) }
        }
        return mine?.let { ButtonTimerConfig(true, it.second, it.third) } ?: ButtonTimerConfig(false, DEFAULT_BUTTON_TIMER_SEC, null)
    }

    /**
     * Seuil de coupure actuellement surveillé sur ce canal par le script `hestia_charge`, ou null
     * s'il n'y en a pas (script absent, arrêté, ou canal non suivi) — jamais stocké, relu à
     * chaque appel. Coûte un `Script.List` (+ un `Script.Eval` seulement si le script tourne) :
     * réservé aux canaux « Actif » sans planning/présence/décompte connu (seul cas où ce seuil
     * serait sinon invisible, voir [kapoue.hestia.ui.screens.dashboard.DashboardViewModel]) —
     * jamais appelé pour tous les canaux à chaque cycle. Mécanisme validé en direct sur la
     * Strip4 le 2026-08-22.
     */
    suspend fun getActiveChargeThreshold(device: Device): Int? {
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return null
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        val running = listResult.getOrNull()?.scripts
            ?.firstOrNull { it.name == ChargeScriptGenerator.SUPERVISOR_SCRIPT_NAME && it.running }
            ?: return null
        val json = rpcClient.scriptEval(ip, running.id, ChargeScriptGenerator.evalReadConfig()).getOrNull()?.result
            ?: return null
        return ChargeScriptGenerator.parseEvalResult(json).firstOrNull { it.first == device.switchId }?.second
    }

    /**
     * Même chose que [getActiveChargeThreshold], côté minuteur bouton : seuil du canal **si et
     * seulement si** il est actuellement armé (`STATE[i].armed`) — un canal configuré mais pas
     * armé (aucun appui bouton en cours) ne doit rien retourner, contrairement à
     * [getButtonTimerConfig] qui lit la config pour le **prochain** appui, armé ou non.
     */
    suspend fun getActiveButtonThreshold(device: Device): Int? {
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return null
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        val running = listResult.getOrNull()?.scripts
            ?.firstOrNull { it.name == ButtonTimerScriptGenerator.SCRIPT_NAME && it.running }
            ?: return null
        val json = rpcClient.scriptEval(ip, running.id, ButtonTimerScriptGenerator.evalReadArmedThresholds()).getOrNull()?.result
            ?: return null
        return ButtonTimerScriptGenerator.parseArmedThresholds(json).firstOrNull { it.first == device.switchId }?.second
    }

    /**
     * Active/reconfigure ou désactive le minuteur déclenché par le bouton physique **de ce
     * canal**, sans jamais toucher aux autres canaux configurés du même appareil. Si le script
     * partagé tourne déjà **et** est à jour, la modification passe par `Script.Eval` (mémoire des
     * autres canaux inchangée — voir [ButtonTimerScriptGenerator]) ; sinon (script absent, arrêté,
     * périmé — voir [ButtonTimerScriptGenerator.parseNotifVersion] — ou reprise d'anciens scripts
     * par canal), un premier déploiement classique reprend les réglages déjà connus des autres
     * canaux avant de les réécrire tous ensemble. [durationSeconds] null = sans limite de durée ;
     * [thresholdW] peut aussi être absent (aucune limite du tout, voir lot « Active pour » sans
     * limite ni coupure, 2026-09-11).
     */
    suspend fun setButtonTimer(device: Device, enabled: Boolean, durationSeconds: Int?, thresholdW: Int?): RpcResult<Unit> {
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        listResult.errorOrNull()?.let { return it }
        var running = listResult.getOrNull()?.scripts?.firstOrNull { it.name == ButtonTimerScriptGenerator.SCRIPT_NAME && it.running }

        if (running != null) {
            // Script périmé (généré par une version de Hestia antérieure à l'ajout de la durée de
            // charge dans la notif, 2026-09-17) : ce script est persistant, jamais redéployé tout
            // seul — Script.Eval laisserait l'ancien texte en place indéfiniment, sans qu'aucune
            // action dans l'appli ne le rattrape jamais (retour David : « un utilisateur lambda ne
            // va pas redémarrer sa prise pour ça »). On l'arrête pour retomber sur le chemin de
            // premier déploiement ci-dessous, qui relit sa config avant de le remplacer — rien
            // n'est perdu.
            val code = rpcClient.scriptGetCode(ip, running.id).getOrNull()?.data
            val upToDate = code != null && ButtonTimerScriptGenerator.parseNotifVersion(code) >= ButtonTimerScriptGenerator.NOTIF_VERSION
            if (!upToDate) {
                rpcClient.scriptStop(ip, running.id)
                running = null
            }
        }

        if (running != null) {
            val evalCode = if (enabled) {
                ButtonTimerScriptGenerator.evalUpsertChannel(
                    buttonTimerChannel(device, durationSeconds, thresholdW),
                )
            } else {
                ButtonTimerScriptGenerator.evalRemoveChannel(device.switchId)
            }
            val eval = rpcClient.scriptEval(ip, running.id, evalCode)
            eval.errorOrNull()?.let { return it }
            // Même réalignement que la présence : sans lui, la mutation disparaît au prochain
            // redémarrage de l'appareil (voir realignPresenceFlash).
            realignButtonTimerFlash(ip, running.id, listOf(device) + siblingsSharingIp(device))
            return RpcResult.Success(Unit)
        }

        val (_, existing) = loadOrMigrateButtonTimerScript(device)
        val others = existing.filterNot { it.switchId == device.switchId }
        val updated = if (enabled) {
            others + buttonTimerChannel(device, durationSeconds, thresholdW)
        } else {
            others
        }
        return deployButtonTimerScript(ip, updated)
    }

    /** Pendant du réalignement de présence pour le minuteur bouton — voir [realignPresenceFlash]. */
    private suspend fun realignButtonTimerFlash(ip: String, scriptId: Int, rows: List<Device>) = withContext(NonCancellable) {
        val json = rpcClient.scriptEval(ip, scriptId, ButtonTimerScriptGenerator.evalReadFull()).getOrNull()?.result
        val snapshot = json?.let { ButtonTimerScriptGenerator.parseLiveSnapshot(it) }
        if (snapshot == null) {
            logger.warn(DiagnosticLogger.RPC, "Réalignement bouton @ $ip : snapshot illisible, flash laissée en l'état")
            return@withContext
        }
        val (liveConfigs, stateJson) = snapshot
        val configs = applyMaskToButtonConfigs(liveConfigs, rows)
        if (configs.isEmpty()) {
            rpcClient.scriptStop(ip, scriptId)
            rpcClient.scriptDelete(ip, scriptId)
            logger.info(DiagnosticLogger.RPC, "Script bouton supprimé (plus aucun canal) @ $ip")
            return@withContext
        }
        val topic = ntfyTopic()
        val code = ButtonTimerScriptGenerator.generate(
            configs,
            ntfyTopic = topic,
            ntfyEndBody = if (topic != null) context.getString(R.string.notif_button_timer_ended) else "",
            ntfyCutoffBody = if (topic != null) cutoffBodyTemplate() else "",
            initialStateJson = stateJson,
        )
        rpcClient.scriptStop(ip, scriptId).errorOrNull()?.let {
            logger.warn(DiagnosticLogger.RPC, "Réalignement bouton @ $ip : Stop refusé, flash laissée en l'état")
            return@withContext
        }
        val put = rpcClient.scriptPutCode(ip, scriptId, code)
        if (put.errorOrNull() != null) {
            logger.warn(DiagnosticLogger.RPC, "Réalignement bouton @ $ip : PutCode refusé, redémarrage sur l'ancien texte")
            rpcClient.scriptStart(ip, scriptId)
            return@withContext
        }
        rpcClient.scriptSetConfig(ip, scriptId, enable = true)
        rpcClient.scriptStart(ip, scriptId)
        logger.info(DiagnosticLogger.RPC, "Flash bouton réalignée @ $ip (${configs.size} canal(aux))")
    }


    // --- Planning (précis, Schedule natif ; ou simulation de présence, script partagé) ---

    /**
     * Lit les plannings réellement présents sur l'appareil, **précis et simulations de présence
     * confondus** (jamais supposés) — fusion Planning/Présence du 2026-08-18, un seul point
     * d'entrée pour les deux réalisations (voir [Planning]). Un planning **Unique** dont
     * l'échéance est passée est supprimé de l'appareil dans la foulée (pas de tâche de fond : le
     * nettoyage se fait à l'occasion de la prochaine lecture) — n'arrive jamais pour une
     * simulation de présence, qui ne peut pas être Unique.
     */
    suspend fun getPlannings(device: Device): RpcResult<List<Planning>> = when (val state = getPlanningState(device)) {
        is RpcResult.Success -> RpcResult.Success(state.value.plannings)
        is RpcResult.RpcError -> state
        is RpcResult.Failure -> state
    }

    /**
     * Comme [getPlannings], avec ce qui entoure la liste : la semaine A / B en cours du canal et
     * le nombre de programmes encore libres sur l'appareil (voir [PlanningState]).
     */
    suspend fun getPlanningState(device: Device): RpcResult<PlanningState> {
        // Appareils démo : aucun réseau (évite un timeout par tuile fictive à chaque relevé) —
        // planning/présence factices pour illustrer ces deux états, voir demoPlannings.
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return RpcResult.Success(PlanningState(demoPlannings(device)))
        val (ip, r) = withIp(device) { i -> rpcClient.scheduleList(i) }
        var currentWeek: PlanningWeek? = null
        var freeJobs = PlanningState.MAX_SCHEDULE_JOBS
        val native = when (r) {
            is RpcResult.Success -> {
                freeJobs = (PlanningState.MAX_SCHEDULE_JOBS - r.value.jobs.size).coerceAtLeast(0)
                // Semaines A / B : relues sur l'appareil à chaque lecture, jamais stockées. Sans
                // aucun programme, il n'y a rien à étiqueter : pas d'appel.
                val weekPlan = if (r.value.jobs.isEmpty()) {
                    null
                } else {
                    when (val weeks = readWeekPlan(ip, device.switchId, r.value.jobs.map { it.id }.toSet())) {
                        is RpcResult.Success -> weeks.value
                        is RpcResult.RpcError -> return weeks
                        is RpcResult.Failure -> return weeks
                    }
                }
                currentWeek = weekPlan?.current
                val all = healOverdueSkips(
                    ip, attachSkips(reconstructPlannings(r.value.jobs, channelControlFor(device), device.switchId, weekPlan), r.value.jobs), currentWeek,
                )
                val (expired, active) = all.partition { it.isExpiredOnce() }
                val toClean = expiredOnceGuard.claim(ip, expired) { "${it.onJobId}#${it.offJobId}" }
                if (toClean.isNotEmpty()) {
                    logger.info(DiagnosticLogger.RPC, "Nettoyage de ${toClean.size} planning(s) Unique expiré(s)")
                    toClean.forEach { p ->
                        p.onJobId?.let { rpcClient.scheduleDelete(ip, it) }
                        p.offJobId?.let { rpcClient.scheduleDelete(ip, it) }
                        p.cutoffScriptId?.let { rpcClient.scriptStop(ip, it); rpcClient.scriptDelete(ip, it) }
                    }
                }
                // Seuil de coupure relu à part (un appel Script.GetCode par planning concerné) :
                // jamais stocké, toujours l'état réel du script sur l'appareil.
                active.map { p ->
                    val scriptId = p.cutoffScriptId ?: return@map p
                    val code = rpcClient.scriptGetCode(ip, scriptId).getOrNull()?.data ?: return@map p
                    p.copy(cutoffThresholdW = ChargeScriptGenerator.parseThreshold(code))
                }
            }
            is RpcResult.RpcError -> return r
            is RpcResult.Failure -> return r
        }
        // Présence = script `Switch` : jamais pour un variateur (lot C3).
        // Un volet n'a pas de script de présence non plus (Switch seulement).
        if (!device.hasScripting || device.isLight || device.isCover) {
            return RpcResult.Success(PlanningState(native, currentWeek, freeJobs))
        }
        val presence = getPresenceWindows(device).getOrNull().orEmpty().map { w ->
            Planning(
                startHour = w.startHour, startMinute = w.startMinute,
                endHour = w.endHour, endMinute = w.endMinute,
                days = w.days, marginMinutes = w.marginMinutes,
            )
        }
        return RpcResult.Success(PlanningState((native + presence).sortedWith(planningDisplayOrder), currentWeek, freeJobs))
    }

    /**
     * Semaines A / B du canal [switchId] telles que notées sur l'appareil, ou `null` s'il n'en a
     * pas. La liste est ramenée aux programmes encore présents ([jobIds]) : l'appareil réattribue
     * les numéros libres, un numéro resté dans la clé après une suppression faite ailleurs (son
     * interface web) étiquetterait un jour un tout autre planning. Quand la clé en contenait, elle
     * est corrigée sur l'appareil dans la foulée (best-effort), comme le nettoyage d'un Unique passé.
     *
     * Appareil sans KVS ou clé illisible : traité comme sans semaines. Seule une panne réseau est
     * une erreur — lire les plannings sans leurs semaines ferait passer un planning de la semaine
     * B pour un planning coupé à la main.
     */
    private suspend fun readWeekPlan(ip: String, switchId: Int, jobIds: Set<Int>): RpcResult<WeekPlan?> {
        val stored = when (val many = rpcClient.kvsGetMany(ip, WeekCodec.MATCH)) {
            is RpcResult.Success -> WeekCodec.decodeMany(many.value)[switchId]
            is RpcResult.RpcError -> null
            is RpcResult.Failure -> return many
        } ?: return RpcResult.Success(null)
        val kept = stored.retainOnly(jobIds)
        if (kept != stored) {
            val healed = if (kept.isEmpty) rpcClient.kvsDelete(ip, WeekCodec.key(switchId)) else rpcClient.kvsSet(ip, WeekCodec.key(switchId), WeekCodec.encode(kept))
            logger.info(DiagnosticLogger.RPC, "Semaines @ $ip#$switchId : numéros disparus retirés de la clé (${if (healed is RpcResult.Success) "fait" else "à refaire"})")
        }
        return RpcResult.Success(kept.takeUnless { it.isEmpty })
    }

    /**
     * Réécrit la clé des semaines du canal [switchId] : relit les programmes et la clé, applique
     * [change] à ce qui est noté (ou `null` s'il n'y a rien), n'écrit que si cela change quelque
     * chose, et supprime la clé quand plus aucun planning n'a de semaine.
     * @return faux si une lecture ou l'écriture a échoué : rien n'est alors garanti sur la clé.
     */
    private suspend fun rewriteWeekKey(ip: String, switchId: Int, change: (WeekPlan?) -> WeekPlan?): Boolean {
        val jobIds = rpcClient.scheduleList(ip).getOrNull()?.jobs?.map { it.id }?.toSet() ?: return false
        val stored = when (val many = rpcClient.kvsGetMany(ip, WeekCodec.MATCH)) {
            is RpcResult.Success -> WeekCodec.decodeMany(many.value)[switchId]
            is RpcResult.RpcError -> null
            is RpcResult.Failure -> return false
        }
        val updated = change(stored?.retainOnly(jobIds))?.retainOnly(jobIds)
        return when {
            updated == null || updated.isEmpty -> stored == null || rpcClient.kvsDelete(ip, WeekCodec.key(switchId)) is RpcResult.Success
            updated == stored -> true
            else -> rpcClient.kvsSet(ip, WeekCodec.key(switchId), WeekCodec.encode(updated)) is RpcResult.Success
        }
    }

    // --- « Passer la prochaine fois » ---

    /**
     * Un créneau passé dont l'heure de reprise est dépassée de plus de [SKIP_OVERDUE_MINUTES]
     * minutes : le programme de reprise n'a pas tourné (appareil débranché à ce moment-là). Sans
     * rattrapage, le planning resterait désactivé jusqu'à la même date l'an prochain. Il est
     * réactivé ici, à l'occasion de la lecture (aucune tâche de fond), et le programme de reprise
     * retiré. Un planning de la semaine qui n'est pas en cours reste désactivé.
     */
    private suspend fun healOverdueSkips(ip: String, plannings: List<Planning>, currentWeek: PlanningWeek?): List<Planning> {
        val limit = LocalDateTime.now().minusMinutes(SKIP_OVERDUE_MINUTES)
        return plannings.map { p ->
            val skip = p.skip?.takeIf { it.resumeAt.isBefore(limit) } ?: return@map p
            val enable = !p.isOffWeek(currentWeek)
            val done = !enable || setPlanningJobsEnabled(ip, p, true)
            if (done) rpcClient.scheduleDelete(ip, skip.jobId)
            logger.info(DiagnosticLogger.RPC, "Créneau passé @ $ip : reprise du ${skip.resumeAt} manquée, planning ${p.onJobId} ${if (done) "réactivé" else "à réactiver"}")
            if (done) p.copy(enabled = enable, skip = null) else p
        }
    }

    /** Active ou désactive les deux programmes de [planning], l'extinction d'abord ; faux si l'un des deux échoue. */
    private suspend fun setPlanningJobsEnabled(ip: String, planning: Planning, enable: Boolean): Boolean =
        listOfNotNull(planning.offJobId, planning.onJobId).all { rpcClient.scheduleSetEnable(ip, it, enable) is RpcResult.Success }

    /**
     * Pose le programme de reprise : à [at], réactiver [reEnable] puis se supprimer. En deux
     * temps, car son propre numéro n'est connu qu'une fois créé. Retiré s'il ne peut pas être
     * complété : un programme de reprise qui ne se supprime pas se rejouerait chaque année.
     * @return son numéro, ou null si rien n'est resté sur l'appareil.
     */
    private suspend fun createResumeJob(ip: String, at: LocalDateTime, reEnable: List<Int>): Int? {
        val timespec = ScheduleCodec.timespecOnce(at.hour, at.minute, at.toLocalDate())
        val id = rpcClient.scheduleCreateCalls(ip, timespec, resumeCalls(reEnable, selfId = null)).getOrNull()?.id ?: return null
        if (rpcClient.scheduleSetCalls(ip, id, resumeCalls(reEnable, selfId = id)) !is RpcResult.Success) {
            rpcClient.scheduleDelete(ip, id)
            return null
        }
        return id
    }

    /**
     * « Passer la prochaine fois » : le prochain créneau de [planning] n'a pas lieu, puis le
     * planning reprend tout seul. Entièrement sur l'appareil : ses deux programmes sont
     * désactivés, et un programme de reprise daté (fin du créneau + 1 min) les réactive puis se
     * supprime. L'appli peut être fermée entre-temps.
     *
     * Le programme de reprise est posé **d'abord** : si la suite échoue, il reste au pire un
     * programme qui réactive ce qui l'est déjà. L'ordre inverse pourrait laisser un planning
     * désactivé sans rien pour le réactiver.
     */
    suspend fun skipNextSlot(device: Device, planning: Planning): SkipResult = planningWrite {
        val state = (getPlanningState(device) as? RpcResult.Success)?.value ?: return@planningWrite SkipResult.Failed
        // Relu sur l'appareil : l'écran peut dater de plusieurs secondes.
        val fresh = state.plannings.firstOrNull { !it.isPresence && it.onJobId == planning.onJobId && it.offJobId == planning.offJobId }
            ?: return@planningWrite SkipResult.NotApplicable
        val now = LocalDateTime.now()
        if (!fresh.canSkipNext(now)) return@planningWrite SkipResult.NotApplicable
        val slot = fresh.nextSlot(now) ?: return@planningWrite SkipResult.NotApplicable
        if (state.freeJobs < 1) return@planningWrite SkipResult.DeviceFull
        val ip = currentIp(device)
        val jobs = listOfNotNull(fresh.offJobId, fresh.onJobId)
        val resumeId = createResumeJob(ip, resumeInstant(slot), jobs) ?: return@planningWrite SkipResult.Failed
        if (!setPlanningJobsEnabled(ip, fresh, false)) {
            setPlanningJobsEnabled(ip, fresh, true)
            rpcClient.scheduleDelete(ip, resumeId)
            return@planningWrite SkipResult.Failed
        }
        logger.info(DiagnosticLogger.RPC, "Créneau du ${slot.start} passé @ $ip#${device.switchId} (planning ${fresh.onJobId}, reprise n° $resumeId)")
        SkipResult.Done
    }

    /** Annule un saut : le planning est réactivé tout de suite, son programme de reprise retiré. */
    suspend fun cancelSkip(device: Device, planning: Planning): RpcResult<Unit> = planningWrite {
        val skip = planning.skip ?: return@planningWrite RpcResult.Success(Unit)
        val state = when (val r = getPlanningState(device)) {
            is RpcResult.Success -> r.value
            is RpcResult.RpcError -> return@planningWrite r
            is RpcResult.Failure -> return@planningWrite r
        }
        val ip = currentIp(device)
        // Un planning de la semaine qui n'est pas en cours ne doit pas être réactivé pour autant.
        if (!planning.isOffWeek(state.currentWeek) && !setPlanningJobsEnabled(ip, planning, true)) {
            return@planningWrite RpcResult.Failure(RpcFailure.UNREACHABLE)
        }
        rpcClient.scheduleDelete(ip, skip.jobId)
        logger.info(DiagnosticLogger.RPC, "Saut annulé @ $ip#${device.switchId} (planning ${planning.onJobId})")
        RpcResult.Success(Unit)
    }

    /**
     * Change la semaine A / B en cours du canal : les programmes de la semaine quittée sont
     * désactivés, ceux de [target] activés, puis la clé de l'appareil notée. Tout se passe sur
     * l'appareil ; une fois fait, il joue la semaine choisie, appli fermée.
     *
     * Ordre choisi pour qu'une bascule interrompue ne laisse jamais la prise dans un état sans
     * issue : si un planning de la semaine quittée est en cours, la prise est **éteinte d'abord**
     * (son extinction va être désactivée : elle resterait allumée sans fin prévue). À la moindre
     * erreur ensuite, tout ce qui a été changé est remis comme avant, prise rallumée comprise.
     * Un planning de [target] dont le créneau couvre l'heure actuelle est démarré à la fin, comme
     * à la création d'un planning.
     */
    suspend fun switchWeek(device: Device, target: PlanningWeek): WeekSwitchResult = planningWrite {
        val state = (getPlanningState(device) as? RpcResult.Success)?.value ?: return@planningWrite WeekSwitchResult.NotSwitched
        val from = state.currentWeek
        if (from == null || from == target) return@planningWrite WeekSwitchResult.Done
        val ip = currentIp(device)
        fun jobsOf(week: PlanningWeek) = state.plannings.filter { it.week == week }.flatMap { listOfNotNull(it.offJobId, it.onJobId) }
        val effects = weekSwitchEffects(state.plannings, target, LocalDateTime.now())
        logger.info(DiagnosticLogger.RPC, "Semaine ${device.ipAddress}#${device.switchId} : $from → $target")

        // Sauts des plannings de semaine retirés d'abord : leur programme de reprise réactiverait
        // plus tard un planning de la semaine quittée. La bascule décide seule de qui est actif.
        for (skip in state.plannings.filter { it.week != null }.mapNotNull { it.skip }) {
            if (rpcClient.scheduleDelete(ip, skip.jobId) !is RpcResult.Success) return@planningWrite WeekSwitchResult.NotSwitched
        }
        if (effects.stops != null && setChannelAt(ip, device, on = false) !is RpcResult.Success) {
            return@planningWrite WeekSwitchResult.NotSwitched
        }
        val changed = mutableListOf<Pair<Int, Boolean>>() // (programme, état d'avant)
        var failed = false
        for ((ids, enable) in listOf(jobsOf(from) to false, jobsOf(target) to true)) {
            for (id in ids) {
                if (failed) break
                if (rpcClient.scheduleSetEnable(ip, id, enable) is RpcResult.Success) changed += id to !enable else failed = true
            }
        }
        if (!failed && !rewriteWeekKey(ip, device.switchId) { it?.copy(current = target) }) failed = true
        if (failed) {
            // Retour en arrière, dans l'ordre inverse ; la prise est rallumée si on l'avait éteinte.
            var restored = true
            for ((id, before) in changed.asReversed()) {
                if (rpcClient.scheduleSetEnable(ip, id, before) !is RpcResult.Success) restored = false
            }
            if (effects.stops != null && setChannelAt(ip, device, on = true) !is RpcResult.Success) restored = false
            logger.warn(DiagnosticLogger.RPC, "Semaine ${device.ipAddress}#${device.switchId} : bascule interrompue, ${if (restored) "état d'avant rétabli" else "retour en arrière incomplet"}")
            return@planningWrite if (restored) WeekSwitchResult.NotSwitched else WeekSwitchResult.Incomplete
        }
        // Best-effort, comme à la création : la bascule elle-même est faite.
        if (effects.starts != null) setChannelAt(ip, device, on = true)
        WeekSwitchResult.Done
    }

    /**
     * Ordre d'affichage des plannings : jour d'abord (lundi → dimanche, cohérent avec les puces de
     * sélection, voir [ScheduleCodec.displayRank]), heure de début ensuite (retour David,
     * 2026-09-28 : le tri ne se faisait jusque-là que par heure, jours ignorés). Un planning
     * récurrent se classe sur son premier jour actif ; un Unique (days vide, date renseignée) sur
     * le jour réel de sa date.
     */
    private val planningDisplayOrder: Comparator<Planning> = compareBy(
        { p ->
            p.days.minOfOrNull { ScheduleCodec.displayRank(it) }
                ?: p.date?.let { ScheduleCodec.displayRank(it.dayOfWeek.value % 7) }
                ?: 0
        },
        { it.startMinutes },
        { it.endMinutes },
    )

    /**
     * Reconstruit les plannings à partir des programmes cron. On ne retient que les jobs
     * de l'action du canal ([ChannelControl]), puis on apparie chaque allumage à son extinction :
     * - **créneau récurrent de journée** : même jeu de jours, extinction plus tard dans la journée ;
     * - **récurrent de nuit** (passe minuit) : extinction le matin, sur les jours **décalés au
     *   lendemain** (voir la création) ;
     * - **Unique** : apparié par date (même date si extinction plus tard le même jour, sinon le
     *   lendemain pour un créneau de nuit), jamais par jour de semaine.
     * On prend à chaque fois l'extinction la plus proche. Les créneaux ne se chevauchant pas
     * (garanti à la création), l'appariement reste sans ambiguïté pour les plannings créés par Hestia.
     * Un éventuel second appel `Script.Start` (job allumage) donne [Planning.cutoffScriptId].
     */
    private fun reconstructPlannings(jobs: List<ScheduleJob>, control: ChannelControl, channelId: Int, weeks: WeekPlan? = null): List<Planning> {
        data class Ev(val jobId: Int, val minutes: Int, val on: Boolean, val days: Set<Int>, val date: LocalDate?, val scriptId: Int?, val enable: Boolean)
        val events = jobs.mapNotNull { job ->
            val call = job.actionFor(control, channelId) ?: return@mapNotNull null
            val params = call.params ?: return@mapNotNull null
            val on = params["on"]?.jsonPrimitive?.booleanOrNull ?: return@mapNotNull null
            val parsed = ScheduleCodec.parse(job.timespec) ?: return@mapNotNull null
            val scriptCall = job.calls.firstOrNull { it.method == "Script.Start" || it.method == "Script.Stop" }
            val scriptId = scriptCall?.params?.get("id")?.jsonPrimitive?.intOrNull
            Ev(job.id, parsed.hour * 60 + parsed.minute, on, parsed.days, parsed.date, scriptId, job.enable)
        }
        val ons = events.filter { it.on }.sortedBy { it.minutes }
        val offs = events.filterNot { it.on }.toMutableList()
        val plannings = mutableListOf<Planning>()
        for (on in ons) {
            val match = if (on.date != null) {
                offs.filter { it.date == on.date && it.minutes > on.minutes }.minByOrNull { it.minutes }
                    ?: offs.filter { it.date == on.date.plusDays(1) }.minByOrNull { it.minutes }
            } else {
                offs.filter { it.days == on.days && it.minutes > on.minutes }.minByOrNull { it.minutes }
                    ?: offs.filter { it.days == ScheduleCodec.nextDay(on.days) }.minByOrNull { it.minutes }
            } ?: continue
            offs.remove(match)
            plannings += Planning(
                startHour = on.minutes / 60, startMinute = on.minutes % 60,
                endHour = match.minutes / 60, endMinute = match.minutes % 60,
                days = on.days, onJobId = on.jobId, offJobId = match.jobId, date = on.date,
                // L'allumage décide si le créneau a lieu : c'est son interrupteur qui fait foi.
                cutoffScriptId = on.scriptId, enabled = on.enable,
                // Semaine A / B : jamais pour un Unique (une date précise, toujours joué).
                week = if (on.date == null) weeks?.weekOf(on.jobId) else null,
            )
        }
        return plannings.sortedWith(planningDisplayOrder)
    }

    /**
     * Crée un planning après contrôle de conflit (contre tous les plannings existants, précis ou
     * simulations de présence — [getPlannings] renvoie désormais les deux confondus) et de limite
     * atteinte. [date] non nul = planning **Unique** (une seule occurrence, à cette date précise) ;
     * [days] est alors ignoré. Le contrôle de chevauchement d'un Unique se fait sur le jour de
     * semaine de [date] : deux Uniques au même jour de semaine mais à des dates différentes
     * peuvent donc se signaler comme en conflit à tort (cas rare, accepté pour ne pas
     * complexifier le contrôle).
     *
     * [cutoffThresholdW] : coupure sur seuil de consommation — planning **précis** uniquement
     * (Unique ou récurrent). Déploie un script dédié à ce planning (jamais partagé, jamais
     * réutilisé par un autre minuteur ou planning). Pour un récurrent, le script se réarme
     * proprement à chaque occurrence (`Script.Start` après un `Script.Stop` réexécute le script
     * depuis le début, aucun état résiduel — validé en direct).
     *
     * [marginMinutes] non nul = **simulation de présence** plutôt que planning précis : jamais
     * Unique, jamais de coupure sur seuil (mutuellement exclusif, décidé le 2026-08-18 — l'appelant
     * ne doit jamais fournir les deux à la fois, ignoré ici par construction si c'était le cas).
     * Réalisée par le script de présence de ce canal plutôt que par Schedule natif — ne compte pas
     * dans [MAX_PLANNINGS], qui ne concerne que les programmes cron.
     */
    suspend fun createPlanning(
        device: Device,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        days: Set<Int>,
        date: LocalDate? = null,
        cutoffThresholdW: Int? = null,
        marginMinutes: Int? = null,
        /** Semaine A ou B (planning précis récurrent seulement), `null` = toutes les semaines. */
        week: PlanningWeek? = null,
    ): CreatePlanningResult = planningWrite {
        createPlanningNow(device, startHour, startMinute, endHour, endMinute, days, date, cutoffThresholdW, marginMinutes, week)
    }

    /**
     * Mène une écriture de planning jusqu'au bout, même si l'appelant est annulé en route (écran
     * quitté pendant l'enregistrement). Une écriture enchaîne plusieurs appels à l'appareil
     * (script, extinction, allumage, retrait de l'ancienne réalisation) : interrompue au milieu,
     * elle laissait un script de coupure orphelin, un programme en double ou un planning sans
     * extinction. Ce n'est pas une tâche de fond : rien ne dure au-delà de ces quelques appels.
     */
    private suspend fun <T> planningWrite(block: suspend () -> T): T = withContext(NonCancellable) { block() }

    private suspend fun createPlanningNow(
        device: Device,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        days: Set<Int>,
        date: LocalDate?,
        cutoffThresholdW: Int?,
        marginMinutes: Int?,
        requestedWeek: PlanningWeek?,
    ): CreatePlanningResult {
        // Filet de sécurité (lot C3) : l'interface ne propose jamais présence ni coupure pour un variateur.
        if (!planningRequestAllowed(device, cutoffThresholdW, marginMinutes)) return CreatePlanningResult.Error
        // Une semaine n'a de sens que pour un planning précis récurrent.
        val week = requestedWeek.takeIf { date == null && marginMinutes == null }
        // Un Unique déjà révolu serait créé sur l'appareil puis supprimé quelques secondes après
        // par le nettoyage automatique (getPlannings) — sans retour à l'utilisateur. On le refuse net.
        if (date != null && !onceEndAt(startHour, startMinute, endHour, endMinute, date).isAfter(LocalDateTime.now())) {
            return CreatePlanningResult.PastOnce
        }
        val state = when (val r = getPlanningState(device)) {
            is RpcResult.Success -> r.value
            is RpcResult.RpcError -> return CreatePlanningResult.Error
            is RpcResult.Failure -> return CreatePlanningResult.Error
        }
        val existing = state.plannings
        if (marginMinutes == null && existing.count { !it.isPresence } >= MAX_PLANNINGS) {
            return CreatePlanningResult.LimitReached
        }
        // Limite réelle de l'appareil : 20 programmes, partagés par toutes ses sorties.
        if (marginMinutes == null && state.deviceFull) return CreatePlanningResult.DeviceProgramsFull

        val startMin = startHour * 60 + startMinute
        val endMin = endHour * 60 + endMinute
        val conflictDays = date?.let { setOf(cronDayOf(it)) } ?: days
        val newIntervals = ScheduleCodec.weeklyIntervals(startMin, endMin, conflictDays)
        // Un planning de la semaine A et un de la semaine B ne tournent jamais ensemble.
        existing.filterNot { neverSameWeek(week, it.week) }.firstOrNull { p ->
            ScheduleCodec.intervalsOverlap(newIntervals, ScheduleCodec.weeklyIntervals(p.startMinutes, p.endMinutes, p.conflictDays()))
        }?.let { return CreatePlanningResult.Conflict(it) }

        // getPlannings ci-dessus vient de réussir : l'emplacement IP qui fonctionne est à jour.
        val ip = currentIp(device)

        if (marginMinutes != null) {
            // Déjà lues via getPlannings ci-dessus (existing) — inutile de rappeler
            // getPresenceWindows, qui referait le même aller-retour RPC pour rien.
            val windows = existing.filter { it.isPresence }.map { it.toPresenceWindow() }
            val newWindow = PresenceWindow(startHour, startMinute, endHour, endMinute, marginMinutes, days)
            return when (setPresenceWindows(device, windows + newWindow)) {
                is RpcResult.Success -> {
                    // Une présence tout juste (re)créée n'a jamais été désactivée pour aujourd'hui
                    // — sans ça, une présence supprimée puis recréée restait marquée « désactivée »
                    // indéfiniment (bug vécu en direct par David le 2026-08-22).
                    appPreferences.clearPresenceDisabledToday(device.id)
                    CreatePlanningResult.Success
                }
                else -> CreatePlanningResult.Error
            }
        }

        val scriptId = if (cutoffThresholdW != null) {
            val planEndBody = ntfyPlanningTexts(device, startHour, startMinute, endHour, endMinute, cutoffThresholdW)?.endBody.orEmpty()
            when (val script = createCutoffScript(ip, device.switchId, cutoffThresholdW, device.name, planEndBody, device.notifies(NotifyKind.CUTOFF))) {
                is CutoffScriptOutcome.Ready -> script.id
                CutoffScriptOutcome.NoRoom -> return CreatePlanningResult.ScriptLimitReached
                CutoffScriptOutcome.Failed -> return CreatePlanningResult.Error
            }
        } else {
            null
        }

        // Premier planning de semaine du canal : sa semaine devient la semaine en cours.
        val enabled = jobsEnabledAfterWrite(week, state.currentWeek, previous = null)
        val jobs = createPlanningJobs(
            ip, device, startHour, startMinute, endHour, endMinute, days, date, cutoffThresholdW, scriptId, enabled = enabled,
        )
        if (jobs == null) {
            scriptId?.let { rpcClient.scriptDelete(ip, it) }
            return CreatePlanningResult.Error
        }
        if (week != null) {
            val ids = listOf(jobs.first, jobs.second)
            if (!rewriteWeekKey(ip, device.switchId) { (it ?: WeekPlan(week)).with(week, ids) }) {
                // Sans sa semaine notée, il passerait pour un planning de toutes les semaines : annulé.
                ids.forEach { rpcClient.scheduleDelete(ip, it) }
                scriptId?.let { rpcClient.scriptDelete(ip, it) }
                return CreatePlanningResult.Error
            }
        }
        if (enabled) applyIfAlreadyActive(ip, device, startHour, startMinute, endHour, endMinute, days, date)
        // Même raison que côté présence ci-dessus : un planning tout juste créé/modifié n'a
        // jamais été désactivé pour aujourd'hui. Sans effet pour un Unique (jamais marqué désactivé).
        appPreferences.clearPlanningDisabledToday(device.id)
        return CreatePlanningResult.Success
    }

    /**
     * Crée les deux programmes d'un planning précis, **l'extinction d'abord**, l'allumage ensuite.
     * Si l'appareil cesse de répondre entre les deux, il reste au pire une extinction seule, sans
     * effet sur une prise éteinte — dans l'ordre inverse (celui d'avant le 2026-12-22), il restait
     * un allumage sans extinction : une prise allumée tous les jours et jamais éteinte.
     * @return (id de l'allumage, id de l'extinction), ou `null` si rien n'est resté sur l'appareil.
     */
    private suspend fun createPlanningJobs(
        ip: String,
        device: Device,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        days: Set<Int>,
        date: LocalDate?,
        cutoffThresholdW: Int?,
        scriptId: Int?,
        /** Faux = programmes créés désactivés (réécriture d'un planning désactivé sur l'appareil). */
        enabled: Boolean = true,
        /**
         * (allumage, extinction) à réécrire **sur place** au lieu de créer deux programmes : pour
         * un appareil plein. En cas d'échec rien n'est supprimé ; c'est à l'appelant de remettre
         * les programmes comme avant.
         */
        replace: Pair<Int, Int>? = null,
    ): Pair<Int, Int>? {
        val startMin = startHour * 60 + startMinute
        val endMin = endHour * 60 + endMinute
        // Créneau de nuit (fin plus tôt que le début) : l'extinction tombe le lendemain.
        val onTimespec = date?.let { ScheduleCodec.timespecOnce(startHour, startMinute, it) }
            ?: ScheduleCodec.timespec(startHour, startMinute, days)
        val offTimespec = if (date != null) {
            val offDate = if (endMin < startMin) date.plusDays(1) else date
            ScheduleCodec.timespecOnce(endHour, endMinute, offDate)
        } else {
            val offDays = if (endMin < startMin) ScheduleCodec.nextDay(days) else days
            ScheduleCodec.timespec(endHour, endMinute, offDays)
        }
        val ntfy = ntfyPlanningTexts(device, startHour, startMinute, endHour, endMinute, cutoffThresholdW)
        if (replace != null) {
            val (onJob, offJob) = replace
            rpcClient.scheduleRewrite(
                ip, offJob, offTimespec, channelControlFor(device), device.switchId, on = false,
                scriptCallMethod = if (scriptId != null) "Script.Eval" else null,
                scriptId = scriptId,
                scriptCode = if (scriptId != null) "planEnd()" else null,
                ntfyTopic = if (scriptId != null) null else ntfy?.topic, ntfyTitle = ntfy?.title, ntfyBody = ntfy?.endBody,
                enable = enabled,
            ).errorOrNull()?.let { return null }
            rpcClient.scheduleRewrite(
                ip, onJob, onTimespec, channelControlFor(device), device.switchId, on = true, scriptCallMethod = "Script.Start", scriptId = scriptId,
                ntfyTopic = ntfy?.topic, ntfyTitle = ntfy?.title, ntfyBody = ntfy?.startBody,
                enable = enabled,
            ).errorOrNull()?.let { return null }
            if (date != null) makeOnceSelfCleaning(ip, onJob, offJob)
            return replace
        }
        val offId = rpcClient.scheduleCreate(
            ip, offTimespec, channelControlFor(device), device.switchId, on = false,
            // Avec seuil : le script décide lui-même de notifier la fin (planEnd) — pas de ntfy
            // dans le programme, qui préviendrait à 18 h même après une coupure sur seuil
            // (retour David, 2026-09-28). Sans seuil : inchangé, le programme notifie seul.
            scriptCallMethod = if (scriptId != null) "Script.Eval" else null,
            scriptId = scriptId,
            scriptCode = if (scriptId != null) "planEnd()" else null,
            ntfyTopic = if (scriptId != null) null else ntfy?.topic, ntfyTitle = ntfy?.title, ntfyBody = ntfy?.endBody,
            enable = enabled,
        ).getOrNull()?.id ?: return null
        val onId = rpcClient.scheduleCreate(
            ip, onTimespec, channelControlFor(device), device.switchId, on = true, scriptCallMethod = "Script.Start", scriptId = scriptId,
            ntfyTopic = ntfy?.topic, ntfyTitle = ntfy?.title, ntfyBody = ntfy?.startBody,
            enable = enabled,
        ).getOrNull()?.id
        if (onId == null) {
            // Pas d'extinction orpheline si on peut encore la retirer ; sinon elle est inoffensive.
            rpcClient.scheduleDelete(ip, offId)
            return null
        }
        if (date != null) makeOnceSelfCleaning(ip, onId, offId)
        return onId to offId
    }

    /**
     * Rend un planning Unique auto-nettoyant : son programme d'extinction supprime, après avoir
     * éteint, ses deux programmes (voir [onceSelfCleaningCalls]). Les appels d'origine sont relus
     * sur l'appareil plutôt que reconstruits ici : ce qui y est écrit fait foi. Best-effort : si
     * la lecture ou l'écriture échoue, le planning est créé quand même et le nettoyage d'un Unique
     * passé à la prochaine lecture ([getPlannings]) reste le filet.
     */
    private suspend fun makeOnceSelfCleaning(ip: String, onId: Int, offId: Int) {
        val off = rpcClient.scheduleList(ip).getOrNull()?.jobs?.firstOrNull { it.id == offId }
        val updated = off?.let { rpcClient.scheduleSetCalls(ip, offId, onceSelfCleaningCalls(it.calls, onId, offId)) }
        if (updated !is RpcResult.Success) {
            logger.warn(DiagnosticLogger.RPC, "Unique @ $ip : auto-suppression non posée (programme n° $offId), nettoyage laissé à l'appli")
        }
    }

    /**
     * Un planning précis dont la fenêtre couvre déjà l'instant de sa création (ou modification)
     * ne s'applique **jamais** tout seul : le programme cron ne déclenche qu'à sa prochaine
     * occurrence (demain, si l'heure de départ du jour est déjà passée) — jamais rétroactivement.
     * Sans ce rattrapage, la tuile affichait « Planifié » (l'heure du téléphone tombe dans le
     * créneau) alors que la prise, elle, n'avait jamais reçu l'ordre — bug vécu en direct par
     * David le 2026-08-22 (pire encore pour un Unique créé après son heure de départ : le
     * programme ne se déclenche alors plus *jamais*, une seule occurrence ratée pour toujours).
     * Best-effort, ne fait jamais échouer la création/modification elle-même si ce rattrapage rate.
     */
    private suspend fun applyIfAlreadyActive(
        ip: String,
        device: Device,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        days: Set<Int>,
        date: LocalDate?,
    ) {
        val nowActive = Planning(startHour, startMinute, endHour, endMinute, days, date = date).isActiveNow()
        if (nowActive) setChannelAt(ip, device, on = true)
    }

    /** Allume/éteint le canal selon sa nature (lot C3) : `Switch.Set` ou `Light.Set` (dernier niveau). */
    private suspend fun setChannelAt(ip: String, device: Device, on: Boolean): RpcResult<*> =
        when (channelControlFor(device)) {
            ChannelControl.SWITCH -> rpcClient.setSwitch(ip, device.switchId, on = on)
            ChannelControl.LIGHT -> lightRpc.setLight(ip, device.switchId, on = on, brightness = null)
        }

    /** [startBody]/[endBody] nul = notif coupée pour ce canal (voir [planningNotify]). */
    private data class NtfyPlanningTexts(val topic: String, val title: String, val startBody: String?, val endBody: String?)

    /**
     * Textes ntfy d'un planning (début/fin), ou null si ntfy est désactivé — rien à générer. Un
     * corps nul ne produit aucun appel, exactement comme ntfy désactivé pour ce créneau.
     */
    private fun ntfyPlanningTexts(
        device: Device,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        cutoffThresholdW: Int?,
    ): NtfyPlanningTexts? {
        val topic = ntfyTopic() ?: return null
        val notify = planningNotify(device, isPresence = false)
        val start = formatClockTime(startHour, startMinute)
        val end = formatClockTime(endHour, endMinute)
        return NtfyPlanningTexts(
            topic = topic,
            title = device.name,
            // Seuil de coupure précisé dans la notif de début quand il y en a un (retour David,
            // 2026-09-28) — sinon rien ne distinguait un planning avec coupure d'un planning simple.
            startBody = when {
                !notify.start -> null
                cutoffThresholdW != null -> context.getString(R.string.notif_planning_started_with_threshold, start, end, cutoffThresholdW)
                else -> context.getString(R.string.notif_planning_started, start, end)
            },
            endBody = if (notify.end) context.getString(R.string.notif_planning_ended, start, end) else null,
        )
    }

    /**
     * Texte de la notif de coupure sur seuil, durée de charge en tête (2026-10-29, idée d'upstream
     * 2.18.0) : la durée n'est connue qu'à l'exécution du script, [NtfyScriptSupport.DURATION_MARKER]
     * lui garde sa place dans la phrase traduite (voir [NtfyScriptSupport.bodyWithDuration]).
     */
    private fun cutoffBodyTemplate(): String =
        context.getString(R.string.notif_cutoff_triggered_with_duration, NtfyScriptSupport.DURATION_MARKER)

    /**
     * Code du script de coupure d'un planning, partagé entre sa création ([createCutoffScript]) et
     * sa réécriture en place ([upgradeCutoffScriptsIfDue]) : les deux produisent exactement le
     * même script pour les mêmes réglages.
     */
    private fun cutoffScriptCode(
        scriptId: Int,
        switchId: Int,
        thresholdW: Int,
        ntfyTitle: String,
        planEndBody: String,
        notifyCutoff: Boolean,
    ): String {
        val topic = ntfyTopic()
        return ChargeScriptGenerator.generate(
            switchId, thresholdW, belowSec = 60, selfId = scriptId,
            ntfyTopic = topic, ntfyTitle = ntfyTitle,
            ntfyBody = if (topic != null) cutoffBodyTemplate() else "",
            planEndBody = planEndBody,
            notifyCutoff = notifyCutoff,
        )
    }

    /**
     * Crée un script de coupure sur seuil **dédié** (jamais partagé) avec le seuil donné. Nom
     * unique par appel : le script `hestia_charge` du minuteur peut rester sur l'appareil (il ne
     * se supprime jamais lui-même, seulement s'auto-désactive), un nom identique ferait échouer
     * `Script.Create`.
     */
    private suspend fun createCutoffScript(
        ip: String,
        switchId: Int,
        thresholdW: Int,
        ntfyTitle: String,
        planEndBody: String,
        notifyCutoff: Boolean,
    ): CutoffScriptOutcome {
        // Pas d'éviction du relais ici, volontairement : ce script reste enable:false en
        // permanence (voir plus bas), il ne consomme donc jamais de slot dans la limite des 3
        // scripts activés — même raison que ChargeScriptGenerator.SUPERVISOR_SCRIPT_NAME, voir
        // upsertChargeSupervisorChannel.
        var create = rpcClient.scriptCreate(ip, ChargeScriptGenerator.uniquePlanningScriptName())
        if (create is RpcResult.RpcError) {
            // Refus de l'appareil : le plus souvent sa limite de scripts. Les scripts de coupure
            // qu'aucun programme n'appelle plus sont retirés, puis un seul nouvel essai.
            if (removeOrphanCutoffScripts(ip) == 0) return CutoffScriptOutcome.NoRoom
            create = rpcClient.scriptCreate(ip, ChargeScriptGenerator.uniquePlanningScriptName())
            if (create is RpcResult.RpcError) return CutoffScriptOutcome.NoRoom
        }
        val id = create.getOrNull()?.id ?: return CutoffScriptOutcome.Failed
        val code = cutoffScriptCode(id, switchId, thresholdW, ntfyTitle, planEndBody, notifyCutoff)
        rpcClient.scriptPutCode(ip, id, code).errorOrNull()?.let {
            rpcClient.scriptDelete(ip, id)
            return CutoffScriptOutcome.Failed
        }
        // Pas d'auto-démarrage au boot : c'est le planning (Script.Start dans le cron d'allumage)
        // qui l'active, jamais l'appareil de lui-même.
        rpcClient.scriptSetConfig(ip, id, enable = false).errorOrNull()?.let {
            rpcClient.scriptDelete(ip, id)
            return CutoffScriptOutcome.Failed
        }
        return CutoffScriptOutcome.Ready(id)
    }

    /**
     * Retire de l'appareil à [ip] les scripts de coupure de planning orphelins (voir
     * [orphanCutoffScriptIds]). Ne fait rien si l'une des deux lectures échoue : sans la liste
     * complète des programmes, on ne peut pas savoir qu'un script n'est plus appelé.
     * @return le nombre de scripts retirés.
     */
    private suspend fun removeOrphanCutoffScripts(ip: String): Int {
        val scripts = rpcClient.scriptList(ip).getOrNull()?.scripts ?: return 0
        val jobs = rpcClient.scheduleList(ip).getOrNull()?.jobs ?: return 0
        var removed = 0
        for (id in orphanCutoffScriptIds(scripts, jobs)) {
            if (rpcClient.scriptDelete(ip, id).errorOrNull() == null) removed++
        }
        if (removed > 0) logger.info(DiagnosticLogger.RPC, "$removed script(s) de coupure orphelin(s) retiré(s) @ $ip")
        return removed
    }

    /**
     * Réécrit en place le script de coupure [scriptId] d'un planning que l'on modifie (nouveau
     * seuil, nouveaux textes). Jusqu'au 2026-12-22 chaque modification créait un script neuf avant
     * de supprimer l'ancien : sur un appareil arrivé à sa limite de scripts, la création était
     * refusée et la modification ne s'enregistrait jamais. Le script n'est jamais en cours ici :
     * un planning dans son créneau ne se modifie pas.
     */
    private suspend fun rewriteCutoffScript(
        ip: String,
        scriptId: Int,
        switchId: Int,
        thresholdW: Int,
        ntfyTitle: String,
        planEndBody: String,
        notifyCutoff: Boolean,
    ): CutoffScriptOutcome {
        rpcClient.scriptStop(ip, scriptId)
        val code = cutoffScriptCode(scriptId, switchId, thresholdW, ntfyTitle, planEndBody, notifyCutoff)
        rpcClient.scriptPutCode(ip, scriptId, code).errorOrNull()?.let { return CutoffScriptOutcome.Failed }
        return CutoffScriptOutcome.Ready(scriptId)
    }

    /**
     * Modifie un planning : contrôle de conflit (en s'excluant lui-même), puis remplace sa
     * réalisation sur l'appareil. On **crée d'abord** la nouvelle, on **supprime ensuite**
     * l'ancienne : si le réseau lâche en cours, on risque au pire un doublon (récupérable), jamais
     * une perte. [marginMinutes] peut changer par rapport à [old] : passer d'un planning précis à
     * une simulation de présence (ou l'inverse) fonctionne, en basculant proprement de mécanisme
     * (Schedule natif ↔ script de présence).
     */
    suspend fun updatePlanning(
        device: Device,
        old: Planning,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        days: Set<Int>,
        date: LocalDate? = null,
        cutoffThresholdW: Int? = null,
        marginMinutes: Int? = null,
        /**
         * Semaine A / B voulue. Par défaut celle de [old] : toutes les réécritures à l'identique
         * (resynchronisation ntfy, mise à niveau) gardent ainsi la semaine sans y penser.
         */
        week: PlanningWeek? = old.week,
    ): CreatePlanningResult = planningWrite {
        updatePlanningNow(device, old, startHour, startMinute, endHour, endMinute, days, date, cutoffThresholdW, marginMinutes, week)
    }

    private suspend fun updatePlanningNow(
        device: Device,
        old: Planning,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        days: Set<Int>,
        date: LocalDate?,
        cutoffThresholdW: Int?,
        marginMinutes: Int?,
        requestedWeek: PlanningWeek?,
    ): CreatePlanningResult {
        // Filet de sécurité (lot C3) : l'interface ne propose jamais présence ni coupure pour un variateur.
        if (!planningRequestAllowed(device, cutoffThresholdW, marginMinutes)) return CreatePlanningResult.Error
        val week = requestedWeek.takeIf { date == null && marginMinutes == null }
        // Seuil de l'ancien planning non relu : l'appelant n'a pas pu le recopier, réécrire
        // supprimerait la coupure sans rien dire (voir Planning.thresholdUnread).
        if (old.thresholdUnread) {
            logger.warn(DiagnosticLogger.RPC, "Planning ${old.onJobId} (${device.name}) : seuil de coupure non relu, modification refusée")
            return CreatePlanningResult.ThresholdUnread
        }
        if (date != null && !onceEndAt(startHour, startMinute, endHour, endMinute, date).isAfter(LocalDateTime.now())) {
            return CreatePlanningResult.PastOnce
        }
        val state = when (val r = getPlanningState(device)) {
            is RpcResult.Success -> r.value
            is RpcResult.RpcError -> return CreatePlanningResult.Error
            is RpcResult.Failure -> return CreatePlanningResult.Error
        }
        val existing = state.plannings
        // D'ordinaire la nouvelle réalisation est créée avant de retirer l'ancienne, ce qui
        // demande deux programmes libres le temps de l'échange. Appareil plein : un planning précis
        // qui reste précis est réécrit **sur place** (mêmes numéros de programmes), et remis tel
        // quel si la réécriture échoue en route. Seul un passage présence → précis, qui a besoin
        // de deux programmes de plus, reste impossible.
        val oldJobIds = old.onJobId?.let { on -> old.offJobId?.let { off -> on to off } }
        val inPlace = state.deviceFull && marginMinutes == null && !old.isPresence && oldJobIds != null
        if (marginMinutes == null && state.deviceFull && !inPlace) return CreatePlanningResult.DeviceProgramsFull
        // Un passage présence → précis consomme un nouveau programme cron : à vérifier contre la
        // limite (jamais nécessaire dans les autres cas, le compte de programmes cron ne peut pas
        // augmenter : précis → précis remplace à l'identique, tout le reste libère un programme).
        if (marginMinutes == null && old.isPresence && existing.count { !it.isPresence } >= MAX_PLANNINGS) {
            return CreatePlanningResult.LimitReached
        }
        val startMin = startHour * 60 + startMinute
        val endMin = endHour * 60 + endMinute
        // Conflit avec les AUTRES plannings uniquement (on s'exclut soi-même).
        val conflictDays = date?.let { setOf(cronDayOf(it)) } ?: days
        val newIntervals = ScheduleCodec.weeklyIntervals(startMin, endMin, conflictDays)
        existing.filterNot { it.isSameEntryAs(old) || neverSameWeek(week, it.week) }
            .firstOrNull { p ->
                ScheduleCodec.intervalsOverlap(newIntervals, ScheduleCodec.weeklyIntervals(p.startMinutes, p.endMinutes, p.conflictDays()))
            }
            ?.let { return CreatePlanningResult.Conflict(it) }

        // getPlannings ci-dessus vient de réussir : l'emplacement IP qui fonctionne est à jour.
        val ip = currentIp(device)

        if (marginMinutes != null) {
            // Déjà lues via getPlannings ci-dessus (existing) — inutile de rappeler
            // getPresenceWindows, qui referait le même aller-retour RPC pour rien.
            val windows = existing.filter { it.isPresence }.map { it.toPresenceWindow() }
            val kept = if (old.isPresence) windows.filterNot { it.matchesPlanning(old) } else windows
            val newWindow = PresenceWindow(startHour, startMinute, endHour, endMinute, marginMinutes, days)
            val result = setPresenceWindows(device, kept + newWindow)
            if (result !is RpcResult.Success) return CreatePlanningResult.Error
            // Bascule précis → présence : retirer l'ancienne réalisation cron.
            if (!old.isPresence) {
                old.onJobId?.let { rpcClient.scheduleDelete(ip, it) }
                old.offJobId?.let { rpcClient.scheduleDelete(ip, it) }
                old.cutoffScriptId?.let { rpcClient.scriptStop(ip, it); rpcClient.scriptDelete(ip, it) }
            }
            appPreferences.clearPresenceDisabledToday(device.id)
            return CreatePlanningResult.Success
        }

        // Script de coupure de l'ancien planning réutilisé quand le nouveau en veut un aussi.
        val reusedScriptId = old.cutoffScriptId?.takeIf { cutoffThresholdW != null }
        val scriptId = if (cutoffThresholdW != null) {
            val planEndBody = ntfyPlanningTexts(device, startHour, startMinute, endHour, endMinute, cutoffThresholdW)?.endBody.orEmpty()
            val notifyCutoff = device.notifies(NotifyKind.CUTOFF)
            val script = if (reusedScriptId != null) {
                rewriteCutoffScript(ip, reusedScriptId, device.switchId, cutoffThresholdW, device.name, planEndBody, notifyCutoff)
            } else {
                createCutoffScript(ip, device.switchId, cutoffThresholdW, device.name, planEndBody, notifyCutoff)
            }
            when (script) {
                is CutoffScriptOutcome.Ready -> script.id
                CutoffScriptOutcome.NoRoom -> return CreatePlanningResult.ScriptLimitReached
                CutoffScriptOutcome.Failed -> return CreatePlanningResult.Error
            }
        } else {
            null
        }

        // Un planning désactivé depuis l'interface web de l'appareil le reste après réécriture
        // (modification, resynchronisation ntfy, mise à niveau) : Hestia ne le réactive jamais seul.
        // Créneau passé (« Passer la prochaine fois ») : gardé si le planning est réécrit à
        // l'identique (resynchronisation ntfy, mise à niveau) et que la reprise est encore à venir ;
        // abandonné dès que ses heures, ses jours ou sa semaine changent — le créneau sauté n'est
        // plus le même. Abandonné, le planning redevient actif.
        val sameTiming = marginMinutes == null && date == null && old.date == null && days == old.days && week == old.week &&
            startHour == old.startHour && startMinute == old.startMinute && endHour == old.endHour && endMinute == old.endMinute
        val keptSkip = old.skip?.takeIf { sameTiming && it.resumeAt.isAfter(LocalDateTime.now()) }
        val previous = old.takeUnless { it.isPresence }?.let { if (it.skip != null && keptSkip == null) it.copy(enabled = true) else it }
        val keepEnabled = jobsEnabledAfterWrite(week, state.currentWeek, previous = previous)
        // Réécriture sur place : les deux programmes sont d'abord relus tels quels, pour pouvoir
        // les remettre à l'identique. Sans cette copie, on ne commence pas.
        val originals = if (inPlace) {
            val wanted = setOf(oldJobIds!!.first, oldJobIds.second)
            rpcClient.scheduleList(ip).getOrNull()?.jobs?.filter { it.id in wanted }?.takeIf { it.size == 2 }
                ?: return CreatePlanningResult.Error
        } else {
            emptyList()
        }
        suspend fun restoreOriginals() {
            val restored = originals.map { rpcClient.scheduleRestore(ip, it) is RpcResult.Success }.all { it }
            logger.warn(DiagnosticLogger.RPC, "Planning ${old.onJobId} (${device.name}) : réécriture sur place interrompue, ${if (restored) "programmes remis comme avant" else "retour en arrière incomplet"}")
        }
        val jobs = createPlanningJobs(
            ip, device, startHour, startMinute, endHour, endMinute, days, date, cutoffThresholdW, scriptId, enabled = keepEnabled,
            replace = oldJobIds.takeIf { inPlace },
        )
        if (jobs == null) {
            if (inPlace) restoreOriginals()
            // Un script réutilisé appartient encore à l'ancien planning, resté en place : on le garde.
            if (reusedScriptId == null) scriptId?.let { rpcClient.scriptDelete(ip, it) }
            return CreatePlanningResult.Error
        }
        // Clé des semaines avant de retirer l'ancienne réalisation : anciens numéros retirés,
        // nouveaux étiquetés. Si elle échoue, les nouveaux programmes sont annulés et l'ancien
        // planning reste intact.
        if (week != null || old.week != null) {
            val oldIds = listOfNotNull(old.onJobId, old.offJobId)
            val newIds = listOf(jobs.first, jobs.second)
            val written = rewriteWeekKey(ip, device.switchId) { stored ->
                // Sur place, anciens et nouveaux numéros sont les mêmes : retirés puis réétiquetés.
                (stored ?: week?.let { WeekPlan(it) })?.without(oldIds)?.with(week, newIds)
            }
            if (!written) {
                if (inPlace) restoreOriginals() else newIds.forEach { rpcClient.scheduleDelete(ip, it) }
                if (reusedScriptId == null) scriptId?.let { rpcClient.scriptDelete(ip, it) }
                return CreatePlanningResult.Error
            }
        }
        // Programme de reprise de l'ancien planning : il vise ses anciens numéros. Sur place, ils
        // n'ont pas changé et il reste valable s'il est gardé ; sinon il est retiré, et reposé sur
        // les nouveaux numéros quand le saut est gardé. S'il ne peut pas être reposé, le planning
        // est réactivé plutôt que laissé désactivé sans rien pour le réveiller.
        old.skip?.let { oldSkip ->
            if (!(inPlace && keptSkip != null)) rpcClient.scheduleDelete(ip, oldSkip.jobId)
            if (!inPlace && keptSkip != null && createResumeJob(ip, keptSkip.resumeAt, listOf(jobs.second, jobs.first)) == null) {
                listOf(jobs.second, jobs.first).forEach { rpcClient.scheduleSetEnable(ip, it, true) }
                logger.warn(DiagnosticLogger.RPC, "Planning ${jobs.first} (${device.name}) : saut non reposé après réécriture, planning réactivé")
            }
        }
        // Nouveaux programmes en place : retirer l'ancienne réalisation.
        if (old.isPresence) {
            // Bascule présence → précis : retirer l'ancienne plage du script de présence. Déjà lues
            // via getPlannings en haut de fonction (existing), rien n'a changé côté présence depuis.
            val windows = existing.filter { it.isPresence }.map { it.toPresenceWindow() }
            setPresenceWindows(device, windows.filterNot { it.matchesPlanning(old) })
        } else {
            // Réécrits sur place, les programmes de l'ancien planning SONT ceux du nouveau.
            if (!inPlace) {
                old.onJobId?.let { rpcClient.scheduleDelete(ip, it) }
                old.offJobId?.let { rpcClient.scheduleDelete(ip, it) }
            }
            if (reusedScriptId == null) old.cutoffScriptId?.let { rpcClient.scriptStop(ip, it); rpcClient.scriptDelete(ip, it) }
        }
        if (keepEnabled) applyIfAlreadyActive(ip, device, startHour, startMinute, endHour, endMinute, days, date)
        // Même raison que côté présence ci-dessus : un planning tout juste créé/modifié n'a
        // jamais été désactivé pour aujourd'hui. Sans effet pour un Unique (jamais marqué désactivé).
        appPreferences.clearPlanningDisabledToday(device.id)
        return CreatePlanningResult.Success
    }

    /**
     * Vrai si [this] et [other] sont la **même** entrée — pour s'exclure soi-même d'un contrôle de
     * chevauchement lors d'une modification. Un planning précis se reconnaît par ses identifiants
     * de programme cron ; une simulation de présence n'en a pas (rien à adresser individuellement
     * côté script), on la reconnaît donc par son contenu exact.
     */
    private fun Planning.isSameEntryAs(other: Planning): Boolean = if (other.isPresence) {
        isPresence && startHour == other.startHour && startMinute == other.startMinute &&
            endHour == other.endHour && endMinute == other.endMinute &&
            days == other.days && marginMinutes == other.marginMinutes
    } else {
        onJobId == other.onJobId && offJobId == other.offJobId
    }

    /** Vrai si cette plage de présence correspond exactement à ce [Planning] (voir [isSameEntryAs]). */
    private fun PresenceWindow.matchesPlanning(p: Planning): Boolean =
        startHour == p.startHour && startMinute == p.startMinute &&
            endHour == p.endHour && endMinute == p.endMinute &&
            days == p.days && marginMinutes == p.marginMinutes

    /**
     * Reconvertit un [Planning] de présence (tel que renvoyé par [getPlannings]) en [PresenceWindow]
     * — évite de rappeler [getPresenceWindows] (un aller-retour RPC) alors qu'on vient déjà de lire
     * ce canal via [getPlannings]. Uniquement valable sur un [Planning.isPresence].
     */
    private fun Planning.toPresenceWindow(): PresenceWindow =
        PresenceWindow(startHour, startMinute, endHour, endMinute, marginMinutes ?: 0, days)

    /** Jour de semaine cron (0 = dimanche … 6 = samedi) d'une date. */
    private fun cronDayOf(date: LocalDate): Int = date.dayOfWeek.value % 7

    /** Jours utilisables pour un contrôle de chevauchement : jour de semaine de sa date pour un
     * planning Unique (dont [Planning.days] est vide), [Planning.days] tel quel sinon. */
    private fun Planning.conflictDays(): Set<Int> = date?.let { setOf(cronDayOf(it)) } ?: days

    /**
     * Supprime un planning — ses deux programmes cron (et son éventuel script de coupure dédié)
     * pour un planning précis, ou sa plage dans le script de présence partagé du canal pour une
     * simulation de présence. Si le planning est **en cours** (créneau actif), on **éteint** la
     * prise dans la foulée : supprimer l'allumeur sans éteindre laisserait la prise allumée sans
     * extinction prévue.
     */
    suspend fun deletePlanning(device: Device, planning: Planning): RpcResult<Unit> =
        planningWrite { deletePlanningNow(device, planning) }

    private suspend fun deletePlanningNow(device: Device, planning: Planning): RpcResult<Unit> {
        if (planning.isPresence) {
            val windows = getPresenceWindows(device).getOrNull().orEmpty()
            val result = setPresenceWindows(device, windows.filterNot { it.matchesPlanning(planning) })
            if (result is RpcResult.Success && planning.isActiveNow()) {
                val (_, set) = withIp(device) { i -> setChannelAt(i, device, on = false) }
                set.errorOrNull()?.let { return it }
            }
            return result
        }
        val onJobId = planning.onJobId ?: return RpcResult.Failure(RpcFailure.MALFORMED_RESPONSE)
        val offJobId = planning.offJobId ?: return RpcResult.Failure(RpcFailure.MALFORMED_RESPONSE)
        val (ip, first) = withIp(device) { i -> rpcClient.scheduleDelete(i, onJobId) }
        first.errorOrNull()?.let { return it }
        rpcClient.scheduleDelete(ip, offJobId).errorOrNull()?.let { return it }
        planning.cutoffScriptId?.let { rpcClient.scriptStop(ip, it); rpcClient.scriptDelete(ip, it) }
        // Son programme de reprise n'a plus rien à réactiver.
        planning.skip?.let { rpcClient.scheduleDelete(ip, it.jobId) }
        // Ses numéros quittent la clé des semaines (qui disparaît avec le dernier planning de
        // semaine). Best-effort : la prochaine lecture le refait si besoin (voir readWeekPlan).
        if (planning.week != null) rewriteWeekKey(ip, device.switchId) { it }
        if (planning.isActiveNow()) {
            setChannelAt(ip, device, on = false)
        }
        return RpcResult.Success(Unit)
    }

    // --- Pause d'un planning (retiré de l'appareil, mémorisé le temps de la pause) ---

    fun observePausedPlannings(deviceId: Long): Flow<List<PausedPlanning>> =
        pausedPlanningDao.observeForDevice(deviceId)

    /**
     * Met en pause : retire réellement le planning de l'appareil (mêmes appels que
     * [deletePlanning], y compris l'extinction s'il est en cours), puis mémorise sa config
     * localement pour pouvoir le recréer à l'identique. Le mémo n'est écrit **qu'après** le succès
     * du retrait sur l'appareil — en cas d'échec (appareil injoignable), rien n'est mémorisé et le
     * planning reste tel quel, comme pour une suppression ratée.
     */
    suspend fun pausePlanning(device: Device, planning: Planning): RpcResult<Unit> = planningWrite {
        // Seuil non relu : le mémo de pause le perdrait, et la reprise recréerait le planning sans
        // coupure (voir Planning.thresholdUnread). L'écran ne propose pas la pause dans ce cas.
        if (planning.thresholdUnread) {
            logger.warn(DiagnosticLogger.RPC, "Planning ${planning.onJobId} (${device.name}) : seuil de coupure non relu, pause refusée")
            return@planningWrite RpcResult.Failure(RpcFailure.MALFORMED_RESPONSE)
        }
        // Désactivé sur l'appareil : le mémo de pause ne retient pas cet état, la reprise le
        // recréerait actif. Il ne tourne déjà pas ; l'écran ne propose pas la pause.
        // Un planning de semaine désactivé est le plus souvent celui de l'autre semaine, état
        // normal : il se met en pause et retrouve sa semaine à la reprise.
        if (!planning.enabled && planning.week == null && planning.skip == null) {
            logger.warn(DiagnosticLogger.RPC, "Planning ${planning.onJobId} (${device.name}) : désactivé sur l'appareil, pause refusée")
            return@planningWrite RpcResult.Failure(RpcFailure.MALFORMED_RESPONSE)
        }
        val result = deletePlanningNow(device, planning)
        if (result is RpcResult.Success) {
            pausedPlanningDao.insert(
                PausedPlanning(
                    deviceId = device.id,
                    startHour = planning.startHour,
                    startMinute = planning.startMinute,
                    endHour = planning.endHour,
                    endMinute = planning.endMinute,
                    days = planning.days.sorted().joinToString(","),
                    date = planning.date?.toString(),
                    cutoffThresholdW = planning.cutoffThresholdW,
                    marginMinutes = planning.marginMinutes,
                    week = planning.week?.name,
                ),
            )
        }
        result
    }

    /**
     * Réactive : recrée le planning sur l'appareil (mêmes contrôles de conflit qu'une création
     * normale — un autre planning ou une présence a pu apparaître entre-temps). Le mémo local
     * n'est effacé qu'en cas de succès ; sinon il reste en attente, réessayable.
     */
    suspend fun resumePlanning(device: Device, paused: PausedPlanning): CreatePlanningResult = planningWrite {
        val days = paused.days.split(",").filter { it.isNotBlank() }.map { it.toInt() }.toSet()
        val date = paused.date?.let { LocalDate.parse(it) }
        val result = createPlanningNow(
            device, paused.startHour, paused.startMinute, paused.endHour, paused.endMinute,
            days, date, paused.cutoffThresholdW, paused.marginMinutes,
            paused.week?.let { name -> PlanningWeek.entries.firstOrNull { it.name == name } },
        )
        if (result is CreatePlanningResult.Success) {
            pausedPlanningDao.delete(paused)
        }
        result
    }

    /** Oublie définitivement un planning en pause, sans le recréer sur l'appareil. */
    suspend fun deletePausedPlanning(paused: PausedPlanning) {
        pausedPlanningDao.delete(paused)
    }

    /** Teste la connexion et déduit les capacités de l'appareil (rejette les Gen1). */
    suspend fun probe(ip: String): RpcResult<DeviceCapabilities> = rpcClient.probe(ip)

    // --- Mise à jour du firmware (vérification et installation, toujours à la demande) ---

    /**
     * Vérifie manuellement si une mise à jour du firmware est disponible. Combine la version
     * installée (`Shelly.GetDeviceInfo`) et les versions publiées (`Shelly.CheckForUpdate`).
     * Ne propose jamais l'installation d'une bêta (voir [FirmwareCheckResult.BetaOnly]).
     */
    /**
     * Version de firmware installée, lue **localement** (`Shelly.GetDeviceInfo` uniquement — pas
     * `Shelly.CheckForUpdate`, qui contacte les serveurs Shelly). Pour le journal de diagnostic :
     * null si l'appareil est injoignable, jamais une exception qui bloquerait le rapport.
     */
    suspend fun getInstalledFirmwareVersion(device: Device): String? {
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return null
        val (_, r) = withIp(device) { ip -> rpcClient.getDeviceInfo(ip) }
        return r.getOrNull()?.ver
    }

    suspend fun checkFirmwareUpdate(device: Device): FirmwareCheckResult {
        // « Living Room Lamp » (.2) simule une maj disponible en mode démo — sert à prévisualiser
        // le bandeau du Tableau et le bouton Installer sans attendre une vraie maj (retour David,
        // 2026-09-23). Tous les autres appareils démo restent « à jour ».
        if (device.ipAddress == "${DEMO_IP_PREFIX}2") return FirmwareCheckResult.UpdateAvailable("1.0.0", "1.1.0")
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return FirmwareCheckResult.UpToDate("démo")
        val (ip, infoResult) = withIp(device) { i -> rpcClient.getDeviceInfo(i) }
        val installed = infoResult.getOrNull()?.ver ?: return FirmwareCheckResult.Error
        val update = rpcClient.checkForUpdate(ip).getOrNull() ?: return FirmwareCheckResult.Error
        val checkResult = when {
            update.stable != null -> FirmwareCheckResult.UpdateAvailable(installed, update.stable.version)
            update.beta != null -> FirmwareCheckResult.BetaOnly(installed, update.beta.version)
            else -> FirmwareCheckResult.UpToDate(installed)
        }
        // Numéros de version en toutes lettres dans le journal (retour David, 2026-09-25) : sans
        // ça, un échec d'installation qui a en fait réussi côté appareil (voir le bug corrigé le
        // même jour sur Shelly.Update) était indiscernable d'un vrai échec sans aller vérifier la
        // version installée à la main.
        logger.info(DiagnosticLogger.RPC, "Firmware $ip : version installée $installed, ${checkResult.describeForLog()}")
        // Le bandeau « Maj dispo » du Tableau suit la dernière vérification, quelle qu'elle soit
        // (2026-12-22) : jusque-là seul le passage automatique le posait, et un « Vérifier » à la
        // main qui trouvait l'appareil à jour le laissait affiché jusqu'au lendemain.
        setFirmwareUpdateAvailable(device, checkResult is FirmwareCheckResult.UpdateAvailable)
        return checkResult
    }

    /** Vrai pour un appareil factice du mode démo : aucun appel réseau n'a de sens pour lui. */
    fun isDemoDevice(device: Device): Boolean = device.ipAddress.startsWith(DEMO_IP_PREFIX)

    private fun FirmwareCheckResult.describeForLog(): String = when (this) {
        is FirmwareCheckResult.UpToDate -> "à jour"
        is FirmwareCheckResult.UpdateAvailable -> "maj stable $newVersion disponible"
        is FirmwareCheckResult.BetaOnly -> "seule une bêta ($betaVersion) est disponible"
        FirmwareCheckResult.Error -> "vérification échouée"
    }

    /**
     * Met à niveau, sans action de l'utilisateur, les scripts de coupure déjà posés sur les prises
     * (2026-10-29, idées d'upstream 2.16.2 et 2.18.0) — sinon rien ne les rattraperait jamais
     * (« un utilisateur lambda ne va pas y penser ») :
     *
     * - planning avec seuil sans `planEnd()` (antérieur à upstream 2.16.0, double notif après une
     *   coupure) : **réenregistré à l'identique** via [updatePlanning] ;
     * - planning au texte de coupure périmé (durée en fin de phrase) : script **réécrit en place**,
     *   même id, programmes intacts ;
     * - minuteur bouton au texte périmé : **réaligné** en gardant sa mémoire (minuteur armé compris).
     *   Le script superviseur « Active pour » se redéploie déjà tout seul au prochain armement.
     *
     * Décision par script dans [CutoffScriptUpgrade]. Jamais touché : un planning **en cours**
     * (reporté au lancement suivant), un planning dont le seuil n'a pas pu être relu (le
     * réenregistrer sans seuil supprimerait la coupure), les appareils démo. Une fois par jour au
     * plus, au lancement, après [checkFirmwareUpdatesIfDue] ; le passage n'est marqué fait que si
     * rien n'a été reporté ou n'a échoué. Un conflit avec un autre planning ne se résoudra pas tout
     * seul : retenté le lendemain seulement, pour ne pas remplir le journal.
     */
    suspend fun upgradeCutoffScriptsIfDue() {
        val stamp = "${LocalDate.now()}#${ChargeScriptGenerator.NOTIF_VERSION}.${ButtonTimerScriptGenerator.NOTIF_VERSION}"
        if (appPreferences.lastCutoffUpgradeStamp == stamp) return
        // Ne porte que sur les notifications envoyées par la prise : sans ntfy réglé ici, la
        // réécriture les retirerait (voir ntfyNeverSetHere). Journée non marquée : refait dès que
        // ntfy sera réglé.
        if (ntfyNeverSetHere()) return
        var complete = true
        val devices = getDevicesOnce().filter { it.supportsSwitch && !it.ipAddress.startsWith(DEMO_IP_PREFIX) }
        for (device in devices) {
            val plannings = (getPlannings(device) as? RpcResult.Success)?.value ?: continue
            for (p in plannings) {
                if (p.isPresence) continue
                val scriptId = p.cutoffScriptId ?: continue
                val threshold = p.cutoffThresholdW ?: continue
                val ip = currentIp(device)
                val code = rpcClient.scriptGetCode(ip, scriptId).getOrNull()?.data ?: continue
                val label = "%02d:%02d-%02d:%02d".format(p.startHour, p.startMinute, p.endHour, p.endMinute)
                when (CutoffScriptUpgrade.decide(code, p.isActiveNow())) {
                    CutoffScriptUpgrade.NONE -> Unit
                    CutoffScriptUpgrade.POSTPONE -> {
                        complete = false
                        logger.info(DiagnosticLogger.RPC, "Planning $label (${device.name}) à mettre à niveau, en cours : reporté")
                    }
                    CutoffScriptUpgrade.REWRITE_TEXT -> {
                        val endBody = ntfyPlanningTexts(device, p.startHour, p.startMinute, p.endHour, p.endMinute, threshold)?.endBody.orEmpty()
                        val newCode = cutoffScriptCode(
                            scriptId, device.switchId, threshold, device.name, endBody, notifyCutoff = device.notifies(NotifyKind.CUTOFF),
                        )
                        if (rpcClient.scriptPutCode(ip, scriptId, newCode).errorOrNull() == null) {
                            val from = ChargeScriptGenerator.parseNotifVersion(code)
                            logger.info(DiagnosticLogger.RPC, "Planning $label (${device.name}) : script de coupure mis à niveau (v$from→v${ChargeScriptGenerator.NOTIF_VERSION})")
                        } else {
                            complete = false
                            logger.warn(DiagnosticLogger.RPC, "Planning $label (${device.name}) : texte de coupure non mis à jour, retenté au prochain lancement")
                        }
                    }
                    CutoffScriptUpgrade.RESAVE -> when (val r = updatePlanning(device, p, p.startHour, p.startMinute, p.endHour, p.endMinute, p.days, p.date, threshold)) {
                        CreatePlanningResult.Success ->
                            logger.info(DiagnosticLogger.RPC, "Planning $label (${device.name}) mis à niveau (fin de planning sans double notif)")
                        is CreatePlanningResult.Conflict ->
                            logger.warn(DiagnosticLogger.RPC, "Planning $label (${device.name}) : mise à niveau impossible, chevauche un autre planning — retentée demain")
                        else -> {
                            complete = false
                            logger.warn(DiagnosticLogger.RPC, "Planning $label (${device.name}) : mise à niveau refusée ($r), retentée au prochain lancement")
                        }
                    }
                }
            }
        }
        // Minuteur bouton au texte périmé : un passage par appareil physique (script partagé).
        for ((_, members) in devices.filter { it.hasScripting }.groupBy { it.ipAddress }) {
            val (ip, list) = withIp(members.first()) { i -> rpcClient.scriptList(i) }
            val button = list.getOrNull()?.scripts?.firstOrNull { it.name == ButtonTimerScriptGenerator.SCRIPT_NAME && it.running } ?: continue
            val code = rpcClient.scriptGetCode(ip, button.id).getOrNull()?.data ?: continue
            if (ButtonTimerScriptGenerator.parseNotifVersion(code) >= ButtonTimerScriptGenerator.NOTIF_VERSION) continue
            // Issue journalisée par realignButtonTimerFlash elle-même ; un échec est retenté demain.
            logger.info(DiagnosticLogger.RPC, "Minuteur bouton @ $ip : texte de coupure périmé, réalignement")
            realignButtonTimerFlash(ip, button.id, members)
        }
        if (complete) appPreferences.lastCutoffUpgradeStamp = stamp
    }

    /**
     * Vérification automatique du firmware — une fois par jour maximum, au lancement de l'appli,
     * **uniquement** pour les appareils avec le Cloud Shelly déjà activé (le consentement à un
     * contact du firmware Shelly est déjà donné pour ceux-là — voir CLAUDE.md, nouvelle exception
     * documentée à côté de ntfy et du Cloud). Réutilise [checkFirmwareUpdate] telle quelle (même
     * appel RPC local que le bouton Vérifier manuel de Configurer) : un appareil injoignable à cet
     * instant (détecteur de fumée endormi, coupure réseau…) est silencieusement ignoré pour
     * aujourd'hui, rattrapé le lendemain — jamais de tâche de fond dédiée, juste ce passage unique
     * au lancement (voir DashboardViewModel.init).
     */
    suspend fun checkFirmwareUpdatesIfDue() {
        val today = LocalDate.now().toString()
        val byIp = getDevicesOnce().groupBy { it.ipAddress }
        for ((address, members) in byIp) {
            val first = members.first()
            if (first.ipAddress.startsWith(DEMO_IP_PREFIX)) continue
            // Par appareil (2026-12-22) : n'est noté « vu aujourd'hui » que celui qui a répondu.
            // Un appareil injoignable à ce lancement-ci est retenté au lancement suivant, au lieu
            // d'attendre le lendemain comme avec la date unique d'avant.
            if (appPreferences.firmwareCheckedOn(address) == today) continue
            val cloud = getCloudInfo(first) as? CloudInfo.Available ?: continue
            // Cloud coupé : pas de consentement, rien à demander aujourd'hui (réponse reçue : noté).
            // Le bandeau est posé ou levé par checkFirmwareUpdate lui-même.
            if (cloud.enabled && checkFirmwareUpdate(first) is FirmwareCheckResult.Error) continue
            appPreferences.setFirmwareCheckedOn(address, today, byIp.keys)
        }
    }

    /**
     * Lance l'installation de la mise à jour stable. Asynchrone côté appareil : ce retour signale
     * seulement que l'installation a **démarré**, pas qu'elle a abouti — l'appareil redémarre pour
     * l'appliquer et devient temporairement injoignable. Bandeau « Maj dispo » du Tableau effacé
     * tout de suite sur tous les canaux du groupe, plutôt que d'attendre la prochaine vérification
     * automatique (jusqu'à un jour) — il n'a plus rien à annoncer une fois l'installation lancée.
     */
    suspend fun installFirmwareUpdate(device: Device): RpcResult<Unit> {
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) {
            clearFirmwareUpdateAvailable(device)
            return RpcResult.Success(Unit)
        }
        val (_, r) = withIp(device) { ip -> rpcClient.updateFirmware(ip) }
        if (r is RpcResult.Success) clearFirmwareUpdateAvailable(device)
        return when (r) {
            is RpcResult.Success -> RpcResult.Success(Unit)
            is RpcResult.RpcError -> r
            is RpcResult.Failure -> r
        }
    }

    private suspend fun clearFirmwareUpdateAvailable(device: Device) = setFirmwareUpdateAvailable(device, false)

    /** Pose ou lève le bandeau « Maj dispo » pour tous les canaux de l'appareil physique de [device]. */
    private suspend fun setFirmwareUpdateAvailable(device: Device, available: Boolean) {
        val ids = (listOf(device) + siblingsSharingIp(device)).map { it.id }
        // Lignes relues en base : l'instantané de l'appelant date d'avant ses appels réseau.
        deviceDao.updateFresh(ids) { it.copy(firmwareUpdateAvailable = available) }
    }

    /**
     * Redémarre l'appareil (dépannage, ex. script planté). Toujours à la demande explicite,
     * jamais bloqué par un minuteur en cours — c'est justement un des cas où ça peut servir.
     */
    suspend fun rebootDevice(device: Device): RpcResult<Unit> {
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return RpcResult.Success(Unit)
        val (_, r) = withIp(device) { ip -> rpcClient.reboot(ip) }
        return when (r) {
            is RpcResult.Success -> RpcResult.Success(Unit)
            is RpcResult.RpcError -> r
            is RpcResult.Failure -> r
        }
    }

    // --- Cloud Shelly (opt-in, désactivé par défaut — voir CLAUDE.md) ---

    /**
     * Lit l'état cloud réel de l'appareil physique : jamais mémorisé par Hestia, toujours relu.
     * Combine `Cloud.GetConfig` (activé + serveur assigné), `Cloud.GetStatus` (connecté) et
     * `Shelly.GetDeviceInfo` (MAC, affiché comme « Cloud ID »).
     */
    suspend fun getCloudInfo(device: Device): CloudInfo {
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return CloudInfo.Unavailable
        val (ip, configResult) = withIp(device) { i -> rpcClient.cloudGetConfig(i) }
        val config = configResult.getOrNull() ?: return CloudInfo.Unavailable
        val connected = rpcClient.cloudGetStatus(ip).getOrNull()?.connected ?: false
        val macId = rpcClient.getDeviceInfo(ip).getOrNull()?.mac
        return CloudInfo.Available(
            enabled = config.enable,
            connected = connected,
            server = config.server,
            macId = macId,
        )
    }

    /**
     * Met en cache le MAC (« Cloud ID ») sur tous les canaux d'un même appareil physique — lu une
     * fois en local, il reste disponible ensuite même hors réseau, pour le repli cloud (lot 3).
     * N'écrit que les canaux dont la valeur a effectivement changé. [members] ne sert qu'à désigner
     * les lignes : elles sont relues en base avant écriture (une copie périmée effacerait l'épingle).
     */
    suspend fun cacheCloudId(members: List<Device>, macId: String) {
        deviceDao.updateFresh(members.map { it.id }) { it.withCloudId(macId) }
    }

    /** Active/désactive le canal Cloud du firmware. Toujours à la demande explicite de l'utilisateur. */
    suspend fun setCloudEnabled(device: Device, enabled: Boolean): RpcResult<Unit> {
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return RpcResult.Success(Unit)
        val (_, result) = withIp(device) { ip -> rpcClient.cloudSetConfig(ip, enabled) }
        return when (result) {
            is RpcResult.Success -> RpcResult.Success(Unit)
            is RpcResult.RpcError -> result
            is RpcResult.Failure -> result
        }
    }

    suspend fun channelExists(ip: String, switchId: Int): Boolean = deviceDao.exists(ip, switchId)

    /**
     * Ajoute un ou plusieurs canaux d'un même appareil physique, en **persistant les capacités
     * réellement détectées** par la sonde (source de vérité — le type reste cosmétique).
     * @return le nombre de canaux effectivement ajoutés.
     */
    suspend fun addChannels(
        name: String,
        ip: String,
        type: DeviceType,
        capabilities: DeviceCapabilities,
        switchIds: List<Int>,
    ): Int {
        var basePosition = deviceDao.maxPosition() + 1
        var added = 0
        // Nom de l'appareil physique : celui déjà configuré sur l'appareil (Sys/Shelly.GetDeviceInfo,
        // ex. déjà nommé depuis l'appli Shelly ou une autre installation d'Hestia) prime sur le nom
        // saisi ici, sinon on garde ce dernier — nom des prises, 2026-09-07.
        val resolvedDeviceName = capabilities.reportedName?.takeIf { it.isNotBlank() } ?: name
        val needsPhysicalPush = capabilities.reportedName.isNullOrBlank()
        // (switchId, id, nomDeCanal, fautPousserLeCanal) des canaux effectivement insérés — la
        // poussée RPC elle-même est différée après la boucle (une seule coroutine séquentielle,
        // voir plus bas : deux `appScope.launch` concurrents sur le même indicateur de
        // rattrapage pourraient se marcher dessus et laisser un état « confirmé » trompeur).
        val insertedChannels = mutableListOf<Triple<Int, Long, String>>()
        val pushChannel = mutableSetOf<Int>()
        for (switchId in switchIds) {
            if (deviceDao.exists(ip, switchId)) continue
            // Idem par canal : le nom déjà présent sur l'appareil (Switch.GetConfig.name) prime sur
            // le générique « <nom saisi> · N », pour ne pas écraser un nom déjà choisi ailleurs.
            val channelName = capabilities.channelNames[switchId]
                ?: if (switchIds.size > 1) "$name · ${switchId + 1}" else name
            val newId = deviceDao.insert(
                Device(
                    name = channelName,
                    deviceName = resolvedDeviceName,
                    ipAddress = ip,
                    switchId = switchId,
                    type = type,
                    model = capabilities.model,
                    supportsSwitch = switchId in capabilities.switchChannels,
                    hasScripting = capabilities.hasScripting,
                    hasPowerMetering = capabilities.hasPowerMetering,
                    position = basePosition,
                ),
            )
            insertedChannels += Triple(switchId, newId, channelName)
            // Nom des prises (2026-09-07) : si ce nom de canal est une nouveauté pour Hestia (pas
            // déjà lu sur l'appareil ci-dessus), il faudra le pousser dessus.
            if (capabilities.channelNames[switchId] == null && switchId in capabilities.switchChannels) {
                pushChannel += switchId
            }
            basePosition++
            added++
        }
        if (insertedChannels.isNotEmpty() && (needsPhysicalPush || pushChannel.isNotEmpty())) {
            appScope.launch {
                var physicalOk = true
                if (needsPhysicalPush) {
                    val anyInserted = Device(
                        id = insertedChannels.first().second, name = resolvedDeviceName,
                        deviceName = resolvedDeviceName, ipAddress = ip, switchId = insertedChannels.first().first,
                        type = type,
                    )
                    physicalOk = pushPhysicalName(anyInserted, resolvedDeviceName)
                }
                for ((switchId, id, channelName) in insertedChannels) {
                    val channelOk = if (switchId in pushChannel) {
                        val inserted = Device(
                            id = id, name = channelName, deviceName = resolvedDeviceName,
                            ipAddress = ip, switchId = switchId, type = type, supportsSwitch = true,
                        )
                        pushChannelName(inserted)
                    } else {
                        true
                    }
                    if (physicalOk && channelOk) appPreferences.markNameSynced(id) else appPreferences.markNameUnsynced(id)
                }
            }
        }
        logger.info(DiagnosticLogger.DB, "Ajout appareil $ip : $added canal(aux) sur ${switchIds.size}")
        return added
    }

    /**
     * Relit le nom réel de l'appareil physique (Shelly.GetDeviceInfo) et, pour chaque canal
     * pilotant un relais, son propre nom de canal (Switch.GetConfig) — et resynchronise Room en
     * silence s'ils diffèrent. **L'appareil fait toujours autorité**, jamais l'inverse : même
     * principe que pour l'état, jamais de supposition (voir CLAUDE.md). Nom des prises, 2026-09-07.
     *
     * [members] doit contenir tous les canaux d'un même appareil physique (même IP) — un seul
     * appel Shelly.GetDeviceInfo est fait pour le groupe, jamais un par canal. Pour un appareil
     * mono-canal (détecteur de fumée compris, qui n'a pas de composant Switch), le nom de canal
     * suit celui de l'appareil physique — cohérent avec [Device.deviceName] « toujours identique
     * à [Device.name] » pour ce cas.
     *
     * Exclut les canaux qui ont un renommage local pas encore confirmé poussé sur l'appareil
     * (voir [nameCatchUpIfNeeded], lot 3) : sans quoi « l'appareil fait autorité » écraserait à
     * tort le nom fraîchement choisi par l'utilisateur avant même d'avoir pu le pousser dessus.
     */
    suspend fun resyncDeviceNames(members: List<Device>) {
        val relevant = members.filter { appPreferences.isNameSynced(it.id) }
        val first = relevant.firstOrNull() ?: return
        if (first.ipAddress.startsWith(DEMO_IP_PREFIX)) return
        val (ip, deviceInfoResult) = withIp(first) { candidateIp -> rpcClient.getDeviceInfo(candidateIp) }
        val physicalName = deviceInfoResult.getOrNull()?.name?.takeIf { it.isNotBlank() }
        val monoChannel = members.size == 1
        for (device in relevant) {
            val channelName = when (channelNameRpc(device)) {
                ChannelNameRpc.SWITCH -> rpcClient.getSwitchConfig(ip, device.switchId).getOrNull()?.name
                ChannelNameRpc.LIGHT -> lightRpc.getConfig(ip, device.switchId).getOrNull()?.name
                ChannelNameRpc.COVER -> coverRpc.getConfig(ip, device.switchId).getOrNull()?.name
                ChannelNameRpc.NONE -> null
            }?.takeIf { it.isNotBlank() }
            // Un variateur garde le nom de son canal lu à l'ajout : pas de repli sur le nom physique.
            val resolvedName = channelName ?: physicalName.takeIf { monoChannel && !device.isLight && !device.isCover }
            // Ligne relue en base : [device] date d'avant les appels réseau (épingle HTTPS comprise).
            val written = deviceDao.updateFresh(listOf(device.id)) { current ->
                var updated = current
                if (physicalName != null && physicalName != updated.deviceName) {
                    updated = updated.copy(deviceName = physicalName)
                }
                if (resolvedName != null && resolvedName != updated.name) {
                    updated = updated.copy(name = resolvedName)
                }
                updated
            }
            if (written > 0) {
                logger.info(DiagnosticLogger.DB, "Nom resynchronisé depuis l'appareil : ${device.name} → ${resolvedName ?: device.name}")
            }
        }
    }

    /**
     * Ajoute un détecteur de fumée. Contrairement à [addChannels], pas de sonde complète
     * (`Shelly.GetComponents`, coûteuse et de toute façon inutile ici — pas de canal à détecter) :
     * juste une lecture légère du nom déjà présent sur l'appareil (`Shelly.GetDeviceInfo`),
     * **synchrone**, bornée par le timeout HTTP existant (5 s max, voir NetworkModule). Corrigé le
     * 2026-09-23 : l'écran d'ajout demande maintenant explicitement à l'utilisateur de réveiller le
     * détecteur (3 appuis brefs, mode config 2 min) juste avant de valider, ce qui donne à cette
     * lecture une vraie chance d'aboutir tout de suite plutôt que d'écraser aveuglément un nom déjà
     * choisi ailleurs (autre installation d'Hestia, appli Shelly officielle) avec le texte saisi —
     * bug vécu en direct par David le 2026-09-23 (« 123 » saisi comme texte temporaire, resté
     * affiché après ajout, alors que les prises du même lot avaient bien récupéré leur vrai nom).
     * Si l'appareil ne répond pas malgré tout (oubli du réveil, rendormi entre-temps), on retombe
     * sur l'ancien comportement : le texte saisi est poussé en tâche de fond, best-effort, rattrapé
     * au prochain réveil sinon ([nameCatchUpIfNeeded], lot 3).
     * @return le nom finalement retenu (celui de l'appareil si trouvé, sinon celui saisi), ou null
     * si ce canal (IP, switchId 0) existe déjà.
     */
    suspend fun addSmokeDetector(name: String, ip: String): String? {
        if (deviceDao.exists(ip, 0)) return null
        val reportedName = rpcClient.getDeviceInfo(ip).getOrNull()?.name?.takeIf { it.isNotBlank() }
        val resolvedName = reportedName ?: name
        val newId = deviceDao.insert(
            Device(
                name = resolvedName,
                deviceName = resolvedName,
                ipAddress = ip,
                switchId = 0,
                type = DeviceType.SMOKE_DETECTOR,
                supportsSwitch = false,
                hasScripting = false,
                hasPowerMetering = false,
                position = deviceDao.maxPosition() + 1,
            ),
        )
        logger.info(DiagnosticLogger.DB, "Ajout détecteur de fumée $ip")
        if (reportedName != null) {
            // Diagnostic exploitable après coup (voir CLAUDE.md § 7) : sans cette trace, impossible
            // de distinguer a posteriori « l'appareil n'avait vraiment aucun nom » de « la lecture
            // a échoué, le texte saisi a écrasé un nom déjà présent » — question posée en direct
            // par David le 2026-09-23.
            logger.info(DiagnosticLogger.RPC, "Nom lu sur le détecteur $ip à l'ajout : « $reportedName »")
            appPreferences.markNameSynced(newId)
        } else {
            logger.warn(
                DiagnosticLogger.RPC,
                "Détecteur $ip injoignable (ou sans nom) à l'ajout : texte saisi « $name » poussé à la place",
            )
            appScope.launch {
                val inserted = Device(id = newId, name = name, deviceName = name, ipAddress = ip, switchId = 0, type = DeviceType.SMOKE_DETECTOR)
                if (pushPhysicalName(inserted, name)) {
                    appPreferences.markNameSynced(newId)
                } else {
                    appPreferences.markNameUnsynced(newId)
                }
            }
        }
        return resolvedName
    }

    suspend fun updateDevice(device: Device) = deviceDao.update(device)

    /**
     * Met à jour les champs partagés d'un appareil physique (nom, adresses IP, type) sur **tous**
     * ses canaux d'un coup — jamais leurs noms de canal individuels ([Device.name], laissés tels
     * quels). Évite qu'une IP modifiée sur un seul canal d'un bloc multi-canaux laisse les autres
     * pointer sur l'ancienne (ils partagent tous la même prise physique). [members] ne sert qu'à
     * désigner les lignes : elles sont relues en base avant écriture, jamais recopiées depuis un
     * instantané d'écran (qui effacerait une épingle HTTPS acceptée depuis, ou la ferait revenir).
     */
    suspend fun updateDeviceGroup(
        members: List<Device>,
        deviceName: String,
        ipAddress: String,
        ip2Address: String?,
        ipName: String?,
        ip2Name: String?,
        type: DeviceType,
    ) {
        deviceDao.updateFresh(members.map { it.id }) {
            it.withSharedFields(deviceName, ipAddress, ip2Address, ipName, ip2Name, type)
        }
    }

    // --- LED d'état (nuit) ---

    /**
     * Détecte le composant LED réel de l'appareil physique et lit son état — jamais mémorisé
     * au-delà de l'appel, relu à chaque ouverture de l'écran comme tout le reste chez Hestia. Le
     * composant n'existe qu'une fois par appareil physique, jamais par canal ([members] sert
     * uniquement à choisir l'ordre de détection le plus probable — bloc multi-canaux vs prise
     * solo — et à résoudre l'IP courante). Nom **et casse** du composant variables selon le modèle
     * (`plugs_ui` en minuscules sur Plug M Gen3, `POWERSTRIP_UI` en majuscules sur Shelly Strip 4,
     * validé en direct le 2026-08-15) : essaie les combinaisons plausibles jusqu'à la première qui
     * répond, jamais supposée à l'avance.
     */
    suspend fun getLedState(members: List<Device>): Pair<String?, LedNightModeState> {
        val device = members.first()
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return null to LedNightModeState.UNAVAILABLE
        for (component in ledComponentCandidates(members.size > 1)) {
            val (_, result) = withIp(device) { ip -> rpcClient.ledUiGetConfig(ip, component) }
            when (result) {
                is RpcResult.Success -> {
                    val nightMode = result.value.leds?.nightMode
                    val state = if (nightMode?.enable == true && nightMode.brightness <= 0.0) {
                        LedNightModeState.OFF
                    } else {
                        LedNightModeState.ON
                    }
                    return component to state
                }
                // Injoignable : inutile d'essayer les autres noms, l'appareil ne répondra pas plus.
                is RpcResult.Failure -> return null to LedNightModeState.UNAVAILABLE
                // Mauvais nom/casse pour ce composant sur ce modèle : essai suivant.
                is RpcResult.RpcError -> continue
            }
        }
        return null to LedNightModeState.UNAVAILABLE
    }

    /**
     * Réécrit `night_mode` en entier. [enabled] = « allumée, réduite à [LED_NIGHT_BRIGHTNESS] %
     * de [LED_NIGHT_WINDOW] » ; sinon éteinte en permanence (0 %, fenêtre couvrant toute la
     * journée). [component] doit provenir d'un appel [getLedState] réussi pour ce même appareil.
     */
    suspend fun setLedState(members: List<Device>, component: String, enabled: Boolean): RpcResult<Unit> {
        val device = members.first()
        val brightness = if (enabled) LED_NIGHT_BRIGHTNESS else 0
        val window = if (enabled) LED_NIGHT_WINDOW else LED_ALWAYS_WINDOW
        val (_, result) = withIp(device) { ip -> rpcClient.ledUiSetConfig(ip, component, brightness, window) }
        return when (result) {
            is RpcResult.Success -> RpcResult.Success(Unit)
            is RpcResult.RpcError -> result
            is RpcResult.Failure -> result
        }
    }

    /** Ordre d'essai : nom probable en premier selon solo/bloc, casse basse puis haute. */
    private fun ledComponentCandidates(isGroup: Boolean): List<String> {
        val primary = if (isGroup) "powerstrip_ui" else "plugs_ui"
        val secondary = if (isGroup) "plugs_ui" else "powerstrip_ui"
        return listOf(primary, primary.uppercase(), secondary, secondary.uppercase())
    }

    suspend fun deleteDevice(device: Device) {
        deviceDao.delete(device)
        logger.info(DiagnosticLogger.DB, "Suppression appareil ${device.ipAddress} canal ${device.switchId}")
        // Chaque canal a sa propre entrée de coffre : on l'efface par id (la ligne n'existe plus en base).
        devicePasswords.removeId(device.id)
        reloadSavedPins("mot de passe retiré")
        appPreferences.setSmokeCutoffToReview(appPreferences.smokeCutoffToReview.value - device.id)
        appPreferences.setNotifyResyncPending(device.id, false)
        // Un détecteur supprimé ne doit plus apparaître dans les futurs déploiements du relais
        // (trouvé en revue de code avant publication, 2026-09-03) — un relais déjà en cours
        // d'exécution garde malgré tout son entrée MAC→nom en mémoire (limite connue et
        // acceptée, jamais nettoyée, sans conséquence pratique : entrée fantôme jamais réutilisée).
        if (device.type == DeviceType.SMOKE_DETECTOR) resyncSmokeRelay()
    }

    /** Supprime tous les canaux d'un même appareil physique d'un coup. */
    suspend fun deleteDeviceGroup(members: List<Device>) {
        for (device in members) deleteDevice(device)
    }

    /**
     * Réordonne pour l'affichage : les canaux d'un même appareil physique (même IP) restent
     * toujours groupés côte à côte, jamais mélangés avec un autre appareil entre eux — l'ordre
     * brut de `position` par canal individuel ne garantit pas cette contiguïté (ex. un canal
     * isolé d'un bloc de 4 prises pris en sandwich entre deux appareils sans rapport). Le groupe
     * prend la place du premier de ses canaux dans l'ordre existant ; à l'intérieur du groupe,
     * tri par canal (`switchId`). Ne modifie jamais `position` en base, uniquement l'affichage —
     * partagé entre le Tableau et Réglages pour un ordre toujours identique entre les deux écrans.
     */
    fun groupedForDisplay(devices: List<Device>): List<Device> {
        val firstIndexByIp = LinkedHashMap<String, Int>()
        devices.forEachIndexed { index, d -> firstIndexByIp.putIfAbsent(d.ipAddress, index) }
        return devices
            .groupBy { it.ipAddress }
            .entries
            .sortedBy { (ip, _) -> firstIndexByIp.getValue(ip) }
            .flatMap { (_, members) -> members.sortedBy { it.switchId } }
    }

    /**
     * Réordonnancement (Réglages, monter/descendre) : reçoit la liste complète déjà réordonnée
     * (groupes entiers déplacés en bloc, jamais un seul canal isolé) et réécrit `position` de
     * façon strictement séquentielle pour refléter ce nouvel ordre.
     */
    suspend fun reorderDevices(orderedDevices: List<Device>) {
        // Lignes relues en base : la liste vient de l'écran et peut être périmée.
        orderedDevices.forEachIndexed { index, device ->
            if (device.position != index) deviceDao.updateFresh(listOf(device.id)) { it.copy(position = index) }
        }
    }

    /**
     * Corrige une fois pour toutes, au lancement (sans effet si déjà à jour, sûr à rappeler) :
     * 1. Noms de canaux ajoutés avant l'adoption du séparateur « · » (ex. « Shelly Strip 4 1 » →
     *    « Shelly Strip 4 · 1 »), uniquement les appareils multi-canaux.
     * 2. [Device.deviceName] non renseigné (appareils ajoutés avant ce champ) : pour un appareil
     *    seul, son propre nom. Pour un multi-canaux, le nom de base déduit d'un canal qui suit
     *    encore le format « Base · N » (peu importe lequel), ou à défaut le nom du 1ᵉʳ canal.
     */
    suspend fun fixLegacyChannelNames() {
        val byIp = getDevicesOnce().groupBy { it.ipAddress }
        for (members in byIp.values) {
            if (members.size <= 1) {
                val solo = members.first()
                if (solo.deviceName.isBlank()) deviceDao.update(solo.copy(deviceName = solo.name))
                continue
            }
            // Corrige d'abord le séparateur, en gardant trace des noms à jour localement (la
            // liste `members` ne reflète pas encore les écritures ci-dessous).
            val upToDateNames = HashMap<Long, String>()
            for (device in members) {
                val n = device.switchId + 1
                val correctSuffix = " · $n"
                val fixedName = if (!device.name.endsWith(correctSuffix) && device.name.endsWith(" $n")) {
                    device.name.removeSuffix(" $n") + correctSuffix
                } else {
                    device.name
                }
                upToDateNames[device.id] = fixedName
                if (fixedName != device.name) deviceDao.update(device.copy(name = fixedName))
            }
            if (members.any { it.deviceName.isBlank() }) {
                val patterned = members.sortedBy { it.switchId }
                    .firstOrNull { upToDateNames.getValue(it.id).endsWith(" · ${it.switchId + 1}") }
                val baseName = patterned?.let { upToDateNames.getValue(it.id).removeSuffix(" · ${it.switchId + 1}") }
                    ?: (members.minByOrNull { it.switchId } ?: members.first()).let { upToDateNames.getValue(it.id) }
                for (device in members) {
                    if (device.deviceName.isBlank()) deviceDao.update(device.copy(deviceName = baseName, name = upToDateNames.getValue(device.id)))
                }
            }
        }
    }

    /**
     * Recrée les plannings et redéploie le script de présence de **tous les appareils
     * joignables** pour refléter l'état actuel de ntfy (activation, sujet) — appelé quand
     * l'utilisateur bascule le réglage. Un appareil injoignable à cet instant n'est pas marqué à
     * jour : le Tableau le rattrapera de lui-même dès qu'il redeviendra joignable ([ntfyCatchUpIfNeeded]).
     *
     * Lancé sur [appScope], pas sur l'appelant — même raison que [resyncDeviceName] : ça peut
     * enchaîner de nombreux allers-retours RPC (tous les appareils, tous leurs plannings), pas
     * question que ça s'arrête net si l'utilisateur quitte l'écran Réglages entre-temps.
     */
    fun resyncNtfyForAllDevices() {
        appScope.launch {
            for (device in getDevicesOnce()) {
                if (resyncNtfyForDevice(device)) appPreferences.markNtfySynced(device.id)
            }
        }
    }

    /**
     * Redéploie (planning, présence, minuteur bouton) avec le nom actuel de l'appareil — le nom
     * affiché dans les notifications ntfy est écrit en dur dans les scripts au moment de leur
     * déploiement, pas relu dynamiquement par la prise. Sans ce réappel après un renommage, les
     * notifications garderaient l'ancien nom indéfiniment. Best-effort : si l'appareil est
     * injoignable au moment du renommage, l'ancien nom reste dans les scripts jusqu'à la prochaine
     * modification qui les redéploie (limite connue, non résolue automatiquement pour l'instant).
     *
     * Lancé sur [appScope], pas sur l'appelant : ceci peut enchaîner plusieurs allers-retours RPC
     * (un par planning), et l'écran Modifier se ferme aussitôt après un renommage réussi — un
     * `viewModelScope.launch` classique se serait fait tuer par la destruction du ViewModel avant
     * la fin, laissant l'ancien nom dans les notifications malgré une attente de plusieurs minutes
     * (bug vécu en direct le 2026-08-19).
     *
     * Pousse aussi le nouveau nom sur l'appareil lui-même (Switch.SetConfig.name, nom des prises,
     * 2026-09-07) — même best-effort silencieux : purement cosmétique, jamais bloquant.
     *
     * [alsoPhysicalName] : pour un appareil mono-canal où [Device.name] et [Device.deviceName]
     * changent ensemble (voir invariant sur [Device.deviceName]), pousse aussi le nom d'appareil
     * physique (Sys.SetConfig) **dans la même coroutine** que le nom de canal, pour que les deux
     * réussites/échecs alimentent un seul et même indicateur de rattrapage — deux `appScope.launch`
     * concurrents sur le même indicateur pourraient se marcher dessus et le laisser à tort
     * « confirmé ». Laisser à `null` quand seul le nom de canal change (renommage d'un canal au
     * sein d'un groupe, jamais le nom partagé — voir [SettingsViewModel.renameChannel]).
     *
     * En cas d'échec (appareil injoignable au moment du renommage), marque le canal « pas encore
     * confirmé » : le Tableau le rattrapera de lui-même dès qu'il redeviendra joignable
     * ([nameCatchUpIfNeeded], lot 3, 2026-09-07) — même principe que [ntfyCatchUpIfNeeded].
     */
    fun resyncDeviceName(device: Device, alsoPhysicalName: String? = null) {
        appScope.launch {
            resyncNtfyForDevice(device)
            val channelOk = pushChannelName(device)
            val physicalOk = alsoPhysicalName?.let { pushPhysicalName(device, it) } ?: true
            if (channelOk && physicalOk) appPreferences.markNameSynced(device.id) else appPreferences.markNameUnsynced(device.id)
        }
    }

    /**
     * Pousse le nom de l'appareil physique (en-tête d'un bloc multi-canaux) sur l'appareil
     * lui-même (Sys.SetConfig.device.name) — même nom que celui visible depuis l'appli Shelly
     * officielle ou le cloud. Best-effort et silencieux, même logique que [resyncDeviceName] : un
     * seul appel RPC pour tout le groupe, jamais un par canal — mais chaque canal du groupe est
     * marqué (pas seulement le premier), pour que le rattrapage reparte dès que n'importe lequel
     * d'entre eux redevient joignable. Pour un appareil **mono**-canal, préférer le paramètre
     * [alsoPhysicalName] de [resyncDeviceName] (une seule coroutine, pas deux concurrentes).
     */
    fun pushPhysicalDeviceName(members: List<Device>, name: String) {
        val first = members.firstOrNull() ?: return
        if (first.ipAddress.startsWith(DEMO_IP_PREFIX)) return
        appScope.launch {
            val ok = pushPhysicalName(first, name)
            for (member in members) {
                if (ok) appPreferences.markNameSynced(member.id) else appPreferences.markNameUnsynced(member.id)
            }
        }
    }

    /**
     * Rattrapage best-effort du nom (canal + appareil physique) resté injoignable au moment d'un
     * renommage ou d'un ajout : appelé par le Tableau à chaque relevé où l'appareil répond, ne
     * fait rien s'il est déjà confirmé (évite de le repousser à chaque cycle). Repousse les deux à
     * la fois plutôt que de retenir lequel avait échoué à l'origine — idempotent, sans effet si
     * déjà à jour côté appareil. Même principe que [ntfyCatchUpIfNeeded]. Lot 3, 2026-09-07.
     */
    suspend fun nameCatchUpIfNeeded(device: Device) {
        if (appPreferences.isNameSynced(device.id)) return
        val channelOk = pushChannelName(device)
        val physicalOk = pushPhysicalName(device, device.deviceName)
        if (channelOk && physicalOk) appPreferences.markNameSynced(device.id)
    }

    /** @return vrai si le canal n'a pas de nom côté appareil, ou si le nom a bien été écrit dessus. */
    private suspend fun pushChannelName(device: Device): Boolean {
        val (_, result) = when (channelNameRpc(device)) {
            ChannelNameRpc.SWITCH -> withIp(device) { ip -> rpcClient.switchSetConfigName(ip, device.switchId, device.name) }
            // Variateur (C1, 2026-10-07) : même principe via Light.SetConfig.
            ChannelNameRpc.LIGHT -> withIp(device) { ip -> lightRpc.setConfigName(ip, device.switchId, device.name) }
            // Volet (S1, 2026-10-07) : même principe via Cover.SetConfig.
            ChannelNameRpc.COVER -> withIp(device) { ip -> coverRpc.setConfigName(ip, device.switchId, device.name) }
            ChannelNameRpc.NONE -> return true
        }
        return result is RpcResult.Success
    }

    /** @return vrai si le nom de l'appareil physique a bien été écrit dessus. */
    private suspend fun pushPhysicalName(device: Device, name: String): Boolean {
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return true
        val (_, result) = withIp(device) { ip -> rpcClient.sysSetConfigName(ip, name) }
        return result is RpcResult.Success
    }

    /**
     * Rattrapage best-effort : appelé par le Tableau à chaque relevé où l'appareil répond, ne
     * fait rien s'il est déjà à jour pour la génération ntfy courante (évite de tout recréer à
     * chaque cycle de 5 s). Aucune tâche de fond dédiée — le rattrapage n'a lieu que parce que le
     * Tableau interroge de toute façon déjà l'appareil.
     */
    suspend fun ntfyCatchUpIfNeeded(device: Device) {
        if (appPreferences.isNtfySynced(device.id)) return
        if (resyncNtfyForDevice(device)) appPreferences.markNtfySynced(device.id)
    }

    /**
     * Change les types de notification d'un canal (écran Modifier), puis réécrit sur [appScope]
     * ce qui porte les appels ntfy de ce canal — voir [resyncNotificationsFor]. Sans effet si le
     * masque enregistré est déjà celui-là.
     */
    suspend fun setNotifyMask(device: Device, mask: Int) {
        val stored = deviceDao.getById(device.id) ?: return
        if (stored.notifyMask == mask) return
        deviceDao.updateFresh(listOf(device.id)) { it.copy(notifyMask = mask) }
        logger.info(DiagnosticLogger.DB, "Notifications ${device.id} : masque $mask")
        appScope.launch { resyncNotificationsFor(device) }
    }

    /** Ensemble observable des canaux dont un changement de masque attend encore d'être appliqué. */
    val notifyResyncPendingFlow: StateFlow<Set<Long>> get() = appPreferences.notifyResyncPending

    /** Vrai si un changement de masque de ce canal attend encore d'être appliqué sur l'appareil. */
    fun notifyResyncPending(deviceId: Long): Boolean = deviceId in appPreferences.notifyResyncPendingIds()

    /**
     * Rattrapage, au lancement de l'appli uniquement (aucune tâche de fond), des changements de
     * masque restés en attente — appelé par le Tableau après [upgradeCutoffScriptsIfDue].
     */
    suspend fun applyPendingNotifyResyncs() {
        val pending = appPreferences.notifyResyncPendingIds()
        if (pending.isEmpty()) return
        var applied = 0
        for (id in pending) {
            val device = deviceDao.getById(id)
            if (device == null) {
                appPreferences.setNotifyResyncPending(id, false)
                continue
            }
            if (resyncNotificationsFor(device)) applied++
        }
        logger.info(DiagnosticLogger.RPC, "Notifications : $applied rattrapage(s) appliqué(s)")
    }

    /**
     * Réécrit plannings (présence comprise), événements de volet et minuteur de bouton via
     * [resyncNtfyOutcome] pour refléter le masque du canal, relu en base sous le verrou du canal
     * (deux bascules rapprochées : la seconde attend la première puis applique le dernier masque).
     * Reporté (canal marqué en attente, retenté au lancement suivant) si l'appareil est
     * injoignable ou si une réécriture a échoué ; un planning avec coupure sur seuil dans son
     * créneau attend seul le lancement suivant, le reste est réécrit tout de suite (voir
     * [resyncNtfyOutcome]). Seul un passage complet efface l'attente.
     *
     * Les scripts transitoires liés à un minuteur en cours (surveillance de charge,
     * hestia_timer_notify) ne sont pas réécrits ici : le nouveau masque s'appliquera au prochain
     * démarrage d'un minuteur, qui les construit déjà d'après le masque du canal.
     *
     * @return vrai si la resynchronisation a été faite en entier.
     */
    private suspend fun resyncNotificationsFor(device: Device): Boolean = ntfyResyncLocks.withLock(device.id) {
        val fresh = deviceDao.getById(device.id)
        if (fresh == null) {
            appPreferences.setNotifyResyncPending(device.id, false)
            return@withLock false
        }
        // ntfy jamais réglé ici : rien à écrire sur l'appareil, et surtout ne pas effacer les
        // notifications qu'une autre installation y a posées. Le masque est en base ; il sera
        // appliqué par la resynchronisation générale au premier vrai réglage de ntfy.
        if (ntfyNeverSetHere()) {
            appPreferences.setNotifyResyncPending(fresh.id, false)
            logger.info(DiagnosticLogger.RPC, "Notifications ${fresh.id} : ntfy jamais réglé ici, appareil laissé tel quel")
            return@withLock true
        }
        val reason = when (resyncNtfyOutcome(fresh)) {
            NtfyResyncOutcome.DONE -> null
            NtfyResyncOutcome.UNREACHABLE -> "injoignable"
            // Attente déjà posée et journalisée par resyncNtfyOutcome.
            NtfyResyncOutcome.PARTIAL_IN_SLOT -> return@withLock false
            NtfyResyncOutcome.FAILED -> "échec d'une réécriture"
        }
        if (reason != null) {
            appPreferences.setNotifyResyncPending(fresh.id, true)
            logger.info(DiagnosticLogger.RPC, "Notifications ${fresh.id} : resynchronisation reportée ($reason)")
            return@withLock false
        }
        appPreferences.setNotifyResyncPending(fresh.id, false)
        true
    }

    /**
     * @return faux seulement si l'appareil est injoignable (à retenter plus tard) ; un échec de
     * réécriture ou un planning avec seuil en cours (rattrapé au lancement suivant) comptent comme
     * faits, voir [countsAsSynced]. Un passage complet efface aussi une attente de masque du canal :
     * tout vient d'être réécrit avec le masque relu en base.
     * Sérialisé par canal et relu en base sous le verrou, comme [resyncNotificationsFor] : les
     * appelants ont tous écrit la ligne avant d'appeler, et une ligne relue ne peut pas réécrire
     * les scripts avec un masque ou un nom périmé. Ligne supprimée entre-temps : rien à faire.
     */
    private suspend fun resyncNtfyForDevice(device: Device): Boolean = ntfyResyncLocks.withLock(device.id) {
        val fresh = deviceDao.getById(device.id) ?: return@withLock true
        // Installation neuve ou importée, ntfy jamais réglé : appareil laissé tel quel (voir
        // ntfyNeverSetHere), compté à jour pour cette génération.
        if (ntfyNeverSetHere()) {
            if (!fresh.ipAddress.startsWith(DEMO_IP_PREFIX)) {
                logger.info(DiagnosticLogger.RPC, "ntfy @ ${fresh.ipAddress} : jamais réglé ici, appareil laissé tel quel")
            }
            return@withLock true
        }
        val outcome = resyncNtfyOutcome(fresh)
        if (outcome == NtfyResyncOutcome.DONE) appPreferences.setNotifyResyncPending(fresh.id, false)
        outcome.countsAsSynced()
    }

    /**
     * Corps de la resynchronisation, sans verrou (appelé sous [ntfyResyncLocks]). Un planning
     * avec coupure sur seuil dans son créneau n'est jamais réécrit (ça relancerait sa coupure en
     * plein créneau) : lui seul est laissé tel quel, tout le reste (autres plannings, événements de
     * volet, minuteur de bouton) est réécrit tout de suite — couper ntfy ou changer de sujet prend
     * effet aussitôt pour tout ce qui peut l'être sans risque. Le canal est alors marqué en attente
     * pour quel que soit l'appelant : le planning sauté est réécrit au lancement suivant
     * ([applyPendingNotifyResyncs], qui le saute à nouveau s'il est encore dans son créneau).
     * Un planning Unique déjà passé (PastOnce) n'est pas un échec.
     */
    private suspend fun resyncNtfyOutcome(device: Device): NtfyResyncOutcome {
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return NtfyResyncOutcome.DONE
        var reachable = true
        val failures = mutableListOf<String>()
        var inSlot = emptyList<Planning>()
        if (hasNativePlannings(device)) {
            // getPlannings fusionne plannings précis et simulations de présence : ce seul relevé
            // couvre désormais les deux (plus besoin d'un second passage par getPresenceWindows).
            when (val r = getPlannings(device)) {
                is RpcResult.Success -> {
                    val split = splitThresholdInSlot(r.value, LocalDateTime.now())
                    inSlot = split.inSlot
                    for (p in split.rewriteNow) {
                        val result = updatePlanning(device, p, p.startHour, p.startMinute, p.endHour, p.endMinute, p.days, p.date, p.cutoffThresholdW, p.marginMinutes)
                        if (result is CreatePlanningResult.Error) failures += "planning ${p.onJobId ?: p.cutoffScriptId ?: "présence"}"
                    }
                }
                is RpcResult.RpcError, is RpcResult.Failure -> reachable = false
            }
        }
        // Volets (lot S2) : leurs événements portent aussi l'appel ntfy — à réécrire de même.
        if (device.isCover && !coverSchedules.get().resyncNtfy(device)) reachable = false
        // Le script du minuteur de bouton physique est propre à Switch : ni variateur ni volet.
        if (device.hasScripting && !device.isLight && !device.isCover) {
            if (reachable) {
                val buttonConfig = getButtonTimerConfig(device)
                if (buttonConfig.enabled) {
                    val result = setButtonTimer(device, true, buttonConfig.durationSeconds, buttonConfig.thresholdW)
                    if (result !is RpcResult.Success) failures += "minuteur bouton"
                }
            }
        }
        if (failures.isNotEmpty()) {
            logger.warn(DiagnosticLogger.RPC, "Notifications ${device.id} : réécriture échouée (${failures.joinToString()})")
        }
        if (inSlot.isNotEmpty()) {
            appPreferences.setNotifyResyncPending(device.id, true)
            val ids = inSlot.joinToString { (it.onJobId ?: it.cutoffScriptId).toString() }
            logger.info(DiagnosticLogger.RPC, "Notifications ${device.id} : planning $ids en cours ou au seuil non relu, réécrit au prochain lancement")
        }
        return when {
            !reachable -> NtfyResyncOutcome.UNREACHABLE
            failures.isNotEmpty() -> NtfyResyncOutcome.FAILED
            inSlot.isNotEmpty() -> NtfyResyncOutcome.PARTIAL_IN_SLOT
            else -> NtfyResyncOutcome.DONE
        }
    }

    // --- Relais ntfy pour les détecteurs de fumée (Lot 4a/4b, voir SMOKE-DETECTOR.md) ---

    /**
     * Libère un slot en évinçant `hestia_smoke_relay` si l'appareil est déjà saturé — **jamais
     * l'inverse** : un vrai réglage métier (présence, minuteur bouton, coupure sur seuil) a
     * toujours priorité sur le relais, qui n'est qu'un confort ajouté par Hestia pour un besoin
     * qui n'est pas le sien (Lot 4b, retour David 2026-09-01 : « il ne faut jamais que
     * l'utilisateur soit bloqué dans l'usage de sa prise à cause d'un besoin technique pour le
     * détecteur »). À appeler juste avant de créer un **nouveau** script métier sur [ip], à partir
     * de [scripts] déjà lu par l'appelant (pas de second appel réseau). Ne fait rien si le relais
     * est absent ou si l'appareil a encore de la place — jamais d'éviction inutile.
     */
    private suspend fun evictSmokeRelayIfNeeded(ip: String, scripts: List<ScriptEntry>) {
        if (scripts.count { it.enable } < MAX_ENABLED_SCRIPTS_PER_DEVICE) return
        val relay = scripts.firstOrNull { it.name == SmokeRelayScriptGenerator.SCRIPT_NAME } ?: return
        rpcClient.scriptStop(ip, relay.id)
        rpcClient.scriptDelete(ip, relay.id)
        logger.info(DiagnosticLogger.RPC, "Relais détecteur de fumée évincé sur $ip (place nécessaire pour un vrai réglage)")
    }

    /**
     * Recalcule et repousse la couverture du relais ntfy pour tous les détecteurs de fumée connus
     * — script relais déployé de façon **opportuniste** sur jusqu'à [MAX_RELAY_TARGETS] appareils
     * scriptables ayant de la place (jamais un appareil désigné à l'avance, voir
     * `SmokeRelayScriptGenerator`), puis `Webhook.Create` reposé sur chaque détecteur joignable
     * avec la liste actuelle. Best-effort et silencieux : un appareil injoignable ou saturé est
     * simplement ignoré, sans erreur visible côté utilisateur.
     *
     * Mêmes déclencheurs que [resyncNtfyForAllDevices] (activation/sujet ntfy), en plus de l'ajout
     * d'un détecteur — jamais de tâche de fond dédiée. Un détecteur endormi au moment de l'appel
     * sera rattrapé de lui-même à son prochain réveil détecté par le Tableau (voir
     * [smokeWebhookCatchUpIfNeeded]).
     */
    fun resyncSmokeRelay() {
        appScope.launch { resyncSmokeRelayInternal() }
    }

    /**
     * Corrige directement le bandeau de couverture zéro (Lot 4c) quand un relevé ponctuel (ex.
     * [isSmokeRelay] depuis Réglages) trouve un relais bien vivant sans passer par une vraie
     * resynchronisation — un script relais `enable:true` survit à une coupure de courant/réseau
     * et peut donc être retrouvé alors que le dernier résultat connu datait d'avant (retour David,
     * 2026-09-03). Ne sert jamais à faire *apparaître* le bandeau, seulement à le faire
     * disparaître plus tôt qu'attendu.
     */
    fun confirmSmokeRelayCoverage() {
        appPreferences.setSmokeRelayCoverageOk(true)
    }

    /**
     * Vrai si [device] héberge actuellement le script relais — pour le picto de Réglages (Lot 4b).
     * Relu à chaque fois, jamais mémorisé (peut changer à tout moment par éviction ou
     * redistribution) : un seul `Script.List`, valable pour n'importe quel canal d'un même bloc
     * physique (même IP, script partagé).
     */
    suspend fun isSmokeRelay(device: Device): Boolean {
        // Appareils démo : jamais relais (le transport refuse de toute façon leurs adresses).
        if (device.ipAddress.startsWith(DEMO_IP_PREFIX)) return false
        // Appareil devenu protégé : un script orphelin éventuel ne compte plus comme relais (P3).
        if (currentSmokeTargetGate().blockOf(device) != null) return false
        val (_, result) = withIp(device) { ip -> rpcClient.scriptList(ip) }
        return result.getOrNull()?.scripts?.any { it.name == SmokeRelayScriptGenerator.SCRIPT_NAME } == true
    }

    /**
     * Réécrit, au lancement de l'appli, les relais posés avec un code plus ancien que
     * [SmokeRelayScriptGenerator.VERSION] — sans quoi une amélioration du relais (priorité urgente,
     * alarme sans doublon) n'atteindrait jamais un relais déjà en place, tant que l'utilisateur ne
     * touche pas à ntfy. Ne fait rien sans détecteur, ni tant que ntfy n'a jamais été réglé ici ;
     * tant qu'un relais ne répond pas, retenté au lancement suivant. Aucune tâche de fond.
     */
    suspend fun upgradeSmokeRelayIfDue() {
        if (appPreferences.smokeRelayVersion >= SmokeRelayScriptGenerator.VERSION) return
        if (ntfyNeverSetHere()) return
        logger.info(DiagnosticLogger.RPC, "Relais fumée : mise à niveau vers la version ${SmokeRelayScriptGenerator.VERSION}")
        resyncSmokeRelayInternal()
    }

    /**
     * Rattrapage best-effort : appelé par le Tableau dès qu'un détecteur répond en local (donc
     * réveillé, la seule fenêtre où poser un webhook a un sens) — même principe que
     * [ntfyCatchUpIfNeeded], ne fait rien s'il est déjà à jour pour la génération ntfy courante.
     */
    suspend fun smokeWebhookCatchUpIfNeeded(device: Device) {
        if (appPreferences.isSmokeRelaySynced(device.id)) return
        // Ne marque « à jour » que si CE détecteur a réellement été joint (trouvé en revue de code
        // avant publication, 2026-09-03) : sinon un détecteur rendormi entre le relevé du Tableau
        // et cet appel restait marqué synced sans que son webhook n'ait pu être reposé, jusqu'au
        // prochain changement ntfy — qui peut ne jamais arriver pour un utilisateur qui n'y touche
        // plus, le laissant durablement sans relais malgré le rattrapage prévu pour ça.
        if (device.id in resyncSmokeRelayInternal()) appPreferences.markSmokeRelaySynced(device.id)
    }

    /**
     * Une seule resynchronisation du relais à la fois. Plusieurs déclencheurs la lancent chacun de
     * leur côté (réglage ntfy, ajout d'un détecteur, appareil devenu protégé, rattrapage du
     * Tableau) : menées de front, deux passes liraient la même liste de webhooks et en créeraient
     * chacune — un webhook en double, donc une notification en double à la prochaine alarme. En
     * file, chaque passe relit l'état laissé par la précédente et ne trouve plus rien à écrire.
     */
    private val smokeResyncLock = Mutex()

    /** @return les détecteurs dont les webhooks sont, au retour, exactement ceux voulus — pas ceux restés injoignables ou à refaire. */
    private suspend fun resyncSmokeRelayInternal(): Set<Long> = smokeResyncLock.withLock { resyncSmokeRelayLocked() }

    private suspend fun resyncSmokeRelayLocked(): Set<Long> {
        // Jamais de relais à déployer sur des appareils démo, ni de détecteur démo à rebrancher.
        val all = getDevicesOnce().filterNot { it.ipAddress.startsWith(DEMO_IP_PREFIX) }
        val detectors = all.filter { it.type == DeviceType.SMOKE_DETECTOR }
        if (detectors.isEmpty()) return emptySet()
        // ntfy jamais réglé ici (voir ntfyNeverSetHere) : cette installation n'a aucun sujet à
        // relayer. Elle ne pose donc aucun relais, ne réécrit pas ceux qu'une autre installation
        // a posés et ne touche pas aux webhooks des détecteurs — sinon un relais tout neuf, sans
        // sujet, pourrait remplacer dans leurs webhooks celui qui relaie vraiment les alarmes.
        // Détecteurs comptés à jour pour cette génération : tout sera refait au premier réglage.
        if (ntfyNeverSetHere()) {
            logger.info(DiagnosticLogger.RPC, "Relais fumée : ntfy jamais réglé ici, relais et webhooks laissés tels quels")
            return detectors.map { it.id }.toSet()
        }

        val topic = if (appPreferences.ntfyEnabled.value) appPreferences.ntfyTopic.value else null
        val bodies = SmokeRelayScriptGenerator.Bodies(
            alarm = context.getString(R.string.sensor_relay_body_alarm),
            alarmOff = context.getString(R.string.sensor_relay_body_alarm_off),
            alarmTest = context.getString(R.string.sensor_relay_body_alarm_test),
        )
        val names = detectors.mapNotNull { d ->
            d.cloudId?.let { mac -> SmokeRelayScriptGenerator.DeviceName(mac.uppercase(), d.name) }
        }

        // Un candidat par appareil physique (même IP), pas par canal : le moteur de scripts Shelly
        // est partagé par appareil, pas par canal (voir ButtonTimerScriptGenerator).
        val gate = currentSmokeTargetGate()
        val candidates = relayCandidates(all, gate)
        val excluded = all.filter { it.hasScripting }.map { it.ipAddress }.distinct().size - candidates.size
        if (excluded > 0) logger.info(DiagnosticLogger.RPC, "Relais : $excluded candidat(s) protégé(s) exclu(s)")

        val relayTargets = mutableListOf<Pair<String, Int>>()
        val deployed = mutableListOf<RelayDeploy>()
        for (device in candidates) {
            if (relayTargets.size >= MAX_RELAY_TARGETS) break
            val outcome = deploySmokeRelay(device, topic, names, bodies)
            deployed += outcome
            if (outcome is RelayDeploy.Ready) relayTargets += outcome.ip to outcome.scriptId
        }
        // Aucun relais prêt mais un candidat n'a simplement pas répondu : la liste vide ne prouve
        // rien, les webhooks en place sur les détecteurs ne sont pas retirés (voir keepWebhooksUntouched).
        val keepIfNone = keepWebhooksUntouched(deployed)
        // Tous les relais visités viennent d'être réécrits avec le code courant : version notée,
        // sauf si l'un d'eux n'a pas répondu (retenté au lancement suivant).
        if (deployed.none { it is RelayDeploy.Failed }) appPreferences.smokeRelayVersion = SmokeRelayScriptGenerator.VERSION
        // Bandeau de couverture zéro (Lot 4c) : dernier résultat connu, pas recalculé à l'ouverture
        // de l'app — seulement à chaque resynchronisation réelle comme celle-ci.
        //
        // Ne jamais dégrader directement sur `relayTargets.isEmpty()` (bug vécu en direct par
        // David le 2026-09-23 : bandeau rouge affiché en pleine page Réglages alors que le picto
        // du relais était bien vert) — `deploySmokeRelay` fait un `Script.List` PUIS plusieurs
        // appels d'écriture par candidat ; un simple aléa réseau sur l'un d'eux suffit à faire
        // échouer toute la tentative pour ce passage-ci, sans que le relais déjà en place ait
        // réellement disparu. Avant d'afficher le rouge, on retente une simple lecture (même
        // vérification que le picto de Réglages, [isSmokeRelay], bien plus fiable qu'un
        // redéploiement complet) — seulement si elle aussi ne trouve rien, la couverture est
        // vraiment tombée à zéro.
        if (relayTargets.isNotEmpty()) {
            appPreferences.setSmokeRelayCoverageOk(true)
        } else if (candidates.none { isSmokeRelay(it) }) {
            appPreferences.setSmokeRelayCoverageOk(false)
        }

        val reached = mutableSetOf<Long>()
        for (detector in detectors) {
            if (pushSmokeWebhooks(detector, relayTargets, keepIfNone)) reached += detector.id
        }
        return reached
    }

    /**
     * Déploie ou réécrit `hestia_smoke_relay` sur [device] si possible (code complet à chaque
     * fois, sujet, noms et textes compris) — mais **jamais** si l'appareil est déjà saturé (3 scripts actifs, cf.
     * [MAX_ENABLED_SCRIPTS_PER_DEVICE]) sans que ce script y soit déjà : toujours évictable par un vrai
     * réglage métier, jamais l'inverse.
     * @return [RelayDeploy.Ready] si prêt à recevoir des appels, [RelayDeploy.NoRoom] si saturé,
     * [RelayDeploy.Failed] si injoignable ou si une écriture a échoué (à retenter).
     */
    private suspend fun deploySmokeRelay(
        device: Device,
        topic: String?,
        names: List<SmokeRelayScriptGenerator.DeviceName>,
        bodies: SmokeRelayScriptGenerator.Bodies,
    ): RelayDeploy {
        val (ip, listResult) = withIp(device) { i -> rpcClient.scriptList(i) }
        val scripts = listResult.getOrNull()?.scripts ?: return RelayDeploy.Failed
        val existing = scripts.firstOrNull { it.name == SmokeRelayScriptGenerator.SCRIPT_NAME }
        if (existing == null && scripts.count { it.enable } >= MAX_ENABLED_SCRIPTS_PER_DEVICE) return RelayDeploy.NoRoom

        val scriptId = existing?.id ?: run {
            val create = rpcClient.scriptCreate(ip, SmokeRelayScriptGenerator.SCRIPT_NAME)
            // Refus net de l'appareil (plus de place pour un script) : rien à retenter. Sans
            // réponse exploitable, c'est un aléa.
            create.getOrNull()?.id ?: return if (create is RpcResult.RpcError) RelayDeploy.NoRoom else RelayDeploy.Failed
        }

        // Le code enregistré est toujours réécrit en entier, jamais seulement corrigé en mémoire
        // par Script.Eval comme jusqu'au 2026-12-22 : le sujet, les noms et les textes changés par
        // Eval ne survivaient pas à un redémarrage de la prise (coupure de courant), qui repartait
        // sur le code du premier déploiement — ancien sujet, ou aucun sujet et plus aucune alarme
        // relayée. Le relais ne retient rien d'un appel à l'autre : l'arrêter une seconde ne perd
        // rien.
        val code = SmokeRelayScriptGenerator.generate(topic, names, bodies)
        if (existing?.running == true) rpcClient.scriptStop(ip, scriptId)
        val written = rpcClient.scriptPutCode(ip, scriptId, code).errorOrNull() == null
        if (!written && existing == null) return RelayDeploy.Failed
        rpcClient.scriptSetConfig(ip, scriptId, enable = true)
        // Écriture ratée sur un relais déjà en place : il est relancé sur son ancien code, qui
        // vaut mieux que plus de relais du tout, et le passage est compté à refaire.
        val started = rpcClient.scriptStart(ip, scriptId).errorOrNull() == null
        if (!written) {
            logger.warn(DiagnosticLogger.RPC, "Relais fumée @ $ip : code non réécrit, ancien relais ${if (started) "relancé" else "resté arrêté"} — à refaire")
            return RelayDeploy.Failed
        }
        if (!started) return RelayDeploy.Failed
        return RelayDeploy.Ready(ip, scriptId)
    }

    /**
     * Met les 3 webhooks natifs (un par événement) de [detector] en accord avec [relayTargets].
     * Ne fait rien si le détecteur est injoignable ou sans MAC en cache ([Device.cloudId], voir
     * [getLocalSensorStatus]) : réessaiera à son prochain réveil.
     *
     * Jusqu'au 2026-12-22, les anciens webhooks étaient supprimés puis les nouveaux créés sans
     * lire la réponse, et le détecteur compté « joint » quoi qu'il arrive. Un détecteur sur pile
     * ne reste éveillé que quelques secondes : rendormi entre les deux, il se retrouvait sans
     * aucun webhook, marqué à jour, et une alarme n'était plus relayée vers ntfy sans aucun
     * signal. Désormais rien n'est retiré avant que son remplaçant soit en place
     * ([planWebhookSync]), et tout échec laisse le détecteur « à refaire ».
     *
     * [keepIfNone] : aucun relais n'est prêt à cet instant, mais un candidat n'a simplement pas
     * répondu — les webhooks en place ne sont alors pas retirés sur la foi de cette liste vide.
     *
     * @return vrai seulement si les webhooks du détecteur sont, au retour, exactement ceux voulus.
     */
    private suspend fun pushSmokeWebhooks(
        detector: Device,
        relayTargets: List<Pair<String, Int>>,
        keepIfNone: Boolean,
    ): Boolean {
        val mac = detector.cloudId?.uppercase() ?: return false
        val (ip, listResult) = withIp(detector) { i -> rpcClient.webhookList(i) }
        val existing = listResult.getOrNull()?.hooks ?: return false
        // Même lecture réutilisée pour les marques « à revoir » : aucun appel réseau de plus.
        val cutoffTargets = existing.firstOrNull { it.name == SMOKE_CUTOFF_WEBHOOK_NAME }
            ?.urls.orEmpty().mapNotNull(::parseCutoffTargetUrl)
        updateReviewMark(detector, SmokeCutoffState.Configured(cutoffTargets))
        if (relayTargets.isEmpty() && keepIfNone) {
            logger.warn(DiagnosticLogger.RPC, "Détecteur $ip : aucun relais joignable à l'instant, webhooks laissés en place — à refaire")
            return false
        }
        val plan = planWebhookSync(existing, SMOKE_WEBHOOK_NAME, SMOKE_WEBHOOK_EVENTS) { event ->
            relayTargets.map { (relayIp, scriptId) -> relayHookUrl(relayIp, scriptId, event, mac) }
        }
        if (applyWebhookPlan(ip, SMOKE_WEBHOOK_NAME, plan) !is RpcResult.Success) {
            logger.warn(DiagnosticLogger.RPC, "Détecteur $ip : webhooks du relais non posés en entier (rendormi ?) — à refaire au prochain réveil")
            return false
        }
        return true
    }

    /**
     * Mène [plan] sur le détecteur à [ip], dans l'ordre du contrat : toutes les créations, chacune
     * vérifiée, puis seulement les suppressions, chacune vérifiée. S'arrête à la première erreur
     * et la renvoie : l'appelant ne marque alors rien comme fait, et les anciens webhooks restent
     * en service.
     */
    private suspend fun applyWebhookPlan(ip: String, name: String, plan: WebhookSyncPlan): RpcResult<Unit> {
        if (plan.isNoOp) return RpcResult.Success(Unit)
        for (hook in plan.create) {
            rpcClient.webhookCreate(ip, cid = 0, event = hook.event, name = name, urls = hook.urls)
                .errorOrNull()?.let { return it }
        }
        for (id in plan.deleteIds) {
            rpcClient.webhookDelete(ip, id).errorOrNull()?.let { return it }
        }
        logger.info(DiagnosticLogger.RPC, "Webhooks $name sur $ip : ${plan.create.size} créé(s), ${plan.deleteIds.size} retiré(s)")
        return RpcResult.Success(Unit)
    }

    // --- Coupure de prise en cas d'alarme (Lot 5, voir SMOKE-DETECTOR.md) ---

    /** Une cible de coupure : adresse IP + canal (`switchId`) d'une prise à éteindre. */
    data class SmokeCutoffTarget(val ip: String, val switchId: Int)

    /**
     * État de la config de coupure d'un détecteur : [Unknown] = jamais lue avec succès (détecteur
     * endormi la plupart du temps, à distinguer d'une vraie liste vide — sinon l'écran affiche
     * « désactivé » alors qu'on n'en sait simplement rien, retour David 2026-09-03 : « ça laisse
     * penser que la config n'est pas passée »). [Configured] = lue avec succès, éventuellement vide.
     */
    sealed interface SmokeCutoffState {
        data object Unknown : SmokeCutoffState
        data class Configured(val targets: List<SmokeCutoffTarget>) : SmokeCutoffState
    }

    /**
     * État de coupure actuellement configuré sur [detector] — relu directement depuis ses
     * webhooks natifs (`Webhook.List`), **jamais stocké côté Hestia** (principe du projet : aucune
     * configuration d'appareil en propre). [SmokeCutoffState.Unknown] si injoignable à cet instant
     * (détecteur endormi) : pas d'appel réseau visible tant qu'on ne l'a pas réveillé, très
     * différent de « coupure désactivée ». Un seul hook suffit à connaître la liste actuelle : tous
     * les événements câblés partagent exactement les mêmes URLs (voir [setSmokeCutoffTargets]).
     */
    suspend fun getSmokeCutoffState(detector: Device): SmokeCutoffState {
        val (_, result) = withIp(detector) { ip -> rpcClient.webhookList(ip) }
        val hooks = result.getOrNull()?.hooks ?: return SmokeCutoffState.Unknown
        val targets = hooks.filter { it.name == SMOKE_CUTOFF_WEBHOOK_NAME }
            .firstOrNull()?.urls.orEmpty().mapNotNull(::parseCutoffTargetUrl)
        return SmokeCutoffState.Configured(targets).also { updateReviewMark(detector, it) }
    }

    /** Pose ou lève la marque « à revoir » de [detector] d'après une lecture réelle de sa coupure. */
    private suspend fun updateReviewMark(detector: Device, state: SmokeCutoffState) {
        // Porte construite d'abord (suspend), puis lecture et écriture de l'ensemble sans suspension.
        val gate = currentSmokeTargetGate()
        val current = appPreferences.smokeCutoffToReview.value
        val updated = reviewMarksAfterRead(current, detector.id, state, gate)
        if (updated == current) return
        appPreferences.setSmokeCutoffToReview(updated)
        logger.info(DiagnosticLogger.RPC, "Coupure à revoir : détecteur ${detector.id} ${if (detector.id in updated) "on" else "off"}")
    }

    /**
     * Un appareil vient de devenir protégé (mot de passe, premier certificat) : toutes les coupures
     * peuvent viser une cible désormais interdite. On marque chaque détecteur « à revoir » (levée à
     * sa prochaine vraie lecture), on oublie les « relais à jour » pour reposer les webhooks à son
     * prochain réveil, et on relance la resynchronisation du relais.
     */
    private suspend fun markDetectorsForReview(reason: String) {
        val ids = getDevicesOnce()
            .filter { it.type == DeviceType.SMOKE_DETECTOR && !it.ipAddress.startsWith(DEMO_IP_PREFIX) }
            .map { it.id }
        if (ids.isEmpty()) return
        appPreferences.setSmokeCutoffToReview(appPreferences.smokeCutoffToReview.value + ids)
        appPreferences.clearSmokeRelaySynced()
        resyncSmokeRelay()
        logger.info(DiagnosticLogger.RPC, "Détecteurs à revoir ($reason)")
    }

    /**
     * Remplace la configuration de coupure sur [detector] par exactement [targets] : le nouveau
     * webhook est créé **avant** de retirer l'ancien (voir [planWebhookSync]), rien n'est écrit si
     * la liste est déjà la bonne. Le webhook natif appelle directement `Switch.Set` sur
     * chaque prise visée, en GET (comme l'exemple officiel Shelly) — **autonome, sans app ni
     * script**, contrairement au relais ntfy du Lot 4 qui n'avait pas cette option.
     */
    suspend fun setSmokeCutoffTargets(detector: Device, requested: List<SmokeCutoffTarget>): RpcResult<Int> {
        // Défense en profondeur : une cible devenue protégée n'est jamais réécrite dans un webhook.
        val (targets, dropped) = allowedCutoffTargets(requested, currentSmokeTargetGate())
        if (dropped.isNotEmpty()) {
            logger.info(DiagnosticLogger.RPC, "Coupure : ${dropped.size} cible(s) protégée(s) retirée(s) pour ${detector.ipAddress}")
        }
        val (ip, listResult) = withIp(detector) { i -> rpcClient.webhookList(i) }
        listResult.errorOrNull()?.let { return it }
        val existing = listResult.getOrNull()?.hooks.orEmpty()
        // Création avant suppression (2026-12-22) : jusque-là l'ancien webhook était retiré
        // d'abord — si le détecteur se rendormait juste après, il n'y avait plus de coupure du
        // tout à la prochaine alarme. Les deux écritures restent vérifiées (2026-09-03) : une
        // prise décochée ne peut pas rester coupée « en douce », l'erreur remonte à l'écran et la
        // demande est à refaire.
        val urls = targets.map(::cutoffTargetUrl)
        val plan = planWebhookSync(existing, SMOKE_CUTOFF_WEBHOOK_NAME, SMOKE_CUTOFF_EVENTS) { urls }
        applyWebhookPlan(ip, SMOKE_CUTOFF_WEBHOOK_NAME, plan).errorOrNull()?.let { return it }
        return RpcResult.Success(dropped.size)
    }

    // --- Mode démo (captures d'écran, build debug uniquement) ---

    suspend fun hasDemoDevices(): Boolean = deviceDao.countDemoDevices() > 0

    /**
     * Une dizaine d'appareils fictifs (retour David, 2026-09-21 — captures F-Droid) couvrant les
     * cas visuels principaux : prise seule dans chaque état, bloc multi-canaux, détecteur de fumée
     * dans ses 3 états. Noms toujours en anglais, indépendamment de la langue système du téléphone
     * (voir [kapoue.hestia.ui.AppShellViewModel.demoModeActive] et `HestiaApp`, qui force la
     * locale anglaise pendant tout le mode démo) — jamais un mélange de langues sur une capture.
     * Masque aussi les vrais appareils tant qu'il y en a au moins un (voir [observeDevices]).
     */
    suspend fun addDemoDevices() {
        if (deviceDao.countDemoDevices() > 0) return
        var position = deviceDao.maxPosition() + 1

        // Prises seules — un scénario visuel distinct chacune, voir demoStatus/demoPlannings.
        val solo = listOf(
            Triple("Scooter Charger", "203.0.113.1", DeviceType.PLUG), // active
            Triple("Living Room Lamp", "203.0.113.2", DeviceType.LAMP), // idle
            Triple("Space Heater", "203.0.113.3", DeviceType.PLUG), // timed
            Triple("Garden Plug", "203.0.113.4", DeviceType.PLUG), // offline
            Triple("Office Plug", "203.0.113.5", DeviceType.PLUG), // schedule in progress
            Triple("Entrance Light", "203.0.113.6", DeviceType.PLUG), // presence in progress
        )
        for ((name, ip, type) in solo) {
            deviceDao.insert(
                Device(
                    name = name, deviceName = name, ipAddress = ip, switchId = 0, type = type, model = "Demo",
                    supportsSwitch = true, hasScripting = true, hasPowerMetering = true, position = position,
                    // Bandeau « Maj dispo » du Tableau : réplique en base ce que checkFirmwareUpdate
                    // simule déjà pour ce même appareil démo, pour le prévisualiser sans attendre un
                    // vrai passage de la vérification automatique (retour David, 2026-09-23).
                    firmwareUpdateAvailable = ip == "203.0.113.2",
                ),
            )
            position++
        }

        // Variateur démo (fork, 2026-10-07) — voir LightRepository/demoLightStatus. Le « Living
        // Room Lamp » ci-dessus reste une prise : il sert aux captures F-Droid de l'amont.
        deviceDao.insert(
            Device(
                name = "Bedroom Dimmer", deviceName = "Bedroom Dimmer", ipAddress = "203.0.113.7", switchId = 0,
                type = DeviceType.LAMP, model = "Demo", supportsSwitch = false, isLight = true,
                hasScripting = true, hasPowerMetering = true, position = position,
            ),
        )
        position++

        // Variateur multi-light démo (contrôleur RGBW en mode light, 4 canaux) : montre la ligne de
        // cercles du Tableau sans matériel — états variés, voir LightRepository/demoLightStatus.
        val kitchenIp = "203.0.113.11"
        listOf("Island", "Table", "Counter", "Cabinet").forEachIndexed { lightId, name ->
            deviceDao.insert(
                Device(
                    name = name, deviceName = "Kitchen Lights", ipAddress = kitchenIp, switchId = lightId,
                    type = DeviceType.LAMP, model = "Demo", supportsSwitch = false, isLight = true,
                    hasScripting = true, hasPowerMetering = true, position = position,
                ),
            )
            position++
        }

        // Volets démo (S1, 2026-10-07) — voir CoverRepository/demoCoverStatus : « .12 » calibré à
        // 60 %, « .13 » non calibré (ouvrir/fermer seulement).
        listOf("Living Room Shutter" to "203.0.113.12", "Bedroom Shutter" to "203.0.113.13").forEach { (name, ip) ->
            deviceDao.insert(
                Device(
                    name = name, deviceName = name, ipAddress = ip, switchId = 0,
                    type = DeviceType.SHUTTER, model = "Demo", supportsSwitch = false, isCover = true,
                    hasScripting = true, hasPowerMetering = true, position = position,
                ),
            )
            position++
        }

        // Bloc multi-canaux (façon vraie multiprise) — mix d'états sur les 4 canaux, voir
        // demoStripStatus.
        val stripIp = "203.0.113.10"
        listOf("Fridge", "TV", "Console", "Router").forEachIndexed { switchId, name ->
            deviceDao.insert(
                Device(
                    name = name, deviceName = "Kitchen Strip", ipAddress = stripIp, switchId = switchId,
                    type = DeviceType.PLUG, model = "Demo",
                    supportsSwitch = true, hasScripting = true, hasPowerMetering = true, position = position,
                ),
            )
            position++
        }

        // Détecteurs de fumée — les 3 états possibles, voir demoSensorStatus.
        val detectors = listOf(
            "Kitchen Smoke Detector" to "203.0.113.20", // normal
            "Garage Smoke Detector" to "203.0.113.21", // alarme
            "Hallway Smoke Detector" to "203.0.113.22", // batterie faible
        )
        for ((name, ip) in detectors) {
            deviceDao.insert(
                Device(
                    name = name, deviceName = name, ipAddress = ip, switchId = 0, type = DeviceType.SMOKE_DETECTOR,
                    model = "Demo", supportsSwitch = false, hasScripting = false, hasPowerMetering = false, position = position,
                ),
            )
            position++
        }
    }

    suspend fun removeDemoDevices() = deviceDao.deleteDemoDevices()

    /** État injecté d'un appareil démo (varié pour de belles captures), sans aucun réseau. */
    private fun demoStatus(device: Device): RpcResult<SwitchStatusResult> {
        return when (device.ipAddress.substringAfterLast('.').toIntOrNull()) {
            2 -> RpcResult.Success(SwitchStatusResult(id = device.switchId, output = false)) // Repos
            3 -> RpcResult.Success(                                                          // Minuté
                SwitchStatusResult(
                    id = device.switchId, output = true,
                    timerStartedAt = System.currentTimeMillis() / 1000.0,
                    timerDuration = 5400.0,
                ),
            )
            4 -> RpcResult.Failure(RpcFailure.UNREACHABLE)                                   // Hors ligne
            10 -> demoStripStatus(device.switchId)                                           // Bloc multi-canaux
            // 1 (actif), 5 (planning en cours) et 6 (présence en cours) partagent le même statut
            // switch — c'est getPlannings qui distingue planning/présence sur ces deux derniers.
            else -> RpcResult.Success(
                SwitchStatusResult(id = device.switchId, output = true, apower = 479.3),
            )
        }
    }

    /** Un état différent par canal du bloc démo, pour illustrer le mélange typique d'une vraie multiprise. */
    private fun demoStripStatus(switchId: Int): RpcResult<SwitchStatusResult> = when (switchId) {
        0 -> RpcResult.Success(SwitchStatusResult(id = 0, output = true, apower = 62.0)) // Fridge : toujours actif
        1 -> RpcResult.Success(SwitchStatusResult(id = 1, output = false)) // TV : éteinte
        2 -> RpcResult.Success(                                            // Console : minutée
            SwitchStatusResult(
                id = 2, output = true, apower = 210.0,
                timerStartedAt = System.currentTimeMillis() / 1000.0,
                timerDuration = 3600.0,
            ),
        )
        else -> RpcResult.Success(SwitchStatusResult(id = 3, output = true, apower = 8.5)) // Router : actif en continu
    }

    /**
     * Planning/présence factices pour les prises démo .5/.6 — fenêtre toujours calée sur
     * « maintenant » (±1 h, tous les jours) plutôt qu'un horaire fixe : reste « en cours » quelle
     * que soit l'heure à laquelle le mode démo est activé, jamais une capture qui tombe à plat en
     * dehors d'une fenêtre figée.
     */
    private fun demoPlannings(device: Device): List<Planning> {
        val suffix = device.ipAddress.substringAfterLast('.').toIntOrNull()
        if (suffix != 5 && suffix != 6 && suffix != 7) return emptyList()
        val start = LocalTime.now().minusHours(1)
        val end = LocalTime.now().plusHours(1)
        val everyDay = (0..6).toSet()
        val marginMinutes = if (suffix == 6) 30 else null // présence = marge non nulle, voir Planning.isPresence
        return listOf(Planning(start.hour, start.minute, end.hour, end.minute, everyDay, marginMinutes = marginMinutes))
    }

    /** Les 3 états visuels d'un détecteur de fumée démo — voir SmokeDetectorTile. */
    private fun demoSensorStatus(device: Device): RpcResult<SensorReadingResult> {
        val now = System.currentTimeMillis() / 1000
        return when (device.ipAddress.substringAfterLast('.').toIntOrNull()) {
            21 -> RpcResult.Success( // Alarme
                SensorReadingResult(alarm = true, mute = false, batteryPercent = 91, batteryError = false, temperatureC = 46.0, updatedAtEpochSec = now),
            )
            22 -> RpcResult.Success( // Batterie faible
                SensorReadingResult(alarm = false, mute = false, batteryPercent = 11, batteryError = false, temperatureC = 21.0, updatedAtEpochSec = now),
            )
            else -> RpcResult.Success( // Normal
                SensorReadingResult(alarm = false, mute = false, batteryPercent = 87, batteryError = false, temperatureC = 21.0, updatedAtEpochSec = now),
            )
        }
    }

    internal companion object {
        const val DEMO_IP_PREFIX = "203.0.113." // RFC 5737 TEST-NET-3, jamais routable
        // Chaque planning = 2 programmes cron ; la prise en tient ~20, on plafonne à 10 plannings.
        const val MAX_PLANNINGS = 10

        /** Retard au-delà duquel une reprise de créneau passé est considérée comme manquée. */
        const val SKIP_OVERDUE_MINUTES = 5L
        const val DEFAULT_BUTTON_TIMER_SEC = 1800
        /** Grâce avant surveillance en mode « sans limite de durée » (voir [ChargeScriptGenerator]). */
        const val UNLIMITED_CHARGE_GRACE_SEC = 15 * 60
        /** LED d'état : intensité et fenêtre nocturne quand allumée (voir [getLedState]). */
        const val LED_NIGHT_BRIGHTNESS = 30
        val LED_NIGHT_WINDOW = listOf("22:00", "08:00")
        /** LED éteinte en permanence : même mécanisme `night_mode`, fenêtre couvrant toute la journée. */
        val LED_ALWAYS_WINDOW = listOf("00:00", "23:59")

        // --- Relais ntfy des détecteurs de fumée (Lot 4a, voir SMOKE-DETECTOR.md) ---
        val SMOKE_WEBHOOK_EVENTS = listOf("smoke.alarm", "smoke.alarm_off", "smoke.alarm_test")
        const val SMOKE_WEBHOOK_NAME = "hestia_smoke_relay"
        /** Limite dure du firmware Shelly (RPC `-108` au-delà), voir `ButtonTimerScriptGenerator`. */
        const val MAX_ENABLED_SCRIPTS_PER_DEVICE = 3
        /** Limite du firmware sur le nombre d'URLs d'un même webhook natif (`Webhook.Create`). */
        const val MAX_RELAY_TARGETS = 5

        // --- Coupure de prise en cas d'alarme (Lot 5, voir SMOKE-DETECTOR.md) ---
        const val SMOKE_CUTOFF_WEBHOOK_NAME = "hestia_smoke_cutoff"

        /**
         * Alarme réelle uniquement — `smoke.alarm_test` retiré le 2026-09-03 après validation en
         * conditions réelles (coupure confirmée dans la seconde suivant un appui long) : le garder
         * aurait coupé une vraie prise à chaque test mensuel de routine du détecteur.
         */
        val SMOKE_CUTOFF_EVENTS = listOf("smoke.alarm")
    }
}
