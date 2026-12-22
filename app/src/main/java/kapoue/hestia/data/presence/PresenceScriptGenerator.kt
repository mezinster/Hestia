package kapoue.hestia.data.presence

import kapoue.hestia.data.notifications.NtfyScriptSupport
import kapoue.hestia.domain.model.PresenceWindow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Génère (et relit) le script JavaScript de simulation de présence poussé sur l'appareil Shelly.
 * Structure de base **validée sur Plug M Gen3** (Timer.set, Date, Math.random, Shelly.call).
 *
 * **Un seul script par appareil physique** (2026-08-18, script « superviseur », même refonte que
 * le minuteur bouton et la coupure sur seuil) : le moteur de scripts Shelly n'autorise que 3
 * scripts activés simultanément par appareil — un script par canal aurait saturé cette limite dès
 * qu'un bloc multi-canaux avait la présence configurée sur plusieurs canaux en même temps que le
 * bouton et/ou le seuil. Un seul script surveille désormais tous les canaux configurés à la fois,
 * chacun avec ses propres plages et son propre état.
 *
 * Ajouter/retirer un canal sur un script déjà **en cours d'exécution** passe exclusivement par
 * [evalUpsertChannel]/[evalRemoveChannel] via `Script.Eval` (voir `DeviceRepository`) — jamais par
 * [generateSupervisor], qui redéploierait tout le script et réinitialiserait la mémoire de tous
 * les canaux déjà suivis (bug de conception vécu et corrigé sur le bouton et le seuil avant
 * d'attaquer ce lot, voir BACKLOG.md). [generateSupervisor] ne sert donc qu'au tout premier
 * déploiement (aucun script existant, ou existant mais arrêté).
 */
object PresenceScriptGenerator {

    /** Un seul nom, fixe : un seul script de ce type par appareil physique. */
    const val SCRIPT_NAME = "hestia_presence"

    private const val SUPERVISOR_MARKER = "// hestia_presence_supervisor:"

    /**
     * Nom **hérité** (avant le 2026-08-18), un par canal — reconnu uniquement pour migrer une
     * configuration existante vers le script partagé, jamais recréé. Voir [DeviceRepository.
     * loadOrMigratePresenceScript].
     */
    fun legacyScriptName(switchId: Int): String = "hestia_presence_$switchId"

    private const val LEGACY_MARKER = "// hestia_windows:"

    /**
     * Config d'un canal suivi par le superviseur. [windows] : ses plages, chacune avec ses propres
     * jours (2026-08-18, fusion Planning/Présence — `Date.getDay()` en JS suit déjà la même
     * convention que [PresenceWindow.days], 0 = dimanche … 6 = samedi, aucune conversion). [name]
     * sert uniquement au titre des notifications ntfy de ce canal.
     */
    data class ChannelConfig(
        val switchId: Int,
        val name: String,
        val windows: List<PresenceWindow>,
        /** Faux = pas de notif de début/fin de plage (`np: false`) ; la bascule a lieu quand même. */
        val notify: Boolean = true,
    )

    /** Littéral JS des plages d'un canal : `[[début,fin,marge,[jours]],…]`. */
    private fun windowsLiteral(windows: List<PresenceWindow>): String =
        windows.joinToString(",", "[", "]") {
            "[${it.startMinutes},${it.endMinutes},${it.marginMinutes},[${it.days.sorted().joinToString(",")}]]"
        }

    /** Littéral JS d'un canal, partagé entre [generateSupervisor] et [evalUpsertChannel]. */
    private fun channelLiteral(c: ChannelConfig): String =
        "{ switchId: ${c.switchId}, name: \"${NtfyScriptSupport.jsString(c.name)}\", windows: ${windowsLiteral(c.windows)}${if (c.notify) "" else ", np: false"} }"

    /**
     * Littéral JS d'un état de suivi vierge, partagé entre [generateSupervisor] et
     * [evalUpsertChannel]. `stoodDownUntil` : instant (secondes Unix) jusqu'auquel ce canal reste
     * passif malgré ses plages — voir [evalStopToday]. `day` : jour **local** des horaires tirés au
     * sort (voir [LOCAL_DAY_JS]).
     */
    private const val FRESH_STATE = "{ day: null, on: [], off: [], stoodDownUntil: null }"

    /**
     * Expression JS du jour **local** de `d` (une `Date`), sous la forme AAAAMMJJ. Jusqu'au
     * 2026-12-22 le jour était `Math.floor(unixtime / 86400)`, un jour **UTC** : il changeait en
     * pleine nuit (1 h en France l'hiver, 4 h à UTC+4…) alors que les heures des plages sont
     * locales. Les horaires tirés au sort étaient donc retirés au milieu d'une plage de nuit, et
     * une coupure « pour aujourd'hui » prenait fin à cette heure-là. `Date` donne bien l'heure
     * locale de l'appareil : le script s'en sert déjà pour `getHours()` et `getDay()`.
     */
    const val LOCAL_DAY_JS = "(d.getFullYear() * 10000 + (d.getMonth() + 1) * 100 + d.getDate())"

    /**
     * Expression JS, autonome (elle n'appelle aucune fonction du script, pour marcher aussi par
     * `Script.Eval` sur un script déployé par une version plus ancienne) : instant Unix jusqu'auquel
     * une coupure « pour aujourd'hui » tient. C'est le minuit local qui vient, **ou plus tard si
     * une plage du jour passe minuit** : la fin réelle de cette plage, le lendemain. Coupée à 21 h,
     * une présence 22:00 → 01:30 ne doit pas reprendre à minuit pour une heure et demie.
     *
     * [windowsExpr] : plages `[début, fin, marge, [jours]]` en minutes ; [offExpr] : fins tirées au
     * sort pour la journée, ou `null` (fin nominale). Attend une variable `sys` (état `sys` de
     * l'appareil, `unixtime` renseigné) dans la portée. Même forme que l'expression d'upstream
     * 3.0.0, vérifiée par son auteur sur une vraie prise : ce code tourne sur l'appareil et ne
     * peut pas être essayé ici.
     */
    fun standDownEndJs(windowsExpr: String, offExpr: String): String = """
        (function (ws, offs, u) {
          let d = new Date(u * 1000);
          let midnight = u - (d.getHours() * 3600 + d.getMinutes() * 60 + d.getSeconds());
          let until = midnight + 86400;
          let today = d.getDay();
          for (let j = 0; j < ws.length; j++) {
            let w = ws[j];
            if (w[0] <= w[1] || w[3].indexOf(today) < 0) continue;
            let off = (offs && offs[j] !== undefined && offs[j] !== null) ? offs[j] : w[1];
            let end = midnight + 86400 + off * 60;
            if (end > until) until = end;
          }
          return until;
        })($windowsExpr, $offExpr, sys.unixtime)
    """.trimIndent().replace("\n", " ")

    /**
     * Premier déploiement du script partagé (aucun script existant, ou existant mais arrêté) —
     * [configs] contient en pratique un seul canal (celui qu'on vient de configurer). [ntfyTopic]
     * non nul = notifie via ntfy à chaque bascule ([ntfyStartBody]/[ntfyEndBody] = textes début/
     * fin, génériques : plusieurs plages possibles par canal, le script ne sait pas laquelle a
     * déclenché au moment de basculer — seul le titre, le nom du canal, varie, résolu à
     * l'exécution comme pour le minuteur bouton et le seuil).
     *
     * Un créneau de nuit (qui passe minuit) est actif soit le soir d'un jour autorisé, soit le
     * matin qui suit un jour autorisé (même logique que [kapoue.hestia.domain.model.Planning.
     * isActiveNow], traduite en JS) — l'heure de bascule du matin réutilise le tirage aléatoire du
     * jour courant (le script ne garde qu'un seul jour de tirages à la fois par canal).
     */
    fun generateSupervisor(
        configs: List<ChannelConfig>,
        ntfyTopic: String? = null,
        ntfyStartBody: String = "",
        ntfyEndBody: String = "",
        /** État vivant à reprendre tel quel (JSON de `STATE`, lu via [evalReadFull]) — pour le
         * réalignement de la flash après une mutation `Eval` (2026-08-22, voir `DeviceRepository.
         * realignPresenceFlash`) : le script redémarre avec exactement la mémoire qu'il avait.
         * Null = premier déploiement, état vierge par canal. */
        initialStateJson: String? = null,
    ): String {
        val marker = configs.joinToString(",", "[", "]") { "[${it.switchId},${windowsLiteral(it.windows)}]" }
        val cfgArray = configs.joinToString(",\n          ", "[\n          ", "\n        ]") { channelLiteral(it) }
        val notifyStart = NtfyScriptSupport.callDynamicTitle(ntfyTopic, "name", ntfyStartBody)
        val notifyEnd = NtfyScriptSupport.callDynamicTitle(ntfyTopic, "name", ntfyEndBody)
        val stateInit = if (initialStateJson != null) {
            "let STATE = $initialStateJson;"
        } else {
            "let STATE = [];\n        for (let i = 0; i < CFG.length; i++) {\n          STATE.push($FRESH_STATE);\n        }"
        }
        return """
        // Généré par Hestia — simulation de présence (plusieurs canaux)
        $SUPERVISOR_MARKER$marker
        let CFG = $cfgArray;
        $stateInit

        function rnd(m) { return Math.floor(Math.random() * (2 * m + 1)) - m; }

        function planDay(state, windows, day) {
          state.day = day;
          state.on = [];
          state.off = [];
          for (let j = 0; j < windows.length; j++) {
            state.on.push(windows[j][0] + rnd(windows[j][2]));
            state.off.push(windows[j][1] + rnd(windows[j][2]));
          }
        }
        function notifyStart(name) { $notifyStart }
        function notifyEnd(name) { $notifyEnd }

        Timer.set(60000, true, function () {
          let sys = Shelly.getComponentStatus("sys");
          if (!sys || !sys.unixtime) return;
          let d = new Date(sys.unixtime * 1000);
          let now = d.getHours() * 60 + d.getMinutes();
          let today = d.getDay();
          let yesterday = (today + 6) % 7;
          let day = $LOCAL_DAY_JS;
          for (let i = 0; i < CFG.length; i++) {
            let cfg = CFG[i];
            let s = STATE[i];
            if (s.day !== day) planDay(s, cfg.windows, day);
            // Coupé « pour aujourd'hui » (voir evalStopToday) : totalement passif sur ce canal
            // jusqu'à l'instant noté, ni allumage ni extinction — sans ce garde, le prochain passage
            // continuait d'éteindre le canal dès qu'il repassait à ON par un autre moyen (bug
            // trouvé en direct le 2026-08-24 : un minuteur bouton débloqué par la coupure du jour
            // s'allumait, puis se faisait immédiatement recouper par ce tick).
            if (s.stoodDownUntil && sys.unixtime < s.stoodDownUntil) continue;
            let st = Shelly.getComponentStatus("switch", cfg.switchId);
            if (!st) continue;
            let inWin = false;
            for (let j = 0; j < cfg.windows.length; j++) {
              let w = cfg.windows[j];
              let onAt = s.on[j];
              let offAt = s.off[j];
              let over = w[0] > w[1];
              let days = w[3];
              let appliesToday = days.indexOf(today) >= 0;
              let appliesYesterday = days.indexOf(yesterday) >= 0;
              let match = over
                ? ((appliesToday && now >= onAt) || (appliesYesterday && now < offAt))
                : (appliesToday && now >= onAt && now < offAt);
              if (match) { inWin = true; break; }
            }
            if (inWin && !st.output) { Shelly.call("Switch.Set", { id: cfg.switchId, on: true }); if (cfg.np !== false) notifyStart(cfg.name); }
            if (!inWin && st.output) { Shelly.call("Switch.Set", { id: cfg.switchId, on: false }); if (cfg.np !== false) notifyEnd(cfg.name); }
          }
        });
        """.trimIndent()
    }

    /**
     * Code `Script.Eval` pour ajouter [config], ou le remplacer s'il existe déjà (nouvelles plages
     * pour un canal déjà suivi — repart avec un état de suivi vierge, ce qui est le comportement
     * voulu). Reconstruit `CFG`/`STATE` par un tableau tampon (`for`+`push`), jamais `.splice()`.
     */
    fun evalUpsertChannel(config: ChannelConfig): String = """
        (function () {
          let kept = [];
          let keptState = [];
          for (let i = 0; i < CFG.length; i++) {
            if (CFG[i].switchId !== ${config.switchId}) { kept.push(CFG[i]); keptState.push(STATE[i]); }
          }
          kept.push(${channelLiteral(config)});
          keptState.push($FRESH_STATE);
          CFG = kept;
          STATE = keptState;
        })();
    """.trimIndent()

    /** Code `Script.Eval` pour retirer le canal [switchId] du suivi ; ne fait rien s'il est absent. */
    fun evalRemoveChannel(switchId: Int): String = """
        (function () {
          let kept = [];
          let keptState = [];
          for (let i = 0; i < CFG.length; i++) {
            if (CFG[i].switchId !== $switchId) { kept.push(CFG[i]); keptState.push(STATE[i]); }
          }
          CFG = kept;
          STATE = keptState;
        })();
    """.trimIndent()

    /**
     * Code `Script.Eval` pour couper le canal [switchId] **pour aujourd'hui seulement**, sans
     * toucher à la configuration permanente ([CFG], jamais modifiée ici) — demande de David,
     * 2026-08-22 : l'arrêt complet ([evalRemoveChannel]) retirait le canal pour tous les jours
     * programmés, trop radical pour « je rentre chez moi, j'éteins pour aujourd'hui ».
     *
     * Note dans `STATE[i].stoodDownUntil` la fin de la coupure ([standDownEndJs]) : le tick de
     * [generateSupervisor] devient alors totalement passif sur ce canal jusque-là (ni allumage, ni
     * extinction), plutôt que
     * de simplement raccourcir la fenêtre en cours comme avant le 2026-08-24. Nécessaire depuis le
     * couplage bouton/présence (voir `ButtonTimerScriptGenerator.evalSetBlockedOffToday`) : un
     * minuteur bouton débloqué par cette coupure peut désormais rallumer le canal plus tard dans
     * la journée — sans passivité totale, ce tick l'aurait aussitôt recoupé (fenêtre déjà
     * considérée terminée), avant même que le minuteur bouton n'ait eu la moindre chance de tenir
     * sa durée. Passé cet instant la coupure n'a plus d'effet — rien à nettoyer explicitement.
     *
     * `stoodDownDay` (jour UTC, seul repère compris par un script déployé avant le 2026-12-22) est
     * encore écrit : l'appelant réécrit le script juste après, mais si cette réécriture échoue,
     * l'ancien script garde ainsi son comportement d'avant plutôt que d'ignorer la coupure.
     */
    fun evalStopToday(switchId: Int): String = """
        (function () {
          for (let i = 0; i < CFG.length; i++) {
            if (CFG[i].switchId !== $switchId) continue;
            let sys = Shelly.getComponentStatus("sys");
            if (!sys || !sys.unixtime) return "false";
            STATE[i].stoodDownUntil = ${standDownEndJs("CFG[i].windows", "STATE[i].off")};
            STATE[i].stoodDownDay = Math.floor(sys.unixtime / 86400);
            Shelly.call("Switch.Set", { id: $switchId, on: false });
            return "true";
          }
          return "false";
        })();
    """.trimIndent()

    /** Code `Script.Eval` pour lire les plages actuellement suivies de tous les canaux. */
    fun evalReadConfig(): String = """
        (function () {
          let r = [];
          for (let i = 0; i < CFG.length; i++) {
            r.push([CFG[i].switchId, CFG[i].windows]);
          }
          return JSON.stringify(r);
        })();
    """.trimIndent()

    /** Code `Script.Eval` pour lire le snapshot vivant complet (config **et** état) — réalignement flash. */
    fun evalReadFull(): String = "JSON.stringify({cfg:CFG,state:STATE})"

    /**
     * Décode le snapshot de [evalReadFull] : la config typée (pour régénérer le script, marqueur
     * compris) et l'état brut (JSON de `STATE`, réinjecté tel quel via `initialStateJson` de
     * [generateSupervisor] — jamais interprété par Hestia, seule sa position par canal compte).
     * Null si illisible, ou si config et état ne sont plus alignés (jamais vu, pur garde-fou).
     */
    fun parseLiveSnapshot(json: String): Pair<List<ChannelConfig>, String>? = runCatching {
        val root = Json.parseToJsonElement(json) as? JsonObject ?: return null
        val cfgArr = root["cfg"] as? JsonArray ?: return null
        val stateArr = root["state"] as? JsonArray ?: return null
        if (cfgArr.size != stateArr.size) return null
        val configs = cfgArr.map { el ->
            val obj = el as? JsonObject ?: return null
            val switchId = obj["switchId"]?.jsonPrimitive?.intOrNull ?: return null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return null
            val windows = (obj["windows"] as? JsonArray)?.mapNotNull { parseWindow(it) } ?: return null
            ChannelConfig(switchId, name, windows, obj["np"]?.jsonPrimitive?.booleanOrNull ?: true)
        }
        configs to stateArr.toString()
    }.getOrNull()

    /**
     * Décode `[[canal,[[début,fin,marge,[jours]],…]],…]`, qu'il vienne du marqueur du script
     * (texte enregistré, script arrêté) ou du résultat de [evalReadConfig] (script en cours) — même
     * forme dans les deux cas, une seule fonction de lecture.
     */
    fun parseChannels(json: String): List<Pair<Int, List<PresenceWindow>>> {
        val root = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonArray ?: return emptyList()
        return root.mapNotNull { channelEl ->
            val channelArr = channelEl as? JsonArray ?: return@mapNotNull null
            val switchId = channelArr.getOrNull(0)?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            val windowsArr = channelArr.getOrNull(1) as? JsonArray ?: return@mapNotNull null
            val windows = windowsArr.mapNotNull { parseWindow(it) }
            switchId to windows
        }
    }

    /** Relit le marqueur du script superviseur (texte enregistré) — voir [parseChannels]. */
    fun parseSupervisor(code: String): List<Pair<Int, List<PresenceWindow>>>? {
        val line = code.lineSequence().firstOrNull { it.trimStart().startsWith(SUPERVISOR_MARKER) } ?: return null
        return parseChannels(line.trim().removePrefix(SUPERVISOR_MARKER).trim())
    }

    /**
     * Relit les plages d'un ancien script **par canal** (avant le 2026-08-18), pour la migration
     * vers le script partagé uniquement — voir [DeviceRepository.loadOrMigratePresenceScript].
     * Retourne null si le marqueur est absent ou illisible.
     */
    fun parseLegacyChannel(code: String): List<PresenceWindow>? {
        val line = code.lineSequence().firstOrNull { it.trimStart().startsWith(LEGACY_MARKER) } ?: return null
        val payload = line.trim().removePrefix(LEGACY_MARKER).trim()
        val rows = runCatching { Json.decodeFromString<List<List<JsonElement>>>(payload) }.getOrNull() ?: return null
        return rows.mapNotNull { parseWindow(JsonArray(it)) }
    }

    private fun parseWindow(el: JsonElement): PresenceWindow? {
        val r = el as? JsonArray ?: return null
        if (r.size < 3) return null
        val start = r[0].jsonPrimitive.intOrNull ?: return null
        val end = r[1].jsonPrimitive.intOrNull ?: return null
        val margin = r[2].jsonPrimitive.intOrNull ?: return null
        // Marqueur d'avant le 2026-08-18 (fusion Planning/Présence) : pas de 4ᵉ élément, la plage
        // s'appliquait tous les jours — on le retrouve à l'identique plutôt que de la faire
        // disparaître silencieusement d'un appareil déjà configuré.
        val days = (r.getOrNull(3) as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull }?.toSet() ?: (0..6).toSet()
        return PresenceWindow(
            startHour = start / 60, startMinute = start % 60,
            endHour = end / 60, endMinute = end % 60,
            marginMinutes = margin,
            days = days,
        )
    }
}
