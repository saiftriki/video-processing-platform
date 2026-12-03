# Storage Access Module — Spécification technique

Version 1.0 · Distributed Video Processing Platform · V1

Références : [structure](../PROJECT_STRUCTURE.md), [REST](../communication/REST_API.md), [gRPC](../communication/GRPC_CONTRACTS.md), [Storage Server](../storage-server/STORAGE_SERVER.md).

## 1. Responsabilités

Module interne du Main Server, dans `com.videoplatform.mainserver.storage`. Il encapsule le client gRPC du Storage Server et relie les flux HTTP aux flux gRPC sans fichier multimédia temporaire ni chargement intégral en mémoire. Il ne gère ni authentification, ni propriété des vidéos, ni jobs. Le contrôleur ou le JobManager décide quels fichiers sont accessibles. Le Storage Server reste l'autorité sur les fichiers physiques.

## 2. Classes et interfaces

| Classe | Rôle |
|---|---|
| `StorageClient` | Canal gRPC réutilisable, stubs, quatre opérations réseau |
| `StorageException` | Erreur interne typée (code gRPC, cause, caractère temporaire) |
| `StorageConfig` | Adresse, délais et limites de streaming (package `mainserver.config`) |

Ne pas importer de classes de l'application `storage-server`. Réutiliser les messages générés dans `com.videoplatform.contracts.grpc.storage`. Signatures indicatives :

```java
public final class StorageClient implements AutoCloseable {
    public FileInfo upload(FileRef file, InputStream source,
                           OptionalLong expectedSize) throws IOException { /* ... */ }
    public FileInfo getFileInfo(FileRef file) throws IOException { /* ... */ }
    public void download(FileRef file, OutputStream destination,
                         long expectedSize) throws IOException { /* ... */ }
    public boolean delete(FileRef file) throws IOException { /* ... */ }
    public void close() { /* ... */ }
}
```

Les flux fournis appartiennent à l'appelant (le contrôleur ferme l'échange HTTP). Le client gRPC ferme/annule ses ressources propres, sans fermer prématurément la réponse HTTP. Le caller ne réutilise pas un flux après échec. `StorageException` peut étendre `IOException` pour conserver une API simple.

## 3. Configuration et canal

```properties
storage.host=localhost
storage.port=50052
storage.maxFileSizeBytes=2147483648
storage.chunkSizeBytes=65536
grpc.maxInboundMessageSize=1048576
grpc.unaryTimeoutSeconds=5
grpc.transferTimeoutSeconds=1800
```

Un `ManagedChannel` partagé par les threads du Main Server, stub asynchrone pour upload et stub bloquant pour unary/download. Créer un stub avec deadline par appel, ne pas recréer un canal par requête. Plaintext uniquement sur réseau de confiance. Compression de fichiers désactivée. Les délais s'appliquent à chaque RPC entier ; un délai gRPC n'est pas un timeout HTTP de lecture du navigateur.

## 4. Upload : HTTP vers gRPC

1. Le contrôleur authentifie, valide `Filename`, extension, taille annoncée, puis génère `videoId` et `FileRef` (`original.mp4` ou `original.mov`).
2. Le client ouvre `UploadFile` et envoie exactement un `FileMetadata` en premier ; `size_bytes` est absent si la taille est inconnue.
3. Lire le corps HTTP dans un buffer de 64 Kio. Compter les octets avec `long`, vérifier les limites et envoyer des `UploadChunk.data` non vides. Construire chaque `ByteString` à partir du nombre réel d'octets lus.
4. Respecter `ClientCallStreamObserver.isReady()` et le signal `setOnReadyHandler()` (installé via `ClientResponseObserver.beforeStart`) ; attendre avec une primitive de synchronisation bornée par la deadline, sans boucle active. Ne pas effectuer de lecture HTTP bloquante dans le callback gRPC. Un seul producteur écrit dans le flux.
5. Vérifier EOF, taille non nulle et taille annoncée. Terminer par `onCompleted()`, attendre `UploadResponse`, vérifier référence et taille retournées. Le stockage publie le fichier uniquement après réception complète.
6. Le contrôleur persiste la vidéo et son job `ANALYZE_VIDEO` selon le Video Processing Module. Répondre 201 seulement après la confirmation durable et la publication JMS.

En cas de dépassement de taille, interruption HTTP, annulation ou erreur gRPC : annuler le RPC, débloquer les attentes, fermer l'échange HTTP. Si le stockage a peut-être publié le fichier, utiliser `GetFileInfo` pour le diagnostic ; ne pas réessayer automatiquement avec un corps HTTP déjà consommé. Si l'upload est confirmé mais l'enregistrement métier échoue, ne supprimer le fichier que si l'absence de référence métier est certaine ; sinon journaliser l'UUID pour réconciliation. Pas de suppression aveugle d'un original déjà référencé.

## 5. Download : gRPC vers HTTP

Le contrôleur vérifie la session, le propriétaire et l'état métier, résout `FileRef`, appelle `getFileInfo` puis définit `Content-Type`, `Content-Disposition` et `Content-Length` (long). Aucun Range en V1. Pour une taille inconnue, `sendResponseHeaders(200, 0)` permet le mode chunked ; le contrat de stockage fournit normalement la taille réelle.

`download` utilise l'itérateur du stub bloquant, dans un `Context.CancellableContext` propre à la requête. Lire un chunk à la fois, valider la taille et écrire vers `OutputStream`. Vérifier la quantité totale à EOF. Ne pas concaténer les chunks. Annuler le contexte en cas de déconnexion ou d'échec de l'écriture HTTP ; le serveur distant doit fermer son flux. Les délais et la pression naturelle du flux limitent les ressources. Une erreur survenant après l'envoi des headers impose de fermer la réponse, jamais d'ajouter du JSON au fichier.

## 6. Métadonnées, suppression et erreurs

`getFileInfo` retourne le `FileInfo` du contrat (référence, taille, MIME). `delete` est interne et idempotent ; `false` signifie absent. Ne pas effacer un résultat ambigu ou encore utilisé par un worker. Aucun mécanisme de remplacement des fichiers publiés.

| Statut gRPC | Interprétation HTTP (avant engagement des headers) |
|---|---|
| `INVALID_ARGUMENT` | 400 si requête invalide ; 500 si défaut interne de référence |
| `NOT_FOUND` | 404 si asset inconnu ; 503 si résultat attendu absent au stockage |
| `ALREADY_EXISTS`, `FAILED_PRECONDITION` | 409 si conflit utilisateur ; sinon erreur interne à traiter |
| `RESOURCE_EXHAUSTED` | 413 si dépassement de taille confirmé ; sinon 503 pour saturation/espace |
| `UNAVAILABLE`, `DEADLINE_EXCEEDED` | 503 |
| `INTERNAL` | 500 |

Ne jamais exposer la stack trace, les chemins internes ou les messages bruts du stockage. Retry borné uniquement pour une lecture unary idempotente, dans son budget de temps ; pas de retry automatique d'un transfert commencé. Une erreur `CANCELLED` causée par une déconnexion ne nécessite pas de réponse HTTP supplémentaire.

## 7. Concurrence et validation

Le client est partagé ; buffers, contexte, compteur et état du streaming sont propres à chaque appel. Ne pas maintenir le verrou DB lors d'une opération réseau. Les threads HTTP peuvent rester occupés pendant un transfert ; le pool de 16 threads borne la concurrence HTTP, le Storage Server limite les transferts à 8. Les callbacks gRPC ne doivent jamais attendre un thread HTTP qui attend lui-même ce callback.

Tests : tailles > 1 Mio et proches de 2 Gio (avec hash comparé), longueur inconnue, limite dépassée, client lent, déconnexion, deadline, erreur avant/après headers, saturation, absence de copie locale, deux téléchargements concurrents, fermeture du canal à l'arrêt. Tester les cas où un fichier est publié mais la réponse gRPC est perdue.
