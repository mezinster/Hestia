package kapoue.hestia.data.backup

import kapoue.hestia.core.util.isValidIpv4
import kapoue.hestia.domain.model.DeviceType
import kapoue.hestia.domain.model.DriverType

/** Pourquoi un fichier d'import est refusé. Sert au journal de diagnostic, jamais affiché tel quel. */
sealed interface BackupProblem {
    /** Champ `devices` absent du fichier : ce n'est pas une sauvegarde d'appareils. */
    data object MissingDevices : BackupProblem

    /** Appareil n° [index] (à partir de 0) : [field] porte une valeur inutilisable. */
    data class BadDevice(val index: Int, val field: String) : BackupProblem

    /** Deux lignes pour la même adresse et le même canal. */
    data class Duplicate(val index: Int) : BackupProblem
}

/**
 * Contrôle **tout** le fichier avant la moindre écriture. Jusqu'au 2026-12-22, l'import vidait
 * la liste puis insérait ligne à ligne ce qu'il lisait : une adresse fantaisiste, un type inconnu
 * (remplacé en silence par « prise ») ou un doublon passaient, et une erreur en route laissait
 * une liste à moitié remplacée.
 *
 * Règles : liste des appareils présente ; nom non vide ; adresses IPv4 pures (la seconde aussi si
 * elle existe — une adresse avec port, chemin ou identifiants finirait dans une URL) ; canal
 * positif ou nul ; type et pilote connus de cette version ; jamais deux fois la même adresse et le
 * même canal. Une liste vide est valable : c'est une sauvegarde sans appareil.
 *
 * @return `null` si le fichier est utilisable, sinon le premier problème trouvé.
 */
fun validateBackup(devices: List<DeviceBackup>?): BackupProblem? {
    if (devices == null) return BackupProblem.MissingDevices
    val seen = mutableSetOf<Pair<String, Int>>()
    devices.forEachIndexed { index, d ->
        val field = when {
            d.name.isBlank() -> "name"
            !isPlainIpv4(d.ipAddress) -> "ipAddress"
            d.ip2Address != null && d.ip2Address.isNotEmpty() && !isPlainIpv4(d.ip2Address) -> "ip2Address"
            d.switchId < 0 -> "switchId"
            DeviceType.entries.none { it.name == d.type } -> "type"
            DriverType.entries.none { it.name == d.driver } -> "driver"
            else -> null
        }
        if (field != null) return BackupProblem.BadDevice(index, field)
        if (!seen.add(d.ipAddress to d.switchId)) return BackupProblem.Duplicate(index)
    }
    return null
}

/** IPv4 stricte, sans espace autour : la valeur est recopiée telle quelle en base. */
private fun isPlainIpv4(value: String): Boolean = value == value.trim() && isValidIpv4(value)
