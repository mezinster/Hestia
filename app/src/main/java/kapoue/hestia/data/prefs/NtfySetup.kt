package kapoue.hestia.data.prefs

/**
 * Sujet ntfy réellement écrit sur les appareils : celui saisi si ntfy est activé, sinon aucun.
 *
 * La génération ntfy d'[AppPreferences] ne suit que les changements de cette valeur. Avant le
 * 2026-12-22 elle suivait séparément l'interrupteur et le champ : activer ntfy sur un téléphone
 * neuf, avant d'avoir collé le sujet, réécrivait tous les appareils avec un sujet vide —
 * notifications et relais des alarmes fumée coupés jusqu'au collage.
 */
fun effectiveNtfyTopic(enabled: Boolean, topic: String?): String? =
    if (enabled) topic?.takeIf { it.isNotBlank() } else null
