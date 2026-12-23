# Hestia — Checklist de validation manuelle

À dérouler sur les deux appareils avant chaque publication.

**Matériel**
- Sony sous Android 11 (API 30) — cible principale
- Pixel 10 Pro sous Android 17 (API 37) — validation de la permission réseau local
- Shelly Plug M Gen3, IP `192.168.1.96`, sans authentification

Marquer chaque ligne OK / KO / N/A, et noter l'appareil concerné en cas d'écart.

---

## 1. Premier lancement

- [ ] L'application s'ouvre **sans aucun popup de permission**
- [ ] Les trois onglets sont navigables
- [ ] L'écran Tableau affiche l'état vide avec l'invitation à ajouter un appareil
- [ ] L'écran À propos est complet : version, licence, QR code, mentions
- [ ] Le QR code fonctionne : le scanner avec un autre téléphone renvoie bien vers le dépôt

## 2. Permission réseau local (Pixel / Android 17 en priorité)

- [ ] L'écran d'explication apparaît **avant** la demande système, au premier contact réseau
- [ ] Refuser la permission : l'application reste navigable, aucun plantage, aucun écran bloquant
- [ ] Les tuiles affichent « Permission requise » avec un bouton de relance
- [ ] Le bouton de relance ouvre bien la demande, ou la page système si le refus est définitif
- [ ] Les Réglages affichent l'état correct de la permission
- [ ] Accorder la permission : les tuiles repassent en état normal sans redémarrer l'application
- [ ] Révoquer la permission depuis les réglages système pendant que l'application tourne :
      retour au premier plan, comportement correct

## 3. Ajout d'un appareil

- [ ] Les deux tuiles (Prise / Détecteur de fumée) s'affichent avant tout autre champ, rien
      d'autre visible avant ce choix
- [ ] Adresse IP invalide rejetée avec un message clair (`192.168.1`, `abc`, champ vide)
- [ ] IP valide mais aucun appareil : message d'erreur explicite, pas de plantage
- [ ] IP d'un appareil non-Shelly (ex. la box) : rejet propre
- [ ] Ajout de la Plug M : succès, modèle correctement rapporté
- [ ] Le nombre de canaux détectés est correct (1 pour la Plug M)
- [ ] Doublon (même IP + même canal) : refusé avec message
- [ ] Modification du nom : prise en compte immédiate sur le Tableau
- [ ] Suppression : confirmation demandée, tuile retirée
- [ ] Réordonnancement conservé après redémarrage de l'application

### 3bis. Prise — sonde automatique sur l'IP (lot 2026-09-23)

- [ ] IP valide saisie, puis pause ~1 s sans rien taper : sonde automatique déclenchée (spinner),
      sans avoir quitté le champ
- [ ] IP valide saisie, puis touche « Suivant »/« OK » du clavier : sonde déclenchée immédiatement
- [ ] Prise avec un nom déjà configuré : champ Nom absent, nom trouvé affiché en lecture seule
- [ ] Prise sans nom (jamais configurée) ou injoignable : champ Nom apparaît normalement
- [ ] IP corrigée après une sonde réussie : nouvelle sonde relancée, nom trouvé remasqué le temps
      du nouveau test
- [ ] Ajout réussi : bouton grisé + spinner, puis nom réel affiché quelques secondes, puis
      fermeture automatique de l'écran
- [ ] Appareil multi-canaux (Strip4) : sélection des canaux toujours fonctionnelle, confirmation
      finale identique
- [ ] Permission réseau local refusée : la sonde automatique ne se déclenche pas (aucun popup
      pendant la saisie), seul le tap sur Ajouter déclenche la demande de permission, comme avant

### 3ter. Détecteur de fumée — réveil manuel à l'ajout (lot 2026-09-23)

- [ ] IP et Nom saisis : le texte d'instruction (réveil 3 clics) n'apparaît qu'une fois les deux
      champs remplis
- [ ] Bouton Ajouter invisible pendant les 3 s qui suivent l'apparition du texte, puis apparaît
- [ ] Détecteur réveillé (3 appuis brefs) avant de taper Ajouter : le vrai nom de l'appareil est
      récupéré et affiché en confirmation (pas le texte saisi)
- [ ] Détecteur non réveillé / rendormi entre-temps : ajout quand même réussi (jusqu'à ~5 s
      d'attente), nom saisi poussé sur l'appareil (comportement de repli), confirmation affiche ce
      nom saisi
- [ ] Doublon (même IP) refusé avec message, comme pour une prise

## 4. Tableau et pilotage

- [ ] La tuile reflète l'état réel de la prise au lancement
- [ ] Allumer depuis l'application : la prise réagit, la LED et le libellé changent
- [ ] Éteindre depuis l'application : idem
- [ ] Allumer depuis l'interface web de la prise (`http://192.168.1.96`) :
      l'application reflète le changement en moins de 10 s
- [ ] Pull-to-refresh : rafraîchissement immédiat
- [ ] Le polling s'arrête en arrière-plan (vérifier l'absence de requêtes, ou la batterie)
- [ ] Le polling reprend au retour au premier plan
- [ ] Débrancher la prise : passage en « Hors ligne » avec bouton Réessayer
- [ ] Le bouton Réessayer fonctionne une fois la prise rebranchée
- [ ] Avec deux appareils dont un hors ligne : l'autre reste pleinement pilotable
- [ ] Couper le Wi-Fi du téléphone : message clair, pas de plantage
- [ ] Bouton d'ouverture de l'interface web : le navigateur s'ouvre sur la bonne adresse
- [ ] **Puissance instantanée** affichée en haut à droite de la tuile pour un appareil qui
      mesure : `0.0 W` au repos (point décimal, même en français), valeur réelle en charge,
      mise à jour à chaque relevé
- [ ] Un appareil **sans mesure** n'affiche aucune puissance ; une prise **hors ligne** non plus
- [ ] Tuile Actif avec seuil de coupure à côté d'une tuile Indisponible : même hauteur dans la
      grille, pas de décalage visible entre les deux colonnes

### 4bis. Vérification automatique du firmware (lot 2026-09-23)

- [ ] Mode démo (appui long sur le logo) : bandeau bleu « Maj dispo » visible sur la tuile
      « Living Room Lamp », absent sur les autres appareils factices
- [ ] Tap sur le bandeau : ouvre Modifier l'appareil, défile automatiquement jusqu'à la section
      Firmware, relance une vérification toute seule (spinner bref)
- [ ] Bandeau affiché **une seule fois** sur un bloc multiprises (pas répété par mini-cercle)
- [ ] Un appareil réel avec le Cloud désactivé : jamais de vérification automatique, jamais de
      bandeau, même après plusieurs relances de l'appli
- [ ] Un appareil réel avec le Cloud activé et déjà à jour : pas de bandeau
- [ ] Après une installation lancée (bouton Installer) : le bandeau disparaît immédiatement du
      Tableau, sans attendre la prochaine vérification automatique

## 5. Minuteur

- [ ] `1h` : la prise s'allume, le compte à rebours démarre et décroît
- [ ] Le compte à rebours reste cohérent après rotation de l'écran
- [ ] Le compte à rebours reste cohérent après mise en arrière-plan puis retour
- [ ] **Fermer complètement l'application** : la prise se coupe bien à l'échéance
- [ ] **Éteindre le téléphone** pendant un minuteur : la prise se coupe bien à l'échéance
- [ ] Le compte à rebours est correct après réouverture de l'application
- [ ] Annulation d'un minuteur en cours : la prise s'éteint et le compte à rebours disparaît
- [ ] **Non-régression (bug du minuteur persistant)** : laisser un minuteur aller **jusqu'à son
      terme**, puis rallumer la prise avec le simple interrupteur → elle doit **rester allumée**
      indéfiniment, sans coupure automatique
- [ ] Même vérification depuis le **bouton physique** de la prise après un minuteur terminé
- [ ] `Switch.GetConfig` de la prise : `auto_off` doit rester à `false` après usage du minuteur
      (`curl -s "http://<ip>/rpc/Switch.GetConfig?id=0"`)
- [ ] Rouleaux « Perso » : sélection fluide, valeurs `0-23` et `0-59`
- [ ] Durée de 0 minute refusée
- [ ] Durée longue (ex. 12 h) acceptée et correcte

## 6. Simulation de présence

- [ ] Déploiement du script : succès confirmé après relecture de l'état réel
- [ ] Le script apparaît sous le nom `hestia_presence` dans l'interface web de la prise
- [ ] Un script portant un autre nom n'est ni modifié ni supprimé
- [ ] Désinstaller puis réinstaller l'application, réajouter l'appareil :
      le script existant est bien détecté et son état correctement affiché
- [ ] Arrêt du script depuis l'application : effectif côté appareil
- [ ] Redémarrage de la prise (débrancher / rebrancher) : le script repart automatiquement
- [ ] Lancer un minuteur alors que le script est actif : le dialogue d'avertissement apparaît
- [ ] Les trois issues du dialogue se comportent comme prévu
- [ ] **Tuile du Tableau** : « Mode présence » en orange, plage horaire en dessous, sur **une
      seule ligne** (vérifier sur l'écran le plus étroit — Sony) pour ne pas casser l'alignement
- [ ] Le voyant de la tuile reste **plein/creux** selon l'état réel pendant la simulation
- [ ] **Appui sur l'interrupteur pendant une simulation** : le dialogue apparaît, avec la plage
      horaire rappelée
- [ ] `Arrêter la simulation` : le script est retiré de la prise, la bascule demandée s'applique,
      la tuile repasse en « Actif » / « Repos » et **la prise ne se rallume plus toute seule**
- [ ] `Annuler` : aucun effet, ni sur la prise ni sur le script
- [ ] Après arrêt, les horaires sont toujours mémorisés (redéploiement possible sans les ressaisir)
- [ ] Le Tableau ne ralentit pas malgré la lecture supplémentaire de l'état des scripts
- [ ] Dérive d'horloge : l'avertissement apparaît si l'écart dépasse 2 minutes
      (testable en coupant l'accès réseau de la prise un temps prolongé)

## 7. Sauvegarde

- [ ] Export : fichier créé, JSON lisible et complet
- [ ] Le dialogue d'avertissement apparaît avant tout import
- [ ] « Annuler » n'écrase rien
- [ ] Import du même fichier : état identique restitué
- [ ] Import alors que des appareils différents existent : ils sont bien tous remplacés
- [ ] Import d'un fichier corrompu ou d'un JSON quelconque : refus propre avec message
- [ ] Import sur une installation vierge : état complet restitué

## 8. Journal de diagnostic

- [ ] Cinq appuis sur le logo ouvrent l'écran de journal
- [ ] Moins de cinq appuis n'ouvrent rien, et aucun retour visuel n'apparaît pendant la séquence
- [ ] Appuis espacés de plus de 2 secondes : le compteur est réinitialisé, rien ne s'ouvre
- [ ] L'en-tête contient version de l'application, version d'Android, modèle, état de la
      permission, nombre d'appareils
- [ ] Les changements d'écran sont journalisés
- [ ] Un appui sur un interrupteur est journalisé, avec le résultat de l'appel RPC
- [ ] Une erreur réseau (prise débranchée) est journalisée avec un contexte exploitable
- [ ] L'avertissement sur les adresses IP est affiché avant partage
- [ ] Le partage ouvre bien la feuille système et le contenu arrive intact
      (tester vers un mail et vers une messagerie)
- [ ] Utilisation intensive prolongée : le nombre d'entrées plafonne, les plus anciennes
      sont supprimées, la taille de l'application ne dérive pas
- [ ] Aucun ralentissement perceptible de l'interface avec le journal actif

## 9. Planning (composant Schedule)

- [ ] Section « Planning » visible sur le détail d'un appareil commutable, vide au départ
- [ ] Ajouter un planning (ex. 09:00–17:00, tous les jours) : il apparaît dans la liste
- [ ] Vérifier côté prise : `curl -s -X POST http://<ip>/rpc -H 'Content-Type: application/json'
      -d '{"id":1,"method":"Schedule.List"}'` → **2 programmes** (allumage + extinction)
- [ ] Fermer et rouvrir l'écran : le planning est **relu depuis la prise** (pas mémorisé localement)
- [ ] Choix de jours précis (ex. Lun–Ven) : correctement affiché et relu
- [ ] Fin avant début : bouton Valider désactivé, message d'erreur
- [ ] Aucun jour sélectionné : refusé
- [ ] **Conflit planning ↔ planning** : un créneau qui chevauche un existant est refusé avec message
- [ ] **Conflit planning ↔ présence** : refusé si le mode présence est actif
- [ ] Supprimer un planning : ses **deux** programmes disparaissent de la prise
- [ ] **Éditer** un planning (tap sur ses horaires) hors créneau : dialogue pré-rempli,
      la validation remplace les 2 programmes (vérifier au curl : nouveaux horaires, anciens partis)
- [ ] **Édition bloquée** : taper un planning **en cours** (heure actuelle dans son créneau) →
      message « Planning en cours », pas de dialogue
- [ ] **Suppression d'un planning en cours** : le popup ajoute l'avertissement « la prise restera
      allumée », et après suppression la prise **reste bien allumée**
- [ ] Édition sans conflit avec soi-même : garder les mêmes horaires en éditant → accepté (pas de
      faux conflit)
- [ ] 10 plannings : le bouton d'ajout se grise
- [ ] Le planning se déclenche réellement à l'heure dite (test avec un créneau proche), et
      **survit à un débranchement/rebranchement** de la prise

### 9bis. Notifications ntfy des plannings et minuteurs (lot 2026-09-29)

- [x] Minuteur « Active pour » **sans seuil** sur deux canaux d'une Strip4 à quelques secondes
      d'écart : une notification de fin par canal (script partagé `hestia_timer_notify`) — validé
      le 2026-10-03
- [x] Planning **avec seuil** coupé avant son heure de fin (prise à vide, seuil 10 W, 3 min) :
      « Coupure sur seuil » après 1 min, **aucune** notification « planning terminé » ensuite —
      validé le 2026-10-03
- [ ] **Non testé faute de charge** : planning avec seuil qui va jusqu'à son heure de fin sans
      coupure (charge > seuil pendant tout le créneau, ex. lampe 20 W avec seuil 5 W) → une seule
      notification « planning terminé » envoyée par `planEnd()`. Si le cas se présente en vrai et
      que la notification manque : 5 taps sur le titre du Tableau, envoyer le journal ; piste =
      l'OFF-job du planning doit appeler `Script.Eval planEnd()` (voir `DeviceRepository`,
      `createPlanning`/`updatePlanning`) et le script `ChargeScriptGenerator.generate` doit être
      encore actif à cette heure.

## 10. Thèmes et affichage

- [ ] Thème clair : tous les textes lisibles, aucun contraste douteux
- [ ] Thème sombre : idem
- [ ] Bascule du thème système pendant l'utilisation : pas de plantage, rendu correct
- [ ] Chaque état est accompagné d'un libellé texte, jamais de la seule couleur
- [ ] Grande police système : aucun texte tronqué ni chevauchement
- [ ] Rotation de l'écran sur tous les écrans : pas de perte d'état
- [ ] Écran de petite taille (Sony) : grille lisible, boutons atteignables au pouce
- [ ] Réglages → Langue : bascule Système → English → Français → Русский → Système, appliquée immédiatement sur tous les écrans
- [ ] Re-sélectionner la langue déjà active : rien ne se passe (pas de clignotement)
- [ ] Android 13+ (Pixel) : changer la langue de Hestia dans Paramètres → Langue de l'appli ; Réglages → Langue reflète le choix
- [ ] Android 11–12 (Sony) : langue forcée conservée après rotation, bascule du thème sombre et redémarrage de l'appli
- [ ] Android 11–12 (Sony) : retour à « Suivre la langue du système » → langue du téléphone, pas la dernière langue forcée
- [ ] Notification Android (worker) et texte ntfy d'un minuteur nouvellement armé : dans la langue choisie, pas celle du système
- [ ] Minuteur (Détail) : 30 min / 1 h / 2 h / Manuel → la lampe s'allume, « … · extinction dans 0:29:59 » sur le Détail et la tuile, puis s'éteint seule à l'échéance, même appli fermée.
- [ ] Éteindre pendant le minuteur l'annule (plus de décompte, pas de rallumage).
- [ ] **À vérifier sur vrai matériel** : bouger le curseur pendant un minuteur — le décompte continue-t-il ou l'appareil l'annule-t-il ? (L'écran affiche ce que fait l'appareil ; le mode démo suppose qu'il continue.) Idem pour Manuel → « Sans limite » pendant un minuteur.
- [ ] Renommer un variateur (Modifier ou Réglages) : le nom apparaît dans l'interface web de l'appareil / l'appli Shelly ; appareil injoignable au moment du renommage → nom poussé au retour sur le Tableau.
- [ ] Nom changé depuis l'interface web de l'appareil → repris par Hestia au passage par Réglages.
- [ ] Appareil multi-light (RGBW en mode light) sans noms : chaque canal reçoit son nom sur l'appareil. Appareil dont les canaux sont déjà nommés : noms inchangés après l'ajout.
- [ ] Mode démo : toujours en anglais ; en sortant, retour à la langue choisie
- [ ] Russe : pluriels corrects dans Réglages (2 канала, 5 каналов) et textes ntfy en cyrillique lisibles sur le téléphone

## 11. Navigation

- [ ] Bouton retour système cohérent sur tous les écrans
- [ ] Quitter un écran avec des modifications non enregistrées : dialogue de confirmation
- [ ] « Abandonner » quitte sans enregistrer, « Continuer » revient à l'édition
- [ ] Aucun écran ne peut être atteint sans possibilité de retour

## 12. Avant publication

- [ ] `./gradlew lint` sans avertissement bloquant
- [ ] `./gradlew testDebugUnitTest` au vert
- [ ] Le manifeste ne déclare que `INTERNET` et `ACCESS_LOCAL_NETWORK`
- [ ] Recherche dans le code : aucune URL en dur autre que les adresses saisies
- [ ] `versionName` et `versionCode` incrémentés, aucun 13 dans le `versionName`
- [ ] Métadonnées fastlane à jour (description, captures, bannière)
- [ ] Mention d'indépendance présente dans l'À propos, le README et la fiche F-Droid
- [ ] Aucun mot de passe ni donnée sensible dans le journal de diagnostic
- [ ] Installation propre de l'APK release sur les deux appareils, parcours complet refait

## Variateurs (fork, 2026-10-07)

- [ ] Ajout d'un variateur (Dimmer Gen3/Gen4, Plus Wall Dimmer…) via la tuile « Variateur » : ajouté, nom lu sur l'appareil.
- [ ] Même appareil ajouté via « Prise / relais » : même résultat (ce sont les composants qui décident).
- [ ] Relais (Plug M) ajouté via la tuile « Variateur » : enregistré et affiché comme « Prise / relais » (pas Variateur).
- [ ] Appareil mixte (≥ 2 relais + un light, même IP) : bandeau multi-canaux des relais intact, quel que soit l'ordre ; un seul light en tuile séparée, 2 lights ou plus sur la même IP en leur propre ligne de cercles.
- [ ] Mise à jour firmware disponible : bandeau sur la tuile du variateur.
- [ ] Plus RGBW PM en mode light : une seule ligne de 4 cercles. En mode rgb/rgbw : refus « mode couleur ».
- [ ] Tuile : « Allumée · N % » / « Éteinte » / « Indisponible » ; bouton marche/arrêt OK ; tap → Détail.
- [ ] Détail : curseur, envoi au relâchement seulement ; lampe éteinte + curseur → s'allume à ce niveau.
- [ ] Appareil débranché pendant un réglage : message « injoignable », curseur revient à la valeur réelle.
- [ ] Ni présence ni coupure sur seuil proposées pour un variateur.
- [ ] Réglages : variateur « En ligne » quand il répond.
- [ ] RGBW en mode light : une seule ligne de 4 cercles (nom du groupe, état de chaque canal en texte, décompte du minuteur) ; tap sur un cercle → Détail du canal.
- [ ] Mise à jour par-dessus une version sans variateurs (base v17) : aucun appareil perdu.
- [ ] Mode démo : « Bedroom Dimmer » allumé à 40 % au départ ; bouton et curseur changent l'état.
- [ ] Planning de variateur : créé depuis le Détail (sans présence ni coupure proposées) → visible dans l'interface web de l'appareil (Schedules) avec `Light.Set` ; la lampe s'allume (dernier niveau) et s'éteint aux heures prévues, appli fermée.
- [ ] Tuile / ligne multi-light : « Allumée · 40 % · programmée jusqu'à 22:00 » pendant le planning ; un minuteur en cours affiche son décompte à la place.
- [ ] Extinction depuis l'appli ou le bouton mural pendant un planning récurrent → désactivé pour aujourd'hui (repris demain).
- [ ] Pause / reprise / modification / suppression d'un planning de variateur ; suppression pendant le créneau → la lampe s'éteint.
- [ ] ntfy activé → planning de variateur → ntfy désactivé (ou sujet changé) : la tâche dans l'interface web de l'appareil ne contient plus d'appel `HTTP.Request` (ou pointe vers le nouveau sujet).
- [ ] Bouton mural / interrupteur d'un variateur : noter la valeur `source` observée dans le journal de diagnostic (détection « désactivé aujourd'hui » à confirmer sur matériel réel).
- [ ] Planning créé dans l'appli Shelly avec une luminosité : le modifier depuis Hestia le recrée sans luminosité (dernier niveau) — comportement voulu.
- [ ] Non-régression : plannings du Plug M de référence (relais) inchangés — création, relecture, extinction, coupure sur seuil, présence.

## Volets (fork, 2026-10-07)

- [ ] Ajout d'un 2PM en mode volet via « Volet » (et via « Prise / relais » : même résultat) ; Pro Dual Cover : deux tuiles.
- [ ] Tuile : état écrit (Ouvert / Fermé / Ouverture… N % / Arrêté à N % / Calibration…) ; ▲ ■ ▼ fonctionnent.
- [ ] Détail : Ouvrir / Arrêter / Fermer ; curseur de position seulement si calibré, envoi au relâchement ; volet non calibré → message + Calibrer.
- [ ] Calibration depuis Hestia : confirmation, « Calibration… », puis curseur disponible.
- [ ] Obstacle (ou coupure de sécurité) : message de défaut lisible.
- [ ] Renommer un volet : nom visible dans l'interface web de l'appareil.
- [ ] **Langues** : hors mode démo (qui force l'anglais), Réglages → Langue → English, Français, Русский, puis « Langue du système » : tuile et Détail d'un volet (états, boutons, dialogue de calibration, défauts) dans la bonne langue à chaque fois.
- [ ] Mode démo : « Living Room Shutter » (calibré, 60 %) bouge à l'écran ; « Bedroom Shutter » demande une calibration.
- [ ] Non-régression : relais (Plug M) et variateurs inchangés.
- [ ] Limite connue : un appareil exposant à la fois un relais (ou variateur) et un volet avec le même id (ex. `switch:0` + `cover:0`) — le volet est ignoré à l'ajout (journalisé). Aucun modèle Shelly connu ne le fait.

## Volets — plannings (fork, 2026-10-07)

- [ ] Événement créé depuis Hestia (Ouvrir 07:30 lun–ven) : visible dans l'interface web de l'appareil (Schedules) avec `Cover.Open` ; s'exécute appli fermée.
- [ ] Fermer 21:00 tous les jours, Aller à 50 % 13:00 le 24 déc. (une fois) : idem ; l'événement unique disparaît après son passage.
- [ ] Plage (ouvrir 07:30 / fermer 21:00) et plage inversée : deux événements créés ; doublon et limite (10) refusés avec un message clair.
- [ ] Position proposée seulement si le volet est calibré.
- [ ] Pause puis reprise : la tâche disparaît puis revient sur l'appareil.
- [ ] Tâche créée dans l'appli Shelly officielle : apparaît dans la liste de Hestia.
- [ ] ntfy activé → notification à l'exécution ; ntfy désactivé → la tâche ne contient plus d'`HTTP.Request`.
- [ ] ntfy désactivé pendant que le volet est hors ligne → au retour en ligne, ses tâches ne contiennent plus d'`HTTP.Request` (rattrapage).
- [ ] Notifications locales (si activées) au moment de chaque événement.
- [ ] Tuile : « Fermé · ouvre à 07:30 », « ouvre lun 07:30 » quand ce n'est pas aujourd'hui, « ouvre 24/12/2026 13:00 » (date courte) pour un unique à plus de 6 jours.
- [ ] **Langues** : hors mode démo, EN / FR / RU / système : section, dialogue, tuile et notifications dans la bonne langue.
- [ ] Non-régression : plannings du Plug M (relais) et d'un variateur inchangés.

## Scripts de coupure — mise à niveau automatique (fork, 2026-10-29)

Idées d'upstream 2.16.2 et 2.18.0, réimplémentées. Sans matériel côté fork : à valider par un
testeur sur une vraie prise avec ntfy activé.

- [ ] Notif de coupure sur seuil (planning, « Active pour », bouton physique) : la durée vient **en tête** — « 1h14 of charging — … » / « 1h14 de charge — … » / « 1h14 зарядки — … ».
- [ ] Planning avec seuil posé par une version antérieure (texte « …après 1h14 ») : au lancement suivant, script réécrit **en place** (même id dans l'interface web, programmes inchangés), journal « texte de coupure mis à jour ».
- [ ] Planning avec seuil sans `planEnd()` (antérieur à upstream 2.16.0) : réenregistré à l'identique au lancement, plus de double notif « planning terminé » après une coupure.
- [ ] Planning **en cours** au lancement : jamais touché, journal « reporté », mis à niveau au lancement suivant.
- [ ] Minuteur bouton armé avec texte périmé : réaligné au lancement, minuteur en cours conservé.
- [ ] Second lancement le même jour : aucun appel de mise à niveau (journal muet).

## Connexion chiffrée HTTPS (fork, lot C1)

Épinglage du certificat des appareils qui imposent le HTTPS (firmware 2.x). Les premiers points
demandent un vrai appareil ; le dernier utilise `tools/fake_shelly_https.py` (usage local seulement).

- [ ] Ajout d'un appareil HTTPS : un dialogue montre l'empreinte du certificat ; elle est **identique** à celle de l'interface web de l'appareil.
- [ ] Annuler dans ce dialogue : l'appareil n'est pas ajouté, rien n'est enregistré.
- [ ] Confirmer : l'appareil est ajouté, sa tuile n'affiche **aucun bandeau** et répond (état, marche/arrêt).
- [ ] Multiprise HTTPS : **un seul** dialogue pour tous les canaux, puis tous les canaux ajoutés.
- [ ] Appareil avec une seconde adresse (IP 2) : l'épingle couvre aussi l'adresse 2, bascule sur l'IP 2 sans nouveau dialogue.
- [ ] Certificat changé (réinitialisation de l'appareil ou remplacement) : la tuile affiche le bandeau « Certificat changé » (texte, pas seulement une couleur) ; le tap ouvre Modifier l'appareil, qui propose un dialogue « changé » avec la nouvelle empreinte.
- [ ] Accepter le nouveau certificat : le bandeau disparaît, l'appareil répond de nouveau.
- [ ] Oublier le certificat (Modifier l'appareil) : l'épingle est supprimée ; la tuile affiche « Connexion chiffrée à confirmer » jusqu'à une nouvelle confirmation.
- [ ] Port 443 coupé (ou appareil injoignable en HTTPS) : la tuile passe en injoignable, **jamais** de repli en HTTP clair (journal de diagnostic : aucun appel `http://` vers cet appareil).
- [ ] Sauvegarde puis restauration : l'épingle est conservée, aucun nouveau dialogue après restauration.
- [ ] Démarrage à froid (appli tuée) directement sur le détail d'un appareil épinglé : les appels partent bien en HTTPS, jamais en HTTP.
- [ ] Multiprise épinglée, dans un même passage par Modifier l'appareil : « Vérifier le certificat » → Faire confiance, puis renommer et Enregistrer (ou basculer le Cloud) : l'épingle est conservée sur tous les canaux (journal : appels en `https://`). Même chose dans l'autre sens : Oublier puis Enregistrer → l'épingle ne revient pas.
- [ ] Mise à jour depuis une installation en base v20 (version précédant le lot C1) : appareils et réglages conservés, `certPin` vide (aucun bandeau HTTPS sur les appareils HTTP). Vérification manuelle uniquement : le projet n'a pas de banc de test de migration Room automatisé (spec § 5.2).
- [ ] **Appareil Android réel** : un certificat changé est bien signalé « Certificat changé » (et non « injoignable ») — Conscrypt garde la `PinMismatchException` dans la chaîne des causes.
- [ ] **Vrai Shelly firmware 2.x avec HTTPS imposé** : `POST /rpc` sur le port 80 répond par un 30x vers `https://` ; l'appareil est détecté et la tuile indique « connexion chiffrée à confirmer ».
- [ ] Essai avec `tools/fake_shelly_https.py` (émulateur : `adb reverse tcp:80 tcp:8080` et `adb reverse tcp:443 tcp:8443`, ajout avec 127.0.0.1) : redirection 301 détectée, dialogue avec l'empreinte affichée par le script, marche/arrêt fonctionnel ; relancer le script sans option garde le même certificat (l'épingle reste valable) ; relancer avec `--rotate-cert` → bandeau « Certificat changé ».

## Mot de passe d'appareil (fork, lot C2)

Authentification digest SHA-256 des appareils protégés par un mot de passe. Les points « vrai
appareil » demandent un Shelly dont l'authentification est activée ; les autres utilisent
`tools/fake_shelly_https.py` (usage local seulement, le script n'affiche jamais le mot de passe).
Lancements utiles (émulateur : `adb reverse tcp:80 tcp:8080`, `tcp:443 tcp:8443`, ajout avec 127.0.0.1) :

```bash
# Appareil protégé en HTTP simple (pas de redirection, pas de TLS)
python3 tools/fake_shelly_https.py --http-only --http-port 8080 --password secret
# Appareil protégé en HTTPS (certificat puis mot de passe)
python3 tools/fake_shelly_https.py --password secret
# Idem avec anti-brute-force : 429 pendant 60 s après 3 refus
python3 tools/fake_shelly_https.py --password secret --throttle-after 3
# Certificat changé alors qu'un mot de passe est enregistré
python3 tools/fake_shelly_https.py --password secret --rotate-cert
```

- [ ] Ajout d'un appareil protégé en **HTTP** (`--http-only --password`) : un champ « mot de passe » est proposé ; avec le bon, l'appareil est ajouté, la tuile répond, **aucun bandeau**.
- [ ] Ajout d'un appareil protégé en **HTTPS** : d'abord le dialogue du certificat, puis le mot de passe ; la tuile répond ensuite.
- [ ] Mot de passe **faux** à l'ajout : message clair, et **une seule** tentative dans le journal de diagnostic (pas de rafale de requêtes vers l'appareil).
- [ ] Mot de passe faux enregistré depuis Modifier l'appareil : bandeau « Mot de passe refusé » (texte, pas seulement une couleur) ; **relancer l'appli** (tuée puis rouverte) : aucune requête vers cette adresse (journal muet, script sans nouvelle ligne) tant qu'aucun mot de passe n'est ressaisi.
- [ ] Ressaisir le bon mot de passe (ou le même, une fois l'appareil corrigé) : le bandeau disparaît, l'appareil répond.
- [ ] Appareil protégé ajouté sans mot de passe (ou détecteur de fumée protégé) : bandeau « Mot de passe requis » ; le tap ouvre Modifier l'appareil, où le mot de passe se saisit.
- [ ] Mot de passe saisi mais pas encore confirmé par l'appareil (injoignable au moment de l'enregistrement) : bandeau « Mot de passe à vérifier », qui disparaît au premier échange réussi.
- [ ] `--throttle-after 3` puis trois mauvais essais : bandeau « Appareil saturé, réessaie plus tard » ; **aucune** requête vers l'appareil pendant 60 s (script muet), puis reprise automatique.
- [ ] Multiprise / Strip (plusieurs canaux sur une même adresse) : un seul mot de passe pour tous les canaux ; un refus ne génère pas une tentative par canal.
- [ ] Certificat changé (`--rotate-cert`) sur un appareil avec mot de passe enregistré : bandeau « Certificat changé » ; après acceptation du nouveau certificat, le mot de passe est **suspendu** (effacé) : bandeau « Mot de passe requis » jusqu'à ressaisie.
- [ ] Jamais d'en-tête `Authorization` en HTTP clair vers une adresse signalée « connexion chiffrée à confirmer » ou « certificat changé » (journal du script : chaque requête se termine par `auth=yes` ou `auth=no`, jamais la valeur ; dans ces états, aucune ligne `[http ]` ne porte `auth=yes`).
- [ ] Supprimer l'appareil : son mot de passe est effacé (en le rajoutant, le mot de passe est de nouveau demandé).
- [ ] Sauvegarde **JSON** (Réglages) : le fichier exporté ne contient **aucun** mot de passe ; après restauration, la tuile affiche « Mot de passe requis ».
- [ ] Sauvegarde **Android** / transfert d'appareil : les mots de passe ne sont pas restaurés (fichier `hestia_device_passwords` exclu de `backup_rules.xml` et `data_extraction_rules.xml`).
- [ ] Journal de diagnostic sans secret : après un scénario complet (ajout, mot de passe faux, bon mot de passe), enregistrer l'export du journal (Réglages → Journal → Exporter) puis vérifier que la valeur saisie n'y figure pas, ni aucun en-tête `Authorization` :
  `grep -c -e 'secret' -e 'Authorization' hestia-journal.txt` → `0` (remplacer `secret` par le mot de passe réellement tapé et le chemin par celui du fichier exporté). Le journal note seulement « mot de passe enregistré / retiré / accepté / refusé pour <ip> ».
- [ ] Script `fake_shelly_https.py` : sans en-tête, `curl -si -X POST -d '{"id":1,"method":"Shelly.GetDeviceInfo"}' http://127.0.0.1:8080/rpc` → 401 avec `WWW-Authenticate: Digest qop="auth", realm="shellyplugmg3-fake", ... algorithm=SHA-256`.

## Cible protégée des détecteurs de fumée (fork, lot C3)

Une coupure sur alarme ou un relais ntfy ne vise jamais un appareil protégé par mot de passe, ni un
appareil qui exige HTTPS ou dont le certificat est épinglé : le webhook natif du détecteur appelle
l'appareil en HTTP clair, sans identifiants (règle `SmokeTargetGate`, voir `SMOKE-DETECTOR.md`).
Points « vrai appareil » recommandés ; sinon `tools/fake_shelly_https.py` (même émulateur qu'en C2,
`adb reverse` comme ci-dessus).

- Cible protégée HTTP : `python3 tools/fake_shelly_https.py --http-only --http-port 8080 --password secret`.
- Cible HTTPS sans mot de passe : `python3 tools/fake_shelly_https.py` (certificat accepté, aucun
  mot de passe enregistré sur cette adresse : le message HTTPS est attendu, pas le message d'authentification).

- [ ] Détecteur dont la liste de coupure contient la cible protégée HTTP : la ligne est grisée avec le
  texte « Cet appareil exige une authentification et ne peut pas être commandé directement par une alarme de fumée. » ;
  la cible HTTPS affiche « Cet appareil n'accepte que les connexions chiffrées (HTTPS) et ne peut pas être commandé directement par une alarme de fumée. ».
- [ ] Saisir à la main l'adresse IP de la cible protégée dans le champ libre : refus avec le même texte, rien n'est ajouté à la liste.
- [ ] Configurer une prise ouverte comme cible de coupure, puis enregistrer un mot de passe sur cette prise (Modifier l'appareil) :
  la tuile du détecteur affiche « Coupure sur alarme à revoir ». Ouvrir le détecteur pendant qu'il dort affiche
  « Un appareil est devenu protégé depuis la dernière lecture de ce détecteur. Réveille le détecteur pour vérifier ses cibles de coupure. » ;
  une fois réveillé, la ligne affiche « À revoir : l'alarme ne peut plus couper cet appareil. Décoche-le pour le retirer. ».
  La décocher fait disparaître le bandeau à la lecture suivante, sans autre action.
- [ ] Relais ntfy installé sur une prise qui reçoit ensuite un mot de passe : après la resynchronisation déclenchée par
  l'enregistrement (ou au prochain réveil d'un détecteur), le picto relais de Réglages passe sur un autre appareil ;
  s'il n'en reste aucun, le bandeau de couverture zéro apparaît. Le script resté sur l'appareil protégé n'est pas supprimé et ne fait plus partie du relais, c'est attendu.
- [ ] Détecteur de fumée protégé par mot de passe : il remonte toujours son état (alarme, batterie) et coupe toujours
  les prises ouvertes configurées. Vérifier sur un vrai détecteur : un test qui n'émet pas `smoke.alarm` ne déclenche pas la coupure, ce n'est pas une erreur.
- [ ] Journal de diagnostic : après le scénario (adresse refusée, cible retirée, marque posée et levée), exporter le journal
  (Réglages → Journal → Exporter) puis `grep -c -e 'secret' -e 'Authorization' -e 'admin:' hestia-journal.txt` → `0`
  et `grep -c 'http://[^ ]*@' hestia-journal.txt` → `0` (remplacer `secret` par le mot de passe réellement tapé, et le chemin par celui du fichier exporté).
  Les lignes attendues : « Cible saisie refusée (protégée) : <ip> », « Coupure : N cible(s) protégée(s) retirée(s) pour <ip> »,
  « Coupure à revoir : détecteur <id> on/off », « Relais : N candidat(s) protégé(s) exclu(s) » ; jamais de mot de passe ni d'URL avec identifiants.

## Notifications par appareil (fork, lot D)

Section « Notifications » de l'écran Modifier l'appareil : un interrupteur par type de notification,
stocké dans `notifyMask` (63 = tout activé, valeur par défaut). Couper un type ne change **jamais** le
comportement de l'appareil (coupure, minuteur, planning, présence) : seuls les envois ntfy et les
notifications locales disparaissent. À valider sur un **vrai appareil** avec ntfy activé (plannings,
scripts et volets se relisent via `Schedule.List` ou l'interface web de l'appareil) : l'émulateur
`tools/fake_shelly_https.py` ne gère ni plannings ni scripts et ne sert qu'aux flux HTTPS et mot de passe (C1/C2).

- [ ] La section n'apparaît que dans **Modifier** (jamais au flux d'ajout) et est **absente** pour un détecteur de fumée (qui n'est jamais filtré, son relais ntfy non plus).
- [ ] Prise (relais) : jusqu'à cinq interrupteurs (Début de planning, Fin de planning, Coupure sur seuil, Fin de minuteur, Simulation de présence) ; « Coupure sur seuil » seulement si l'appareil a scripts **et** mesure de puissance, « Simulation de présence » seulement avec scripts.
- [ ] Variateur : **deux** interrupteurs seulement (Début / Fin de planning). Volet : **un seul** (Mouvements programmés du volet).
- [ ] Prise, « Fin de planning » coupé : au prochain déclenchement, le ntfy de **début** arrive, celui de **fin** non, et la prise s'éteint quand même à l'heure de fin (vérifier les appels `HTTP.Request` du planning dans `Schedule.List` ou l'interface web).
- [ ] Prise, « Début de planning » coupé : même vérification, côté début.
- [ ] Planning avec seuil **en cours** (créneau actif) : seul **ce** planning attend, tout le reste de l'appareil (autres plannings, présence, événements de volet, minuteur bouton) est réécrit **tout de suite** ; la note « Appliqué au prochain lancement… » s'affiche aussitôt (en direct, sans quitter l'écran) ; journal « Notifications <id> : planning <ids> en cours, réécrit au prochain lancement » ; le planning en cours n'est pas réécrit (sa coupure reste armée, mêmes ids dans `Schedule.List` et `Script.List`) ; au lancement suivant, hors créneau, il est réécrit et la note disparaît (encore en créneau : à nouveau sauté, la note reste).
- [ ] Même créneau actif, mais **ntfy coupé ou sujet changé** dans Réglages, ou **canal renommé** : prend effet aussitôt sur tout l'appareil sauf le planning en cours, qui suit au lancement suivant (même ligne de journal, même note dans Modifier).
- [ ] Appareil injoignable au moment du changement (ou réécriture en échec) : même note, changement rattrapé au prochain lancement de l'appli une fois l'appareil revenu ; journal « Notifications <id> : resynchronisation reportée (injoignable) » (ou « échec d'une réécriture », avec en plus « réécriture échouée (…) ») ; au lancement suivant, une seule ligne globale « Notifications : N rattrapage(s) appliqué(s) » (aussi quand N = 0), pas de ligne par appareil.
- [ ] Changement appliqué sur l'appareil **tout de suite**, en arrière-plan, sans bouton supplémentaire : relire l'appareil (interface web) après quelques secondes.
- [ ] « Fin de minuteur » coupé : plus de ntfy à la fin d'un minuteur, mais le minuteur coupe toujours la prise à l'échéance. Un minuteur déjà en cours n'est pas réécrit : le nouveau choix s'applique dès le prochain démarrage de minuteur.
- [ ] « Coupure sur seuil » coupé : plus de ntfy sur coupure, la coupure sur seuil a toujours lieu (un minuteur déjà en cours garde son ancien texte, le choix vaut dès le prochain démarrage).
- [ ] « Simulation de présence » coupé : la présence bascule toujours la prise, sans notification.
- [ ] Volet, « Mouvements programmés » coupé : une ouverture / fermeture programmée s'exécute **sans** aucun ntfy ni notification locale (les appels `HTTP.Request` ont disparu des tâches du volet dans `Schedule.List`).
- [ ] **Notifications locales** (Réglages, si activées) filtrées de la même façon : un type coupé ne poste plus de notification sur le téléphone, y compris pour les bornes de planning.
- [ ] ntfy **et** notifications locales tous deux désactivés dans Réglages (un seul des deux suffit à ne pas afficher la note) : la section affiche « Les notifications sont désactivées dans les Réglages. » et reste cohérente.
- [ ] Sauvegarde JSON : le `notifyMask` est exporté et restauré ; une **ancienne sauvegarde** (sans ce champ) se restaure avec tout activé (63).
- [ ] Mise à jour depuis une base v21 : appareils conservés, `notifyMask` à 63 partout (vérification manuelle, pas de banc de migration Room automatisé).
- [ ] Scripts de coupure en version de notification **2** déjà présents sur un appareil : réécrits en version **3** par la mise à niveau quotidienne, sans toucher à un planning en cours : journal « Planning … : script de coupure mis à niveau (v2→v3) » pour un planning à seuil, « Minuteur bouton @ <ip> : texte de coupure périmé, réalignement » pour un minuteur bouton.
- [ ] Journal de diagnostic : « Notifications <id> : masque <n> » à chaque changement, plus les lignes de report / rattrapage ci-dessus ; aucun secret.

## Fiabilité — lot 1 (fork, 2026-12-22)

Corrections reprises de la relecture d'upstream 3.0.0, réécrites pour le fork. Vérifiées ici par les
tests unitaires seulement (`SmokeWebhookSyncTest`, `NtfySetupTest`, `BackupValidationTest`,
`PlanningWritesTest`, `StandDownScriptTest`) : les points ci-dessous demandent un **vrai appareil**
(ou `tools/fake_shelly_https.py` quand c'est indiqué).

**Détecteur de fumée**

- [ ] Changer le sujet ntfy, réveiller le détecteur : journal « Webhooks hestia_smoke sur … : n créé(s), n retiré(s) » ;
  `Webhook.List` du détecteur montre exactement 3 webhooks `hestia_smoke`, jamais 0 ni 6 une fois la passe finie.
- [ ] Rejouer la même resynchronisation sans rien changer : aucune écriture de webhook (rien au journal).
- [ ] Débrancher toutes les prises relais, réveiller le détecteur : journal « aucun relais joignable à l'instant,
  webhooks laissés en place » ; ses webhooks sont intacts. Rebrancher une prise, réveiller : relais de nouveau visé.
- [ ] Changer le sujet ntfy, puis couper et rétablir le courant de la prise relais : un test d'alarme arrive bien sur le
  **nouveau** sujet (le sujet survit au redémarrage de la prise).
- [ ] Coupure sur alarme : décocher une prise, enregistrer → `Webhook.List` ne montre qu'un webhook `hestia_smoke_cutoff`,
  avec la nouvelle liste.

**Installation neuve ou importée (ntfy jamais réglé)**

- [ ] Téléphone A avec ntfy réglé, plannings et minuteur de bouton notifiés. Exporter, importer sur un téléphone B neuf :
  message « Configuration restaurée. Si vous utilisez ntfy, ressaisissez votre sujet… ». Ouvrir le Tableau de B :
  journal « ntfy @ … : jamais réglé ici, appareil laissé tel quel » ; les notifications de A arrivent toujours.
- [ ] Sur B, activer ntfy **sans** coller de sujet : rien n'est réécrit. Coller le sujet : resynchronisation normale.
- [ ] Sur B avec un détecteur : journal « Relais fumée : ntfy jamais réglé ici… », le relais posé par A relaie toujours.

**Sauvegarde**

- [ ] Importer un fichier avec une adresse `192.168.1.96:8080`, un type inconnu ou deux fois la même adresse et le même
  canal : « Fichier invalide ou incompatible. », la liste d'appareils est **inchangée**, journal « Import refusé : … ».

**Plannings**

- [ ] Prise avec 10 scripts : modifier l'heure d'un planning avec seuil → enregistré (script de coupure réécrit en place,
  même numéro dans `Script.List`).
- [ ] Prise pleine, **créer** un planning avec seuil : « Cet appareil n'a plus de place pour un script de coupure de plus… ».
- [ ] Quitter l'écran pendant « Enregistrement » d'un planning : `Schedule.List` montre bien les deux programmes, pas d'allumage seul.
- [ ] Planning avec seuil dont la lecture du script échoue (faux appareil : `Script.GetCode` en erreur) : ligne
  « Seuil de coupure pas encore relu… », édition et pause inactives, suppression possible ; le seuil réapparaît à la lecture suivante.
- [ ] Planning Unique : après son extinction, appli fermée, `Schedule.List` ne contient plus ses deux programmes.

**Présence, « couper pour aujourd'hui »**

- [ ] Présence 22:00 → 01:30, coupée pour aujourd'hui à 21:00 : la lampe ne se rallume ni à minuit, ni à 1 h, ni à
  l'heure du changement de jour UTC ; elle reprend normalement le lendemain soir.
- [ ] Même scénario avec un minuteur de bouton sur le canal : le bouton arme son minuteur jusqu'à la même échéance, plus après.

**Minuteur avec coupure sur seuil**

- [ ] Faux appareil refusant `Script.Create` : lancer « sans limite de durée » avec seuil → la prise est rééteinte et le
  Tableau affiche « La coupure automatique n'a pas pu être installée… ». Prise injoignable : « La prise n'a pas répondu… ».

## Fiabilité — lot 2 (fork, 2026-12-22)

Vérifié ici par les tests unitaires (`PlanningWritesTest`, `StandDownScriptTest`, `PlanningRefreshTest`) et, pour le
script relais, par une exécution sous Node. Les points ci-dessous demandent un **vrai appareil**.

**Planning désactivé sur l'appareil**

- [ ] Depuis l'interface web de la prise, désactiver les programmes d'un planning : dans Configurer il est estompé avec
  « Désactivé sur l'appareil : ce créneau n'a pas lieu… », jamais « En cours », bouton pause inactif ; la tuile ne dit pas « Planifié ».
- [ ] Modifier son heure depuis Hestia : `Schedule.List` montre les nouveaux programmes toujours `enable:false`.
- [ ] Le réactiver depuis l'interface web : il redevient normal à la lecture suivante.

**Alarme fumée**

- [ ] Au premier lancement après la mise à jour : journal « Relais fumée : mise à niveau vers la version 2 », le code du
  script `hestia_smoke_relay` contient `Priority: "urgent"`.
- [ ] Alarme réelle (ou fumée d'essai) avec deux prises relais : **une seule** notification, en priorité urgente avec le
  pictogramme d'alarme (appli ntfy 1.22.2 ou plus). Test du détecteur et fin d'alarme : priorité normale.
- [ ] Vérifier sur ntfy.sh que l'identifiant de la notification ne contient pas l'adresse MAC du détecteur.

**Firmware**

- [ ] Bandeau « Maj dispo » affiché, installer la mise à jour depuis l'interface web, puis « Vérifier » dans Hestia :
  le bandeau disparaît tout de suite.
- [ ] Prise débranchée au lancement, puis rebranchée et appli relancée le même jour : sa vérification a lieu (journal « Firmware … »).
- [ ] En 4G/5G avec le repli Cloud : pas de bandeau sur la tuile ; Modifier affiche « L'appareil ne répond pas sur le réseau local… »
  à la place de Vérifier et Redémarrer.

**Charge réseau du Tableau**

- [ ] Journal ou capture réseau, Tableau ouvert sur un bloc 4 prises : `Schedule.List` au plus une fois par canal toutes
  les 30 s, plus rien pour une prise débranchée.
- [ ] Créer un planning dans Configurer, revenir au Tableau : la tuile le reflète au relevé suivant (≤ 5 s), pas après 30 s.
- [ ] Présence en cours : la tuile passe à « Présence » à l'heure dite, et en sort à la fin, sans relancer l'appli.

## Semaines A / B (fork, 2026-12-22)

Idée reprise d'upstream 2.19.0, réécrite pour le fork ; la clé écrite sur l'appareil (`hestia_wk_<canal>`) garde
volontairement le même format, pour qu'un appareil partagé avec l'appli d'origine montre les mêmes semaines.
Vérifié par les tests unitaires (`PlanningWeekTest`) et sur `tools/fake_shelly_https.py`, qui gère désormais
`Schedule.*` et `KVS.*` (les programmes ne s'y exécutent pas). Les points marqués **vrai appareil** en demandent un.

- [ ] Créer un planning « Semaine A » : le choix « En cours : Semaine A » apparaît en haut des plannings ;
  `KVS.GetMany` montre `hestia_wk_0` = `{"cur":"a","a":[n,n],"b":[]}`.
- [ ] Créer un planning « Semaine B » aux mêmes heures : accepté (pas de conflit entre A et B), affiché
  « Semaine B · inactif, une autre semaine est en cours », ses deux programmes sont `enable:false`.
- [ ] Un planning « Toutes les semaines » aux mêmes heures qu'un planning A : refusé pour conflit.
- [ ] Passer en semaine B hors de tout créneau : pas de confirmation ; les programmes A passent à `enable:false`,
  les B à `enable:true`, la clé à `"cur":"b"`.
- [ ] **Vrai appareil** — passer en B pendant un planning A en cours : confirmation « la prise sera éteinte tout de
  suite », puis la prise s'éteint ; passer vers une semaine dont un planning couvre l'heure : elle s'allume.
- [ ] **Vrai appareil** — couper le Wi-Fi de la prise au milieu d'une bascule : message « La semaine n'a pas été changée… »,
  et `Schedule.List` retrouve l'état d'avant.
- [ ] Modifier un planning B (heure) : il reste en semaine B, la clé porte ses nouveaux numéros et plus les anciens.
- [ ] Mettre en pause un planning B puis le reprendre : il revient en semaine B.
- [ ] Supprimer le dernier planning de semaine : la clé `hestia_wk_0` disparaît, le choix de la semaine aussi.
- [ ] Supprimer un programme d'un planning de semaine depuis l'interface web, rouvrir Configurer : journal
  « Semaines @ … : numéros disparus retirés de la clé ».
- [ ] Remplir l'appareil à 20 programmes (10 plannings, toutes sorties confondues) : « Ajouter » est grisé avec
  « Cet appareil est plein… ».
- [ ] Tableau : la feuille rapide d'une prise avec plannings de semaine montre le même choix ; il est grisé pendant
  la bascule ; il est absent pour une prise vue par le repli Cloud.
- [ ] Bloc multiprises : chaque sortie a sa propre semaine (`hestia_wk_0`, `hestia_wk_1`…).
- [ ] Mise à jour depuis une version précédente avec un planning en pause : il est toujours là (base v22 → v23).
- [ ] **Vrai appareil, avec upstream Hestia ≥ 2.19.0 sur un autre téléphone** : les deux applis montrent les mêmes semaines.

## Passer la prochaine fois, et modification sur appareil plein (fork, 2026-12-22)

Idées reprises d'upstream 3.0.0 et 3.1.0, réécrites pour le fork. Vérifié par les tests unitaires
(`PlanningSkipTest`) ; `tools/fake_shelly_https.py` permet d'essayer les écrans et de lire les programmes posés,
mais il ne les exécute pas : les points **vrai appareil** demandent une vraie prise.

**Passer la prochaine fois**

- [ ] Planning récurrent hors de son créneau : bouton « Passer la prochaine fois », confirmation avec le jour et
  l'heure du créneau. Après validation : ligne « Prochain créneau passé · reprise … », le planning n'est plus « en cours »
  à l'heure dite ; `Schedule.List` montre ses deux programmes `enable:false` et un troisième programme daté
  (fin du créneau + 1 min) avec deux `Schedule.Update … enable:true` puis un `Schedule.Delete` de lui-même.
- [ ] Pendant le créneau d'un planning : le bouton est grisé. Unique et présence : pas de bouton.
- [ ] Annuler le saut : les deux programmes repassent à `enable:true`, le programme de reprise disparaît.
- [ ] **Vrai appareil** — laisser passer l'heure de reprise, appli fermée : les deux programmes sont réactivés et le
  programme de reprise a disparu ; le créneau suivant a bien lieu.
- [ ] **Vrai appareil** — prise débranchée à l'heure de reprise, puis rebranchée : à l'ouverture de Configurer, journal
  « reprise du … manquée, planning … réactivé ».
- [ ] Planning passé, puis changement du sujet ntfy (réécriture à l'identique) : le saut est toujours là, sur les
  nouveaux numéros de programmes.
- [ ] Planning passé, puis modification de son heure : le saut disparaît, le planning est actif.
- [ ] Planning de semaine A passé, puis passage en semaine B : son programme de reprise est retiré ; il ne se
  réactive pas tout seul pendant la semaine B.
- [ ] Supprimer ou mettre en pause un planning passé : le programme de reprise est retiré avec lui.
- [ ] Appareil à 20 programmes : « Passer un créneau demande un programme libre… ».

**Modifier un planning sur un appareil plein**

- [ ] Appareil à 20 programmes : modifier l'heure d'un planning → enregistré ; `Schedule.List` montre les **mêmes**
  numéros de programmes avec la nouvelle heure.
- [ ] **Vrai appareil** — couper le Wi-Fi de la prise au milieu de cette modification : message d'erreur, et les deux
  programmes sont revenus à leur ancienne heure (journal « programmes remis comme avant »).
- [ ] Appareil plein, changer une présence en planning précis : refusé avec « Cet appareil est plein… ».
