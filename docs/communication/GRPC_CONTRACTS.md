# gRPC Contracts — version 1.0

Références : [spécification globale](../PROJECT_SPECIFICATION.md), [JMS](JMS_CONTRACT.md). Contrats Proto3 dans `shared-contracts/src/main/proto/`. Main Server : JobControlService sur 50051 ; Storage Server : StorageService sur 50052. Workers clients des deux services ; Main Server client du stockage. Aucun port entrant sur les workers.

## 1. Conventions

Chunks 65536 octets maximum, message entrant 1 Mio, tailles int64, upload maximal 2 Gio (2147483648 octets), compression des fichiers désactivée. Délais configurables : unary 5 s, transfert 30 min. Canal réutilisé, fermé à l'arrêt. TLS désactivé uniquement en démonstration sur réseau de confiance ; ne pas exposer les ports internes publiquement. Les contrats ci-dessous sont les schémas proposés à implémenter, pas du code déjà compilé.

## 2. storage.proto

```protobuf
syntax = "proto3";
package videoplatform.storage;
option java_package = "com.videoplatform.contracts.grpc.storage";
option java_multiple_files = true;
option java_outer_classname = "StorageProto";

service StorageService {
  rpc UploadFile(stream UploadChunk) returns (UploadResponse);
  rpc DownloadFile(FileRequest) returns (stream FileChunk);
  rpc GetFileInfo(FileRequest) returns (FileInfo);
  rpc DeleteFile(FileRequest) returns (DeleteResponse);
}

message FileRef {
  string video_id = 1;
  string filename = 2;
}
message FileMetadata {
  FileRef file = 1;
  optional int64 size_bytes = 2;
}
message UploadChunk {
  oneof payload {
    FileMetadata metadata = 1;
    bytes data = 2;
  }
}
message UploadResponse {
  FileInfo info = 1;
}
message FileRequest {
  FileRef file = 1;
}
message FileChunk {
  bytes data = 1;
}
message FileInfo {
  FileRef file = 1;
  int64 size_bytes = 2;
  string content_type = 3;
}
message DeleteResponse {
  bool deleted = 1;
}
```

### Règles du stockage

- FileRef contient un UUID vidéo complet et un nom simple parmi `original.mp4`, `original.mov`, `thumbnail.jpg`, `audio.mp3`, `WIDTHxHEIGHT.mp4`. Les dimensions dans les noms sont des entiers positifs pairs. Interdire chemins absolus, séparateurs, `..`, liens symboliques et toute résolution hors de `storage/`.
- UploadFile : premier message metadata unique, puis chunks data non vides. Compter les octets avec long, vérifier la taille annoncée si présente et la limite totale ; refuser le fichier vide. Écrire dans un fichier temporaire unique sur le même système de fichiers, publier par renommage atomique si disponible, puis répondre avec FileInfo. Sur annulation/échec, supprimer le temporaire. Ne jamais exposer un fichier partiel.
- Les fichiers publiés sont immuables en V1 : une destination existante retourne ALREADY_EXISTS ; les retries doivent vérifier le résultat existant et le réutiliser uniquement s'il correspond au même traitement logique. Le module de traitement doit coordonner les retries et le remplacement éventuel d'un résultat orphelin avant nouvelle écriture ; pas de remplacement concurrent non contrôlé.
- DownloadFile : ouvrir uniquement le fichier publié, envoyer les données par chunks jusqu'à EOF ; pas de ranges en V1. GetFileInfo fournit taille réelle et MIME déterminé par le nom autorisé. DeleteFile est interne et idempotent (`deleted=false` si absent) ; ne pas l'exposer à l'utilisateur.
- Utiliser les mécanismes de flow control gRPC et des buffers bornés (pas de lecture intégrale du fichier en mémoire). Fermer les flux à la fin ou en cas d'annulation. Côté Main Server, relayer HTTP ↔ gRPC sans copie disque. Côté worker, utiliser un dossier temporaire par job et tentative.

## 3. job_control.proto

```protobuf
syntax = "proto3";
package videoplatform.jobcontrol;
option java_package = "com.videoplatform.contracts.grpc.jobcontrol";
option java_multiple_files = true;
option java_outer_classname = "JobControlProto";
import "storage.proto";

service JobControlService {
  rpc StartJob(StartJobRequest) returns (StartJobResponse);
  rpc UpdateProgress(ProgressRequest) returns (JobResponse);
  rpc CompleteJob(CompletionRequest) returns (JobResponse);
  rpc FailJob(FailureRequest) returns (JobResponse);
}

enum StartDecision {
  START_DECISION_UNSPECIFIED = 0;
  EXECUTE = 1;
  ALREADY_FINALIZED = 2;
  BUSY = 3;
  RETRY_LATER = 4;
}
message StartJobRequest {
  string job_id = 1;
  string worker_id = 2;
  int32 delivery_count = 3;
}
message StartJobResponse {
  StartDecision decision = 1;
  string attempt_id = 2;
  videoplatform.storage.FileRef original = 3;
  videoplatform.storage.FileRef output = 4;
  int32 lease_seconds = 5;
}
message AttemptRef {
  string job_id = 1;
  string worker_id = 2;
  string attempt_id = 3;
}
message ProgressRequest {
  AttemptRef attempt = 1;
  int32 progress = 2;
}
message AnalysisResult {
  int32 width = 1;
  int32 height = 2;
  double duration_seconds = 3;
  bool has_audio = 4;
  videoplatform.storage.FileRef thumbnail = 5;
}
message CompletionRequest {
  AttemptRef attempt = 1;
  oneof result {
    AnalysisResult analysis = 2;
    videoplatform.storage.FileRef output = 3;
  }
}
message FailureRequest {
  AttemptRef attempt = 1;
  string error_code = 2;
  string message = 3;
}
message JobResponse {
  bool accepted = 1;
}
```

### Règles de contrôle

StartJob vérifie l'existence du job actif, son état, les résultats déjà finalisés et l'autorisation d'exécution. EXECUTE retourne les références original et output attendues (thumbnail pour ANALYZE_VIDEO), un attempt_id unique et une durée de lease proposée de 30 s, configurable. Une répétition du même StartJob par le même worker et la même livraison doit retourner la même autorisation si encore valide ; les workerId doivent être uniques par instance. ALREADY_FINALIZED inclut les jobs retirés/remplacés reconnus comme obsolètes ; BUSY signifie une tentative valide en cours, RETRY_LATER une indisponibilité temporaire. Un job inconnu non identifiable comme obsolète retourne NOT_FOUND.

UpdateProgress vérifie le triplet jobId/workerId/attemptId, accepte 0–99, conserve une progression non décroissante pour la tentative, renouvelle la lease. Envoyer environ toutes les secondes, même pendant les transferts ou sans changement de pourcentage. Une nouvelle tentative peut repartir de 0. Les callbacks d'une ancienne tentative sont refusés. Les workers doivent arrêter le traitement s'ils perdent durablement leur autorisation ; ne pas publier un résultat après expiration. La publication doit être coordonnée par le gestionnaire de jobs pour éviter les courses entre tentatives.

CompleteJob vérifie le type de résultat, les références prévues et l'existence du fichier complet au stockage. ANALYZE_VIDEO fournit les dimensions positives, la durée non négative, has_audio et la miniature. RESIZE et EXTRACT_AUDIO fournissent la référence du fichier produit. Enregistrer COMPLETED/progress=100 dans videos.json puis retirer le job actif. FailJob enregistre FAILED et une erreur non sensible, puis retire le job. Les deux méthodes répondent accepted=true uniquement après persistance durable ; un appel répété avec la même tentative finalisée retourne également true. Conserver dans l'état vidéo le dernier jobId et attemptId finalisés pour cette déduplication. Ne jamais modifier un traitement plus récent avec un ancien callback. Les erreurs temporaires relèvent du rollback JMS, pas de FailJob.

## 4. Erreurs gRPC

| Code | Utilisation |
|---|---|
| INVALID_ARGUMENT | Référence, séquence de chunks, dimensions ou progression invalide |
| NOT_FOUND | Fichier ou job inconnu |
| ALREADY_EXISTS | Fichier publié déjà présent |
| FAILED_PRECONDITION | Tentative périmée, résultat incompatible ou non disponible |
| RESOURCE_EXHAUSTED | Taille limite dépassée, espace disque insuffisant |
| UNAVAILABLE | Dépendance temporairement indisponible |
| DEADLINE_EXCEEDED / CANCELLED | Timeout ou annulation |
| INTERNAL | Erreur interne non détaillée au client |

Le succès est exprimé par le statut gRPC OK ; ne pas masquer une erreur de transport dans un booléen. Les décisions métier StartDecision sont des réponses normales. Les erreurs temporaires sont réessayables de façon bornée ; ne jamais réessayer aveuglément un upload partiellement exécuté. Réconcilier son résultat avec GetFileInfo.

## 5. Tests de contrat

Compiler les deux fichiers proto avec les versions du parent Maven ; vérifier stubs et packages. Tester fichier de plus de 1 Mio, fichier proche de 2 Gio, transfert interrompu, metadata absente/dupliquée, taille incorrecte, traversée de chemin, fichier existant, intégrité des octets, suppression idempotente, pression du flux, timeout. Tester StartJob répété, deux workers sur le même job, progression périmée, finalisation répétée, résultat absent et reprise après redelivery. Les détails de coordination des écritures lors d'une perte de lease restent à implémenter et à tester dans les modules concernés.
