# Video Worker — Spécification technique

Version 1.0 · Distributed Video Processing Platform · V1

Références : [structure](../PROJECT_STRUCTURE.md), [spécification globale](../PROJECT_SPECIFICATION.md), [JMS](../communication/JMS_CONTRACT.md), [gRPC](../communication/GRPC_CONTRACTS.md), [traitements](../main-server/VIDEO_PROCESSING_MODULE.md), [stockage](../storage-server/STORAGE_SERVER.md).

## 1. Rôle et organisation

Application Java indépendante, consommateur JMS, sans port d'écoute ni DB métier. Un processus worker traite un seul job à la fois. Plusieurs instances sur une ou plusieurs machines utilisent la même queue `video.jobs`. Chaque instance possède un identifiant unique, deux canaux gRPC réutilisables (Main Server et Storage Server) et son propre répertoire temporaire. Les processus FFmpeg/FFprobe sont lancés séquentiellement à l'intérieur d'un job, jamais plusieurs traitements actifs simultanément.

| Package sous `com.videoplatform.worker` | Classe | Rôle |
|---|---|---|
| racine | `VideoWorker` | Assemblage, lancement, arrêt |
| `config` | `WorkerConfig` | Configuration et validation |
| `jms` | `JobConsumer` | Boucle JMS transactionnelle |
| `grpc` | `JobControlClient`, `StorageClient` | Stubs et transferts |
| `processing` | `JobExecutor` | Exécution d'un job autorisé |
| `processing` | `MediaProcessor`, `ProcessRunner` | Arguments FFmpeg/FFprobe, processus et résultats |
| `processing` | `ProgressReporter` | Heartbeats, progression et annulation |
| `processing` | `JobWorkspace` | Dossier temporaire et nettoyage |

Ne pas dépendre des autres applications Maven. Le client de stockage du worker est local à son application, respecte le même contrat que celui du Main Server, mais travaille avec des fichiers temporaires. Réutiliser les DTO et stubs de `shared-contracts`.

## 2. Configuration

```properties
worker.id=auto
worker.tempDirectory=./temp
worker.progressIntervalMillis=1000
worker.processTimeoutSeconds=3600
worker.busyWaitSeconds=35
worker.maxOutputSizeBytes=2147483648
ffmpeg.executable=ffmpeg
ffprobe.executable=ffprobe
ffmpeg.threads=4
jms.broker.url=tcp://localhost:61616
jms.queue.name=video.jobs
jms.consumerWindowSize=0
job.control.host=localhost
job.control.port=50051
storage.host=localhost
storage.port=50052
storage.chunkSizeBytes=65536
grpc.maxInboundMessageSize=1048576
grpc.unaryTimeoutSeconds=5
grpc.transferTimeoutSeconds=1800
```

`auto` génère un identifiant unique au démarrage ; un identifiant explicite doit être distinct de toute instance en cours ou redémarrée trop rapidement (préfixe opérateur + UUID d'instance recommandé). Timeout de processus proposé : 60 min configurable. Vérifier au démarrage les exécutables et codecs requis (libx264, AAC, libmp3lame, JPEG), ainsi que les permissions et l'espace disque temporaire. Un worker nécessite de la place pour l'original et le résultat (potentiellement ~4 Gio, plus marge). Les sorties trop grandes sont rejetées ; interrompre si le fichier dépasse la limite. Les limites FFmpeg ne garantissent pas un plafond absolu de CPU/mémoire.

## 3. Boucle JMS et autorisation

`JobConsumer` reçoit un `TextMessage` dans une session transactionnelle, valide le DTO et lit JMSXDeliveryCount. Un seul thread manipule la Session. Appeler `StartJob` avant tout téléchargement. Vérifier que le `videoId` et le nom de sortie retourné correspondent au type et aux paramètres du message, sans utiliser un chemin fourni par celui-ci.

| Décision / situation | Action |
|---|---|
| EXECUTE | Exécuter avec le `attemptId` et les références retournés |
| ALREADY_FINALIZED | `commit()` sans traitement |
| BUSY | Réinterroger StartJob pendant une attente bornée (35 s par défaut), puis `rollback()` si toujours BUSY |
| RETRY_LATER, erreur temporaire | `rollback()` |
| NOT_FOUND, message invalide | `rollback()` jusqu'à DLQ, sans création de job |

Sur BUSY, attendre par exemple 1 s entre appels, dans la même livraison JMS et sans autorisation de traitement. Cette attente couvre la lease de 30 s et évite de consommer les trois livraisons avant l'expiration d'une tentative après crash. Adapter le budget à la durée de lease configurée, et interrompre à l'arrêt. Ne pas confirmer BUSY sans preuve qu'une autre livraison valide reste responsable. Le délai de redelivery est 5 s et le maximum 3 livraisons. Le Main Server traite la DLQ. Une erreur de commit peut entraîner une nouvelle livraison ; ne pas lancer un second traitement dans le même worker tant que le premier n'est pas terminé et ses ressources libérées. Reconnecter la session après perte de connexion avec attente bornée et arrêt interruptible.

## 4. Exécution d'une tentative

Signatures indicatives (types réseau générés réutilisés) :

```java
public final class JobExecutor {
    public void execute(JobMessage job, StartJobResponse authorization)
            throws IOException { /* ... */ }
}
public final class MediaProcessor {
    public MediaMetadata probe(Path input) throws IOException { /* ... */ }
    public void createThumbnail(Path input, Path output) throws IOException { /* ... */ }
    public void resize(Path input, Path output, int width, int height)
            throws IOException { /* ... */ }
    public void extractAudio(Path input, Path output) throws IOException { /* ... */ }
}
```

1. Créer `temp/<instanceId>/<jobId>/<attemptId>/` ; noms de fichiers locaux générés, jamais issus de chemins libres.
2. Démarrer les heartbeats, télécharger l'original via gRPC dans ce dossier. `GetFileInfo` fournit la taille ; compter en long, vérifier EOF et taille réelle. Lire/écrire par chunks bornés.
3. Exécuter le traitement en fonction du type. Vérifier le code de sortie, la présence et la taille du résultat ; vérifier les caractéristiques du média produit avec FFprobe si applicable.
4. Vérifier l'autorisation via un heartbeat avant UploadFile. Envoyer le résultat via client streaming, metadata puis chunks ; maintenir les heartbeats pendant le transfert. Attendre une réponse de stockage confirmée.
5. Appeler CompleteJob avec le résultat du contrat (analyse ou FileRef). Attendre confirmation durable, puis commit JMS. Sur erreur définitive, appeler FailJob puis commit seulement après confirmation. Sur erreur temporaire, rollback sans finaliser.
6. Arrêter le reporter et nettoyer le workspace dans `finally`, après fermeture des flux et arrêt de tout processus natif. Si le nettoyage échoue, journaliser pour maintenance. Au démarrage, nettoyer uniquement les répertoires d'instances dont l'arrêt est certain ; ne pas effacer le dossier d'un autre worker actif.

## 5. Commandes multimédias

Construire les arguments en liste `List<String>` pour `ProcessBuilder`, sans shell. Les exemples montrent les commandes équivalentes ; chaque argument est transmis séparément en Java. Utiliser des fichiers locaux propres à la tentative. `-n` refuse un écrasement ; `-nostdin` évite l'attente d'une entrée. Les commandes ne téléchargent aucun média externe. Pour les fichiers non fiables, limiter les protocoles d'entrée et utiliser un environnement de démonstration isolé, à jour.

### ANALYZE_VIDEO

```bash
ffprobe -v error -protocol_whitelist file,pipe -show_format -show_streams -of json original.mov
ffmpeg -hide_banner -nostdin -n -protocol_whitelist file,pipe -i original.mov -map 0:V:0 -frames:v 1 -vf scale=320:-2 -update 1 thumbnail.jpg
```

Parser le JSON avec Jackson ; choisir la première vraie piste vidéo (hors image de couverture), vérifier le conteneur MOV/MP4, dimensions positives, durée finie non négative. Détecter une piste audio. Si la durée est inconnue, stocker 0 et utiliser une progression par phase plutôt qu'un calcul temporel. Les dimensions de référence sont celles du flux vidéo signalées par FFprobe ; FFmpeg peut appliquer la rotation d'affichage lors du traitement, mais les dimensions de sortie restent imposées. Générer une miniature de la première image décodable. Retourner `AnalysisResult(width, height, duration_seconds, has_audio, thumbnail)` après dépôt. Fichier invalide, sans vidéo décodable ou miniature impossible : FAILED.

### RESIZE

```bash
ffmpeg -hide_banner -nostdin -n -nostats -progress pipe:1 -protocol_whitelist file,pipe -i original.mov -map 0:V:0 -map '0:a:0?' -vf 'scale=320:240,setsar=1' -c:v libx264 -pix_fmt yuv420p -threads:v 4 -c:a aac -movflags +faststart 320x240.mp4
```

Dimensions exactes positives paires, chacune inférieure à l'original. Pas de cropping/padding ni préservation obligatoire du ratio. Vidéo H.264/MP4, première piste audio AAC si présente. Le paramètre threads s'applique à l'encodage vidéo et non à tous les threads du processus. Vérifier dimensions et format de sortie avant upload.

### EXTRACT_AUDIO

```bash
ffmpeg -hide_banner -nostdin -n -nostats -progress pipe:1 -protocol_whitelist file,pipe -i original.mov -map 0:a:0 -vn -c:a libmp3lame -b:a 192k audio.mp3
```

Première piste audio, MP3 à 192 kbit/s (valeur proposée). Échec définitif si aucune piste. Les commandes et codecs doivent être vérifiés avec les binaires effectivement installés ; ces exemples ne sont pas des tests exécutés.

## 6. Processus, progression et lease

`ProcessRunner` surveille le processus natif, lit stdout et stderr concurremment (deux tâches de drainage ou redirection bornée adaptée). Ne jamais fusionner stderr avec les données de progression `key=value`. Limiter les logs et le JSON FFprobe ; éviter de bloquer sur des pipes pleins. Appliquer le timeout au processus et tuer proprement, puis de force si nécessaire, les processus associés sur annulation. Aucun enfant natif ne doit survivre à un arrêt normal.

`ProgressReporter` utilise un scheduler distinct, un seul RPC de heartbeat à la fois, un `AtomicInteger` pour la progression et une annulation partagée. Les callbacks ne touchent pas à la Session JMS. Envoyer environ chaque seconde même pendant téléchargement, analyse, upload et attente de confirmation. `out_time_us / durationMicros` fournit la fraction de traitement si la durée est connue. Proposition : 0–10 % téléchargement, 10–90 % traitement, 90–99 % upload ; plafonner à 99 jusqu'à CompleteJob. Pour analyse courte ou durée inconnue, progression par phases. Ne pas régresser dans la même tentative ; une nouvelle tentative peut repartir de 0.

Le Main Server fournit la lease (30 s par défaut). Mesurer une échéance locale conservatrice avec `System.nanoTime()` à partir du début du dernier RPC de renouvellement accepté, sans présumer que l'heure des machines est identique. En cas de refus explicite, arrêter immédiatement ; en cas d'échec temporaire, réessayer dans le budget restant. Un watchdog indépendant du heartbeat impose l'annulation avant la fin de l'autorisation estimée (marge proposée 2 s). Ne pas attendre une deadline gRPC de 30 min après perte de lease. Fermer/cancel les streams et terminer FFmpeg. Le reporter continue jusqu'à confirmation finale ; un refus après une finalisation confirmée ne remet pas en cause celle-ci.

## 7. Erreurs et résultats ambigus

| Type | Exemples | Action |
|---|---|---|
| Définitive | Média invalide, pas d'audio, sortie invalide, limite de taille dépassée | FailJob + commit après confirmation |
| Temporaire | Réseau, stockage saturé, timeout de transfert, perte de lease | Annuler, rollback |
| Opérationnel | FFmpeg absent, disque local plein | Diagnostic, rollback et arrêter/mettre en pause l'instance selon gravité |
| Ambiguë | Upload possiblement publié, résultat déjà existant | Suivre la politique orphelins ci-dessous |

En cas de perte de réponse CompleteJob, réessayer la même requête avec le même attemptId ; si l'autorisation expire sans certitude, rollback. Le Main Server reconnaît un callback répété après finalisation. En cas d'ALREADY_EXISTS, ne pas réutiliser/supprimer un fichier sur la seule base de sa taille. Réutilisation uniquement avec preuve fiable de son propre upload confirmé pendant la tentative valide (ou comparaison intégrale des octets avec son résultat local, conformément au Video Processing Module). Sinon appliquer ORPHANED_RESULT ou rollback si la publication est incertaine. Aucune promesse d'exactly-once ni d'isolation stricte du stockage entre tentatives.

## 8. Arrêt et tests

À l'arrêt, ne plus recevoir de messages ; laisser finir la tentative dans un délai de grâce configurable (30 s), ou annuler processus/flux et rollback. Fermer scheduler, session et connexion JMS, canaux gRPC et fichiers. Les arrêts forcés sont couverts par redelivery et nettoyage de maintenance.

Tests : trois types de jobs, MOV/MP4, entrée corrompue, dimensions/codec exacts, audio absent, gros fichiers, FFmpeg lent, stdout/stderr volumineux, timeout, perte de lease pendant upload, arrêt brutal, redelivery, deux workers simultanés et résultat orphelin. Tester la progression jusqu'à 99 puis 100 uniquement après confirmation serveur.
