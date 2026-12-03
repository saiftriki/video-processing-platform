# DB Module — Spécification technique

Version 1.0 · Distributed Video Processing Platform · V1

Références : [spécification globale](../PROJECT_SPECIFICATION.md), [structure du projet](../PROJECT_STRUCTURE.md), [REST](../communication/REST_API.md), [JMS](../communication/JMS_CONTRACT.md), [gRPC](../communication/GRPC_CONTRACTS.md).

## 1. Objectif et responsabilités

Le DB Module conserve les données métier du Main Server dans quatre collections en mémoire, chargées depuis des fichiers JSON. Une seule instance de `DB` est créée au démarrage et injectée dans les modules HTTP et Video Processing. Les workers et le Storage Server n'accèdent jamais à ces fichiers. Aucun SGBD, ORM, DAO générique ou cache externe en V1.

Le module assure les lectures, les mutations atomiques en mémoire, la validation des invariants locaux et la persistance. L'orchestration JMS, les appels gRPC, les vérifications de fichiers multimédias et la réconciliation métier appartiennent au Video Processing Module. L'authentification et le hachage des mots de passe appartiennent au module HTTP/auth.

## 2. Packages et dépendances

Dans `main-server/src/main/java/com/videoplatform/mainserver/db/` :

- `DB.java` : point d'accès unique aux données.
- `JsonFileStore.java` : lecture et remplacement sûr des fichiers JSON.
- `DataFile.java` : identification des fichiers et suivi des modifications.
- `model/` : `Session`, `User`, `Video`, `Dimensions`, `ProcessingState`, `ProcessingStatus`, `Job`.

Utiliser Java 21, Jackson (`jackson-databind`, `jackson-datatype-jsr310`) et les versions définies dans PROJECT_STRUCTURE.md. Réutiliser `JobType` et `JobParameters` de `com.videoplatform.contracts.jms` ; ne pas les redéfinir.

## 3. Données en mémoire et sur disque

Le répertoire `data/` est configurable. Chaque fichier contient un tableau JSON UTF-8 ; les maps sont reconstruites au chargement.

| Fichier | Structure interne | Clé |
|---|---|---|
| `sessions.json` | `HashMap<String, Session>` | Token |
| `users.json` | `HashMap<Integer, User>` | User ID |
| `videos.json` | `HashMap<String, Video>` | Video ID |
| `jobs.json` | `HashMap<String, Job>` | Job ID |

Utiliser des UUID complets pour `videoId`, `jobId` et `attemptId`. Les champs JSON sont en camelCase ; les dates sont des `Instant` sérialisés en ISO 8601 UTC. Les identifiants numériques de vidéo sont uniques et attribués sous verrou (maximum existant + 1, ou compteur initialisé au chargement).

### 3.1. Modèles immuables

Signatures de référence (imports omis, chaque type public dans son fichier) :

```java
public record Session(String token, int userId, Instant expiresAt) {}

public record User(int id, String name, String username, String passwordHash) {}

public record Dimensions(int width, int height) {}

public enum ProcessingStatus {
    NOT_REQUESTED, QUEUED, PROCESSING, COMPLETED, FAILED
}

public record ProcessingState(
    ProcessingStatus status,
    int progress,
    String jobId,
    String attemptId,
    String error
) {}

public record Video(
    int id,
    String videoId,
    String name,
    String extension,
    int userId,
    Dimensions dimensions,
    Double durationSeconds,
    Boolean hasAudio,
    ProcessingState analysis,
    ProcessingState extractedAudio,
    Map<String, ProcessingState> resizes
) {
    public Video {
        resizes = Map.copyOf(resizes);
    }
}

public record Job(
    String id,
    String videoId,
    JobType type,
    JobParameters parameters,
    ProcessingStatus status,
    boolean published,
    String workerId,
    String attemptId,
    int deliveryCount,
    Instant leaseExpiresAt,
    Instant createdAt
) {}
```

Les records sont remplacés lors d'une modification. Toute collection ou valeur mutable imbriquée (y compris dans `JobParameters`, si applicable) doit faire l'objet d'une copie défensive. Les dimensions, la durée et `hasAudio` peuvent être null avant l'analyse. `resizes` est initialement vide ; `extractedAudio` commence à `NOT_REQUESTED`, progression 0. Les champs optionnels peuvent être null. Ne jamais sérialiser les objets internes `User` ou `Session` directement dans les réponses REST.

### 3.2. Exemples JSON

Les identifiants courts ci-dessous sont illustratifs.

`sessions.json` :
```json
[{"token":"secure-random-token","userId":3,"expiresAt":"2026-12-04T00:00:00Z"}]
```

`users.json` :
```json
[{"id":3,"name":"Liam Brown","username":"liam23","passwordHash":"<encoded hash>"}]
```

`videos.json` :
```json
[
  {
    "id": 1,
    "videoId": "video-001",
    "name": "Extra_Large_4k",
    "extension": "mov",
    "userId": 3,
    "dimensions": {"width": 3840, "height": 2160},
    "durationSeconds": 120.0,
    "hasAudio": true,
    "analysis": {"status":"COMPLETED","progress":100,"jobId":"job-001","attemptId":"attempt-001"},
    "extractedAudio": {"status":"NOT_REQUESTED","progress":0},
    "resizes": {
      "1920x1080": {"status":"COMPLETED","progress":100,"jobId":"job-002","attemptId":"attempt-002"},
      "640x360": {"status":"PROCESSING","progress":45,"jobId":"job-003","attemptId":"attempt-003"}
    }
  }
]
```

`jobs.json` :
```json
[
  {
    "id":"job-003",
    "videoId":"video-001",
    "type":"RESIZE",
    "parameters":{"width":640,"height":360},
    "status":"PROCESSING",
    "published":true,
    "workerId":"worker-01",
    "attemptId":"attempt-003",
    "deliveryCount":1,
    "leaseExpiresAt":"2026-12-03T12:00:30Z",
    "createdAt":"2026-12-03T11:59:00Z"
  }
]
```

`videos.json` est la référence durable des états et de la progression visibles par l'utilisateur. `jobs.json` contient uniquement les jobs actifs et leurs informations d'orchestration ; il ne duplique pas le pourcentage. Le dernier `jobId` et `attemptId` finalisés restent dans l'état du traitement. Un ancien message ne doit jamais modifier un traitement plus récent.

## 4. Classe DB et API interne

```java
public final class DB {
    private final Map<String, Session> sessions = new HashMap<>();
    private final Map<Integer, User> users = new HashMap<>();
    private final Map<String, Video> videos = new HashMap<>();
    private final Map<String, Job> jobs = new HashMap<>();
    private final EnumSet<DataFile> dirtyFiles = EnumSet.noneOf(DataFile.class);
    private final JsonFileStore fileStore;

    public DB(Path dataDirectory) throws IOException {
        fileStore = new JsonFileStore(dataDirectory);
        update();
    }

    public synchronized void update() throws IOException {
        // Load and validate all files before replacing in-memory data.
    }

    public synchronized void save() throws IOException {
        // Persist dirty collections only.
    }
}
```

Signatures fonctionnelles de référence (à intégrer dans `DB`) :

```java
Optional<Session> findSession(String token);
void createSession(Session session) throws IOException;
void deleteSession(String token) throws IOException;
void removeExpiredSessions() throws IOException;

Optional<User> findUser(int userId);
Optional<User> findUserByUsername(String username);
void updateUser(User user) throws IOException;

Optional<Video> findVideo(String videoId);
List<Video> findVideosByUser(int userId);
void createVideo(Video video) throws IOException;

Optional<Job> findJob(String jobId);
List<Job> findActiveJobs();
void createJob(Job job) throws IOException;
void markJobPublished(String jobId) throws IOException;
```

Prévoir également `startJob`, `updateProgress`, `completeJob`, `failJob` et les opérations de réconciliation nécessaires. Leurs signatures définitives seront alignées avec le Video Processing Module et les contrats gRPC ; elles doivent recevoir l'identité de la tentative et effectuer vérification et mutation sous le même verrou. Ne pas coupler le DB Module aux stubs réseau. Les résultats de lecture sont des snapshots immuables ; `List.copyOf` peut être utilisé.

## 5. Invariants et règles métier

- Les sessions expirent après 24 h ; une session expirée ne peut pas authentifier une requête. Supprimer les sessions expirées périodiquement. Tokens opaques générés par `SecureRandom`. Aucun mot de passe en clair ; utiliser PBKDF2WithHmacSHA256, salt individuel aléatoire, itérations configurables et paramètres conservés dans le hash encodé.
- Un username doit être unique, y compris lors d'une modification concurrente. L'inscription est hors périmètre V1.
- Chaque vidéo appartient à un utilisateur existant. Les contrôleurs vérifient la propriété avant toute action. Extensions originales `mov` et `mp4` uniquement.
- Un job cible une vidéo et un traitement précis : analyse, extraction audio ou resize identifié par `WIDTHxHEIGHT`. Pour un resize, dimensions positives, paires et strictement inférieures aux dimensions originales respectives ; analyse terminée requise. Une extraction exige une piste audio.
- Refuser une nouvelle demande si le même traitement est déjà `QUEUED`, `PROCESSING` ou `COMPLETED`. Autoriser une nouvelle demande après `FAILED` avec un nouveau jobId. Vérification et création doivent être atomiques en mémoire.
- Progression entière 0–99 pendant le traitement, non décroissante pour une tentative ; 100 uniquement après finalisation réussie. Une nouvelle tentative peut repartir à 0.
- Une tentative active correspond à `jobId`, `workerId`, `attemptId` et une lease non expirée (30 secondes, configurable). Les heartbeats renouvellent la lease même sans progression. Refuser les callbacks obsolètes. Une répétition de la finalisation déjà persistée pour la même tentative est idempotente.
- Le gestionnaire de jobs vérifie l'existence du résultat complet dans le stockage avant la finalisation ; la DB revérifie l'autorisation sous verrou avant de modifier les données. La coordination de la publication des fichiers entre tentatives reste du ressort du Video Processing Module.

## 6. Concurrence

Toutes les lectures et mutations des maps, y compris `save()` et `update()`, sont protégées par le même moniteur (`synchronized` sur l'instance DB). Les méthodes qui modifient plusieurs collections tiennent le verrou pour toute l'opération. Ne jamais exposer les maps ni effectuer des appels HTTP, JMS, gRPC ou FFmpeg sous le verrou.

Le thread pool HTTP, les callbacks gRPC, le scheduler et le consommateur DLQ partagent l'instance. Pour la V1, les écritures JSON sont effectuées sous verrou : simple et cohérent, mais les lecteurs peuvent attendre pendant la sauvegarde. Pas de `ConcurrentHashMap` ni de verrou lecture/écriture supplémentaire. Ne pas utiliser plusieurs processus sur les mêmes fichiers JSON.

`update()` est réservé au démarrage ou à un rechargement contrôlé, sans mutations concurrentes ni données non sauvegardées. Il n'est jamais appelé à chaque requête. Charger et valider les quatre collections temporaires avant de remplacer l'état courant.

## 7. Persistance et Dirty Tracking

```java
public enum DataFile {
    SESSIONS, USERS, VIDEOS, JOBS
}
```

Toute mutation marque le ou les fichiers correspondants dans `dirtyFiles`. `save()` ne sauvegarde que ces fichiers ; retirer un marqueur seulement après succès. Les erreurs d'écriture sont propagées et journalisées ; conserver les données sales pour réessai et ne pas confirmer un succès durable qui n'a pas eu lieu. Les méthodes métier nécessitant plusieurs écritures utilisent l'ordre explicite de la section 9, pas un ordre arbitraire d'EnumSet.

| Événement | Sauvegarde |
|---|---|
| Login, logout, modification du profil | Immédiate |
| Création d'une vidéo ou d'un job | Immédiate |
| Confirmation de publication JMS, début d'une tentative | Immédiate |
| Progression, heartbeat/renouvellement de lease | Périodique (5 s) |
| Finalisation ou échec définitif | Immédiate |
| Arrêt normal du Main Server | Immédiate après arrêt des mutations |

Un `ScheduledExecutorService` à un thread appelle `save()` toutes les 5 secondes ; intercepter et journaliser les erreurs pour ne pas interrompre les futures exécutions. L'assemblage et l'arrêt du scheduler appartiennent au Main Server. Après une panne, quelques secondes de progression intermédiaire peuvent être perdues.

## 8. JsonFileStore

```java
public final class JsonFileStore {
    public JsonFileStore(Path dataDirectory) { /* Initialize store. */ }

    public <T> List<T> load(String filename, Class<T> type)
            throws IOException { /* Deserialize array. */ }

    public <T> void save(String filename, Collection<T> data)
            throws IOException { /* Safely replace file. */ }
}
```

Configurer Jackson avec `JavaTimeModule` et les dates ISO UTC. Restreindre les noms aux quatre fichiers connus. Écrire un fichier temporaire dans le même répertoire, fermer les flux et synchroniser les données sur disque (`FileChannel.force(true)`), puis remplacer l'original avec `Files.move` et `ATOMIC_MOVE` lorsque le système le permet. Si le remplacement atomique n'est pas supporté, signaler explicitement la garantie réduite et traiter l'erreur de remplacement ; ne pas supprimer l'original avant d'avoir écrit le temporaire. Synchroniser le répertoire si la plateforme le permet. Cette stratégie ne fournit pas de transaction multi-fichier ni de garantie universelle contre toute perte matérielle.

Au premier lancement, créer le répertoire et les tableaux vides manquants ; initialiser `users.json` avec les utilisateurs de démonstration et des hashes valides. Ne jamais écraser automatiquement un JSON invalide. Valider les types, clés uniques, références et états ; arrêter le démarrage en cas de corruption ou d'incohérence non réparable. Les incohérences attendues d'une interruption entre deux écritures métier sont confiées à la réconciliation. Ne pas recréer silencieusement un fichier disparu dans un jeu de données existant : signaler l'anomalie et restaurer les données si nécessaire.

## 9. Cohérence entre fichiers et reprise

La synchronisation Java protège la mémoire, pas une transaction disque multi-fichier. Appliquer les ordres suivants :

**Création :** sous verrou, vérifier la demande, créer le job et son état `QUEUED`, sauvegarder `jobs.json` puis `videos.json`. Après succès seulement, le gestionnaire publie le message JMS hors verrou. Après confirmation de publication, enregistrer `published=true`. Une publication incertaine conserve le même jobId.

**Finalisation :** sous verrou, vérifier la tentative, enregistrer l'état terminal et éventuellement les métadonnées de l'analyse dans `videos.json`, sauvegarder ce fichier, puis retirer le job actif et sauvegarder `jobs.json`. Ne confirmer la finalisation gRPC ou DLQ qu'après succès de ces étapes. Si une écriture échoue, conserver une opération récupérable et réessayer la persistance sans relancer un résultat déjà finalisé. Un état terminal ne doit pas être écrasé par une sauvegarde périodique antérieure.

Au démarrage, le Video Processing Module réconcilie les jobs et les états avant d'accepter les traitements :

- Job actif avec état terminal correspondant : retirer le job obsolète sans retraitement.
- Job enregistré mais état `QUEUED` absent après interruption : restaurer l'état si compatible, sans écraser un traitement plus récent.
- Job non publié ou publication incertaine : republier de manière contrôlée avec le même identifiant.
- Tentative interrompue : vérifier l'autorisation et laisser le gestionnaire gérer la redelivery ou la DLQ. Ne pas supposer que toutes les tâches `PROCESSING` doivent être republiées.
- État actif sans job correspondant : signaler l'incohérence et appliquer la politique de récupération du gestionnaire, sans inventer de résultat.

Les callbacks répétés et les messages anciens ne doivent pas faire régresser un état terminal. Le DB Module fournit les opérations synchronisées de consultation et de réparation ; la politique de reprise et les échanges broker/stockage sont définis dans le module de traitement.

## 10. Validation et évolution

Tests JUnit Jupiter à réaliser dans un répertoire temporaire :

- Chargement initial, aller-retour JSON, dates, valeurs optionnelles et snapshots immuables.
- Détection d'identifiants dupliqués, JSON corrompu et sessions expirées ; unicité des usernames.
- Deux demandes concurrentes pour le même resize : un seul job créé.
- Progression concurrente, renouvellement de lease, rejet des callbacks périmés et finalisation idempotente.
- Dirty Tracking : seuls les fichiers modifiés sont écrits ; échec d'écriture conservant le marqueur.
- Arrêt simulé entre les deux sauvegardes lors de la création ou de la finalisation ; réconciliation sans perte ni duplication logique.
- Redémarrage avec conservation des états finaux et chargement des jobs actifs.

L'architecture permet de remplacer ultérieurement la persistance JSON par une base transactionnelle partagée. Le worker scaling ne nécessite aucune modification de la persistance ; le clustering du Main Server est hors périmètre V1.

Ce document spécifie le comportement attendu ; les extraits sont des signatures de conception, pas une implémentation compilée. Les signatures de contrôle et la stratégie de publication des résultats par tentative seront précisées dans le Video Processing Module.
