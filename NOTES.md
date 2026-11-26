# Notes de fork (ATM10 To The Sky, NeoForge 1.21.1)

Fork de SharedWorld (MIT, copyright "SharedWorld contributors", voir `LICENSE`).
Chemins relatifs à la racine du dépôt. Le code client partagé vit dans
`packages/fabric/src/main/java/link/sharedworld/` (abrégé `sw/` ci-dessous) ;
le sous-projet `packages/fabric/neoforge` le recopie au build
(`prepareSharedSources`) et y ajoute deux classes : `NeoForgePlatform` et
`SharedWorldNeoForgeClient`.

## 1. Comment le mod choisit l'hôte

Le choix est fait **par le backend**, pas par le client. Le client ne fait
qu'appliquer la décision.

- Client : `sw/SharedWorldSessionCoordinator.java` appelle
  `SharedWorldApiClient.enterSession(worldId, waiterSessionId, ackUnclean)`
  (`POST /worlds/{id}/session/enter`). La réponse porte une `action` :
  - `connect` : un hôte est en ligne, on rejoint son adresse (`joinTarget`).
  - `host` : on devient l'hôte, avec une `HostAssignment` (`runtimeEpoch` +
    `hostToken`), puis `SharedWorldHostingManager.beginHosting(...)`.
  - `wait` : quelqu'un est en train de démarrer ou de rendre la main, on
    devient « waiter » et on interroge `observeWaiting` (ou on reçoit un push
    WebSocket via `realtime/SharedWorldPushChannel`).
  - `warn-host` : le dernier hôte a coupé sans finaliser, l'écran
    `UncleanShutdownWarningScreen` demande de confirmer.
- Backend : `packages/server/crates/sw-core/src/realtime/coordinator.rs`
  (`enter_session`, `claim_host`, `resolve`) et
  `runtime_protocol.rs::choose_preferred_candidate`.
  - Aucun runtime et aucun candidat : le premier arrivé prend le bail
    (`claim_host`).
  - Sinon le joueur est inscrit comme waiter. Quand le runtime se libère, le
    candidat est choisi parmi les waiters **frais** (rafraîchis il y a moins de
    20 s) : **le propriétaire du monde d'abord**, puis le membre le plus ancien
    (`joined_at`), puis l'UUID.
  - Conséquence pour `/handoff <joueur>` : le backend public ne permet pas de
    désigner un successeur. À deux joueurs, ce n'est pas bloquant : si seul le
    joueur visé est en attente, c'est lui qui est élu.
- Bail de l'hôte : phases `host-starting` → `host-live` → `host-finalizing`.
  Heartbeat toutes les 30 s (`heartbeatHost`), bail live 150 s, bail
  starting/finalizing 90 s sans progrès, grâce de 30 s après la coupure du
  WebSocket de l'hôte (`timing.rs`, `HOST_DISCONNECT_GRACE_MS`).

## 2. Changement d'hôte (handoff)

Il n'existe pas de transfert direct d'hôte à hôte. Un changement d'hôte se
fait en deux temps : l'hôte courant **libère** le monde, puis un waiter est
**élu** et redémarre le monde chez lui.

1. Départ de l'hôte : `sw/host/SharedWorldReleaseCoordinator.java`, machine à
   états persistée sur disque (`SharedWorldReleaseStore`, phases dans
   `SharedWorldReleasePhase`), donc reprise possible après un crash :
   - `beginGracefulDisconnect` (écran de déconnexion) ouvre un `ReleaseRecord` ;
   - `scheduleBeginFinalization` : `POST /worlds/{id}/begin-finalization`, le runtime
     passe en `host-finalizing` ;
   - `requestLocalDisconnect` : fermeture du serveur intégré ;
   - `scheduleUpload` : `hostControl.uploadFinalReleaseSnapshot` envoie le
     snapshot final (voir section 3) ;
   - `scheduleCompleteFinalization` : `POST /worlds/{id}/complete-finalization`, le
     backend retire le runtime (`retire_runtime`) et désigne le candidat suivant.
   - En cas d'abandon, `releaseHost(graceful=false)` : le prochain hôte verra
     l'avertissement « arrêt non propre ».
2. Côté invités : `sw/SharedWorldGuestRuntimeWatcher.java` +
   `SharedWorldGuestRuntimeWatchLogic.java` détectent la fin de l'époque
   (push WebSocket ou battement de 15 s) et relancent le flux de reconnexion
   du `SharedWorldSessionCoordinator` (ils deviennent waiters).
3. Nouvel hôte : `sw/host/SharedWorldHostingManager.java`
   - `beginHosting` → `prepareAndOpen` : `WorldSyncCoordinator.ensureSynchronizedWorkingCopy`
     télécharge le dernier snapshot dans la copie de travail
     (`sync/ManagedWorldStore`), puis ouvre le monde en solo ;
   - `publishIfNeeded` : publication LAN + tunnel e4mc (ou adresse fixe via
     `CustomJoinAddressPolicy`, utile plus tard pour une IP directe) ;
   - `driveJoinTargetAcquisition` / `confirmHostSession` : le heartbeat envoie
     le `joinTarget` au backend, le runtime passe `host-live`, les waiters
     reçoivent `connect`.
   - `SharedWorldGuestCacheWarmer` pré-télécharge les snapshots chez les
     invités pour raccourcir ce délai.
4. Pendant la session : autosave toutes les 5 minutes
   (`HostingManager.uploadSnapshot`, capture via
   `WorldSnapshotCaptureCoordinator`).

## 3. Synchronisation des fichiers du monde

Code : `sw/sync/`, point d'entrée `WorldSyncCoordinator.uploadSnapshot` et
`ensureSynchronizedWorkingCopy`.

- Scan canonique (`WorldCanonicalizer.scanCanonical`) : hachage SHA-256 de tous
  les fichiers, avec un cache (`WorldScanCache`) ; données du joueur hôte rendues
  neutres. Les fichiers listés dans `LocalOnlyPaths` (Distant Horizons, Voxy, ...)
  ne sont jamais envoyés.
- Empaquetage : les régions (`.mca`) sont regroupées en « region bundles »,
  le reste dans un pack `non-region` (`SharedWorldPack`), découpé en shards
  par dossier racine si trop gros (`SyncPathRules`).
- Plan d'envoi : `prepareUploads` (`POST /worlds/{id}/uploads/prepare`) envoie les
  descripteurs (hash, taille) et la liste des mods de l'hôte ; le backend
  répond ce qui existe déjà (déduplication par contenu).
- Deltas : `ArtifactDeltaEngine`, diff binaire façon rsync contre la base
  locale (`ensureRegionBaselines` / `ensurePackBaseline`).
- Transfert : le backend renvoie des **URL présignées** (S3/R2) ou passe par
  son relais (Drive). Les octets du monde vont directement du client vers le
  bucket. Les **clés S3/R2 sont stockées sur le backend** (chiffrées), pas dans
  le mod : `packages/server/crates/sw-core/src/storage/s3.rs`.
- Finalisation : `finalizeSnapshot` crée un snapshot immuable côté backend. Si
  rien n'a changé, l'envoi est sauté. Le backend garde **un historique de
  snapshots** (`listSnapshots`, `restoreSnapshot`, `deleteSnapshot` dans
  `SharedWorldApiClient`), point d'appui pour la sauvegarde avant handoff.
- Téléchargement : `downloadPlan` puis `DownloadPlanApplier` (vérification des
  hashes, déplacements atomiques, suppression des fichiers en trop).

## 4. Authentification du client auprès du backend

Code : `sw/api/SharedWorldApiClient.java` (`ensureSession`,
`establishCertificateSession`).

- Pas de mot de passe ni de jeton Microsoft envoyé. Le client utilise les
  **clés de profil signées par Mojang** (les mêmes que pour la signature du
  chat) :
  1. `POST /auth/challenge` → un `serverId` (nonce) ;
  2. `POST /auth/complete-cert` avec l'UUID, le nom, la clé publique, sa date
     d'expiration, la signature Mojang de la clé (`keySignature`) et la
     signature du nonce par la clé privée (`SHA256withRSA`) ;
  3. le backend vérifie la chaîne Mojang et renvoie un jeton de session, puis
     chaque requête porte `Authorization: Bearer <token>`. En cas de 401 le
     client se réauthentifie une fois.
- Le jeton est persisté localement par backend + UUID (`sessionPersistence`).
- Mode dev : `-Dsharedworld.devAuthSecret` → `/auth/dev-complete` (backend
  local seulement).
- Les membres sont identifiés par **UUID Minecraft** ; les invitations
  (`createInvite` / `redeemInvite`) ajoutent un membre au monde.
- Opérations d'hôte : en plus du jeton, elles exigent le couple
  `runtimeEpoch` + `hostToken` reçu à l'élection (`matches_host_authorization`).
- Accès au serveur de l'hôte : le serveur intégré tourne en mode en ligne
  (authentification Mojang classique) ; la liste blanche est forcée à « off »
  (`forceWhitelistOff`) car « l'appartenance au monde est la seule autorité ».
  Je n'ai pas trouvé de filtre de connexion par appartenance dans le mod
  principal : l'accès repose sur le secret de l'adresse e4mc, distribuée par le
  backend aux seuls membres. À confirmer.

## 5. Build et tests (phase 0)

Outil choisi : **gradlew.bat sous Windows natif** avec le JDK 21 Adoptium
(WSL n'apporte rien ici, et la seule distribution installée est Kali, arrêtée).
Le sous-projet NeoForge a son propre wrapper (Gradle 9.4.1) mais pas de
`gradlew.bat` : il a été copié depuis la racine (script générique).

Le bucket par défaut est 1.21.11 : il faut **forcer `1.21.1`**.

```powershell
cd packages\fabric\neoforge
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.5.11-hotspot"
.\gradlew.bat --no-daemon "-PsharedworldMcBucket=1.21.1" jar    # environ 3 min au premier build
.\gradlew.bat --no-daemon "-PsharedworldMcBucket=1.21.1" test   # environ 1 min
```

Jar produit : `packages/fabric/neoforge/build/libs/worldrelay-0.5.4+worldrelay.1+mc1.21.1-neoforge.jar`
(mod id `worldrelay`, nom affiché « WorldRelay » ; la version garde la base 0.5.4 car le backend public
active S3/R2 et l'envoi direct seulement pour un client >= 0.5.0 / 0.4.0)
(dépendance requise en jeu : e4mc NeoForge, version testée `6.2.1-neoforge`
d'après `buckets.json`).

Tests avant toute modification (2026-11-26, bucket 1.21.1) : 82 classes,
525 tests, **0 échec, 0 erreur**, 1 ignoré
(`ArtifactDeltaEngineV2Test.pastTwoGiBRoundtripsViaSparseFiles`, ne tourne
qu'avec `-Dsharedworld.test.hugeDelta=true`). Les tests marqués
`integration` sont exclus par le build. Les tests Rust du backend n'ont pas été
lancés (on n'héberge pas le backend).

## 6. Ajouts du fork WorldRelay

Code propre au fork : `packages/fabric/neoforge/src/main/java/link/sharedworld/worldrelay/`
(tests : `packages/fabric/neoforge/src/test/java/`). Le code partagé d'origine
est touché le moins possible.

### Vérification du modpack (`WorldRelayModCheck`, `ModFingerprint`)
- Tâche de configuration NeoForge sur le serveur intégré de l'hôte, seulement
  pour un monde géré et pas pour la connexion de l'hôte lui-même.
- L'hôte envoie sa liste `modid@version` (Minecraft et NeoForge inclus) et sa
  liste d'exclusions (`config/worldrelay-mod-ignores.txt`). **La comparaison se fait
  chez l'invité** : il écrit le détail complet dans `worldrelay/mod-differences.txt`
  et renvoie seulement son empreinte SHA-256 et un résumé (10 lignes par
  rubrique), car un paquet invité vers hôte est limité à 32 767 octets.
- L'hôte compare les empreintes : égales, l'invité entre ; sinon il est
  déconnecté avec le résumé (clé `worldrelay.modcheck.mismatch`, traitée comme un
  renvoi volontaire, donc pas de reconnexion automatique).
- Canal optionnel : WorldRelay ne bloque jamais la connexion à d'autres serveurs ;
  un invité sans WorldRelay est refusé par la tâche (`worldrelay.modcheck.missing_worldrelay`).

### Sauvegarde avant changement d'hôte (`WorldRelayBackups`, `WorldRelayCommands`)
- Logique dans le code partagé (`packages/fabric/src/main/java/link/sharedworld/worldrelay/WorldRelayBackups.java`,
  sans dépendance Minecraft), commandes dans le sous-projet NeoForge.
- Quand l'hôte rend la main, juste après l'envoi final
  (`SharedWorldHostingManager.uploadFinalReleaseSnapshot`), une copie complète
  de la copie de travail part en arrière-plan vers
  `worldrelay/backups/<worldId>/<yyyyMMdd-HHmmss>/` (caches locaux Distant
  Horizons/Voxy et `session.lock` exclus). Le nouvel hôte n'attend pas.
- Tout ce qui réécrit la copie de travail sur cette machine
  (`WorldSyncCoordinator.ensureWorkingCopy` : démarrage d'hôte, pré-téléchargement
  invité, export) attend d'abord la fin de cette copie.
- Rotation : `backupsToKeep` dans `config/worldrelay.properties` (3 par défaut).
- Commandes client (hôte ou invité, sur le monde partagé en cours) :
  `/worldrelay backups`, `/worldrelay restore`, `/worldrelay restore confirm`,
  `/worldrelay restore cancel`. La restauration s'applique **la prochaine fois que
  ce joueur héberge** : la copie de travail est remplacée, puis publiée comme
  nouveau snapshot (chemin « modifications locales » existant). Une reprise
  après crash passe avant ; la restauration attend alors l'hébergement suivant.
- Limites : la sauvegarde n'existe que sur le PC de l'hôte qui est parti ; si le
  jeu est fermé pendant la copie, cette sauvegarde-là est perdue (le dossier
  `.partial` est nettoyé à la suivante).

### Changement d'hôte planifié (`/handoff`, `WorldRelayHandoff`, `HandoffCountdown`)
- `/handoff <joueur> [secondes]` (30 par défaut, 5 à 300) et `/handoff cancel`,
  réservés à l'hôte, cible connectée et différente de l'hôte.
- Compte à rebours côté serveur intégré : barre de boss + messages de chat
  (20, 10, 5..1 s) visibles par tous, y compris ceux qui arrivent en cours.
  Annulé si la cible part ou si le serveur s'arrête.
- À zéro : même chemin que « Sauvegarder et quitter » (`ClientCompat.disconnectFromWorld`
  intercepté par `SharedWorldDisconnectHook`), donc envoi final, sauvegarde
  locale (point c), puis élection par le backend parmi les joueurs en attente.
- Limite : le backend public ne permet pas de désigner le successeur (préférence
  propriétaire, puis attente la plus ancienne). À deux joueurs, la cible est le
  seul candidat ; au-delà, la commande avertit.
- Non testé en jeu à deux (nécessite deux comptes) ; seule la logique du compte
  à rebours a des tests unitaires.

## 7. Étude : nœud sans joueur (serveur Oracle ARM), sans code

### 7.1 Ce qui dépend du client Minecraft
- **Purement client, à réécrire ou abandonner** : tous les écrans (`screen/`),
  `SharedWorldReleaseCoordinator` (machine d'état pilotée par `Minecraft.tick`,
  écran de sauvegarde, déconnexion locale), `SharedWorldHostingManager`
  (ouvre le monde via le serveur intégré, `Minecraft.getInstance()`),
  `WorldSnapshotCaptureCoordinator` (sauvegardes de fond du serveur intégré),
  les mixins de déconnexion / pause / e4mc, `WorldRelayCommands`, et l'arrêt via
  `ClientCompat.disconnectFromWorld` dans `WorldRelayHandoff`.
- **Réutilisable tel quel sur un serveur dédié** (aucune classe client) :
  toute la synchro `sync/` (`WorldSyncCoordinator`, `ArtifactDeltaEngine`,
  `DownloadPlanApplier`, `LocalOnlyPaths`, packs, cache de scan), les
  politiques `host/*Policy`, `SharedWorldReleaseStore`,
  `SharedWorldServerIdentity`, `ModFingerprint`, `WorldRelayBackups`,
  `HandoffCountdown`, la vérification des mods (`WorldRelayModCheck` est déjà côté
  serveur), et le protocole backend (`api/` hors authentification).
- **À découpler** (petites dépendances) : `SharedWorldApiClient` (lit
  `Minecraft.getUser()` et la clé de profil pour s'authentifier) et
  `ManagedWorldStore` (lit `gameDirectory`) : il suffit d'injecter le dossier et
  un fournisseur d'identité.
- **e4mc** : côté client, le tunnel est ouvert quand le monde est « ouvert au
  LAN ». Sur un serveur dédié, on publierait plutôt une adresse directe (le
  code a déjà `CustomJoinAddressPolicy`, pensé pour Tailscale / VPN).

### 7.2 Authentification d'un serveur sans joueur
Le backend identifie les membres par UUID Minecraft prouvé par la clé de profil
signée par Mojang (`/auth/complete-cert`). Deux options :

1. **Compte Minecraft dédié (« bot »)** membre du monde. Le serveur fait une fois
   la connexion Microsoft par code d'appareil, garde le jeton de
   rafraîchissement (fichier hors dépôt, ignoré par git), récupère sa clé de
   profil et signe le nonce comme un client. Reste compatible avec le backend
   public. Coût : un compte Java en plus ; jeton à protéger ; si le bot est
   propriétaire, il est toujours élu en premier (à éviter : laisser un joueur
   propriétaire).
2. **Verrou dans R2, sans le backend** : le serveur et nos clients lisent et
   écrivent les snapshots directement dans notre bucket R2, avec un objet
   `lock` posé par écriture conditionnelle (If-None-Match / If-Match + bail
   avec date d'expiration ; support exact par R2 à vérifier). Plus de dépendance au backend public, mais : il
   faut notre propre stockage (les snapshots actuels sont dans le stockage du
   backend public, non accessible directement), réécrire la partie élection /
   bail côté client, et gérer nous-mêmes les clés R2 sur chaque machine (donc
   des secrets distribués aux joueurs). Incompatible avec « garder le backend
   public » tant qu'on l'utilise.
Recommandation : option 1 tant que le backend public suffit ; option 2 seulement
le jour où on héberge notre backend/stockage.

### 7.3 Connexion des joueurs au nœud
- **IP directe, port 25565** : le serveur publie `ip:25565` (ou un nom DNS)
  comme cible de connexion via le heartbeat (`join_target`, chaîne opaque pour
  le backend). Il faut ouvrir le port dans la liste de sécurité Oracle et le
  pare-feu de l'instance, et garder `online-mode=true` + liste blanche. Le plus
  simple et le plus rapide.
- **Relais e4mc** : évite d'ouvrir un port, mais ajoute de la latence et une
  dépendance à un service tiers ; son fonctionnement en serveur dédié est à
  vérifier. Inutile avec une IP publique Oracle.
- Un nom DNS évite de republier l'adresse si l'IP change.

### 7.4 Effort et plan par étapes
Charge mémoire : ATM10 sur 12 Go et 2 OCPU ARM est juste mais faisable sans
joueurs connectés (précharger peu, pas de Distant Horizons serveur).

1. **Découpler** l'API et le stockage du client (identité et dossier
   injectés), sans changer le comportement. ~1 à 2 jours.
2. **Module serveur dédié** NeoForge (`dist = DEDICATED_SERVER`) : au
   démarrage, authentification du bot, `enter_session`, synchro de la copie de
   travail (code `sync/`), démarrage du monde, heartbeat avec `join_target`
   direct. ~3 à 5 jours.
3. **Libération propre** du serveur : quand un joueur demande à héberger (ou à
   heure fixe), arrêt du monde, envoi final, sauvegarde, fin de finalisation.
   Réutilise `SharedWorldReleasePolicy` et les phases existantes ; boucle pilotée
   par le tick serveur. ~3 jours.
4. **Politique** « hôte de dernier recours » : le serveur ne prend la main que
   si aucun joueur n'héberge, et la rend dès qu'un joueur arrive (il faudrait
   une préférence côté backend que le backend public n'a pas : à défaut, le
   serveur se retire lui-même quand un joueur attend). ~2 jours.
5. **Exploitation** : service systemd, Java 21 ARM, sauvegardes, journaux,
   test de bout en bout à deux. ~2 jours.
Total indicatif : 2 à 3 semaines de travail, dont l'essentiel dans les étapes
2 et 3.
