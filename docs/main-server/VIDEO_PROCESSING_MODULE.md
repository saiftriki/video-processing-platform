# Video Processing Module — Spécification technique

Version 1.0 · Distributed Video Processing Platform · V1

Références : [DB](DB_MODULE.md), [Storage Access](STORAGE_ACCESS_MODULE.md), [JMS](../communication/JMS_CONTRACT.md), [gRPC](../communication/GRPC_CONTRACTS.md), [REST](../communication/REST_API.md).

## 1. Objectif

Module interne du Main Server, responsable de l'orchestration des jobs, sans exécuter FFmpeg. Il valide les demandes, crée les jobs durables, publie les messages, autorise les tentatives, reçoit la progression et finalise les traitements. `videos.json` est la référence des états visibles ; `jobs.json` ne contient que les jobs actifs. Les états finaux conservent le dernier `jobId` et `attemptId`.

## 2. Classes et packages

Sous `com.videoplatform.mainserver.processing` :

| Classe | Rôle |
|---|---|
| `JobManager` | API métier, validation, autorisation et finalisation |
| `JobRecovery` | Réconciliation initiale, republication périodique, traitement des incohérences |
| `jms.JobPublisher` | Publication JMS persistante, confirmation de l'envoi |
| `jms.DeadLetterConsumer` | Consommation transactionnelle de `video.jobs.dlq` |
| `grpc.JobControlServiceImpl` | Adaptation des quatre RPC vers JobManager |

Utiliser `DB`, `StorageClient` et les DTO de `shared-contracts`. Pas de queue métier locale. Les jobs non publiés dans la DB servent de journal d'intention, non de deuxième mécanisme de distribution. Signatures de conception :

```java
public interface JobOperations {
    String submitAnalysis(String videoId) throws IOException;
    String submitResize(int userId, String videoId, int width, int height) throws IOException;
    String submitAudioExtraction(int userId, String videoId) throws IOException;
}
```

`JobManager` peut implémenter cette interface ou exposer directement ces méthodes (pas d'abstraction obligatoire). Il traite également `startJob`, `updateProgress`, `completeJob` et `failJob` à partir de valeurs métier ; les stubs gRPC ne pénètrent pas la DB. Les opérations DB finales sont décrites ci-dessous.

## 3. Soumission des jobs

| Type | Cible dans Video | Paramètres | Fichier attendu |
|---|---|---|---|
| ANALYZE_VIDEO | analysis | objet vide | thumbnail.jpg |
| RESIZE | resizes[WIDTHxHEIGHT] | width, height | WIDTHxHEIGHT.mp4 |
| EXTRACT_AUDIO | extractedAudio | objet vide | audio.mp3 |

Pour resize : propriétaire vérifié, analyse COMPLETED, dimensions positives, paires, strictement inférieures aux originales. Pour audio : analyse COMPLETED et hasAudio=true. Même cible QUEUED/PROCESSING/COMPLETED → 409. FAILED → nouveau jobId autorisé. Les vérifications et la création sont atomiques en mémoire sous verrou DB.

Pour upload, l'original est déjà publié ; créer la vidéo (état analysis QUEUED avec jobId), puis son job avant d'envoyer JMS. Pour réduire le risque entre la création vidéo et job, utiliser une opération DB dédiée `createVideoWithAnalysisJob(Video, Job)` : sauvegarder la vidéo d'abord, puis le job ; une vidéo avec analyse QUEUED et job absent peut être reconstruite avec le jobId enregistré et paramètres vides. Les jobs ordinaires suivent l'ordre DB déjà validé (jobs puis vidéos). Aucune publication avant la réussite des deux sauvegardes. Un échec non réconcilié ne doit pas produire 201.

Ordre normal : créer et persister (QUEUED, published=false), publier le `TextMessage` persistant, attendre confirmation, persister `published=true`, répondre 202 (ou 201 pour upload). Si résultat de publication incertain, conserver le même jobId et retourner 503 si nécessaire ; le frontend relit les vidéos avant toute nouvelle demande. Une publication confirmée suivie d'une erreur DB peut être dupliquée lors de la reprise, ce qui est prévu par la déduplication.

`JobPublisher` utilise une connexion/factory Artemis et une session producteur transactionnelle réservée à un seul thread ou protégée par un verrou propre, jamais celui de DB. Sérialiser les publications par job avec une réservation locale (HTTP et scheduler) ; revérifier si le job est encore actif avant l'envoi. Configurer des délais bornés. Aucun appel réseau sous verrou DB. `markJobPublished` est sans effet si le job a déjà été finalisé.

## 4. Autorisation et états

Le contrat `StartJob` fournit jobId, workerId, deliveryCount (JMSXDeliveryCount). Le gestionnaire charge le job enregistré et déduit les références `original` et `output`. Le workerId est unique par instance. Les paramètres JMS ne constituent pas une nouvelle autorité métier : le worker vérifie que ses paramètres produisent le nom de sortie autorisé par StartJob, sinon il refuse la livraison.

| Décision | Condition |
|---|---|
| EXECUTE | Job actif QUEUED ou ancienne tentative expirée, nouvelle tentative durablement enregistrée |
| EXECUTE (même attemptId) | Même worker et même livraison, lease toujours valide |
| BUSY | Autre tentative encore valide |
| ALREADY_FINALIZED | Job absent et état terminal correspondant identifiable |
| RETRY_LATER | DB non sauvegardée ou dépendance temporairement indisponible |

Pour BUSY, le worker peut réinterroger StartJob dans la même livraison pendant une attente bornée (35 s par défaut), afin de ne pas épuiser les trois livraisons avant la fin de la lease. Un identifiant inconnu non identifiable comme ancien retourne NOT_FOUND selon le contrat. Avec seulement le dernier identifiant conservé, les anciens jobs remplacés ne sont pas tous identifiables ; ils ne sont jamais recréés à partir de JMS et finissent en DLQ si nécessaire. Le consommateur DLQ confirme les messages sans job actif après diagnostic. Ne pas prétendre à une déduplication historique illimitée.

Chaque nouvelle tentative reçoit un UUID `attemptId`, `workerId`, `deliveryCount`, une lease de 30 s, status PROCESSING et progress=0. Persistés avant EXECUTE. L'autorisation répétée renvoie le temps restant (ou renouvelle sous verrou pour la même tentative). La DB contrôle la durée via l'heure du Main Server ; le worker utilise un délai local conservateur. Une nouvelle tentative ne commence pas avant expiration/fin de l'autorisation précédente.

`UpdateProgress` : vérifier le triplet et lease, accepter 0–99, garder max(ancien, reçu), renouveler la lease à chaque heartbeat. Persistance périodique (5 s). Le client gRPC reçoit `accepted=false` ou FAILED_PRECONDITION si la tentative est périmée selon le cas ; choisir de façon uniforme FAILED_PRECONDITION pour un jeton invalide. Aucune transition vers COMPLETED par progression seule.

## 5. Finalisation et opérations DB

Les méthodes DB `startJob`, `updateProgress`, `completeJob`, `failJob` et `failExhaustedJob` effectuent contrôle et mutation dans une même section `synchronized`. Elles manipulent les records immuables, sans appels réseau. Les méthodes de création et de réconciliation suivent les ordres de sauvegarde de DB_MODULE.md, avec l'exception de création vidéo/analyse ci-dessus.

Pour `CompleteJob` :

1. Vérifier d'abord si la même finalisation est déjà persistée (réparer si nécessaire et retourner le résultat idempotent). Sinon lire le snapshot du job et vérifier l'identité de tentative, le type du résultat et la référence attendue. Pour analyse, vérifier dimensions > 0, durée finie non négative, hasAudio et thumbnail attendue.
2. Hors verrou DB, appeler GetFileInfo et vérifier existence, taille positive et type attendu. Cela ne prouve pas l'appartenance à la tentative (voir section 7).
3. Sous verrou DB, revérifier la tentative et la lease ; sauvegarder `videos.json` (COMPLETED, 100, métadonnées d'analyse éventuelles) puis retirer le job et sauvegarder `jobs.json`.
4. Répondre `accepted=true` après confirmation des deux sauvegardes. Un appel répété avec la même tentative finalisée est accepté après réparation d'une éventuelle suppression non persistée.

`FailJob` suit le même ordre, avec FAILED, progression < 100 et erreur non sensible. Seules les erreurs définitives passent par cette méthode ; erreurs temporaires → rollback JMS. Si une écriture échoue, ne pas confirmer la finalisation ; conserver l'information de réparation et bloquer les nouvelles mutations conflictuelles jusqu'à persistance. Ne pas écraser un résultat plus récent. Une répétition d'une finalisation opposée (Complete après Fail, etc.) est refusée, même si l'identifiant correspond.

## 6. Reprise, publication et Dead Letter Queue

Au démarrage, avant d'autoriser les jobs :

- Réparer jobs actifs avec état terminal correspondant (retirer l'entrée), ou job persisté sans état QUEUED (restaurer si compatible).
- Restaurer un job ANALYZE_VIDEO manquant à partir de l'état vidéo initial, si l'original est présent et que le jobId est connu ; autres états actifs sans job : marquer FAILED avec diagnostic, ne pas inventer de succès.
- Conserver les leases persistées jusqu'à expiration ; elles peuvent avoir été sauvegardées avec un léger retard. Pour éviter de reprendre trop tôt après crash Main Server, suspendre les nouvelles autorisations conflictuelles au moins une durée de lease après redémarrage pour les tentatives précédentes. Ne pas republier systématiquement tous les jobs PROCESSING.
- Republier uniquement les jobs non confirmés, même jobId, toutes les 5 s (configurable), après réconciliation. Les jobs publiés restent sous responsabilité du broker persistant. La perte des données du broker nécessite une intervention de maintenance ; pas de garantie de reprise automatique de cette situation.

La DLQ est consommée sur une session transactionnelle distincte. À réception : identifier le job ; si absent/finalisé, confirmer ; si actif et sans tentative valide, enregistrer FAILED `DELIVERY_EXHAUSTED`, sauvegarder puis commit. Si une tentative valide existe, attendre/réexaminer avec une attente bornée et interruptible, ou rollback avec délai DLQ configurable (5 s), sans boucle rapide. Configurer la DLQ pour ne pas éliminer ses propres messages sur rollback ; surveiller et journaliser les échecs persistants. Un message illisible sans jobId est journalisé et confirmé. Ne pas faire de réseau sous le verrou DB. Scheduler et consommateur DLQ vérifient l'état courant à chaque opération.

## 7. Résultats orphelins et limite connue des contrats

Le Storage Server refuse les écrasements, mais `FileRef` ne porte ni jobId ni attemptId. Les tentatives expirées ne peuvent pas être strictement isolées au stockage. On conserve cette limite approuvée, sans modifier `storage.proto`.

- Avant transfert du résultat, le worker doit obtenir un heartbeat accepté et conserver son autorisation pendant le transfert. À perte de lease, arrêter FFmpeg et annuler les transferts ; refuser les callbacks périmés côté Main Server.
- Si une réponse UploadFile est perdue, le worker peut réessayer CompleteJob uniquement avec une preuve locale fiable que son transfert a été confirmé (ou comparaison intégrale des octets du résultat local avec le fichier publié, pendant la même tentative valide). GetFileInfo seul n'est pas une preuve de provenance. Une publication incertaine non prouvée est traitée comme erreur temporaire.
- Si une nouvelle tentative rencontre ALREADY_EXISTS et ne peut établir l'appartenance du fichier à son traitement, ne pas réutiliser, écraser ni supprimer automatiquement ce fichier. Marquer FAILED `ORPHANED_RESULT` lorsque possible ; sinon laisser la DLQ finaliser. Le résultat n'est pas accessible côté HTTP.
- Procédure de maintenance V1 : arrêter les workers concernés (en cas de doute, tous), suspendre les nouvelles soumissions/republications, attendre la fin des transferts, vérifier que le résultat n'est pas référencé comme COMPLETED, supprimer uniquement l'asset orphelin via DeleteFile, puis reprendre. L'utilisateur peut relancer un resize/audio FAILED avec un nouveau jobId. Pour l'analyse FAILED, réimporter le fichier dans la V1 (pas d'endpoint d'analyse à relancer).

Cette politique conservatrice évite les reprises aveugles mais peut nécessiter une intervention après crash. Elle ne garantit pas qu'un ancien worker ne publie jamais pendant une course. Une V2 avec noms par tentative et publication autorisée/fencing au Storage Server résoudrait mieux ce problème ; changement de contrat explicitement hors périmètre. Les tests doivent démontrer la limite, pas la masquer.

## 8. Configuration et tests

```properties
job.leaseSeconds=30
job.recoveryIntervalSeconds=5
jms.broker.url=tcp://localhost:61616
jms.queue.name=video.jobs
jms.dlq.name=video.jobs.dlq
jms.redeliveryDelayMillis=5000
jms.maxDeliveryAttempts=3
```

Tests : soumissions concurrentes, publish perdu, crash entre JSON, callback répété, perte de commit, deux workers sur même job, expiration et ancien callback, progress monotone par tentative, DLQ automatique, erreur de stockage, résultat orphelin, absence de fichier après Complete, arrêt propre. Vérifier que les tâches continuent quand le navigateur ferme et que seule la réussite finale déclenche 100 %. Aucun exactly-once promis ; objectif : état métier cohérent avec livraison au moins une fois.
