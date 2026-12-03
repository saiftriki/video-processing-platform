# HTTP Module — Spécification technique

Version 1.0 · Distributed Video Processing Platform · V1

Références : [REST API](../communication/REST_API.md), [DB](DB_MODULE.md), [Storage Access](STORAGE_ACCESS_MODULE.md), [Video Processing](VIDEO_PROCESSING_MODULE.md), [structure](../PROJECT_STRUCTURE.md).

## 1. Rôle et organisation

Module du Main Server basé sur `com.sun.net.httpserver.HttpServer` (Java 21). Il sert la SPA React compilée, reçoit les requêtes REST, authentifie, valide et délègue la logique métier. Aucune manipulation directe des fichiers JSON ni des sessions JMS. Aucun traitement FFmpeg.

| Package sous `com.videoplatform.mainserver.http` | Classes proposées |
|---|---|
| racine | `HttpModule`, `Router`, `HttpResponse`, `StaticFileHandler` |
| `controller` | `UserController`, `VideoController` |
| `auth` | `SessionAuth`, `PasswordHasher` |

Le Main Server injecte `DB`, `JobManager`, `StorageClient`, configuration et ObjectMapper. Les noms des méthodes reflètent les routes validées et l'ancienne API Node.js. `Router` associe méthode + chemin exact à un handler ; les contextes de HttpServer correspondent à des préfixes, vérifier explicitement le chemin pour éviter les routes accidentelles.

## 2. Routes (contrat normatif : REST_API.md)

| Méthode et route | Handler | Succès |
|---|---|---|
| POST `/api/login` | `logUserIn` | 200 |
| DELETE `/api/logout` | `logUserOut` | 204 |
| GET `/api/user` | `sendUserInfo` | 200 |
| PUT `/api/user` | `updateUser` | 200 |
| GET `/api/videos` | `getVideos` | 200 |
| POST `/api/upload-video` | `uploadVideo` | 201 |
| PATCH `/api/video/extract-audio` | `extractAudio` | 202 |
| PUT `/api/video/resize` | `resizeVideo` | 202 |
| GET `/api/get-video-asset` | `getVideoAsset` | 200 binaire |

Préfixe `/api/` sans version. Route API inconnue → 404 JSON ; méthode invalide → 405 + Allow. Pas de route signup, suppression vidéo ni endpoint jobs V1. Ne pas accepter les requêtes API via le fallback SPA. Parser la query une fois, refuser les paramètres requis dupliqués, les UUID invalides et les tailles/dimensions hors limites. Les mutations JSON ont un corps borné (64 Kio proposé) et un Content-Type adapté ; les corps inconnus ou invalides retournent 400/415/413. Réponses JSON UTF-8, erreurs `{ "code": "...", "message": "..." }`, pas de stack trace.

## 3. Authentification et profil

Toutes les routes API sauf login sont privées. `SessionAuth` lit le cookie `session`, récupère une session non expirée dans DB et fournit `userId`. Cookie opaque de 32 octets aléatoires (`SecureRandom`, Base64 URL-safe), `HttpOnly; SameSite=Strict; Path=/; Max-Age=86400`, `Secure` si HTTPS. Session persistée 24 h, invalidée lors du logout. Refuser un Origin non autorisé sur les mutations lorsqu'il est fourni, y compris login ; pas de CORS ouvert. En développement, autoriser explicitement l'origine Vite configurée. En production, même origine. HTTP clair seulement sur réseau de confiance.

`PasswordHasher` utilise PBKDF2WithHmacSHA256, sel individuel de 16 octets minimum, clé de 256 bits et 600 000 itérations proposées (configurable), vérification en temps constant via `MessageDigest.isEqual`. Format encodé proposé `pbkdf2-sha256$600000$<base64Salt>$<base64Hash>`. Ne pas journaliser identifiants secrets ou tokens ; aucun hash dans les DTO REST. Limiter les essais de login dans une démo exposée à plusieurs clients ; pas de système de sécurité d'entreprise en V1.

`UserController` : login valide username/password, crée la session durablement et écrit le cookie ; logout supprime la session durablement et expire le cookie ; GET retourne id/name/username ; PUT vérifie name/username non vides, username unique sous verrou DB et password facultatif. Hacher hors verrou DB ; protéger les mises à jour concurrentes par opération atomique ou contrôle du snapshot courant. Aucun mot de passe en clair sur disque. Pour l'initialisation des utilisateurs de démonstration, voir DEPLOYMENT.md.

## 4. Contrôleurs vidéo

`getVideos` renvoie les snapshots du propriétaire, convertis en DTO publics (pas de token ni d'identifiant de tentative). Exposer `id`, `videoId`, `name`, `extension`, `userId`, dimensions, durée, hasAudio, analyse et états. Les détails techniques de tentative/lease restent internes.

`uploadVideo` vérifie la session et le header Filename (percent-encoding UTF-8, décoder une fois, nom simple), extension mov/mp4 normalisée et Content-Type `application/octet-stream`. Générer un UUID complet, conserver le nom d'affichage séparé de la référence de stockage. Refuser taille nulle ou > 2 Gio si Content-Length disponible ; compter en `long` dans tous les cas. Relayer directement l'InputStream à StorageClient. Après confirmation, créer vidéo et job d'analyse via JobManager. Retourner 201 uniquement après persistance et confirmation publication ; 503 en cas d'incertitude. Les fichiers invalides détectés par FFprobe restent en analyse FAILED, non téléchargeables. Ne pas charger le corps intégralement ni créer de copie locale.

`resizeVideo` lit JSON `{videoId,width,height}` ; `extractAudio` lit query `videoId`, sans corps. Vérifier propriété, analyse, présence audio et dimensions via JobManager, sous une opération atomique DB pour les doublons. Ne jamais attendre la fin du job. Retourner 202 avec jobId ; les traitements survivent à la déconnexion web.

`getVideoAsset` reçoit videoId/type/dimensions ; résoudre le FileRef à partir des métadonnées fiables, vérifier propriété et état avant appel au stockage. `dimensions` uniquement pour resize (forme canonique WIDTHxHEIGHT). Original et thumbnail exigent analyse COMPLETED, autres résultats COMPLETED. Vidéo d'un autre utilisateur → 404. Pour téléchargement, utiliser Content-Length long, MIME issu de GetFileInfo, Content-Disposition attachment avec nom sûr (ASCII fallback et filename* UTF-8 si nécessaire) ; thumbnail inline. Pas de Range, répondre 200 complet. Transfert via StorageClient, erreur tardive → fermer la connexion sans JSON ajouté. Le code ne redirige jamais le navigateur vers gRPC.

## 5. Fichiers statiques

Servir `web-client/dist/` sur la même origine. Handler GET/HEAD, MIME selon extension (HTML, JS, CSS, SVG, PNG, ICO etc.). Normaliser le chemin, vérifier confinement au répertoire racine et refuser liens symboliques/chemins traversants. Ne pas exposer `data/`, `storage/`, fichiers de configuration ou répertoires. `index.html` sans cache long ; assets Vite hachés peuvent avoir un cache long. Fallback `index.html` uniquement pour les navigations SPA non-API (GET/HEAD de routes connues ou chemins sans extension), pas pour un asset statique manquant. Le mode dev Vite relaie `/api/` vers HTTP 8080.

## 6. Configuration et concurrence

```properties
http.host=0.0.0.0
http.port=8080
http.threadPoolSize=16
http.requestQueueSize=32
http.maxJsonBodyBytes=65536
http.frontendDirectory=./web-client/dist
http.sessionDurationHours=24
http.allowedOrigins=http://localhost:8080,http://localhost:5173
upload.maxFileSizeBytes=2147483648
```

Pool HTTP fixe de 16 threads, file d'attente bornée (32 proposée) ; ne pas créer un thread par connexion sans limite. Rejeter/fermer proprement les connexions en saturation ; 503 si un handler est encore en mesure de répondre. Les gros uploads/downloads occupent un thread HTTP ; proposer au plus 8 transferts HTTP actifs via Semaphore avec `tryAcquire`, libéré dans finally, pour garder des threads disponibles pour login/polling. La limite de 8 transferts du Storage Server reste globale, workers inclus. Les appels réseau et le hachage se font hors verrou DB. `HttpResponse` centralise les headers et codes ; fermer systématiquement `HttpExchange`, request/response streams. Pour 204, utiliser longueur `-1` sans corps. Ne jamais écrire deux réponses.

## 7. Erreurs, tests et limites

Appliquer REST_API.md et STORAGE_ACCESS_MODULE.md : 401 session/identifiants, 400 paramètres invalides/audio absent, 403 origine refusée, 404 vidéo inconnue/non possédée, 409 doublon ou traitement non disponible, 413 upload trop gros, 415 format non accepté, 500 interne, 503 dépendance/saturation. Les exceptions métier sont mappées de manière centralisée ; les erreurs réseau tardives sont journalisées avec identifiants non sensibles.

Tests : toutes les routes/méthodes, cookie et expiration, deux utilisateurs, unicité profil, corps trop gros, fichier sans longueur déclarée, en-têtes Unicode, path traversal, traitement asynchrone et retry, téléchargement proche de 2 Gio, annulation, saturation, assets Vite et fallback, erreur après headers. Aucun HTTPS de production, Range, multipart ni inscription en V1.
