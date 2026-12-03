# Main Server — Spécification technique

Version 1.0 · Distributed Video Processing Platform · V1

Références : [projet](../PROJECT_SPECIFICATION.md), [structure](../PROJECT_STRUCTURE.md), [DB](DB_MODULE.md), [HTTP](HTTP_MODULE.md), [traitements](VIDEO_PROCESSING_MODULE.md), [stockage](STORAGE_ACCESS_MODULE.md), [déploiement](../DEPLOYMENT.md).

## 1. Responsabilités

Application centrale unique, processus Java indépendant. Elle assemble quatre modules internes et possède toutes les données métier. Elle expose HTTP 8080 et JobControlService gRPC 50051 ; se connecte au broker Artemis 61616 et au Storage Server 50052. Le frontend compilé est servi par le module HTTP. Aucun FFmpeg, aucun accès direct aux fichiers multimédias du Storage Server, aucune queue métier locale.

| Classe / package sous `com.videoplatform.mainserver` | Rôle |
|---|---|
| `MainServer` | Point d'entrée, assemblage, cycle de vie |
| `config.MainConfig` | Chargement/validation des propriétés |
| `db.DB` | Instance unique des données et persistance |
| `storage.StorageClient` | Accès gRPC au stockage |
| `processing.JobManager` | Orchestration et règles de jobs |
| `processing.JobRecovery` | Réconciliation et reprise |
| `processing.jms.JobPublisher`, `DeadLetterConsumer` | Connexions JMS et DLQ |
| `processing.grpc.JobControlServiceImpl` | RPC de contrôle |
| `http.HttpModule` | REST et fichiers statiques |

Injection explicite par constructeur, sans conteneur de dépendances ou Singleton statique. Les modules partagent DB et StorageClient. Chaque application possède son propre processus, aucun import de classes exécutables des autres applications.

## 2. API de cycle de vie

```java
public final class MainServer implements AutoCloseable {
    public MainServer(MainConfig config) { /* ... */ }
    public void start() throws Exception { /* ... */ }
    public void awaitTermination() throws InterruptedException { /* ... */ }
    public void close() { /* ... */ }
    public static void main(String[] args) { /* ... */ }
}
```

`MainConfig` regroupe les paramètres des modules. Ordre de configuration : valeurs par défaut de `application.properties` embarqué, fichier externe passé par `--config <path>`, puis variables d'environnement définies dans DEPLOYMENT.md. Valider ports, tailles positives, limites de chunks, chemins et ressources au démarrage. Ne pas journaliser de secrets.

## 3. Initialisation

1. Charger la configuration et vérifier qu'une seule instance utilise `data/` (verrou exclusif de processus via FileChannel sur un fichier `.lock`, proposition). Refuser une seconde instance ; le verrou est local au système de fichiers, pas un mécanisme de cluster.
2. Initialiser Jackson et DB ; charger/valider les quatre JSON. Si données corrompues, arrêter proprement sans les écraser. Au premier démarrage, créer les tableaux et comptes de démonstration selon DEPLOYMENT.md.
3. Créer StorageClient et connexions producteur/consommateur JMS ; vérifier disponibilité des dépendances avec délais bornés. Une vérification du stockage peut utiliser GetFileInfo sur une référence valide inexistante (NOT_FOUND acceptable), ou une connexion gRPC prête ; pas de nouveau RPC requis.
4. Construire JobManager et JobRecovery. Réconcilier DB et jobs ; activer la fenêtre de sécurité des anciennes leases. En cas d'incohérence non réparable, ne pas ouvrir l'API.
5. Démarrer JobControlService sur 50051 et le consommateur DLQ ; activer la republication contrôlée des jobs non confirmés, et les tâches périodiques.
6. Démarrer HttpModule sur 8080 et annoncer la disponibilité. En mode production, `dist/` doit exister ; en développement, API utilisable sans build (propriété dédiée). Le worker peut ensuite démarrer.

En cas d'échec à mi-démarrage, fermer les composants déjà ouverts dans l'ordre inverse. Les dépendances indisponibles au démarrage conduisent à un échec explicite plutôt qu'à un faux état prêt. En fonctionnement, renvoyer 503 pour les opérations dépendantes d'un service indisponible et conserver les intentions déjà persistées.

## 4. Exécuteurs et concurrence

| Ressource | Valeur proposée |
|---|---|
| HTTP pool | 16 threads, file bornée 32 |
| HTTP streaming | 8 transferts actifs au plus |
| JobControl gRPC executor | 8 threads |
| DB save / expiration sessions | scheduler à 1 thread |
| Job recovery | scheduler séparé à 1 thread |
| DLQ consumer | 1 thread dédié |
| JMS producer | session sérialisée sous verrou propre |

Sauvegarder les données sales toutes les 5 s ; nettoyer sessions expirées toutes les 60 s (proposition). Réconciliation/republication périodique toutes les 5 s ; elle ne doit pas bloquer le scheduler de sauvegarde ni le pool HTTP. Les callbacks gRPC ont leur propre pool. Ne jamais effectuer d'appel réseau ou FFmpeg sous le verrou DB. Toutes les opérations critiques DB sont synchronisées et persistent selon DB_MODULE.md. Les exceptions des tâches périodiques sont interceptées et journalisées pour éviter leur arrêt silencieux.

## 5. Configuration principale

```properties
http.host=0.0.0.0
http.port=8080
http.threadPoolSize=16
http.frontendDirectory=./web-client/dist
http.apiOnly=false
job.control.bindHost=127.0.0.1
job.control.port=50051
job.control.threadPoolSize=8
storage.host=localhost
storage.port=50052
jms.broker.url=tcp://localhost:61616
jms.queue.name=video.jobs
jms.dlq.name=video.jobs.dlq
data.directory=./data
data.saveIntervalSeconds=5
job.leaseSeconds=30
job.recoveryIntervalSeconds=5
shutdown.graceSeconds=30
```

Les interfaces d'écoute et adresses client sont indépendantes. Le port HTTP peut écouter sur le LAN pour la démonstration, restreindre par pare-feu ; en local `127.0.0.1` est préférable. Les secrets du broker proviennent de la configuration externe/environnement. Les autres propriétés détaillées sont définies dans les documents de module et DEPLOYMENT.md.

## 6. Arrêt normal

Installer un shutdown hook idempotent. Stopper l'admission HTTP et les nouvelles publications/republications ; arrêter le consommateur DLQ et attendre ses opérations. Garder JobControl disponible pendant la courte phase de drainage si possible, puis arrêter son serveur gRPC. Les workers dont la connexion est interrompue suivent le mécanisme de lease/rollback ; ne pas déclarer leurs jobs terminés à l'arrêt. Attendre ou annuler les opérations en cours avec délai de grâce, fermer les connexions/canaux, arrêter les schedulers et exécuteurs. Après arrêt des mutations, faire `DB.save()` final ; journaliser toute erreur et conserver les fichiers récupérables. Libérer le verrou `data/.lock` en dernier. Ne pas supprimer les données durables, ni la queue JMS.

## 7. Extensibilité et critères de validation

Le scaling V1 consiste uniquement à ajouter des workers (même queue et stockage). Le Main Server reste unique. Une évolution pourrait séparer un coordinateur primaire et des processus HTTP, ou utiliser une base/session partagée et un load balancer. Ne pas partager directement les quatre JSON entre plusieurs Main Servers : `synchronized` ne protège pas des JVM distinctes. Aucune implémentation cluster V1.

Tests d'intégration : lancement avec dépendance manquante, ports occupés, second Main Server même dossier, JSON corrompu, reprise après arrêt forcé, publication incertaine, sauvegarde périodique et fermeture propre des threads. Vérifier l'accès HTTP et gRPC indépendant pendant un transfert volumineux et le fonctionnement avec deux workers. Les tests de bout en bout figurent dans DEPLOYMENT.md.
