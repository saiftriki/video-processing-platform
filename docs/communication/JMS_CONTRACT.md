# JMS Contract — version 1.0

Références : [spécification globale](../PROJECT_SPECIFICATION.md), [gRPC](GRPC_CONTRACTS.md). Jakarta Messaging 3.1.0 et ActiveMQ Artemis (version cible dans PROJECT_STRUCTURE.md). Main Server producteur ; Video Workers consommateurs concurrents. Aucun fichier multimédia dans JMS.

## 1. Configuration

| Paramètre | Valeur initiale |
|---|---|
| Broker URL | tcp://localhost:61616 |
| Address / Queue | video.jobs / video.jobs |
| Routing | ANYCAST |
| Queue durable | true |
| Message | TextMessage, JSON UTF-8 |
| DeliveryMode | PERSISTENT |
| Consumer session | Transactionnelle |
| consumerWindowSize | 0 |
| Redelivery delay | 5000 ms |
| Max delivery attempts | 3 au total |
| Dead letter address / queue | video.jobs.dlq / video.jobs.dlq |
| Jobs simultanés par worker | 1 |

La DLQ est une queue technique de récupération, pas une seconde queue métier. Le Main Server la consomme automatiquement avec une session transactionnelle distincte. Les noms, URL et identifiants sont configurables. Authentifier les connexions au broker ; ne pas exposer le broker sur Internet.

Extrait indicatif de `broker.xml` (dans les sections existantes appropriées) :
```xml
<address name="video.jobs">
  <anycast><queue name="video.jobs" durable="true"/></anycast>
</address>
<address name="video.jobs.dlq">
  <anycast><queue name="video.jobs.dlq" durable="true"/></anycast>
</address>
```
```xml
<address-setting match="video.jobs">
  <dead-letter-address>video.jobs.dlq</dead-letter-address>
  <redelivery-delay>5000</redelivery-delay>
  <max-delivery-attempts>3</max-delivery-attempts>
</address-setting>
```
Configurer le client Artemis avec `consumerWindowSize=0` pour limiter la prélecture. Chaque worker reçoit et traite séquentiellement les messages ; ne pas partager une Session JMS entre threads concurrents.

## 2. Message métier

```json
{
  "jobId":"job-uuid",
  "videoId":"video-uuid",
  "type":"RESIZE",
  "parameters":{"width":1920,"height":1080}
}
```

| Champ | Type | Règle |
|---|---|---|
| jobId | string | UUID unique, stable pendant les retries |
| videoId | string | UUID de la vidéo |
| type | enum string | ANALYZE_VIDEO, RESIZE, EXTRACT_AUDIO |
| parameters | object | width et height entiers pour RESIZE ; objet vide sinon |

DTO communs dans `com.videoplatform.contracts.jms` : `JobMessage`, `JobType`, `JobParameters`. Ne pas inclure utilisateur, token, chemin absolu ou progression. Le worker obtient la référence du fichier original via StartJob. Le message ne constitue pas l'autorité métier ; le Main Server vérifie sa correspondance avec le job enregistré.

## 3. Publication et reprise

1. Sous synchronisation DB, valider le traitement, créer le job et son état QUEUED dans les données métier, sauvegarder durablement.
2. Publier le TextMessage persistant ; attendre confirmation de l'envoi (commit si session producteur transactionnelle).
3. Retourner 202 au client (201 pour l'upload avec analyse).

JSON et JMS ne sont pas une transaction commune. En cas d'échec ou d'incertitude de publication, conserver le job actif et son identifiant ; prévoir une republication contrôlée au redémarrage et périodiquement tant que la publication n'est pas confirmée. Ne pas créer de nouveau jobId pour une republication. Une réponse 503 peut correspondre à une publication incertaine ; le client doit relire /api/videos avant de réessayer. Un job définitivement finalisé ne doit pas être republié. La logique de réconciliation appartient au Video Processing Module.

## 4. Consommation

1. Recevoir un message dans une session transactionnelle ; valider le JSON.
2. Appeler StartJob avec jobId, workerId et numéro de livraison JMSXDeliveryCount. Respecter sa décision et le jeton d'exécution retourné.
3. Si autorisé, télécharger l'original via gRPC, exécuter FFmpeg/FFprobe, transmettre la progression, déposer le résultat dans le Storage Server.
4. Appeler CompleteJob ou FailJob selon le résultat ; attendre la confirmation durable du Main Server.
5. Confirmer par `session.commit()` et nettoyer le dossier temporaire. Une erreur de commit peut déclencher une nouvelle livraison ; les appels de contrôle doivent être idempotents.

| Situation | Action |
|---|---|
| Succès | CompleteJob puis commit |
| Erreur métier ou FFmpeg définitive | FailJob puis commit |
| Panne réseau temporaire | rollback, sans finaliser FAILED |
| Worker interrompu | Livraison non confirmée redistribuable |
| Job déjà finalisé ou remplacé | commit sans traitement |
| Exécution déjà active et valide | Ne pas traiter le doublon ; commit seulement si une autre livraison valide reste responsable du job |
| Job temporairement non autorisé / décision incertaine | rollback |
| Message invalide | rollback jusqu'à DLQ ; journaliser sans secrets |

Le broker fournit une livraison au moins une fois, pas une exécution exactement une fois. Une tentative réessayée peut revenir à QUEUED ou redémarrer PROCESSING à 0. L'autorité d'exécution doit être contrôlée par le Main Server ; utiliser un jeton par tentative et une expiration renouvelée par la progression/heartbeat. Ne pas laisser une tentative périmée finaliser un job. Les détails de verrouillage et de réconciliation seront spécifiés dans le module de traitement.

## 5. Dead Letter Queue

Après 3 livraisons infructueuses, Artemis redirige le message vers `video.jobs.dlq`. Le Main Server consomme la DLQ, extrait jobId et vérifie l'état courant. Si le job reste actif et sans tentative valide concurrente, marquer FAILED dans videos.json avec une erreur générique, sauvegarder puis retirer le job de jobs.json. Confirmer le message DLQ uniquement après cette finalisation durable. Si le job est déjà finalisé ou remplacé, confirmer sans modifier la vidéo. Si une tentative valide existe, différer la résolution et réexaminer le job ; ne pas écraser son résultat. Pour un message illisible sans jobId, journaliser et confirmer (pas de boucle infinie). Une nouvelle demande utilisateur après FAILED crée un nouvel identifiant.

## 6. Tests

Vérifier persistance du broker, distribution à deux workers, une tâche active par worker, rollback et redistribution, arrêt brutal du worker, trois échecs et consommation automatique DLQ, publication incertaine, réception du même jobId deux fois, expiration d'une tentative, finalisation déjà persistée avant perte du commit. Vérifier qu'un message ancien ne modifie pas un nouveau traitement et qu'aucun résultat partiel n'est déclaré COMPLETED.
