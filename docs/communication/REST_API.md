# REST API — version 1.0

Références : [spécification globale](../PROJECT_SPECIFICATION.md), [structure](../PROJECT_STRUCTURE.md). Contrat V1 du Main Server (`HttpServer`, port 8080). Préfixe `/api/`, sans version. Le frontend React utilise `fetch()` sur la même origine (proxy Vite en développement).

## 1. Conventions

JSON UTF-8 (`application/json`), champs camelCase, UUID complets pour `videoId` et `jobId`. Les dates utilisent ISO 8601 UTC. Les réponses de consultation contiennent directement les données ; les mutations réussies renvoient `status: "success"`, `message` et, si applicable, `videoId` ou `jobId`. Les erreurs ont la forme :

```json
{"code":"INVALID_DIMENSIONS","message":"Requested dimensions are invalid."}
```

Toutes les routes sauf login exigent une session valide. Cookie proposé : `session`, opaque, aléatoire, `HttpOnly`, `SameSite=Strict`, `Path=/`, durée 24 h ; `Secure` sous HTTPS. Ne jamais retourner un mot de passe, son hash ou le token dans le JSON. Vérifier l'origine des requêtes de mutation si un header Origin est fourni. Pas de CORS ouvert. Réseau de confiance uniquement en HTTP.

## 2. Routes

| Méthode | Route | Entrée | Succès |
|---|---|---|---|
| POST | `/api/login` | JSON username, password | 200 + cookie |
| DELETE | `/api/logout` | — | 204 + suppression cookie |
| GET | `/api/user` | — | 200 User |
| PUT | `/api/user` | JSON username, name, password facultatif | 200 |
| GET | `/api/videos` | — | 200 Video[] |
| POST | `/api/upload-video` | Header Filename, corps binaire | 201 + videoId |
| PUT | `/api/video/resize` | JSON videoId, width, height | 202 + jobId |
| PATCH | `/api/video/extract-audio` | Query videoId | 202 + jobId |
| GET | `/api/get-video-asset` | Query videoId, type, dimensions selon type | 200 binaire |

Les autres méthodes sur une route connue retournent 405 avec Allow ; une route API inconnue retourne 404, jamais le HTML de la SPA.

## 3. Utilisateurs

Login :
```json
{"username":"liam23","password":"example"}
```
Identifiants incorrects : 401, message générique. Créer une session persistée et retourner le cookie. Réponse 200 : `{"status":"success","message":"Logged in."}`. Logout : invalider le token en base, expirer le cookie et retourner 204 sans corps.

GET user :
```json
{"id":3,"name":"Liam Brown","username":"liam23"}
```
PUT user :
```json
{"username":"liam23","name":"Liam Brown","password":"newPassword"}
```
Le nom et le username sont requis et non vides ; password absent signifie inchangé. Username unique (409 si déjà utilisé). Hacher tout nouveau mot de passe. L'identité provient de la session, jamais d'un ID fourni par le client. Réponse 200 : `{"status":"success","message":"Profile updated."}`.

## 4. Vidéos et progression

GET videos renvoie uniquement les vidéos du propriétaire connecté (tableau vide si aucune). Exemple avec identifiants courts illustratifs :
```json
[
  {
    "id":1,"videoId":"966e8d77","name":"Extra_Large_4k","extension":"mov",
    "dimensions":{"width":3840,"height":2160},"userId":3,
    "durationSeconds":120.5,"hasAudio":true,
    "analysis":{"status":"COMPLETED","progress":100},
    "extractedAudio":{"status":"NOT_REQUESTED","progress":0},
    "resizes":{"1920x1080":{"status":"PROCESSING","progress":45,"jobId":"job-001"}}
  }
]
```
Dimensions, durée et hasAudio peuvent être null avant analyse. États : NOT_REQUESTED (audio), QUEUED, PROCESSING, COMPLETED, FAILED. Progression entière 0–100 ; 100 seulement après finalisation réussie. Un traitement échoué peut exposer `error` (message non sensible). Le polling est effectué toutes les 2 secondes lorsque la vue est active ; au retour sur la page, recharger les données. Aucun endpoint de jobs distinct. La fermeture du navigateur n'annule pas un job.

## 5. Upload

```http
POST /api/upload-video HTTP/1.1
Content-Type: application/octet-stream
Filename: example.mov
Content-Length: 186331136
```
Le corps est le fichier brut, non multipart. Filename est encodé UTF-8 par percent-encoding si nécessaire, décodé une fois et validé comme nom simple (sans chemins ni caractères de contrôle). Le serveur génère un UUID et conserve l'extension normalisée mp4 ou mov. Limite configurable 2 Gio = 2147483648 octets, vérifiée avec un compteur long pendant le transfert, même sans Content-Length. Refuser les fichiers vides et les extensions non acceptées. Transférer avec gRPC sans copie locale ; attendre la confirmation du stockage, persister la vidéo, puis soumettre ANALYZE_VIDEO. La validation du contenu par FFprobe est asynchrone ; un fichier invalide conduit à analysis FAILED. Ne pas rendre la vidéo invalide téléchargeable. Nettoyer les uploads incomplets.

201 Created :
```json
{"status":"success","message":"The file was uploaded successfully.","videoId":"video-uuid"}
```
Ne retourner 201 qu'après acceptation durable de l'upload et de son job d'analyse (voir contrat JMS pour la reprise).

## 6. Traitements

PUT `/api/video/resize` :
```json
{"videoId":"video-uuid","width":1920,"height":1080}
```
Les dimensions sont des entiers positifs et pairs, chacune strictement inférieure à la dimension originale correspondante. Analyse COMPLETED requise. Dimensions exactes, déformation possible, sortie MP4 H.264. Un resize déjà QUEUED, PROCESSING ou COMPLETED retourne 409 ; FAILED autorise une nouvelle demande avec nouveau jobId.

PATCH `/api/video/extract-audio?videoId=video-uuid` : pas de corps. Analyse COMPLETED et hasAudio=true requis. Même règle de doublon et de retry que pour resize. Sortie MP3.

Réponse commune 202 Accepted :
```json
{"status":"success","message":"The job has been queued.","jobId":"job-uuid"}
```
Persister l'état QUEUED avant publication ; ne pas attendre FFmpeg. Les vérifications et la création du job doivent être atomiques du point de vue des requêtes concurrentes.

## 7. Assets

Exemple : `GET /api/get-video-asset?videoId=966e8d77&type=resize&dimensions=1920x1080`.

| type | Nom interne | Content-Type | Content-Disposition |
|---|---|---|---|
| original | original.mp4 ou original.mov | video/mp4 ou video/quicktime | attachment |
| thumbnail | thumbnail.jpg | image/jpeg | inline |
| audio | audio.mp3 | audio/mpeg | attachment |
| resize | WIDTHxHEIGHT.mp4 | video/mp4 | attachment |

`videoId` et `type` obligatoires ; `dimensions` obligatoire uniquement pour resize, format canonique `1920x1080`, interdit pour les autres types. Ne jamais accepter de chemin libre. Original accessible après analyse réussie ; miniature après analyse terminée ; résultat après COMPLETED. Un asset demandé mais non disponible retourne 409 ; un asset inconnu retourne 404. Vérifier l'appartenance avant toute interrogation du stockage. Récupérer GetFileInfo, puis relayer DownloadFile vers la réponse HTTP avec buffers bornés. Utiliser Content-Length (long) si connu ; sinon transfert HTTP chunked. Le nom de téléchargement est validé et correctement échappé. Si le flux échoue après envoi des headers, fermer la réponse, ne pas écrire du JSON dans le flux binaire. Annuler le RPC si le client se déconnecte. HTTP Range hors périmètre V1 : réponse complète 200, pas de 206 ni reprise partielle.

## 8. Erreurs et validation

| HTTP | Cas / code indicatif |
|---|---|
| 400 | INVALID_REQUEST, INVALID_DIMENSIONS, NO_AUDIO_TRACK |
| 401 | INVALID_SESSION, INVALID_CREDENTIALS |
| 403 | FORBIDDEN (origine interdite, par exemple) |
| 404 | VIDEO_NOT_FOUND (y compris vidéo d'un autre utilisateur), ASSET_NOT_FOUND |
| 409 | JOB_ALREADY_EXISTS, ANALYSIS_NOT_READY, ASSET_NOT_READY, USERNAME_TAKEN |
| 413 | FILE_TOO_LARGE |
| 415 | UNSUPPORTED_MEDIA_TYPE |
| 500 | INTERNAL_ERROR |
| 503 | SERVICE_UNAVAILABLE (broker ou stockage temporairement inaccessible) |

Ne pas divulguer les chemins locaux, exceptions ou secrets. Tests : login/logout, expiration, profil, isolation de deux utilisateurs, upload > limite et sans Content-Length, upload MOV/MP4, dimensions impaires et trop grandes, doublons concurrents, retry après FAILED, fermeture/reconnexion, miniature inline, téléchargement intègre par streaming et panne du stockage.
