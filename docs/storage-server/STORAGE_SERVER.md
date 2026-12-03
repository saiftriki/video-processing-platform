# Storage Server — Spécification détaillée

Version 1.0 — Étape 4.4 — V1

Références : [spécification globale](../PROJECT_SPECIFICATION.md), [structure du projet](../PROJECT_STRUCTURE.md), [contrats gRPC](../communication/GRPC_CONTRACTS.md).

## 1. Objectif et responsabilités

Le Storage Server est une application Java indépendante qui centralise les fichiers multimédias. Il fournit un service gRPC au Main Server et aux Video Workers. Il assure la validation des références de fichiers, la lecture et l'écriture par streaming, la publication des uploads complets, la consultation des métadonnées techniques et la suppression interne.

Il ne gère ni utilisateurs, ni sessions, ni jobs, ni données JSON, ni traitement FFmpeg/FFprobe. Le Main Server contrôle les autorisations métier. Les workers traitent les fichiers dans leur propre espace temporaire. Une seule instance du Storage Server possède le dossier de stockage en V1.

## 2. Organisation du code

Module Maven `storage-server`, package de base `com.videoplatform.storage`. Dépendance vers `shared-contracts` pour les messages et stubs générés ; transport gRPC Netty et Protobuf selon les versions du parent Maven. Aucun accès direct aux autres modules applicatifs.

| Package | Classe | Responsabilité |
|---|---|---|
| `storage` | `StorageServer` | Initialisation, démarrage, arrêt |
| `storage.config` | `StorageConfig` | Configuration et validation des paramètres |
| `storage.grpc` | `StorageServiceImpl` | Adaptation des RPC, contrôle des flux, statuts gRPC |
| `storage.files` | `FileStorage` | Opérations locales et coordination par fichier |
| `storage.files` | `FilePathResolver` | Validation et résolution sécurisée des références |
| `storage.files` | `UploadSession` | Ressources et état d'un upload actif |

Les packages du tableau sont relatifs à `com.videoplatform`. Les signatures ci-dessous sont indicatives ; elles définissent le comportement attendu, pas des classes complètes prêtes à compiler.

## 3. Configuration

```properties
storage.port=50052
storage.directory=./storage
storage.maxFileSizeBytes=2147483648
storage.chunkSizeBytes=65536
storage.threadPoolSize=8
storage.maxConcurrentTransfers=8
grpc.maxInboundMessageSize=1048576
```

Configuration par défaut dans `src/main/resources/application.properties`, surchargeable par configuration externe ou variables d'environnement selon les conventions du projet. Les tailles de fichiers et compteurs cumulés sont de type `long` (Protobuf `int64`). La taille du chunk doit rester positive et ne pas dépasser la limite contractuelle de 64 Kio. La limite de 2 Gio s'applique à chaque fichier reçu, original ou résultat. Le pool contient 8 threads et la limite globale est de 8 transferts actifs (uploads et downloads cumulés). Les deux paramètres sont indépendants et configurables.

Les clients utilisent les délais validés dans les contrats gRPC : 5 secondes pour les RPC unary, 30 minutes pour un transfert. Compression des fichiers désactivée. TLS interne hors périmètre V1 ; utiliser exclusivement un réseau de confiance, sans exposition publique du port gRPC.

```java
public record StorageConfig(
    int port,
    Path storageDirectory,
    long maxFileSizeBytes,
    int chunkSizeBytes,
    int threadPoolSize,
    int maxConcurrentTransfers
) {}
```

## 4. Organisation physique et références

`storage/` contient un sous-dossier par UUID vidéo complet et un dossier central `storage/.tmp/`. Exemple de dossier vidéo : `storage/966e8d77-1234-4567-89ab-123456789abc/`.

| Nom de fichier | Contenu | MIME |
|---|---|---|
| `original.mp4` | Original MP4 | `video/mp4` |
| `original.mov` | Original MOV | `video/quicktime` |
| `thumbnail.jpg` | Miniature | `image/jpeg` |
| `WIDTHxHEIGHT.mp4` | Version redimensionnée | `video/mp4` |
| `audio.mp3` | Audio extrait | `audio/mpeg` |
| `.tmp/upload-<uuid>.part` (relatif à `storage/`) | Upload non publié | Non accessible par RPC |

Le nom de l'original conserve son extension. Les fichiers publiés sont immuables en V1 : aucune écriture directe ni écrasement. Les dossiers sont créés si nécessaire. Les temporaires et destinations doivent appartenir au même système de fichiers.

`FilePathResolver.resolve(FileRef)` valide l'UUID canonique complet, le nom simple autorisé et les dimensions positives paires pour les noms de resize. Refuser les séparateurs de chemin, chemins absolus, segments `..`, noms arbitraires et liens symboliques. Résoudre sous une racine absolue normalisée, vérifier le confinement et refuser les liens symboliques dans les composants existants du chemin, y compris les dossiers vidéo et temporaires. Le dossier de stockage doit être administré exclusivement par ce serveur et protégé des modifications externes. Ne jamais accepter de chemin absolu fourni par un client. La validation des dimensions par rapport à l'original appartient au Main Server, et la validation du contenu multimédia au traitement vidéo ; le MIME retourné ici est déduit du nom autorisé.

## 5. Interfaces internes

`StorageServer` expose `start()`, `stop()`, `awaitTermination()` et `main(String[] args)`. Il construit les dépendances une fois et les injecte dans le service.

`StorageServiceImpl` étend `StorageServiceGrpc.StorageServiceImplBase` et implémente les RPC générés `uploadFile`, `downloadFile`, `getFileInfo` et `deleteFile`. Réutiliser exactement les messages du contrat `storage.proto`, sans redéfinir de DTO réseau.

```java
// FileStorage — proposed method signatures
public UploadSession beginUpload(FileRef file, Long expectedSize);
public void writeChunk(UploadSession session, byte[] data);
public FileInfo completeUpload(UploadSession session);
public void abortUpload(UploadSession session);
public InputStream openDownload(FileRef file);
public FileInfo getFileInfo(FileRef file);
public boolean deleteFile(FileRef file);
```

`openDownload` retourne un flux dont la fermeture libère aussi la réservation de lecture, y compris en cas d'erreur. `beginUpload` réserve la destination et crée un temporaire unique. `abortUpload` est idempotente ; elle ne supprime jamais un fichier déjà publié. Les erreurs I/O remontent au service sous une forme explicite et sont converties en statuts gRPC.

```java
// UploadSession — internal state
private final FileRef file;
private final Path temporaryPath;
private final OutputStream outputStream;
private final Long expectedSize;
private long receivedBytes;
```

Une session par upload ; ajouter un état de finalisation interne pour empêcher une double fermeture, une double publication ou une double libération des ressources. Aucun état d'upload n'est sauvegardé dans une base.

## 6. Contrats RPC et streaming

| RPC | Mode | Entrée | Sortie |
|---|---|---|---|
| `UploadFile` | Client streaming | `stream UploadChunk` | `UploadResponse` |
| `DownloadFile` | Server streaming | `FileRequest` | `stream FileChunk` |
| `GetFileInfo` | Unary | `FileRequest` | `FileInfo` |
| `DeleteFile` | Unary | `FileRequest` | `DeleteResponse` |

### 6.1. UploadFile

1. Obtenir une autorisation de transfert sans attendre indéfiniment ; refuser si la capacité est épuisée.
2. Exiger un premier message `metadata` unique (`FileMetadata` avec `FileRef` et `optional int64 size_bytes`). Vérifier la présence effective de la taille via le champ optionnel ; si renseignée, elle doit être strictement positive et dans la limite.
3. Valider la référence, réserver la destination et refuser un fichier déjà publié. Créer `storage/.tmp/upload-<uuid>.part` de façon exclusive.
4. Accepter ensuite uniquement des messages `data` non vides, au maximum 65536 octets chacun. Vérifier la taille cumulée avant chaque écriture, sans débordement numérique. Ne pas attendre la fin du flux pour appliquer la limite de 2 Gio.
5. À la fin du flux, refuser un fichier vide ou une différence avec la taille annoncée. Fermer le flux d'écriture et publier le fichier par renommage sur le même système de fichiers.
6. Retourner `UploadResponse.info` (`FileInfo` : référence, taille réelle, MIME), puis terminer le RPC.
7. En cas d'annulation, d'erreur ou de dépassement de limite, fermer le flux, supprimer le temporaire et libérer réservation et autorisation de transfert.

Utiliser le flow control entrant gRPC : demander les messages progressivement en fonction de la capacité d'écriture (par exemple, contrôle manuel de la demande via `ServerCallStreamObserver`). Aucun tampon de taille proportionnelle au fichier. Le traitement des callbacks d'un upload doit rester séquentiel ; aucun accès concurrent non protégé à `UploadSession`.

La publication utilise `Files.move` avec `ATOMIC_MOVE` lorsque supporté. Sous la réservation exclusive, revérifier l'absence de destination avant le déplacement ; ne jamais demander `REPLACE_EXISTING`. Cette garantie suppose que le serveur est le seul écrivain. Si le déplacement atomique n'est pas disponible, ne pas exposer de fichier partiel : refuser la publication en V1 et nettoyer le temporaire. Cette politique conservatrice évite un fallback non atomique ; vérifier la compatibilité du système de fichiers au déploiement.

### 6.2. DownloadFile

Valider la référence, acquérir une autorisation de transfert et une réservation de lecture, ouvrir le fichier publié puis lire progressivement avec un buffer de 64 Kio. Émettre un `FileChunk.data` par bloc effectivement lu, jusqu'à EOF, puis terminer le RPC. Aucun fichier entier en mémoire (`Files.readAllBytes` interdit pour les médias).

Utiliser `ServerCallStreamObserver.isReady()` et `setOnReadyHandler()` pour respecter le flow control sortant. Sérialiser la boucle d'émission : une seule tâche productrice par flux, sans boucle d'attente active ni accumulation de tâches. Reprendre la lecture lorsque le flux redevient prêt. Les opérations disque s'exécutent hors des threads réseau ; ne pas bloquer le pool en attendant la disponibilité d'un flux. Gérer l'annulation et fermer le fichier même si le client interrompt la réception. Libérer exactement une fois les ressources et autorisations. Aucun HTTP Range ni reprise de transfert en V1.

### 6.3. GetFileInfo

Valider la référence, consulter uniquement un fichier publié régulier et retourner sa taille réelle et son type MIME. Un fichier absent retourne `NOT_FOUND`. La lecture des métadonnées ne réserve pas un fichier pour un futur download ; le client doit donc aussi gérer une erreur lors de l'ouverture effective du flux.

### 6.4. DeleteFile

Suppression interne d'un fichier précis, jamais d'un dossier arbitraire. Refuser si une lecture ou écriture est active sur ce fichier. Retourner `DeleteResponse.deleted=true` si supprimé et `false` si absent. L'opération est idempotente. Ne pas exposer directement ce RPC au navigateur.

## 7. Concurrence et ressources

Utiliser un `ExecutorService` de 8 threads pour les opérations applicatives et disque, une `Semaphore` de 8 autorisations pour les transferts actifs et une `ConcurrentHashMap` pour la coordination des accès par référence de fichier normalisée. Les RPC unary ne consomment pas d'autorisation de transfert ; ils restent soumis aux règles de coordination par fichier.

| Accès simultanés | Règle |
|---|---|
| Lectures d'un même fichier publié | Autorisées |
| Transferts de fichiers différents | Autorisés dans la limite globale |
| Deux uploads vers la même destination | Refuser le second |
| Upload vers un fichier déjà publié | Refuser |
| Lecture d'un fichier non publié | Refuser |
| Suppression pendant une lecture ou un upload | Refuser temporairement |

Les réservations lecture/écriture/suppression sont atomiques par clé (par exemple via `ConcurrentHashMap.compute` avec compteur de lecteurs et état exclusif). Ne pas effectuer d'I/O dans la fonction de coordination. Ne pas supprimer une entrée de coordination d'une façon qui permettrait deux réservations exclusives concurrentes. Utiliser des sections courtes et ne jamais verrouiller globalement tous les transferts. Les réservations ne dépendent pas de l'identité du thread, car les callbacks peuvent s'exécuter sur des threads différents.

Limiter également les travaux en attente ; ne pas créer une queue de chunks ou de tâches illimitée. Une annulation ou une fermeture de connexion doit déclencher le nettoyage, même en présence de callbacks concurrents. Une seule transition terminale par transfert. Les autorisations de la `Semaphore` sont libérées uniquement si elles avaient été acquises.

## 8. Erreurs et journalisation

| Situation | Statut gRPC |
|---|---|
| Référence, ordre des messages ou taille annoncée incohérents | `INVALID_ARGUMENT` |
| Fichier inexistant (lecture/info) | `NOT_FOUND` |
| Destination déjà publiée | `ALREADY_EXISTS` |
| Destination occupée ou suppression incompatible | `FAILED_PRECONDITION` |
| Limite de taille, saturation ou disque plein | `RESOURCE_EXHAUSTED` |
| Annulation du client | `CANCELLED` (si applicable au RPC) |
| Erreur I/O imprévue ou publication impossible | `INTERNAL` |

Ne pas retourner de réponse de succès si l'écriture ou la publication a échoué. Journaliser les erreurs, la référence logique, le nombre d'octets et la durée des transferts, sans contenu binaire ni chemins internes dans les messages transmis aux clients. Une perte de réponse après publication peut laisser un fichier complet : le client réconcilie via `GetFileInfo` avant de réessayer, conformément au contrat gRPC.

## 9. Cycle de vie

Au démarrage : charger et valider la configuration, créer la racine et `.tmp/`, vérifier l'accès en lecture/écriture et nettoyer les anciens `.part` appartenant au serveur. Ne jamais supprimer les fichiers publiés pendant ce nettoyage. Initialiser la coordination, le pool et le service gRPC ; écouter sur le port configuré.

À l'arrêt : arrêter l'acceptation des nouvelles requêtes, laisser une durée bornée aux transferts actifs, annuler les opérations restantes si nécessaire, fermer les flux, nettoyer les temporaires non publiés, arrêter le pool et le serveur gRPC. Les fichiers complets restent disponibles après redémarrage. Aucun nettoyage périodique ni reprise d'upload partiel n'est requis en V1.

## 10. Cohérence avec le traitement vidéo : limite connue

Le `FileRef` validé contient uniquement `video_id` et `filename`. Le Storage Server ne connaît pas `jobId`, `attemptId` ou l'expiration des leases. Il ne peut donc pas empêcher un worker dont l'autorisation a expiré de publier en premier un résultat sous le nom définitif.

Pour la V1, conserver le contrat existant, refuser les écrasements et coordonner les tentatives côté Video Processing Module. Celui-ci doit vérifier la tentative active avant finalisation et réconcilier les résultats orphelins. La seule existence d'un fichier ne prouve pas son appartenance à la bonne tentative. Ne pas promettre une isolation parfaite des tentatives ni réutiliser/supprimer aveuglément un résultat ambigu. Une évolution avec noms temporaires par tentative et publication autorisée par le Main Server pourra fournir une meilleure isolation ; elle nécessiterait une modification des contrats et reste hors périmètre actuel.

## 11. Critères de validation

- Démarrer indépendamment du Main Server et d'Artemis ; vérifier le service gRPC sur le port 50052.
- Upload puis download d'un MP4 et d'un MOV : comparer les tailles et les empreintes SHA-256 calculées dans les tests pour vérifier l'intégrité des octets.
- Tester un fichier volumineux jusqu'à 2 Gio avec mémoire bornée, et refuser un octet au-delà ; vérifier les tailles absentes ou incorrectes, fichiers vides, chunks trop grands, métadonnées absentes ou répétées.
- Tester l'annulation en cours d'upload/download et l'erreur disque : absence de fichier final partiel, fermeture des ressources, libération des autorisations.
- Tester plusieurs lectures du même fichier et des transferts distincts ; refuser le neuvième transfert actif, deux uploads de même destination, un écrasement et une suppression pendant un transfert.
- Tester les références invalides (UUID, noms, traversée de chemin, liens symboliques), les fichiers absents et la suppression idempotente.
- Vérifier le nettoyage des `.part` après redémarrage et la conservation des fichiers publiés.
- Tester un récepteur lent pour vérifier le flow control et l'absence de croissance non bornée des buffers.

Tests unitaires JUnit Jupiter pour la résolution de chemins et le stockage local ; tests d'intégration gRPC avec répertoire temporaire isolé. Les limites peuvent être réduites dans les tests automatisés ; prévoir également un test réel de fichier volumineux.

## 12. Hors périmètre V1

Réplication, cluster de stockage, S3, reprise de transfert, ranges, compression gRPC des médias, base de données locale, RPC bidirectionnel, TLS interne et isolation stricte des tentatives expirées. Le Storage Server reste un composant d'infrastructure indépendant, sans logique métier.
