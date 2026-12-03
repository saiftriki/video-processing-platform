# Distributed Video Processing Platform

**Spécification globale — version 1.2**  
Mini-projet DAR — application répartie de traitement vidéo.

## 1. Objectif et périmètre

Permettre à un utilisateur de déposer des vidéos, de demander des traitements asynchrones et de récupérer les résultats. Les traitements continuent même lorsque l'utilisateur quitte l'interface web. À son retour, il retrouve les états, la progression et les fichiers disponibles.

Le système adopte une architecture client-serveur modulaire avec workers indépendants, une file de tâches commune et un serveur de stockage centralisé. Il ne repose pas sur une architecture microservices.

## 2. Fonctionnalités

- Authentification avec des comptes de démonstration prédéfinis, modification du profil et déconnexion. L'inscription est hors périmètre initial.
- Upload d'une vidéo, consultation de sa liste de vidéos, de ses métadonnées et de sa miniature.
- Redimensionnement vers une largeur et une hauteur choisies ; plusieurs versions d'une même vidéo peuvent coexister.
- Extraction de la piste audio au format MP3.
- Consultation de l'état et de la progression de chaque redimensionnement et de l'extraction audio, même après reconnexion.
- Téléchargement du fichier original, d'une version redimensionnée disponible ou de l'audio extrait.

Chaque utilisateur ne peut consulter et traiter que ses propres vidéos. Une demande de traitement est indépendante de la durée de la session web.

## 3. Architecture et responsabilités

| Élément | Responsabilités |
|---|---|
| Web Client | Interface, formulaires, suivi des traitements et téléchargements. |
| Main Server | Authentification, logique métier, données JSON, orchestration et accès aux fichiers. |
| ActiveMQ Artemis | Une file JMS persistante pour tous les types de jobs. |
| Video Worker | Consommation des jobs, exécution de FFmpeg/FFprobe, suivi et dépôt des résultats. |
| Storage Server | Stockage centralisé et transfert des fichiers via gRPC, sans logique métier. |

Le Main Server contient quatre modules internes :

- **HTTP Server Module** : fichiers statiques, API REST, contrôleurs, authentification et traitement concurrent des requêtes.
- **Video Processing Module** : création des jobs, publication JMS et service gRPC de suivi.
- **Storage Access Module** : client gRPC, métadonnées techniques des fichiers et relais des transferts HTTP.
- **DB Module** : instance unique de `DB`, données métier en mémoire et persistance JSON.

Chaque worker est un processus Java indépendant, exécutable sur la même machine ou une machine distante. Il traite un seul job à la fois. Le Storage Server est également un processus indépendant.

## 4. Technologies et communications

| Technologie | Utilisation |
|---|---|
| Java standard, Maven | Applications backend et gestion des dépendances, sans Spring Boot. |
| `HttpServer`, REST/HTTP | Communication navigateur–Main Server et fichiers statiques. |
| Jakarta Messaging (JMS), ActiveMQ Artemis | Main Server producteur ; workers consommateurs concurrents d'une seule queue. |
| gRPC, Protocol Buffers | Appels unary pour le contrôle et les métadonnées ; streaming pour les fichiers. |
| FFmpeg, FFprobe, `ProcessBuilder` | Traitement multimédia et analyse des fichiers via processus natifs. |
| `ExecutorService` | Exécution concurrente des requêtes HTTP. |
| Jackson, JSON | Sérialisation et persistance des données métier. |
| React, Vite, JavaScript | SPA simple ; build `dist/` servi par le Main Server, sans serveur Node.js en production. |
| Git, GitHub | Collaboration, versionnement et documentation. |

JMS et gRPC sont les deux technologies réparties principales ; REST complète l'accès web. L'acceptation de gRPC comme alternative aux technologies du cours repose sur l'autorisation indiquée par l'étudiant.

## 5. Scénarios principaux

### Upload

Le Main Server authentifie l'utilisateur, valide la requête et génère un identifiant vidéo unique. Il transfère le fichier au Storage Server par gRPC client streaming, sans copie locale permanente ou temporaire. Après confirmation du stockage, il enregistre les métadonnées initiales, puis soumet un job `ANALYZE_VIDEO` pour récupérer les dimensions et générer la miniature. Il retourne l'identifiant vidéo au client. L'analyse peut se poursuivre après la réponse HTTP.

### Traitement asynchrone

Le Main Server valide la propriété de la vidéo et les paramètres, crée le job, persiste son état initial et le publie dans la queue JMS. La réponse HTTP `202 Accepted` confirme l'acceptation de la tâche, sans attendre son résultat.

Un worker consomme le message, récupère l'original par gRPC streaming et le place dans son dossier temporaire. Il lance FFmpeg ou FFprobe avec `ProcessBuilder`, communique l'état et la progression au Main Server par gRPC, puis transfère le résultat au Storage Server. Après confirmation du stockage et de la finalisation durable côté Main Server, il confirme le message JMS et nettoie ses fichiers temporaires.

### Suivi

Le worker transmet la progression environ toutes les secondes. Le navigateur interroge périodiquement l'API REST (environ toutes les deux secondes) pour obtenir les données mises à jour. Les intervalles sont configurables. Les états finaux sont sauvegardés immédiatement ; la progression intermédiaire peut être sauvegardée périodiquement.

### Téléchargement

Le Main Server vérifie les permissions et la disponibilité du fichier, récupère sa taille et son type via gRPC, prépare les headers HTTP (`Content-Type`, `Content-Disposition`, `Content-Length` si connu), puis relaie le flux du Storage Server vers la réponse HTTP. Aucun fichier temporaire n'est créé sur le Main Server. Le transfert utilise une mémoire bornée et le trafic utilisateur passe toujours par le Main Server.

## 6. Jobs et règles métier

Tous les jobs utilisent une seule queue persistante et un identifiant unique `jobId`.

| Type | Paramètres | Résultat |
|---|---|---|
| `ANALYZE_VIDEO` | `videoId` | Métadonnées et `thumbnail.jpg` |
| `RESIZE` | `videoId`, `width`, `height` | `WIDTHxHEIGHT.mp4` |
| `EXTRACT_AUDIO` | `videoId` | `audio.mp3` |

États : `QUEUED`, `PROCESSING`, `COMPLETED`, `FAILED` ; `NOT_REQUESTED` représente un traitement non demandé dans les données vidéo. La progression est comprise entre 0 et 100. Un résultat n'est téléchargeable qu'après confirmation de son stockage complet. Une erreur est enregistrée dans l'état du traitement.

`videos.json` est la référence pour les états visibles et les résultats. `jobs.json` conserve uniquement les jobs actifs ou en attente. À la finalisation, sauvegarder d'abord l'état final de la vidéo, puis supprimer le job actif. Ne pas conserver d'historique complet des jobs.

En cas d'interruption, Artemis peut redistribuer un message non confirmé. La création, la reprise et la finalisation doivent être idempotentes : éviter les traitements concurrents pour une même vidéo et un même résultat, et reconnaître les messages déjà finalisés. Au redémarrage, rapprocher les jobs actifs et leurs états persistés ; republier si nécessaire en utilisant le même identifiant. Les fichiers JSON et JMS ne partagent pas de transaction atomique : prévoir cette réconciliation.

Un worker utilise un seul processus de traitement multimédia à la fois, avec 4 threads d’encodage FFmpeg par défaut, configurables (ce paramètre ne limite pas tous les threads du processus). Les paramètres de concurrence doivent respecter les ressources de la machine.

## 7. Données et persistance

Les données appartiennent exclusivement au Main Server. Les fichiers JSON contiennent des tableaux d'objets ; la classe `DB` les charge dans des maps en mémoire.

| Fichier | Structure mémoire | Clé |
|---|---|---|
| `sessions.json` | `Map<String, Session>` | Token |
| `users.json` | `Map<Integer, User>` | User ID |
| `videos.json` | `Map<String, Video>` | Video ID |
| `jobs.json` | `Map<String, Job>` | Job ID |

Exemples de structures (un objet par entrée) :

**Session**
```json
{"userId": 3, "token": "secure-random-token", "expiresAt": "2026-12-03T12:00:00Z"}
```

**User**
```json
{"id": 3, "name": "Liam Brown", "username": "liam23", "passwordHash": "..."}
```

**Video**
```json
{
  "id": 1,
  "videoId": "966e8d77",
  "name": "Extra_Large_4k",
  "extension": "mov",
  "dimensions": {"width": 3840, "height": 2160},
  "userId": 3,
  "analysis": {"status": "COMPLETED", "progress": 100},
  "extractedAudio": {"status": "NOT_REQUESTED", "progress": 0},
  "resizes": {
    "1920x1080": {"status": "COMPLETED", "progress": 100},
    "640x360": {"status": "PROCESSING", "progress": 45, "jobId": "job-001"}
  }
}
```

**Job**
```json
{
  "id": "job-001",
  "videoId": "966e8d77",
  "type": "RESIZE",
  "parameters": {"width": 640, "height": 360},
  "status": "PROCESSING",
  "workerId": "worker-01"
}
```

Les identifiants courts sont illustratifs ; utiliser des UUID complets pour les vidéos et les jobs. Conserver l’identifiant du dernier job finalisé dans l’état correspondant pour la déduplication.

La classe `DB` possède un constructeur chargeant les fichiers, `update()` pour recharger les données et `save()` pour sauvegarder les données en mémoire. Synchroniser également les opérations de lecture et de modification ; ne pas exposer les collections mutables hors du module. `update()` est réservé à l'initialisation ou à un rechargement contrôlé. Écrire dans des fichiers temporaires avant remplacement des JSON, atomiquement lorsque le système de fichiers le permet. Ne pas réécrire tous les fichiers à chaque mise à jour de progression.

## 8. Stockage multimédia

Le Storage Server possède un dossier `storage/` contenant un sous-dossier par `videoId`. Chaque sous-dossier contient :

- `original.<extension>` : fichier original non modifié ;
- `thumbnail.jpg` : miniature ;
- `WIDTHxHEIGHT.mp4` : une version par résolution produite ;
- `audio.mp3` : audio extrait, si disponible.

Le Storage Server expose `uploadFile()` (client streaming), `downloadFile()` (server streaming), `getFileInfo()` et `deleteFile()` (unary). La suppression est une opération interne ; aucune fonctionnalité de suppression utilisateur n'est imposée en V1.

Utiliser des blocs gRPC configurables (64 Kio initialement), limiter les buffers et gérer la pression du flux. Les uploads sont écrits dans des fichiers temporaires côté stockage puis publiés après réception complète. Les workers utilisent un espace temporaire propre au job et le nettoient en fin de traitement. Le Main Server ne conserve pas de copie multimédia locale.

## 9. Contraintes et extensibilité

- Première version : un Main Server, un Storage Server, un broker et au moins un worker. Ajouter des workers sans modifier la logique métier ni créer de nouvelles queues.
- Configurer les adresses, ports, chemins, identifiants des workers et limites de ressources hors du code source.
- Démonstration sur réseau de confiance ; TLS non obligatoire en V1. Hacher les mots de passe, générer des tokens aléatoires sûrs, contrôler leur expiration et invalider les sessions à la déconnexion.
- Valider la taille et le format des uploads, les dimensions et les chemins de stockage ; empêcher les accès hors du dossier autorisé. Ne pas construire de commande shell à partir d'une entrée utilisateur. Gérer erreurs réseau, délais d'attente, échecs FFmpeg et ressources ouvertes.
- Le clustering du Main Server est hors périmètre V1. Évolution possible : processus primaire centralisant les données et processus HTTP communiquant par gRPC, ou plusieurs Main Servers derrière un répartiteur avec base et sessions partagées. Ne pas partager directement des JSON entre JVM concurrentes ; `synchronized` ne protège qu'un processus. Artemis reste la seule file de distribution.
- Séparer les interfaces de persistance et de stockage de leurs implémentations pour permettre leur évolution.

## 10. Conventions et validation

Le code, les noms de classes, méthodes, variables, packages, champs JSON, contrats Protobuf, endpoints, commentaires de code et messages techniques sont en anglais. La documentation de conception est en français. Utiliser des modules Maven distincts pour les applications indépendantes et mutualiser les contrats réseau. Les versions et l’organisation des packages sont définies dans [PROJECT_STRUCTURE.md](PROJECT_STRUCTURE.md). Les contrats détaillés seront définis dans `communication/`.

La démonstration doit vérifier : connexion, upload et analyse, lancement d'un resize et d'une extraction audio, fermeture puis réouverture du navigateur, progression persistée, téléchargement des résultats, isolation des utilisateurs, gestion d'un échec et exécution de deux jobs par deux workers. Le README décrit le lancement de tous les composants et les prérequis.

### Paramètres validés pour la V1

- Frontend : React avec Vite et JavaScript, appels HTTP via `fetch()`.
- Upload : MP4 et MOV uniquement ; vérifier le contenu avec FFprobe. Limite configurable de 2 Gio (2 147 483 648 octets) par fichier, contrôlée pendant le streaming ; utiliser un compteur `long`.
- Resize : dimensions exactes, sans recadrage ni padding, avec pixels carrés (`setsar=1`). Une modification du ratio peut déformer l’image. Les dimensions doivent être des entiers strictement positifs, pairs et strictement inférieurs aux dimensions originales correspondantes.
- Sorties : MP4/H.264 (`yuv420p`), audio AAC si présent ; extraction MP3 ; miniature JPEG. Conserver le format original à l’upload.
- FFmpeg : 4 threads d’encodage configurables par défaut ; un job actif par worker.
- Valeurs initiales configurables : chunks gRPC de 64 Kio, remontée de progression toutes les secondes, polling web toutes les deux secondes.

Exemple de commande de redimensionnement (arguments transmis séparément à `ProcessBuilder`) :

```bash
ffmpeg -i original.mov -vf "scale=320:240,setsar=1" -c:v libx264 -pix_fmt yuv420p -c:a aac -threads 4 320x240.mp4
```

## 11. Décisions réseau validées

### Ports configurables

| Composant | Port |
|---|---:|
| Main Server — HTTP | 8080 |
| Main Server — gRPC Job Control | 50051 |
| Storage Server — gRPC | 50052 |
| Artemis Core/TCP | 61616 |
| Console Artemis | 8161 |
| Vite (développement uniquement) | 5173 |
| Video Worker | Aucun port d’écoute |

Par défaut, les connexions internes utilisent `localhost`. Les interfaces d’écoute et les adresses des clients sont configurables séparément pour permettre un déploiement sur plusieurs machines. En démonstration locale, limiter l’accès aux interfaces internes au réseau de confiance.

### REST API

Préfixe unique `/api/`, sans version. Authentification par cookie de session opaque `HttpOnly`, `SameSite=Strict`, durée 24 heures. Toutes les routes sauf login nécessitent une session valide.

| Méthode | Route |
|---|---|
| POST | `/api/login` |
| DELETE | `/api/logout` |
| GET | `/api/user` |
| PUT | `/api/user` |
| GET | `/api/videos` |
| POST | `/api/upload-video` |
| PATCH | `/api/video/extract-audio?videoId={videoId}` |
| PUT | `/api/video/resize` |
| GET | `/api/get-video-asset` |

Upload binaire direct (`application/octet-stream`), avec header `Filename` et `Content-Length` si connu. Réponse `201 Created` avec `videoId`. Le resize reçoit `videoId`, `width`, `height` en JSON ; resize et extraction renvoient `202 Accepted` avec `jobId`. Le client consulte les états via `/api/videos`.

L’endpoint unique de fichiers accepte `videoId`, `type` (`original`, `thumbnail`, `audio`, `resize`) et `dimensions` (obligatoire pour `resize`, par exemple `1920x1080`). La miniature est affichée inline ; les autres fichiers sont téléchargés en attachment. Vérifier la propriété et la disponibilité avant tout transfert.

### JMS

Address et queue `video.jobs`, routage `ANYCAST`, queue durable, `TextMessage` JSON persistant (`jobId`, `videoId`, `type`, `parameters`). Session consommateur transactionnelle, `consumerWindowSize=0`, un job actif par worker. Confirmer par `commit()` après finalisation durable ; `rollback()` pour une erreur temporaire. Délai de redistribution : 5 secondes ; maximum 3 tentatives au total. Prévoir une Dead Letter Queue technique pour les messages épuisés ; son traitement exact reste à préciser. Pas de fichier binaire ni de chemin absolu dans le message.

### gRPC

- `StorageService` : `UploadFile` (client streaming), `DownloadFile` (server streaming), `GetFileInfo` et `DeleteFile` (unary). Référence structurée `FileRef` (`video_id`, `filename`) ; validation des chemins par le stockage.
- `JobControlService` : `StartJob`, `UpdateProgress`, `CompleteJob`, `FailJob` (unary). `StartJob` vérifie l’autorisation d’exécuter le job et participe à la déduplication.
- Chunks 64 Kio, taille maximale d’un message entrant 1 Mio, taille des fichiers représentée par `int64`, compression gRPC des fichiers désactivée. TLS interne non obligatoire pour la démonstration de confiance.
- Délais configurables : RPC unary 5 secondes, transfert 30 minutes.

### Autres paramètres validés

Pool HTTP : 16 threads ; sauvegarde périodique des données modifiées : 5 secondes ; états finaux sauvegardés immédiatement ; un worker initial ; JSON UTF-8. Versions exactes des outils et dépendances : voir `PROJECT_STRUCTURE.md`.

### Détails restant à préciser

Les schémas complets des requêtes, réponses et messages Protobuf, les règles de reprise et de gestion de la Dead Letter Queue, les erreurs et les tests des contrats seront définis à l’étape 4.2, après discussion et validation. La compilation conjointe des dépendances reste à vérifier.

